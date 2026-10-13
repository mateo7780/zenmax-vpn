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

    fun setOperator(ctx: Context, op: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_OPERATOR, op).apply()
    }

    fun profileNameFor(op: Operator): String = "☁ ${op.nameFa}"
    fun profileUrlFor(base: String, opId: String, deviceId: String? = null, appVersion: String? = null): String {
        val u = "$base/api/configs?op=$opId&limit=300"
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
        val appVer = try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
        } catch (_: Exception) { "" }
        val batch = reports.take(REPORT_LIMIT_PER_SYNC)
        // Item 12: one batched POST first (up to 50 verdicts, one round-trip
        // instead of 50). Unknown endpoint or any transport error falls back
        // to the legacy sequential loop below — server decides by status.
        if (sendReportsBatch(ctx, batch, op, dev, appVer)) return@withContext batch.size
        var sent = 0
        for (r in batch) {
            try {
                val json = JSONObject()
                    .put("config_hash", r.configHash)
                    .put("operator", op)
                    .put("success", if (r.success) 1 else 0)
                    .put("delay_ms", r.delayMs)
                    .put("device_id", dev)
                    .put("app_version", appVer)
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
        appVer: String,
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
                .put("app_version", appVer)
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
