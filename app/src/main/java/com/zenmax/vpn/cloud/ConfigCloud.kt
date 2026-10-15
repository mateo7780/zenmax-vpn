package com.zenmax.vpn.cloud

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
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

    private const val PREFS = "zenmax_settings"
    private const val KEY_BASE_URL = "cloud_base_url"
    private const val KEY_DEVICE_ID = "cloud_device_id"
    private const val KEY_OPERATOR = "cloud_operator"
    private const val KEY_OPS_CACHE = "cloud_ops_cache"
    private const val KEY_OPS_CACHE_AT = "cloud_ops_cache_at"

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

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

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
     * Detect decision: operator id + Persian name + source + raw MNC.
     * transport is wifi|cell|none (active network, no SSID read — location
     * permission is never requested). mnc is the raw SIM MNC digits
     * ("11"), "multi", or "" when unknown — F maps it to a netKey.
     */
    data class OperatorDecision(
        val operator: String,
        val faName: String,
        val src: String, // sim | net | sim_name | net_name | conflict | hint | default
        val mnc: String,
        val transport: String,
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
            "irancell" in s || "موبایل" in s && "تیلکام" in s || "mtn" in s || "ایرانسل" in s -> "mtn" to "35"
            "mobile telecommunication" in s -> "mtn" to "35"
            "mobile communication company" in s || "mci" in s || "mcci" in s ||
                "hamrah" in s || "همراه اول" in s -> "mci" to "11"
            "telecommunication company of iran" in s || "tci" in s -> "mci" to "11"
            "rightel" in s || "righ" in s || "رایتل" in s -> "rightel" to ""
            "shatel" in s || "sht" in s || "شاتل" in s -> "sht" to "08"
            "saman" in s || "samantel" in s || "سامانتل" in s -> "sam" to "10"
            "mokhaberat" in s || "mkh" in s || "مخابرات" in s -> "mkh" to ""
            "mobinnet" in s || "mobin" in s || "مبین" in s -> "mobinnet" to ""
            "asiatech" in s || "آسیاتک" in s -> "asiatech" to ""
            "hiweb" in s || "hi web" in s || "های‌وب" in s -> "hiweb" to ""
            "parsonline" in s || "pars online" in s || "پارس" in s -> "parsonline" to ""
            "pishgaman" in s || "پیشگامان" in s -> "pishgaman" to ""
            else -> null
        }
    }
    /**
     * MNC digits compared WITHOUT leading zeros: Samantel is 404/010 while
     * some ROMs/tables write 404/10, and the two must not be different
     * operators. "010"->"10", "08"->"8", "0"->"0".
     */
    private fun normMnc(s: String): String = s.trim().trimStart('0').ifEmpty { "0" }

    /**
     * MCC of Iran, for REPORTING only. Some handsets report a permanently
     * wrong country prefix while their MNC digits stay correct, so this is
     * never used to reject a mapping - only to log that the modem profile
     * is off, which is worth seeing in the logs.
     */
    private const val IR_MCC = "404"

    /**
     * MCC+MNC -> operator id + RAW MNC, or null.
     *
     * The RAW MNC (as the SIM reports it) is returned on purpose: it keys
     * per-net memory (`cell/<MNC>`) and must stay stable across releases.
     *
     * NO MCC GATE — deliberately, from real devices. Some handsets report a
     * permanently wrong country prefix while the MNC digits stay correct
     * (observed: one device reports sim=net=43211 for every SIM, i.e. a MCI
     * line behind a broken modem profile, and 43201 for a Samantel one).
     * Rejecting a foreign MCC threw away the only CORRECT signal and left
     * the stale operator NAME to decide. Comparison is normalized, so 3-digit
     * MNCs (Samantel is 404/010) resolve; an unknown MNC still returns null,
     * which is what keeps most roaming out of our buckets.
     *
     * KNOWN TRADE-OFF: a SIM whose foreign MNC collides with one of ours
     * (O2 UK 234/10 vs Samantel 10) resolves to our operator. That only
     * mislabels one roaming visitor's crowd verdicts, while the alternative
     * - rejecting foreign MCCs - mislabels EVERY SIM on the handsets with a
     * broken country prefix, which is the case actually observed here.
     */
    fun operatorForMccMnc(mccMnc: String): Pair<String, String>? {
        if (mccMnc.length < 5) return null
        val raw = mccMnc.substring(3)
        val n = normMnc(raw)
        return when (n) {
            normMnc("11") -> "mci" to raw
            normMnc("35") -> "mtn" to raw
            normMnc("08") -> "sht" to raw
            normMnc("10") -> "sam" to raw
            normMnc("20"), normMnc("21") -> "rightel" to raw
            normMnc("40") -> "mobinnet" to raw
            normMnc("12") -> "hiweb" to raw
            // TODO(server mncs): /api/operators `mncs[]` replaces this map.
            else -> null
        }
    }

    fun faNameFor(op: String): String =
        FALLBACK_OPERATORS.firstOrNull { it.id == op }?.nameFa ?: "عمومی"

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
            appendLine("hintRaw=$hintRaw")
            appendLine("manual=${getManualOperator(ctx) ?: "-"} stored=${getOperator(ctx)}")
            appendLine(
                if (decision != null) {
                    "DECISION operator=${decision.operator} src=${decision.src} mnc=${decision.mnc.ifEmpty { "-" }} name=${decision.faName}"
                } else "DECISION failed"
            )
            appendLine("netKey=${netKeyFor(decision) ?: "-"}")
        }
    }

    /** Worker IP-based hint (W-track: /api/operator-hint). Null on any failure. */
    suspend fun fetchOperatorHint(ctx: Context): String? {
        return withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder().url("${baseUrl(ctx)}/api/operator-hint")
                    .header("User-Agent", "ZenMax/2.0").get().build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext null
                    val op = JSONObject(resp.body?.string() ?: "").optString("operator", "")
                    if (!op.matches(Regex("[a-z0-9]{2,12}"))) null else op
                }
            } catch (_: Exception) {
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
     * Full-auto detect chain (permission-free — no READ_PHONE_STATE, no
     * location). [tunnelUp] must be passed from the caller: while OUR tunnel
     * is up the worker's IP→ASN hint sees the EXIT server's ISP, not the
     * user's line, so the hint is evidence ONLY when nothing is tunnelled.
     *
     * TRANSPORT-AWARE (root fix for "my Samantel line shows as MCI"):
     * Android cannot report the ISP behind a fixed line. On Wi-Fi/other
     * transports the SIM only says WHO ISSUED THE SIM CARD — not who carries
     * the bytes — so the SIM is not evidence and the IP→ASN hint decides
     * first (general when unknown; honest beats confidently wrong).
     * On cellular the SERVING network decides (getNetworkOperator), the SIM
     * is the fallback; a genuine disagreement stays a conflict→general.
     */
    suspend fun detectOperator(ctx: Context, tunnelUp: Boolean = false): OperatorDecision {
        return withContext(Dispatchers.IO) {
            val transport = activeTransport(ctx)
            fun decide(op: String, src: String, mnc: String): OperatorDecision {
                val d = OperatorDecision(op, faNameFor(op), src, mnc, transport)
                try { setOperator(ctx, op) } catch (_: Exception) {}
                currentDecision = d
                com.zenmax.vpn.log.LogCollector.i("Operator", "operator=${d.operator} src=${d.src} mnc=${d.mnc.ifEmpty { "-" }} transport=${d.transport} tunnel=$tunnelUp")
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
            // The hint is only worth asking for when it describes the user's
            // own connection.
            val hint: String? = if (tunnelUp) null else try { fetchOperatorHint(ctx) } catch (_: Exception) { null }
            try {
                val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as android.telephony.TelephonyManager
                val sim = try { tm.simOperator ?: "" } catch (_: Exception) { "" }
                val net = try { tm.networkOperator ?: "" } catch (_: Exception) { "" }
                val simName = try { tm.simOperatorName ?: "" } catch (_: Exception) { "" }
                val netName = try { tm.networkOperatorName ?: "" } catch (_: Exception) { "" }
                // Diagnostics (all permission-free, non-identifying): paste
                // these log lines when detection looks wrong.
                com.zenmax.vpn.log.LogCollector.i(
                    "Operator",
                    "telephony sim=${sim.ifEmpty { "-" }} net=${net.ifEmpty { "-" }} " +
                    "simName=${simName.ifEmpty { "-" }} netName=${netName.ifEmpty { "-" }} " +
                    "transport=$transport tunnel=$tunnelUp hint=${hint ?: "-"}"
                )
                val simMapped = operatorForMccMnc(sim)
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

                if (transport != "cell") {
                    // Fixed line / Wi-Fi / VPN transport: the SIM (and the SIM
                    // NAME) describe the SIM issuer, never the ISP carrying
                    // this traffic. Never let them decide here.
                    if (hint != null) return@withContext decide(hint, "hint", "")
                    com.zenmax.vpn.log.LogCollector.w(
                        "Operator",
                        "transport=$transport not cellular — SIM=$sim (${simName.ifEmpty { "-" }}) ignored as non-evidence, no IP hint"
                    )
                    return@withContext decide("general", "default", "")
                }

                // Cellular: the SUBSCRIBER is the SIM card — that is who pays
                // and whose config conditions matter, and it is the only
                // stable identity (the owner switches SIMs; the serving
                // network stays whatever core the line rides on).
                if (simMapped != null) return@withContext decide(simMapped.first, "sim", simMapped.second)
                // Numeric silent (dual-SIM/odd ROMs): names next, SIM first.
                val simNameMapped = operatorForName(simName)
                if (simNameMapped != null) return@withContext decide(simNameMapped.first, "sim_name", simNameMapped.second)
                // Only now does the serving network speak. A SIM/network
                // mismatch is NORMAL here (a Samantel SIM legitimately rides
                // MCI's core), so it is a fallback - never a conflict→general.
                if (netMapped != null) {
                    if (simMapped != null) {
                        com.zenmax.vpn.log.LogCollector.i(
                            "Operator",
                            "note: SIM=${simMapped.first} but serving network=${netMapped.first} — subscriber wins"
                        )
                    }
                    return@withContext decide(netMapped.first, "net", netMapped.second)
                }
                val netNameMapped = if (!netName.equals(simName, ignoreCase = true)) operatorForName(netName) else null
                if (netNameMapped != null) return@withContext decide(netNameMapped.first, "net_name", netNameMapped.second)
            } catch (e: Exception) {
                com.zenmax.vpn.log.LogCollector.w("Operator", "telephony read failed: ${e.message}")
            }
            // Names and numbers both failed — the IP→ASN hint is the last
            // honest signal (it was fetched once at the top, only when no
            // tunnel is up).
            if (hint != null) return@withContext decide(hint, "hint", "")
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

    suspend fun fetchOperators(ctx: Context): List<Operator> = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder().url("${baseUrl(ctx)}/api/operators")
                .header("User-Agent", "ZenMax/2.0").get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext cachedOperators(ctx)
                val body = resp.body?.string() ?: return@withContext cachedOperators(ctx)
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
            }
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
            val req = Request.Builder().url("${baseUrl(ctx)}/api/reports")
                .post(json.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .header("User-Agent", "ZenMax/2.0").build()
            client.newCall(req).execute().use { resp -> resp.isSuccessful }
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
            val req = Request.Builder().url("${baseUrl(ctx)}/api/usage")
                .post(json.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .header("User-Agent", "ZenMax/2.0").build()
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (e: Exception) {
            Log.w(TAG, "usage failed: ${e.message}")
            false
        }
    }
}
