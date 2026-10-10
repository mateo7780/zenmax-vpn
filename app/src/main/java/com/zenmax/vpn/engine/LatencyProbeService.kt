package com.zenmax.vpn.engine

import com.zenmax.vpn.data.Server
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Semaphore

/**
 * LatencyProbeService v5 — tunnel-only probing (Karing-style).
 *
 * No cold TCP fallback. Probing ONLY works via the active VPN tunnel's
 * sing-box core (urlTest). This guarantees a server only gets a latency
 * if the FULL protocol handshake succeeds through the proxy — exactly
 * what auto-connect needs. Raw TCP ping that bypasses the tunnel is
 * intentionally removed: it caused false positives (ping OK but connect fails).
 *
 * Requires: vpnRunning=true AND coreAccess != null AND coreTags non-empty.
 * If VPN is not running, probeAll returns an error for every server so the
 * UI can prompt the user to enable the tunnel first (like Karing does).
 */
class LatencyProbeService {

    private companion object {
        const val MAX_CONCURRENT_PROBES = 10
        const val PROBE_BATCH_SIZE = 60
    }

    data class ProbeResult(
        val serverId: Long,
        val latencyMs: Int,
        val isCoreTest: Boolean,
        val error: String? = null,
    )

    interface CoreAccess {
        suspend fun urlTest(tag: String): Result<Unit>
        val outbounds: StateFlow<List<CoreOutboundInfo>>
    }

    data class CoreOutboundInfo(val tag: String, val delayMs: Int)

    suspend fun probeAll(
        servers: List<Server>,
        vpnRunning: Boolean,
        coreAccess: CoreAccess? = null,
        coreTags: Map<Long, String> = emptyMap(),
        timeoutMs: Long = 3_000,
        onSetTesting: suspend (List<Long>) -> Unit = {},
        onResult: suspend (ProbeResult) -> Unit,
    ) {
        if (servers.isEmpty()) return
        if (vpnRunning && coreAccess != null && coreTags.isNotEmpty()) {
            probeViaCore(servers, coreAccess, coreTags, timeoutMs, onSetTesting, onResult)
        } else {
            // Tunnel required — no cold fallback. Emit error for every server.
            for (srv in servers) {
                onResult(ProbeResult(srv.id, 0, true, error = "VPN not running — enable tunnel to test"))
            }
            throw IllegalStateException("VPN tunnel not running — enable VPN to test servers via urlTest")
        }
    }

    // ── Core path (VPN running, via tunnel) ──────────────────────────

    private suspend fun probeViaCore(
        servers: List<Server>,
        core: CoreAccess,
        coreTags: Map<Long, String>,
        timeoutMs: Long,
        onSetTesting: suspend (List<Long>) -> Unit,
        onResult: suspend (ProbeResult) -> Unit,
    ) = withContext(Dispatchers.IO) {
        for (batch in servers.chunked(PROBE_BATCH_SIZE)) {
            onSetTesting(batch.map { it.id })
            val sem = Semaphore(MAX_CONCURRENT_PROBES)
            coroutineScope {
                val jobs = batch.map { srv ->
                    val tag = coreTags[srv.id] ?: srv.address
                    async(Dispatchers.IO + CoroutineName("urltest:${srv.id}")) {
                        sem.withPermit {
                            probeOneViaCore(core, srv, tag, timeoutMs, onResult)
                        }
                    }
                }
                jobs.awaitAll()
            }
        }
    }

    private suspend fun probeOneViaCore(
        core: CoreAccess,
        srv: Server,
        tag: String,
        timeoutMs: Long,
        onResult: suspend (ProbeResult) -> Unit,
    ) {
        try {
            val res = withTimeoutOrNull(timeoutMs) { core.urlTest(tag) }
            if (res == null) {
                onResult(ProbeResult(srv.id, 0, true, error = "urlTest timeout"))
                return
            }
            if (res.isSuccess) {
                val histMs = core.outbounds.value.lastOrNull { it.tag == tag }?.delayMs ?: 0
                onResult(ProbeResult(srv.id, histMs, true))
            } else {
                val err = res.exceptionOrNull()
                onResult(ProbeResult(srv.id, 0, true, error = err?.message ?: err.toString()))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onResult(ProbeResult(srv.id, 0, true, error = e.message ?: e.toString()))
        }
    }

    private suspend inline fun <T> Semaphore.withPermit(crossinline block: suspend () -> T): T {
        acquire()
        try { return block() } finally { release() }
    }
}
