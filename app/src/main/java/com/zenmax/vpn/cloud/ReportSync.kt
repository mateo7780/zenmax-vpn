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
 * ReportSync — fire-and-forget crowd reporter (live mode only).
 *
 * [pushLive] is called per probe verdict from the probe onProgress callback;
 * verdicts flush every [LIVE_CHUNK_EVERY] results, [flushLive] sends the
 * remainder at probe end (all paths), [cancelLive] drops the buffer on
 * explicit user cancel. Partial and cancelled probes still count.
 *
 * Runs on its own scope — never blocks UI/probe. All errors swallowed+logged.
 */
object ReportSync {

    private const val TAG = "ReportSync"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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
                // Item 12: liveOp resolved outside the lock (DB call), stored
                // under it — concurrent probes can no longer corrupt attribution.
                var op = synchronized(liveLock) { liveOp }
                if (op == null) {
                    val resolved = extractOpFromUrl(repo.getProfile(profileId)?.url)
                        ?: ConfigCloud.getOperator(appCtx)
                    op = synchronized(liveLock) { liveOp ?: resolved.also { liveOp = it } }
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
                    val sent = ConfigCloud.sendReports(appCtx, toSend, op)
                    try { ConfigCloud.addSentVerdicts(appCtx, sent) } catch (_: Exception) {}
                    Log.i(TAG, "live profile=$profileId op=$op sent=$sent/${toSend.size}")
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
                val op = synchronized(liveLock) { liveOp } ?: ConfigCloud.getOperator(appCtx)
                val sent = ConfigCloud.sendReports(appCtx, batch, op)
                try { ConfigCloud.addSentVerdicts(appCtx, sent) } catch (_: Exception) {}
                Log.i(TAG, "flush op=$op sent=$sent/${batch.size}")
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

    /** Extract ?op= from a cloud profile URL. Null for user/manual profiles. */
    fun extractOpFromUrl(url: String?): String? {
        if (url.isNullOrEmpty()) return null
        val i = url.indexOf("op=")
        if (i < 0) return null
        val v = url.substring(i + 3).substringBefore("&").trim().lowercase()
        return v.ifEmpty { null }
    }
}
