package com.zenmax.vpn.cloud

import android.content.Context
import android.util.Log
import com.zenmax.vpn.ZenMaxApplication
import com.zenmax.vpn.data.Repository
import com.zenmax.vpn.data.isFakeInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * ReportSync — fire-and-forget crowd reporter.
 *
 * Call [reportProfile] after a probe finishes (manual ⚡ or auto): it takes
 * the profile's servers with a FRESH verdict and POSTs a sample to the worker.
 * Sampling caps cost: max 30 servers, prefers alive ones, always includes a
 * few dead ones (negatives matter for scoring).
 *
 * Runs on its own scope — never blocks UI/probe. All errors swallowed+logged.
 */
object ReportSync {

    private const val TAG = "ReportSync"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    const val MAX_PER_SYNC = 30
    const val FRESH_MS = 10 * 60 * 1000L
    /** Live mode: report each probe chunk as it lands (no more wait-for-finish). */
    const val LIVE_CHUNK_EVERY = 10

    /**
     * Live reporter — call from the probe onProgress callback. Buffers verdicts
     * and flushes every [LIVE_CHUNK_EVERY] results. Partial probes still count.
     * Use [flushLive] at probe end for the remainder, [cancelLive] on cancel.
     */
    private val liveBuf = mutableListOf<ConfigCloud.Report>()
    private var liveOp: String? = null
    private val liveLock = Any()

    fun pushLive(ctx: Context, profileId: Long, serverId: Long, latencyMs: Int) {
        val appCtx = ctx.applicationContext
        scope.launch {
            try {
                val app = appCtx as ZenMaxApplication
                val repo = Repository(app.database, appCtx)
                if (liveOp == null) {
                    val profile = repo.getProfile(profileId)
                    liveOp = extractOpFromUrl(profile?.url) ?: ConfigCloud.getOperator(appCtx)
                }
                val s = repo.getServer(serverId) ?: return@launch
                if (s.isFakeInfo() || s.rawUri.isBlank()) return@launch
                val rep = ConfigCloud.Report(
                    configHash = ConfigCloud.hashOfUri(s.rawUri),
                    success = latencyMs > 0,
                    delayMs = if (latencyMs > 0) latencyMs else 0,
                )
                var batch: List<ConfigCloud.Report>? = null
                synchronized(liveLock) {
                    liveBuf.add(rep)
                    if (liveBuf.size >= LIVE_CHUNK_EVERY) {
                        batch = liveBuf.toList()
                        liveBuf.clear()
                    }
                }
                val toSend = batch
                if (toSend != null) {
                    val sent = ConfigCloud.sendReports(appCtx, toSend, liveOp)
                    Log.i(TAG, "live profile=$profileId op=$liveOp sent=$sent/${toSend.size}")
                }
            } catch (e: Exception) {
                Log.w(TAG, "pushLive failed: ${e.message}")
            }
        }
    }

    /** Flush buffered live verdicts (call at probe end, success or fail). */
    fun flushLive(ctx: Context) {
        val appCtx = ctx.applicationContext
        scope.launch {
            try {
                val batch = synchronized(liveLock) {
                    val b = liveBuf.toList()
                    liveBuf.clear()
                    b
                }
                if (batch.isEmpty()) return@launch
                val sent = ConfigCloud.sendReports(appCtx, batch, liveOp ?: ConfigCloud.getOperator(appCtx))
                Log.i(TAG, "flush op=$liveOp sent=$sent/${batch.size}")
            } catch (e: Exception) {
                Log.w(TAG, "flushLive failed: ${e.message}")
            } finally {
                synchronized(liveLock) { liveOp = null }
            }
        }
    }

    /** Drop buffered verdicts (call on probe cancel — stale data is worse than none). */
    fun cancelLive() {
        synchronized(liveLock) { liveBuf.clear(); liveOp = null }
    }

    fun reportProfile(ctx: Context, profileId: Long) {
        val appCtx = ctx.applicationContext
        scope.launch {
            try {
                val app = appCtx as ZenMaxApplication
                val repo = Repository(app.database, appCtx)
                // Operator comes from the TESTED profile's URL (?op=...), NOT the
                // global setting. The setting may lag behind (user switched
                // profile without confirming the picker), which mislabels reports.
                val profile = repo.getProfile(profileId)
                val op = extractOpFromUrl(profile?.url) ?: ConfigCloud.getOperator(appCtx)
                val now = System.currentTimeMillis()
                val servers = repo.getServersByProfile(profileId)
                    .filter { !it.isFakeInfo() && it.rawUri.isNotBlank() && (now - it.latencyTestedAt) < FRESH_MS }

                if (servers.isEmpty()) return@launch
                val alive = servers.filter { it.latencyMs > 0 }.take(20)
                val dead = (servers - alive.toSet()).take((MAX_PER_SYNC - alive.size).coerceAtLeast(0))
                val sample = (alive + dead).take(MAX_PER_SYNC)
                val reports = sample.map {
                    ConfigCloud.Report(
                        configHash = ConfigCloud.hashOfUri(it.rawUri),
                        success = it.latencyMs > 0,
                        delayMs = if (it.latencyMs > 0) it.latencyMs else 0,
                    )
                }
                val sent = ConfigCloud.sendReports(appCtx, reports, op)
                Log.i(TAG, "profile=$profileId op=$op sent=$sent/${reports.size}")
            } catch (e: Exception) {
                Log.w(TAG, "reportProfile failed: ${e.message}")
            }
        }
    }

    /** Extract ?op= from a cloud profile URL. Null for user/manual profiles. */
    fun extractOpFromUrl(url: String?): String? {
        if (url.isNullOrEmpty()) return null
        val i = url.indexOf("op=")
        if (i < 0) return null
        val v = url.substring(i + 3).substringBefore("&").trim().lowercase()
        return v.ifEmpty { null }
    }
}
