package com.zenmax.vpn.cloud

import android.content.Context
import android.util.Log
import com.zenmax.vpn.data.DnsBootstrap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * ConfigCloud — client for the zenmax-config Worker.
 *
 * Server-driven operators: GET /api/operators -> [{id,name_fa,enabled,sort}].
 * Cached 24h in SharedPreferences; fallback list baked in for offline first-run.
 *
 * Reversibility: pure addition. No existing file modified to add this file.
 */
object ConfigCloud {

    private const val TAG = "ConfigCloud"
    const val DEFAULT_BASE_URL = "https://zenmax-config.alineysan-naha.workers.dev"

    /** Hosts under this suffix are resolved from [PINNED_EDGE_IPS], never DNS. */
    private const val WORKER_HOST_SUFFIX = ".workers.dev"

    /**
     * Zero-DNS bootstrap for the worker host.
     *
     * Why pins: some Iranian operators poison the system-DNS answer for
     * *.workers.dev (a wrong-but-valid IP, so "try system first" is useless)
     * AND block public DoH entirely — live-observed: system NXDOMAIN plus
     * Cloudflare and Google resolvers both unreachable. With resolution gone
     * the worker is unreachable too, and with it the IP→ASN operator hint —
     * which is why a hotspot on such a line fell back to "general".
     *
     * Cloudflare serves every worker on EVERY edge IP by SNI, so the
     * hostname never needs resolving. First two entries are this worker's
     * own A records, the rest are generic Cloudflare edges; if one is
     * unreachable OkHttp moves to the next. TLS hostname verification still
     * runs, so a poisoned or hostile address can never impersonate the
     * worker — the connection simply fails.
     *
     * Policy parity (Cloudflare Self-Serve Subscription Agreement 2.2.1(b)):
     * traffic for our domain may only be sent to Cloudflare-assigned IPs, and
     * SNI/Host must always be our OWN hostname (domain fronting is not
     * allowed and is not done anywhere in this app). Every pin below is a
     * Cloudflare edge IP; never add a non-Cloudflare address here.
     */
    private val PINNED_EDGE_IPS = listOf(
        "104.21.54.6",    // this worker's A records (measured 2026-10)
        "172.67.221.237",
        "104.16.0.1",     // generic Cloudflare edge
        "104.17.0.1",
    )

    private const val PREFS = "zenmax_settings"
    private const val KEY_BASE_URL = "cloud_base_url"
    private const val KEY_DEVICE_ID = "cloud_device_id"
    private const val KEY_OPERATOR = "cloud_operator"
    private const val KEY_OPS_CACHE = "cloud_ops_cache"
    private const val KEY_OPS_CACHE_AT = "cloud_ops_cache_at"
    private const val KEY_EGRESS_OP = "cloud_egress_op"
    private const val KEY_EGRESS_ASN = "cloud_egress_asn"
    private const val KEY_EGRESS_ORG = "cloud_egress_org"
    private const val KEY_EGRESS_KEY = "cloud_egress_key"
    private const val KEY_EGRESS_TRY = "cloud_egress_try"
    private const val KEY_EGRESS_OK = "cloud_egress_ok"

    /** A good egress measurement is trusted this long before re-measuring. */
    private const val HINT_OK_TTL_MS = 10 * 60 * 1000L

    /** After a failed/unnamed attempt come back this soon (a new network is immediate). */
    private const val HINT_RETRY_MS = 90 * 1000L

    const val CACHE_TTL_MS = 24 * 3600 * 1000L
    const val REPORT_LIMIT_PER_SYNC = 50

    data class Operator(val id: String, val nameFa: String, val enabled: Boolean, val sort: Int)

    val FALLBACK_OPERATORS = listOf(
        Operator("general", "عمومی", true, 0),
        Operator("mci", "همراه اول", true, 1),
        Operator("mtn", "ایرانسل", true, 2),
        Operator("mkh", "مخابرات", true, 3),
        Operator("sht", "شاتل موبایل", true, 4),
        Operator("sam", "سامانتل", true, 5),
        // G parity: same ids the worker seeds (W-track keeps them in sync).
        // mtn/mkh/sht keep their historic ids (crowd history continuity) —
        // irancell/mokhaberat/shatel are those same networks' parity names.
        Operator("rightel", "رایتل", true, 6),
        Operator("asiatech", "آسیاتک", true, 7),
        Operator("hiweb", "های‌وب", true, 8),
        Operator("mobinnet", "مبین‌نت", true, 9),
        Operator("parsonline", "پارس‌آنلاین", true, 10),
        Operator("pishgaman", "پیشگامان", true, 11),
    )

    /**
     * Cloud client for the worker. Only ever talks to the worker host.
     *
     * Resolution policy:
     *  - *.workers.dev -> PINNED_EDGE_IPS, no DNS at all (see the pin list);
     *    poisoning and DoH-blocking both become irrelevant.
     *  - anything else (custom base URL) -> system DNS, then pinned-IP DoH
     *    (same bootstrap the cores use), then fail-open.
     */
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    if (hostname.endsWith(WORKER_HOST_SUFFIX)) {
                        val pins = PINNED_EDGE_IPS.mapNotNull {
                            try { InetAddress.getByName(it) } catch (_: Exception) { null }
                        }
                        // Last resort BEHIND the pins: whatever the system
                        // resolver says. On a poisoned network that is
                        // NXDOMAIN (nothing to append) or a blackhole address
                        // whose TLS check fails; on a network that merely
                        // blocks the edge ranges it is the one way left.
                        val sys = try { Dns.SYSTEM.lookup(hostname) } catch (_: Exception) { emptyList() }
                        return (pins + sys).distinct()
                    }
                    val sys = try { Dns.SYSTEM.lookup(hostname) } catch (_: Exception) { emptyList() }
                    if (sys.isNotEmpty()) return sys
                    val ip = try {
                        runBlocking {
                            DnsBootstrap.resolveHost(
                                hostname,
                                listOf(DnsBootstrap.CLOUDFLARE, DnsBootstrap.GOOGLE),
                            )
                        }
                    } catch (_: Exception) { null }
                    if (ip != null && ip != hostname && DnsBootstrap.isIpLiteral(ip)) {
                        try { return listOf(InetAddress.getByName(ip)) } catch (_: Exception) {}
                    }
                    return sys
                }
            })
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Client for the operator hint ONLY: same pins, same TLS rules, but a
     * HARD per-call budget. A blackholed edge IP must cost a few seconds, not
     * the whole detection — 4 pins × 3s connect, capped at 13s per call. The
     * ordinary client keeps its generous timeouts for config sync.
     */
    private val hintClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .callTimeout(13, TimeUnit.SECONDS)
            .build()
    }

    // Hint bookkeeping for the CURRENT process (the persisted EgressInfo
    // covers restarts): when we last asked, on which network, and whether it
    // named a carrier. Gates the TTL/backoff so a capabilities burst cannot
    // become a request storm.
    @Volatile private var lastHintTryAt = 0L
    @Volatile private var lastHintNet = ""
    @Volatile private var lastHintOk = false

    // ── prefs ──────────────────────────────────────────────
    fun baseUrl(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_BASE_URL, DEFAULT_BASE_URL) ?: DEFAULT_BASE_URL

    fun setBaseUrl(ctx: Context, url: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_BASE_URL, url.trim().trimEnd('/')).apply()
    }

    /** Stable device id: ANDROID_ID (survives clear-data) with UUID fallback.
     *  ANDROID_ID is per (device, user, app-signing-key) — resets only on
     *  factory reset. No phone number / IMEI / MAC is ever read. */
    fun deviceId(ctx: Context): String {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // 1. already migrated?
        p.getString(KEY_DEVICE_ID, null)?.takeIf { it.isNotEmpty() && !it.startsWith("uuid:") }?.let { return it }
        // 2. ANDROID_ID (stable across clear-data)
        try {
            val androidId = android.provider.Settings.Secure.getString(ctx.contentResolver, android.provider.Settings.Secure.ANDROID_ID)
            if (!androidId.isNullOrEmpty() && androidId != "9774d56d682e549a") {
                val stable = "aid:$androidId"
                p.edit().putString(KEY_DEVICE_ID, stable).apply()
                return stable
            }
        } catch (_: Exception) { }
        // 3. fallback: random UUID (old behavior; resets on clear-data)
        var id = p.getString(KEY_DEVICE_ID, null)?.removePrefix("uuid:")
        if (id.isNullOrEmpty()) {
            id = UUID.randomUUID().toString()
            p.edit().putString(KEY_DEVICE_ID, "uuid:$id").apply()
        }
        return "uuid:$id"
    }

    fun getOperator(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_OPERATOR, "general") ?: "general"

    /** G: operator-owned links for the مشارکت screen (blank = button hidden). */
    const val DONATE_URL = ""
    const val SUPPORT_URL = "https://t.me/zenmaxai"

    fun setOperator(ctx: Context, op: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_OPERATOR, op).apply()
    }

    private const val KEY_OP_MANUAL = "cloud_operator_manual"
    private const val KEY_OP_CHOSEN = "cloud_operator_chosen"

    /**
     * First-run gate: false until the user has answered the operator
     * question once. Nothing else in the app may set it — the picker is the
     * single writer, so "answered" can never be faked by a failed detection.
     */
    fun isOperatorChosen(ctx: Context): Boolean = try {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_OP_CHOSEN, false)
    } catch (_: Exception) { false }

    fun markOperatorChosen(ctx: Context) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_OP_CHOSEN, true).apply()
        } catch (_: Exception) {}
    }

    /** Manual override (user pick, Settings): blank/null = auto-detect. */
    fun getManualOperator(ctx: Context): String? = try {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_OP_MANUAL, null)?.takeIf { it.isNotBlank() }
    } catch (_: Exception) { null }

    fun setManualOperator(ctx: Context, op: String?) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_OP_MANUAL, op ?: "").apply()
        } catch (_: Exception) {}
    }

    /**
     * Last egress measurement (IP→ASN hint) of a Wi-Fi / hotspot /
     * SIM-backed-router line, kept as a RECORD: operator, carrier evidence,
     * the network it was measured on, when, and whether it named a carrier.
     *
     * Why a record and not one operator string: the old code wrote a single
     * value and CLEARED it whenever a hint came back unanswered — live-
     * observed as 7 consecutive failures on a hotspot, each one collapsing
     * the label to عمومی even though the carrier behind it had not changed.
     * Now a failed request changes nothing, a fresh answer replaces the
     * record, and a fresh "general" can only clear it when it was measured
     * on that same network (a genuinely different line keeps its own truth).
     */
    private data class EgressInfo(
        val op: String,
        val asn: Int?,
        val asOrg: String,
        val netKey: String,
        val triedAt: Long,
        val ok: Boolean,
    )

    private fun getEgressInfo(ctx: Context): EgressInfo? = try {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val tried = p.getLong(KEY_EGRESS_TRY, 0L)
        if (tried <= 0L) null
        else EgressInfo(
            op = p.getString(KEY_EGRESS_OP, "") ?: "",
            asn = p.getInt(KEY_EGRESS_ASN, -1).takeIf { it > 0 },
            asOrg = p.getString(KEY_EGRESS_ORG, "") ?: "",
            netKey = p.getString(KEY_EGRESS_KEY, "") ?: "",
            triedAt = tried,
            ok = p.getBoolean(KEY_EGRESS_OK, false),
        )
    } catch (_: Exception) { null }

    /** Writes the record; triedAt is always "now" (this attempt). */
    private fun putEgressInfo(ctx: Context, op: String, asn: Int?, asOrg: String, netKey: String, ok: Boolean) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_EGRESS_OP, op)
                .putInt(KEY_EGRESS_ASN, asn ?: -1)
                .putString(KEY_EGRESS_ORG, asOrg)
                .putString(KEY_EGRESS_KEY, netKey)
                .putLong(KEY_EGRESS_TRY, System.currentTimeMillis())
                .putBoolean(KEY_EGRESS_OK, ok)
                .apply()
        } catch (_: Exception) {}
    }

    /** Operator of the last measured egress (non-general) — used by the decision. */
    fun getEgressOperator(ctx: Context): String? =
        getEgressInfo(ctx)?.op?.takeIf { it.isNotBlank() && it != "general" }

    /** Carrier ASN / AS org of the last measured egress — display/diagnostics. */
    fun getEgressEvidence(ctx: Context): OperatorHint? = getEgressInfo(ctx)?.let { e ->
        if (e.asn == null && e.asOrg.isEmpty()) null
        else OperatorHint(e.op.ifBlank { "general" }, e.asn, e.asOrg)
    }

    /** Established SIM MNCs for the big four (same map as operatorForMccMnc). */
    fun mncForManual(op: String): String = when (op) {
        "mci" -> "11"
        "mtn" -> "35"
        "sht" -> "08"
        "sam" -> "10"
        else -> ""
    }

    /** G: lifetime count of crowd verdicts this device sent (مشارکت screen). */
    fun addSentVerdicts(ctx: Context, n: Int) {
        if (n <= 0) return
        try {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            p.edit().putLong("crowd_sent_total", p.getLong("crowd_sent_total", 0L) + n).apply()
        } catch (_: Exception) {}
    }

    fun sentVerdicts(ctx: Context): Long = try {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("crowd_sent_total", 0L)
    } catch (_: Exception) { 0L }

    // ── E: full-auto operator detect (no picker, no override UI) ──

    /**
     * /api/operator-hint answer: the operator the worker resolved from the
     * caller's IP, plus the evidence it used. The ASN is the RENAME-PROOF
     * identity of the network — carriers re-brand their AS org strings
     * (Irancell's AS 44244 now announces as "Iran Cell Service and
     * Communication Company"), so the UI shows the number, not the name.
     */
    data class OperatorHint(val operator: String, val asn: Int?, val asOrg: String)

    /**
     * Detect decision: operator id + Persian name + source + raw MNC.
     * transport is wifi|cell|none (active network, no SSID read — location
     * permission is never requested). mnc is the raw SIM MNC digits
     * ("11"), "multi", or "" when unknown — F maps it to a netKey.
     * asn/asOrg are the line's carrier evidence when the hint was asked
     * (empty on a purely SIM/number-based decision, e.g. while tunnelled).
     */
    data class OperatorDecision(
        val operator: String,
        val faName: String,
        val src: String, // manual | sim | net | sim_name | net_name | hint | hint_cache | default
        val mnc: String,
        val transport: String,
        val asn: Int? = null,
        val asOrg: String = "",
    )

    /**
     * Carrier-name signals (permission-free): used when the numeric MCC+MNC
     * reads empty or is foreign (common on dual-SIM/odd ROMs, and on SIMs
     * provisioned outside Iran's MCC range). Substring, lowercase.
     *
     * WORDING MATTERS — proven against the real names Android hands out:
     *   "Mobile Communication Company of Iran"     = MCI   (Hamrah Aval)
     *   "Mobile Telecommunication Company of Iran"  = MTN   (Irancell)
     *   "Telecommunication Company of Iran"         = TCI   = MCI's parent
     * One word separates MCI from Irancell, so the multi-word forms are
     * matched BEFORE the short brand forms or the two carriers get swapped.
     */
    fun operatorForName(name: String): Pair<String, String>? {
        val s = name.trim().lowercase()
        if (s.isEmpty()) return null
        return when {
            "irancell" in s || "ایرانسل" in s || "mtn" in s ||
                ("موبایل" in s && "تیلکام" in s) -> "mtn" to "35"
            "mobile telecommunication" in s -> "mtn" to "35"
            "mobile communication company" in s || "mci" in s || "mcci" in s ||
                "hamrah" in s || "همراه" in s -> "mci" to "11"
            "telecommunication company of iran" in s || "tci" in s -> "mci" to "11"
            "rightel" in s || "righ" in s || "rightell" in s || "رایتل" in s -> "rightel" to ""
            "shatel" in s || "sht" in s || "شاتل" in s -> "sht" to "08"
            "saman" in s || "samantel" in s || "سامانتل" in s -> "sam" to "10"
            "mokhaberat" in s || "mkh" in s || "مخابرات" in s ||
                "taliya" in s || "تالیا" in s -> "mkh" to ""
            "mobinnet" in s || "mobin" in s || "مبین" in s -> "mobinnet" to ""
            "asiatech" in s || "آسیاتک" in s -> "asiatech" to ""
            "hiweb" in s || "hi web" in s || "های‌وب" in s || "های وب" in s -> "hiweb" to ""
            "parsonline" in s || "pars online" in s || "پارس" in s -> "parsonline" to ""
            "pishgaman" in s || "پیشگامان" in s -> "pishgaman" to ""
            else -> null
        }
    }
    /**
     * MNC digits compared WITHOUT leading zeros: Samantel is 432/010 while
     * some ROMs/tables write 432/10, and the two must not be different
     * operators. "010"->"10", "08"->"8".
     */
    private fun normMnc(s: String): String = s.trim().trimStart('0').ifEmpty { "0" }

    /**
     * MCC of Iran. ITU E.212 assigns 432 to Iran (404/405/406 is INDIA —
     * a previous revision of this file said 404, which is why every Iranian
     * SIM looked "foreign"). Kept as a named constant so the table below
     * reads as intent, not magic digits.
     */
    private const val IR_MCC = "432"

    /**
     * MCC+MNC -> operator id + RAW MNC, or null.
     *
     * Source: ITU E.212 / national registry (MCC 432 = Iran). The full
     * national allocation is covered so NO Iranian SIM falls through by
     * accident (verified against the 4xx table, 2026-10):
     *   11 MCI · 35 Irancell · 08+50 Shatel · 10 Samantel ·
     *   20+21 RighTel · 40+44 Mobinnet · 09+12+13+46 HiWEB ·
     *   51 Pishgaman · 52 Asiatech · 32+70+71+99 TCI (مخابرات) family.
     * Only brand-less MVNO codes with no bucket of their own (01,02,03,…
     * Taliya rides 32) return null on purpose: an unknown MNC must fall
     * through to names/general, never be forced into a wrong bucket.
     *
     * The RAW MNC (as the SIM reports it) is returned on purpose: it keys
     * per-net memory (`cell/<MNC>`) and must stay stable across releases.
     */
    fun operatorForMccMnc(mccMnc: String): Pair<String, String>? {
        if (mccMnc.length < 5) return null
        if (mccMnc.substring(0, 3) != IR_MCC) return null
        val raw = mccMnc.substring(3)
        val n = normMnc(raw)
        return when (n) {
            normMnc("11") -> "mci" to raw
            normMnc("35") -> "mtn" to raw
            normMnc("08"), normMnc("50") -> "sht" to raw
            normMnc("10") -> "sam" to raw
            normMnc("20"), normMnc("21") -> "rightel" to raw
            normMnc("40"), normMnc("44") -> "mobinnet" to raw
            normMnc("09"), normMnc("12"), normMnc("13"), normMnc("46") -> "hiweb" to raw
            normMnc("51") -> "pishgaman" to raw
            normMnc("52") -> "asiatech" to raw
            // TCI / مخابرات: the incumbent's own codes (Taliya 32, MTCE 70,
            // Kooh-e Noor 71, TCI GSM-WLL 99) all ride the same core.
            normMnc("32"), normMnc("70"), normMnc("71"), normMnc("99") -> "mkh" to raw
            // TODO(server mncs): /api/operators `mncs[]` replaces this map.
            else -> null
        }
    }

    fun faNameFor(op: String): String =
        FALLBACK_OPERATORS.firstOrNull { it.id == op }?.nameFa ?: "عمومی"

    /**
     * One physical SIM as the OS reports it. Permission-free: every field
     * below comes from TelephonyManager.getSimOperator/getSimOperatorName
     * (no permission) read through a per-subscription handle, plus the
     * SubscriptionManager slot bookkeeping (also permission-free to READ;
     * the subscription LIST call itself may throw SecurityException on
     * Android 10+ without READ_PHONE_STATE, which the caller treats as
     * "single-SIM fallback", never as an error).
     */
    data class SimSlot(
        val subId: Int,
        val slotIndex: Int,
        val isData: Boolean,
        val mccMnc: String,
        val simName: String,
    )

    /**
     * How real apps enumerate SIMs (this is the standard recipe):
     * SubscriptionManager.activeSubscriptionInfoList gives one
     * SubscriptionInfo per INSERTED sim; TelephonyManager.
     * createForSubscriptionId(id) scopes every subsequent getter to that
     * SIM, so slot 1's MCC/MNC no longer hides behind slot 0's.
     * The DATA subscription (getDefaultDataSubscriptionId) is flagged,
     * because on a dual-SIM phone the internet line — not slot 0 — is the
     * operator that matters for configs.
     * Any SecurityException / old API -> empty list; the caller falls back
     * to the legacy single-SIM TelephonyManager read. No permission is ever
     * requested: without READ_PHONE_STATE this simply stays single-SIM.
     */
    fun readSimSlots(ctx: Context): List<SimSlot> {
        return try {
            if (android.os.Build.VERSION.SDK_INT < 22) return emptyList()
            val sm = ctx.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE)
                as android.telephony.SubscriptionManager
            val infos = try {
                sm.activeSubscriptionInfoList ?: return emptyList()
            } catch (_: SecurityException) {
                return emptyList()
            } catch (_: Exception) { return emptyList() }
            if (infos.isEmpty()) return emptyList()
            val dataSub = try {
                // Static, API 24+; minSdk is 26 so no version gate needed.
                android.telephony.SubscriptionManager.getDefaultDataSubscriptionId()
            } catch (_: Exception) { -1 }
            val baseTm = ctx.getSystemService(Context.TELEPHONY_SERVICE)
                as android.telephony.TelephonyManager
            infos.mapNotNull { info ->
                try {
                    val sid = info.subscriptionId
                    val tm = if (android.os.Build.VERSION.SDK_INT >= 24) {
                        baseTm.createForSubscriptionId(sid)
                    } else baseTm
                    val code = try { tm.simOperator ?: "" } catch (_: Exception) { "" }
                    val name = try { tm.simOperatorName ?: "" } catch (_: Exception) { "" }
                    SimSlot(
                        subId = sid,
                        slotIndex = try {
                            if (android.os.Build.VERSION.SDK_INT >= 24) info.simSlotIndex else -1
                        } catch (_: Exception) { -1 },
                        isData = sid == dataSub,
                        mccMnc = code,
                        simName = name,
                    )
                } catch (_: Exception) { null }
            }
        } catch (_: Exception) { emptyList() }
    }

    /**
     * The DATA line's SIM, read WITHOUT the subscription list — the call
     * that throws SecurityException on Android 10+ without READ_PHONE_STATE
     * (which this app never requests). getDefaultDataSubscriptionId is a
     * static, permission-free call, and createForSubscriptionId scopes every
     * TelephonyManager getter to that SIM. This is the real dual-SIM fix:
     * the internet line — not the device default / slot-0 SIM that plain
     * tm.simOperator can only ever see — is whose configs matter. Null when
     * there is no data subscription or the OS returns nothing for it.
     */
    fun readDataSim(ctx: Context): SimSlot? {
        return try {
            val subId = android.telephony.SubscriptionManager.getDefaultDataSubscriptionId()
            if (subId < 0) return null
            val baseTm = ctx.getSystemService(Context.TELEPHONY_SERVICE)
                as android.telephony.TelephonyManager
            val tm = baseTm.createForSubscriptionId(subId)
            val code = try { tm.simOperator ?: "" } catch (_: Exception) { "" }
            val name = try { tm.simOperatorName ?: "" } catch (_: Exception) { "" }
            if (code.isEmpty() && name.isEmpty()) return null
            SimSlot(subId = subId, slotIndex = -1, isData = true, mccMnc = code, simName = name)
        } catch (_: Exception) { null }
    }

    // ── F: per-net memory hooks (no SSID read, no location) ──

    /**
     * Latest detect decision, mirrored here for scoring (single writer:
     * [detectOperator]'s decide(); readers: Repository scoring/ranking).
     * Survives rotation (process-global); UI mirrors it via Home flow.
     */
    @Volatile var currentDecision: OperatorDecision? = null

    /**
     * netKey for per-net memory: `cell/<MNC>` | `wifi` (generic, never the
     * SSID). Ambiguous (`cell/multi`, empty MNC, no transport) returns null
     * -> the ranking falls back to the global rate (cold-key behavior).
     */
    fun netKeyFor(d: OperatorDecision?): String? {
        if (d == null) return null
        return when {
            d.transport == "wifi" -> "wifi"
            d.transport == "cell" && d.mnc != "multi" && d.mnc.isNotEmpty() -> "cell/" + d.mnc
            else -> null
        }
    }

    fun netKeyNow(): String? = netKeyFor(currentDecision)

    /**
     * One-shot operator diagnostics for the "copy log" button: every RAW
     * signal, not just the verdict, so a wrong decision can be explained
     * without guessing. Runs a FRESH detection (stale logs are worthless:
     * they may describe a tunnel-up moment). Permission-free; nothing
     * identifying leaves the device beyond the hint call the app already
     * makes on every detection.
     */
    suspend fun operatorDiagnostics(ctx: Context, tunnelUp: Boolean): String = withContext(Dispatchers.IO) {
        val tm = try { ctx.getSystemService(Context.TELEPHONY_SERVICE) as android.telephony.TelephonyManager } catch (_: Exception) { null }
        fun t(v: () -> String) = runCatching(v).getOrElse { "ERR:${it.message}" }
        val sim = t { tm?.simOperator ?: "" }
        val net = t { tm?.networkOperator ?: "" }
        val simName = t { tm?.simOperatorName ?: "" }
        val netName = t { tm?.networkOperatorName ?: "" }
        val phoneType = t { (tm?.phoneType ?: 0).toString() }
        val dataState = t { (tm?.dataState ?: 0).toString() }
        val netCountry = t { tm?.networkCountryIso ?: "" }
        val simCountry = t { tm?.simCountryIso ?: "" }
        val transport = activeTransport(ctx)
        val slotsLine = try {
            val slots = readSimSlots(ctx)
            if (slots.isEmpty()) "slots=-"
            else "slots=" + slots.sortedWith(compareBy({ !it.isData }, { it.slotIndex })).joinToString(" ") {
                "slot${it.slotIndex}${if (it.isData) "*" else ""}:${it.mccMnc.ifEmpty { "-" }}/${it.simName.ifEmpty { "-" }}=>${operatorForMccMnc(it.mccMnc)?.first ?: operatorForName(it.simName)?.first ?: "-"}"
            }
        } catch (_: Exception) { "slots=ERR" }
        val dataSimLine = try {
            val d = readDataSim(ctx)
            if (d == null) "dataSim=-"
            else "dataSim=${d.mccMnc.ifEmpty { "-" }}/${d.simName.ifEmpty { "-" }}=>${operatorForMccMnc(d.mccMnc)?.first ?: operatorForName(d.simName)?.first ?: "-"}"
        } catch (_: Exception) { "dataSim=ERR" }
        val hintRaw = try {
            val req = Request.Builder().url("${baseUrl(ctx)}/api/operator-hint")
                .header("User-Agent", "ZenMax/2.0").get().build()
            client.newCall(req).execute().use { resp -> "${resp.code} " + (resp.body?.string() ?: "") }
        } catch (e: Exception) { "ERR:${e.message}" }
        val decision = try { detectOperator(ctx, tunnelUp) } catch (_: Exception) { null }
        buildString {
            appendLine("=== ZenMax operator diagnostics ===")
            appendLine("app=${appVersion(ctx)} base=${baseUrl(ctx)}")
            appendLine("transport=$transport tunnelUp=$tunnelUp")
            appendLine("sim=$sim net=$net")
            appendLine("simName=$simName netName=$netName")
            appendLine("simCountry=$simCountry networkCountry=$netCountry phoneType=$phoneType dataState=$dataState")
            appendLine("mappedSim=${operatorForMccMnc(sim)?.first ?: "-"} mappedNet=${operatorForMccMnc(net)?.first ?: "-"}")
            appendLine(slotsLine)
            appendLine(dataSimLine)
            appendLine("hintRaw=$hintRaw")
            appendLine("tunnelProxy=${if (com.zenmax.vpn.cloud.TunnelProxy.isUp) "127.0.0.1 (hidden delivery ON)" else "off (direct only)"}")
            val eg = getEgressInfo(ctx)
            val egAge = eg?.let { (System.currentTimeMillis() - it.triedAt) / 1000 }
            val lastTryAge = if (lastHintTryAt > 0) (System.currentTimeMillis() - lastHintTryAt) / 1000 else null
            appendLine(
                "egressCached=${getEgressOperator(ctx) ?: "-"} egressAsn=${getEgressEvidence(ctx)?.asn?.let { "AS$it" } ?: "-"} " +
                    "egressNet=${eg?.netKey?.ifBlank { "-" } ?: "-"} egressAgeS=${egAge ?: "-"} " +
                    "egressOk=${eg?.ok ?: "-"} thisNet=${netIdentity(ctx)} " +
                    "lastTryS=${lastTryAge ?: "-"} lastTryOk=${if (lastHintTryAt > 0) lastHintOk else "-"}"
            )
            appendLine("manual=${getManualOperator(ctx) ?: "-"} stored=${getOperator(ctx)}")
            appendLine(
                if (decision != null) {
                    "DECISION operator=${decision.operator} src=${decision.src} mnc=${decision.mnc.ifEmpty { "-" }} name=${decision.faName} " +
                        "asn=${decision.asn?.let { "AS$it" } ?: "-"} org=${decision.asOrg.ifEmpty { "-" }}"
                } else "DECISION failed"
            )
            appendLine("netKey=${netKeyFor(decision) ?: "-"}")
        }
    }

    /**
     * Worker IP-based hint (W-track: /api/operator-hint). Null on any
     * failure — callers keep their previous signal. The ASN/AS org come
     * along so the UI can show WHICH network this line really belongs to.
     * Runs on [hintClient], so a blackholed edge IP costs seconds, not the
     * detection. Every failure is logged once: the earlier silence made a
     * "why is it عمومی?" report impossible to answer from a log.
     *
     * DIRECT ONLY, by construction: this endpoint echoes the ASN of the line
     * the request was sent on, so it must NEVER go through [delivery] /
     * TunnelProxy — inside our tunnel it would report the EXIT SERVER's
     * carrier as if it were the user's. [hintClient] has no proxy, and this
     * function never calls [delivery]; keep it that way.
     */
    suspend fun fetchOperatorHint(ctx: Context): OperatorHint? {
        return withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder().url("${baseUrl(ctx)}/api/operator-hint")
                    .header("User-Agent", "ZenMax/2.0").get().build()
                hintClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        com.zenmax.vpn.log.LogCollector.w("Operator", "hint http ${resp.code}")
                        return@withContext null
                    }
                    val o = JSONObject(resp.body?.string() ?: "")
                    val op = o.optString("operator", "")
                    if (!op.matches(Regex("[a-z0-9]{2,12}"))) {
                        com.zenmax.vpn.log.LogCollector.w("Operator", "hint bad operator id '$op'")
                        null
                    } else OperatorHint(
                        operator = op,
                        asn = o.optInt("asn", -1).takeIf { it > 0 },
                        asOrg = o.optString("as_org", ""),
                    )
                }
            } catch (e: Exception) {
                com.zenmax.vpn.log.LogCollector.w(
                    "Operator",
                    "hint fetch failed: ${e.javaClass.simpleName}: ${e.message?.take(80)}",
                )
                null
            }
        }
    }

    private fun activeTransport(ctx: Context): String {
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "none"
            when {
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
                else -> "none"
            }
        } catch (_: Exception) {
            "none"
        }
    }

    /**
     * Identity of the network the traffic leaves through, used to validate
     * the egress record: transport + the OS network handle. It changes when
     * the user really moves to another Wi-Fi/hotspot, so a value measured on
     * one line can never be mistaken for another line's answer — and a
     * network change re-measures immediately instead of waiting for the TTL.
     */
    private fun netIdentity(ctx: Context): String = try {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val n = cm.activeNetwork
        val caps = n?.let { cm.getNetworkCapabilities(it) }
        val t = when {
            caps == null -> "none"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            else -> "other"
        }
        "$t:${n?.networkHandle ?: 0L}"
    } catch (_: Exception) { "none:0" }

    /**
     * Full-auto detect chain (permission-free — no READ_PHONE_STATE, no
     * location). [tunnelUp] must be passed from the caller: while OUR tunnel
     * is up the worker's IP→ASN hint sees the EXIT server's ISP, not the
     * user's line, so the hint is evidence ONLY when nothing is tunnelled.
     *
     * HOW APPS ARE SUPPOSED TO READ THE SIM (and what we do):
     * plain TelephonyManager.simOperator only sees the DEFAULT subscription —
     * on a dual-SIM phone that is usually the wrong SIM, and the internet
     * line is invisible to it. The standard recipe is
     * SubscriptionManager.activeSubscriptionInfoList (one entry per INSERTED
     * sim) + createForSubscriptionId(id) to scope every getter to that SIM.
     * That list call throws SecurityException without READ_PHONE_STATE on
     * Android 10+ (which this app never requests), so we ALSO read the DATA
     * subscription directly via getDefaultDataSubscriptionId() (static,
     * permission-free) + createForSubscriptionId(dataSub). The internet
     * line — not slot 0 — is whose configs matter, on every Android version.
     *
     * Chain — CELLULAR: data-SIM MCC/MNC -> other-SIM MCC/MNC -> data-SIM
     * name -> other-SIM name -> serving network code -> network name ->
     * IP hint -> general. The SUBSCRIBER (SIM card) is the stable identity,
     * and the internet line (data sub) wins on dual-SIM.
     * Chain — Wi-Fi / hotspot / SIM-backed router / fixed line: the network
     * CARRYING the traffic is the operator. A phone on a mobile hotspot or a
     * cellular Wi-Fi router must resolve to the carrier behind it — NOT to
     * its own SIM, which carries none of this traffic. The IP→ASN hint
     * (fetched above, only when nothing is tunnelled) names that carrier,
     * then general. While OUR tunnel is up the hint can only see the exit
     * server, so the last untunnelled egress is reused (getEgressOperator).
     * A SIM/network mismatch is NORMAL (an MVNO SIM rides its host's core),
     * never a conflict→general.
     */
    suspend fun detectOperator(ctx: Context, tunnelUp: Boolean = false): OperatorDecision {
        return withContext(Dispatchers.IO) {
            val transport = activeTransport(ctx)
            // Carrier evidence for this decision (ASN + AS org from the hint
            // below). Declared before decide() because the closure uses it.
            var evidence: OperatorHint? = null
            fun decide(op: String, src: String, mnc: String): OperatorDecision {
                val d = OperatorDecision(
                    op, faNameFor(op), src, mnc, transport, evidence?.asn, evidence?.asOrg ?: "",
                )
                try { setOperator(ctx, op) } catch (_: Exception) {}
                currentDecision = d
                com.zenmax.vpn.log.LogCollector.i(
                    "Operator",
                    "operator=${d.operator} src=${d.src} mnc=${d.mnc.ifEmpty { "-" }} " +
                    "asn=${d.asn?.let { "AS$it" } ?: "-"} transport=${d.transport} tunnel=$tunnelUp",
                )
                return d
            }
            // Manual override wins over everything (user pick, Settings).
            // Auto-detect resumes the moment it is cleared.
            try {
                val manual = getManualOperator(ctx)
                if (!manual.isNullOrBlank()) {
                    return@withContext decide(manual, "manual", mncForManual(manual))
                }
            } catch (_: Exception) {}
            // ── Egress measurement (IP→ASN hint) ──────────────────────────
            // The hint is the only signal that can name the carrier behind a
            // Wi-Fi/hotspot line, and it is a network call — so it is asked
            // for ONLY when it can change the answer: no tunnel (otherwise it
            // reports the exit server), and either this is a network we have
            // not measured yet or the value has gone old. A capabilities
            // burst every 3s must not turn into a request every 3s: that
            // alone made detection feel slow.
            val netId = netIdentity(ctx)
            val cached = try { getEgressInfo(ctx) } catch (_: Exception) { null }
            val sinceTryMs = System.currentTimeMillis() - maxOf(lastHintTryAt, cached?.triedAt ?: 0L)
            // Whoever measured LAST decides the window: a good measurement is
            // trusted for HINT_OK_TTL_MS, a failure or an unnamed answer is
            // retried after HINT_RETRY_MS.
            val okLast = if (lastHintTryAt >= (cached?.triedAt ?: 0L)) lastHintOk else cached?.ok == true
            val wantHint = !tunnelUp &&
                (netId != lastHintNet || sinceTryMs > (if (okLast) HINT_OK_TTL_MS else HINT_RETRY_MS))
            val hintObj: OperatorHint? =
                if (wantHint) try { fetchOperatorHint(ctx) } catch (_: Exception) { null } else null
            if (wantHint) {
                lastHintTryAt = System.currentTimeMillis()
                lastHintNet = netId
                lastHintOk = hintObj?.operator?.let { it != "general" } == true
            }
            val measured = hintObj?.operator?.takeIf { it != "general" }
            // Remember the Wi-Fi/hotspot egress. NEVER on a failure — that was
            // the bug: one unanswered request wiped the memory of a carrier
            // that had not changed, and the label collapsed to عمومی in front
            // of the user. A fresh answer replaces the record; a fresh
            // "general" keeps the previous operator only when it was measured
            // on THIS network (same line, momentarily unnameable); on a
            // different network the record is honestly left empty.
            if (!tunnelUp && transport != "cell") {
                val keptOp = cached?.op?.takeIf { it.isNotBlank() && cached.netKey == netId }
                putEgressInfo(
                    ctx,
                    op = measured ?: (if (hintObj != null) keptOp.orEmpty() else cached?.op.orEmpty()),
                    asn = hintObj?.asn ?: cached?.asn,
                    asOrg = hintObj?.asOrg ?: cached?.asOrg.orEmpty(),
                    netKey = if (hintObj != null) netId else cached?.netKey ?: netId,
                    ok = measured != null,
                )
            }
            // What a decision may use for a NON-cellular line: the fresh
            // measurement, else the last honest answer — it survives failed
            // fetches and our own tunnel (the phone's line has not changed).
            // On cellular the SIM chain decides, so the Wi-Fi egress is never
            // allowed to leak in (it stays available as the very last resort
            // only when it was measured just now).
            val hint: String? =
                measured ?: if (transport != "cell") cached?.op?.takeIf { it.isNotBlank() && it != "general" } else null
            evidence = hintObj
                ?: if (transport != "cell") {
                    cached?.let { OperatorHint(it.op.ifBlank { "general" }, it.asn, it.asOrg) }
                } else null
            try {
                val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as android.telephony.TelephonyManager
                val sim = try { tm.simOperator ?: "" } catch (_: Exception) { "" }
                val net = try { tm.networkOperator ?: "" } catch (_: Exception) { "" }
                val simName = try { tm.simOperatorName ?: "" } catch (_: Exception) { "" }
                val netName = try { tm.networkOperatorName ?: "" } catch (_: Exception) { "" }
                // Per-SIM enumeration (best effort): one entry per INSERTED
                // sim, data line first. Empty when the OS will not list
                // subscriptions without READ_PHONE_STATE (Android 10+).
                val slots = try { readSimSlots(ctx) } catch (_: Exception) { emptyList() }
                val ordered = slots.sortedWith(compareBy({ !it.isData }, { it.slotIndex }))
                // The real dual-SIM fix, and the reason the enumerated list
                // being empty no longer matters: read the DATA subscription
                // directly (static + permission-free), so the internet line
                // decides even when the OS hides the subscription list.
                val dataSim = try { readDataSim(ctx) } catch (_: Exception) { null }
                val sims: MutableList<SimSlot> = mutableListOf()
                dataSim?.let { sims.add(it) }
                for (s in ordered) if (sims.none { it.subId == s.subId }) sims.add(s)
                // Diagnostics (all permission-free, non-identifying): paste
                // these log lines when detection looks wrong.
                com.zenmax.vpn.log.LogCollector.i(
                    "Operator",
                    "telephony sim=${sim.ifEmpty { "-" }} net=${net.ifEmpty { "-" }} " +
                    "simName=${simName.ifEmpty { "-" }} netName=${netName.ifEmpty { "-" }} " +
                    "dataSim=${dataSim?.let { "${it.mccMnc.ifEmpty { "-" }}/${it.simName.ifEmpty { "-" }}" } ?: "-"} " +
                    "transport=$transport tunnel=$tunnelUp hint=${hint ?: "-"} " +
                    "hintTry=${if (wantHint) (if (hintObj != null) "ok" else "fail") else "skip"} net=$netId " +
                    "egress=${cached?.op?.ifBlank { "-" } ?: "-"}/${cached?.netKey?.ifBlank { "-" } ?: "-"}"
                )
                if (sims.isNotEmpty()) {
                    com.zenmax.vpn.log.LogCollector.i(
                        "Operator",
                        "sims " + sims.joinToString(" ") {
                            "sub${it.subId}${if (it.isData) "*" else ""}=${it.mccMnc.ifEmpty { "-" }}/${it.simName.ifEmpty { "-" }}"
                        }
                    )
                }
                val netMapped = if (net != sim) operatorForMccMnc(net) else null
                // A wrong country prefix is a broken modem profile, not a
                // different plan: say it out loud, but keep trusting the MNC.
                for ((label, code) in listOf("sim" to sim, "net" to net)) {
                    if (code.length >= 5 && code.substring(0, 3) != IR_MCC) {
                        com.zenmax.vpn.log.LogCollector.w(
                            "Operator",
                            "foreign MCC: $label=$code (mcc=${code.substring(0, 3)} != $IR_MCC) — modem profile off, MNC digits still used"
                        )
                    }
                }

                // 1) Wi-Fi / hotspot / SIM-backed router / fixed line: the
                //    operator is the network CARRYING this traffic, not the
                //    phone's own SIM. The IP→ASN hint (fetched above, only
                //    when nothing is tunnelled) names the carrier behind a
                //    mobile hotspot or a cellular Wi-Fi router.
                if (transport != "cell") {
                    // A fresh measurement, else the last honest answer for
                    // this line (see the egress block above): never عمومی
                    // merely because one request went unanswered.
                    if (hint != null) {
                        return@withContext decide(hint, if (measured != null) "hint" else "hint_cache", "")
                    }
                    com.zenmax.vpn.log.LogCollector.w(
                        "Operator",
                        "transport=$transport not cellular — SIM=${sim.ifEmpty { "-" }} carries no traffic here; no IP hint"
                    )
                    return@withContext decide("general", "default", "")
                }

                // 2) Cellular: the SUBSCRIBER is the SIM card — the only
                //    stable identity. The internet line (data sub) wins on
                //    dual-SIM, so slot 0 can no longer name the wrong carrier.
                for (s in sims) {
                    val m = operatorForMccMnc(s.mccMnc)
                    if (m != null) {
                        if (!s.isData) {
                            com.zenmax.vpn.log.LogCollector.i(
                                "Operator",
                                "sub${s.subId} decides (${m.first}) — data line had no mapping"
                            )
                        }
                        return@withContext decide(m.first, "sim", m.second)
                    }
                }
                if (sims.isEmpty()) {
                    val simMapped = operatorForMccMnc(sim)
                    if (simMapped != null) return@withContext decide(simMapped.first, "sim", simMapped.second)
                }
                // 3) Numeric silent (odd ROMs / MVNO): the SIM NAME next.
                for (s in sims) {
                    val m = operatorForName(s.simName)
                    if (m != null) return@withContext decide(m.first, "sim_name", m.second)
                }
                if (sims.isEmpty()) {
                    val simNameMapped = operatorForName(simName)
                    if (simNameMapped != null) return@withContext decide(simNameMapped.first, "sim_name", simNameMapped.second)
                }
                // 4) Serving network — an MVNO/odd ROM the tables miss; the
                //    carrier actually serving the line is then the answer.
                if (netMapped != null) {
                    com.zenmax.vpn.log.LogCollector.i(
                        "Operator",
                        "no SIM mapping — serving network=${netMapped.first} decides"
                    )
                    return@withContext decide(netMapped.first, "net", netMapped.second)
                }
                val netNameMapped = if (!netName.equals(simName, ignoreCase = true)) operatorForName(netName) else null
                if (netNameMapped != null) return@withContext decide(netNameMapped.first, "net_name", netNameMapped.second)
            } catch (e: Exception) {
                com.zenmax.vpn.log.LogCollector.w("Operator", "telephony read failed: ${e.message}")
            }
            // 5) Names and numbers both failed — the IP→ASN hint is the last
            //    honest signal (fetched once at the top, only when no tunnel
            //    is up so it describes the user's own line).
            if (hint != null) return@withContext decide(hint, if (measured != null) "hint" else "hint_cache", "")
            return@withContext decide("general", "default", "")
        }
    }

    fun profileNameFor(op: Operator): String = "☁ ${op.nameFa}"
    fun profileUrlFor(base: String, opId: String, deviceId: String? = null, appVersion: String? = null): String {
        val u = "$base/api/configs?op=$opId&limit=300"
        val d = if (!deviceId.isNullOrEmpty()) "&device=$deviceId" else ""
        val v = if (!appVersion.isNullOrEmpty()) "&appv=$appVersion" else ""
        return "$u$d$v"
    }

    /**
     * The URL the cloud profile must carry: the worker's MIX contract —
     * proven-healthy configs for THIS operator + a few untested ones, capped
     * per device/hour. `format=text` serves the same set as a plain base64
     * subscription body, so the app's normal sync path consumes it (no second
     * HTTP code path). limit = proven + explore(K); the worker clamps it.
     */
    fun mixUrlFor(
        base: String,
        opId: String,
        deviceId: String? = null,
        appVersion: String? = null,
        limit: Int = 20,
    ): String {
        val u = "$base/api/mix?op=$opId&limit=$limit&format=text"
        val d = if (!deviceId.isNullOrEmpty()) "&device=$deviceId" else ""
        val v = if (!appVersion.isNullOrEmpty()) "&appv=$appVersion" else ""
        return "$u$d$v"
    }

    /** App version name or empty (for ?appv= device registration). */
    fun appVersion(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
    } catch (_: Exception) { "" }

    /** Phone model (e.g. "Xiaomi 22041219PG") — non-identifying, for admin panel. */
    fun phoneModel(): String = try {
        val m = android.os.Build.MANUFACTURER?.replaceFirstChar { it.uppercase() } ?: ""
        val d = android.os.Build.MODEL ?: ""
        "$m $d".trim().take(48)
    } catch (_: Exception) { "" }

    /** Device id or null when it cannot be determined (never blank). */
    fun deviceIdOrNull(ctx: Context): String? = try {
        deviceId(ctx).takeIf { it.isNotBlank() }
    } catch (_: Exception) { null }

    // ── operators (server-driven + cache) ──────────────────
    fun cachedOperators(ctx: Context): List<Operator> {
        return try {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val raw = p.getString(KEY_OPS_CACHE, null) ?: return FALLBACK_OPERATORS
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                Operator(o.getString("id"), o.optString("name_fa", o.getString("id")),
                    o.optInt("enabled", 1) == 1, o.optInt("sort", 99))
            }.sortedBy { it.sort }
        } catch (_: Exception) { FALLBACK_OPERATORS }
    }

    // ── delivery: through our own tunnel first, direct second ──────────

    /**
     * Runs [block] against the worker. When our tunnel is up the request goes
     * through it FIRST (hidden delivery — see TunnelProxy): the operator sees
     * one encrypted stream to our server instead of a TLS handshake carrying
     * the worker's hostname. The hostname is what gets block-listed, never the
     * body (HTTPS), so this — not more encryption — is how the lists travel
     * unseen. [hiddenOk] = false pins a call to the DIRECT path, which is
     * required for the operator hint: it echoes the ASN of the line it was
     * sent on, and through the tunnel that would be our exit server's.
     */
    private fun <T> delivery(hiddenOk: Boolean, tag: String, block: (OkHttpClient) -> T?): T? {
        if (hiddenOk) {
            val p = TunnelProxy.proxy()
            if (p != null) {
                val r = try { block(client.newBuilder().proxy(p).build()) } catch (e: Exception) {
                    Log.w(tag, "hidden fetch failed: ${e.javaClass.simpleName}: ${e.message?.take(60)}")
                    null
                }
                if (r != null) return r
            }
        }
        return try { block(client) } catch (e: Exception) {
            Log.w(tag, "direct fetch failed: ${e.javaClass.simpleName}: ${e.message?.take(60)}")
            null
        }
    }

    /** POST a JSON body to [path]: hidden-first, then direct. true = accepted. */
    private fun postWorker(ctx: Context, path: String, json: String, tag: String): Boolean {
        fun post(c: OkHttpClient): Boolean? = try {
            val req = Request.Builder().url("${baseUrl(ctx)}$path")
                .post(json.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .header("User-Agent", "ZenMax/2.0").build()
            if (c.newCall(req).execute().use { it.isSuccessful }) true else null
        } catch (e: Exception) {
            Log.w(tag, "post $path failed: ${e.javaClass.simpleName}: ${e.message?.take(60)}")
            null
        }
        return delivery(hiddenOk = true, tag = tag) { post(it) } == true
    }

    suspend fun fetchOperators(ctx: Context): List<Operator> = withContext(Dispatchers.IO) {
        try {
            val body = delivery(hiddenOk = true, tag = TAG) { c ->
                val req = Request.Builder().url("${baseUrl(ctx)}/api/operators")
                    .header("User-Agent", "ZenMax/2.0").get().build()
                c.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) null else resp.body?.string()
                }
            }
            if (body.isNullOrBlank()) return@withContext cachedOperators(ctx)
            val arr = JSONObject(body).optJSONArray("operators") ?: return@withContext cachedOperators(ctx)
            val ops = (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                Operator(o.getString("id"), o.optString("name_fa", o.getString("id")),
                    o.optInt("enabled", 1) == 1, o.optInt("sort", 99))
            }.sortedBy { it.sort }
            if (ops.isNotEmpty()) {
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(KEY_OPS_CACHE, arr.toString())
                    .putLong(KEY_OPS_CACHE_AT, System.currentTimeMillis())
                    .apply()
                ops
            } else cachedOperators(ctx)
        } catch (e: Exception) {
            Log.w(TAG, "fetchOperators failed: ${e.message}")
            cachedOperators(ctx)
        }
    }

    // ── report (crowd test results) ────────────────────────
    data class Report(val configHash: String, val success: Boolean, val delayMs: Int)

    /** sha256 of uri WITHOUT #fragment — must match worker identityOf(). */
    fun hashOfUri(rawUri: String): String {
        val ident = rawUri.substringBefore("#").trim()
        val d = MessageDigest.getInstance("SHA-256").digest(ident.toByteArray())
        return d.joinToString("") { "%02x".format(it) }
    }

    suspend fun sendReports(ctx: Context, reports: List<Report>, operator: String? = null): Int = withContext(Dispatchers.IO) {
        if (reports.isEmpty()) return@withContext 0
        val op = operator ?: getOperator(ctx)
        val dev = deviceId(ctx)
        // G privacy parity: verdict payloads carry ONLY config_hash /
        // success / delay_ms / operator / device_id — no app_version,
        // no phone model, no number, no location, no SSID. The worker
        // treats a missing app_version as "" (forward-compatible).
        val batch = reports.take(REPORT_LIMIT_PER_SYNC)
        // Item 12: one batched POST first (up to 50 verdicts, one round-trip
        // instead of 50). Unknown endpoint or any transport error falls back
        // to the legacy sequential loop below — server decides by status.
        if (sendReportsBatch(ctx, batch, op, dev)) return@withContext batch.size
        var sent = 0
        for (r in batch) {
            try {
                val json = JSONObject()
                    .put("config_hash", r.configHash)
                    .put("operator", op)
                    .put("success", if (r.success) 1 else 0)
                    .put("delay_ms", r.delayMs)
                    .put("device_id", dev)
                    .toString()
                val req = Request.Builder().url("${baseUrl(ctx)}/api/report")
                    .post(json.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .header("User-Agent", "ZenMax/2.0").build()
                client.newCall(req).execute().use { resp ->
                    if (resp.code == 429) {
                        return@withContext sent // rate-limited: stop, retry next sync
                    }
                    if (resp.isSuccessful) { sent++ }
                }
            } catch (e: Exception) {
                Log.w(TAG, "report failed: ${e.message}")
                break // offline: stop, keep rest for next time (best-effort anyway)
            }
        }
        sent
    }

    /**
     * Batched crowd reports: POST /api/reports with one JSON array.
     * True only when the server accepts the batch (2xx). 404/5xx/timeout =
     * false and the caller falls back to sequential /api/report.
     */
    private suspend fun sendReportsBatch(
        ctx: Context,
        batch: List<Report>,
        op: String,
        dev: String,
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val arr = org.json.JSONArray()
            for (r in batch) {
                arr.put(
                    org.json.JSONObject()
                        .put("config_hash", r.configHash)
                        .put("success", if (r.success) 1 else 0)
                        .put("delay_ms", r.delayMs)
                )
            }
            val json = org.json.JSONObject()
                .put("operator", op)
                .put("device_id", dev)
                .put("reports", arr)
                .toString()
            postWorker(ctx, "/api/reports", json, TAG)
        } catch (_: Exception) {
            false
        }
    }

    suspend fun sendUsage(ctx: Context, up: Long, down: Long): Boolean = withContext(Dispatchers.IO) {
        try {
            val json = JSONObject()
                .put("device_id", deviceId(ctx))
                .put("bytes_up", up)
                .put("bytes_down", down)
                .toString()
            postWorker(ctx, "/api/usage", json, TAG)
        } catch (e: Exception) {
            Log.w(TAG, "usage failed: ${e.message}")
            false
        }
    }
}
