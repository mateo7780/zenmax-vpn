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

    /** Carrier-name signals (permission-free): used when the numeric
     * MCC+MNC reads empty (common on dual-SIM/odd ROMs). Returns
     * operator + MNC where the MNC is established (big four), else "".
     * Matching is substring, lowercase, on the SIM name first. */
    fun operatorForName(name: String): Pair<String, String>? {
        val s = name.trim().lowercase()
        if (s.isEmpty()) return null
        return when {
            "mci" in s || "hamrah" in s || "همراه اول" in s -> "mci" to "11"
            "irancell" in s || "mtn" in s || "ایرانسل" in s -> "mtn" to "35"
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
    /** MCC+MNC ("43211") -> operator id + raw MNC, or null when unmapped. */
    fun operatorForMccMnc(mccMnc: String): Pair<String, String>? {
        if (mccMnc.length < 5) return null
        return when (mccMnc.substring(3)) {
            "11" -> "mci" to "11"
            "35" -> "mtn" to "35"
            "08" -> "sht" to "08"
            "10" -> "sam" to "10"
            "20", "21" -> "rightel" to mccMnc.substring(3)
            "40" -> "mobinnet" to "40"
            "12" -> "hiweb" to "12"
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
     * location): SIM MNC map, then network MNC map when it differs; a
     * conflict (SIM says one carrier, network another — dual-SIM or
     * roaming) falls back to general with a WARN. Then worker hint by
     * request IP, then general. Every decision is logged
     * (`operator=X src=Y`) by the caller-visible path below.
     * 1B root cause note: phoneCount counts SLOTS, not active SIMs — a
     * dual-slot phone with one SIM must map, never blanket-general. So no
     * early-return on phoneCount; conflict is decided on mapped values.
     */
    suspend fun detectOperator(ctx: Context): OperatorDecision {
        return withContext(Dispatchers.IO) {
            val transport = activeTransport(ctx)
            fun decide(op: String, src: String, mnc: String): OperatorDecision {
                val d = OperatorDecision(op, faNameFor(op), src, mnc, transport)
                try { setOperator(ctx, op) } catch (_: Exception) {}
                currentDecision = d
                com.zenmax.vpn.log.LogCollector.i("Operator", "operator=${d.operator} src=${d.src} mnc=${d.mnc.ifEmpty { "-" }} transport=${d.transport}")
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
                    "transport=$transport"
                )
                val simMapped = operatorForMccMnc(sim)
                val netMapped = if (net != sim) operatorForMccMnc(net) else null
                if (simMapped != null && netMapped != null && simMapped.first != netMapped.first) {
                    // Conflict: SIM and network disagree (dual carriers /
                    // roaming) — general fallback with a WARN, never a guess.
                    com.zenmax.vpn.log.LogCollector.w("Operator", "conflict sim=${simMapped.first} net=${netMapped.first} — general fallback")
                    return@withContext decide("general", "conflict", "")
                }
                if (simMapped != null) return@withContext decide(simMapped.first, "sim", simMapped.second)
                if (netMapped != null) return@withContext decide(netMapped.first, "net", netMapped.second)
                // Numeric reads empty (dual-SIM/odd ROMs) — fall back to the
                // carrier NAME strings (still permission-free).
                val simNameMapped = operatorForName(simName)
                val netNameMapped = if (!netName.equals(simName, ignoreCase = true)) operatorForName(netName) else null
                if (simNameMapped != null && netNameMapped != null && simNameMapped.first != netNameMapped.first) {
                    com.zenmax.vpn.log.LogCollector.w("Operator", "conflict simName=${simNameMapped.first} netName=${netNameMapped.first} — general fallback")
                    return@withContext decide("general", "conflict", "")
                }
                if (simNameMapped != null) return@withContext decide(simNameMapped.first, "sim_name", simNameMapped.second)
                if (netNameMapped != null) return@withContext decide(netNameMapped.first, "net_name", netNameMapped.second)
            } catch (e: Exception) {
                com.zenmax.vpn.log.LogCollector.w("Operator", "telephony read failed: ${e.message}")
            }
            val hint = try { fetchOperatorHint(ctx) } catch (_: Exception) { null }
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
