package com.zenmax.vpn.cloud

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * BrainCheck — pre-connect gate + quota snapshot from /api/brain.
 *
 * Fail-open by design: any transport error (offline, timeout, 5xx) means
 * ALLOW. Only an explicit {allow:false} denies. Never blocks UI more than
 * a few seconds (short timeouts, called from a coroutine).
 */
object BrainCheck {
    private const val TAG = "BrainCheck"

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            // Item 5: hard total bound — the check runs inside a cancellable
            // job, but the blocking execute() itself must also return even if
            // the coroutine lingers (write default would be 10s).
            .callTimeout(7, TimeUnit.SECONDS)
            .build()
    }

    data class Verdict(
        val allow: Boolean,
        val reason: String,          // ok | blocked | over_quota | offline
        val quotaUsed: Long,
        val quotaMax: Long,
        val daysLeft: Int,
        val warn: Boolean,
    )

    suspend fun check(ctx: Context): Verdict = withContext(Dispatchers.IO) {
        val offline = Verdict(true, "offline", 0, 0, 0, false)
        try {
            val dev = ConfigCloud.deviceIdOrNull(ctx) ?: return@withContext offline
            val json = JSONObject()
                .put("device_id", dev)
                .put("app_version", ConfigCloud.appVersion(ctx))
                .put("phone_model", ConfigCloud.phoneModel())
                .put("operator", ConfigCloud.getOperator(ctx))
                .toString()
            val req = Request.Builder().url("${ConfigCloud.baseUrl(ctx)}/api/brain")
                .post(json.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .header("User-Agent", "ZenMax/2.0").build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext offline
                val body = resp.body?.string() ?: return@withContext offline
                val o = JSONObject(body)
                val used = o.optLong("quota_used", 0)
                val max = o.optLong("quota_max", 0)
                Verdict(
                    allow = o.optBoolean("allow", true),
                    reason = o.optString("reason", "ok"),
                    quotaUsed = used,
                    quotaMax = max,
                    daysLeft = o.optInt("days_left", 0),
                    warn = o.optBoolean("warn", max > 0 && used >= max * 0.8),
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "brain check failed (fail-open): ${e.message}")
            offline
        }
    }
}
