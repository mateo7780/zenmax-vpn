package com.zenmax.vpn.engine

import com.zenmax.vpn.data.Server
import com.zenmax.vpn.log.LogCollector
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Semaphore
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.math.min
import kotlin.system.measureNanoTime

/**
 * LatencyProbeService
 *
 * Two probing strategies:
 *
 *  1) **VPN-active path (core url-test):** When the sing-box service is running,
 *     we issue a real `urlTest(tag)` against `https://www.gstatic.com/generate_204`
 *     through each server's *actual* outbound config (TCP+TLS+Reality) by delegating
 *     to [CoreAccess.urlTest].  The sing-box core pushes delay updates back via the
 *     [CoreAccess.outbounds] StateFlow (tag + delayMs), which we read after each test
 *     completes — exactly mirroring Karing / SFA "url-test" semantics. Concurrency
 *     is capped at 10 like Karing / SFA.
 *
 *  2) **VPN-inactive path (cold probe):** When the service is stopped we fall back to
 *     a lightweight concurrent TCP-connect test per server (host:port) using Java
 *     sockets.  This keeps the ⚡ button useful when the VPN is disconnected.
 *
 * Results are emitted as [ProbeResult] via the [onResult] callback (a suspend lambda
 * so callers can persist each result to Room without blocking the probe coroutines).
 */
class LatencyProbeService {

    // ── Public result model ───────────────────────────────────────

    data class ProbeResult(
        val serverId: Long,
        val latencyMs: Int,        // >=0 real round-trip, 0 = timed-out/error
        val isCoreTest: Boolean,   // true = ran through libbox urlTest (VPN running)
        val error: String? = null,
    )

    /**
     * Abstraction so [LatencyProbeService] is testable / decoupled from
     * `LibboxRunner`.
     */
    interface CoreAccess {
        /** Issue a real url-test for the outbound identified by [tag]. */
        suspend fun urlTest(tag: String): Result<Unit>

        /** Live stream of (tag, delayMs) entries pushed by the core after each test. */
        val outbounds: StateFlow<List<CoreOutboundInfo>>
    }

    data class CoreOutboundInfo(val tag: String, val delayMs: Int)

    /**
     * Run a full probe sweep and emit every result live via [onResult].
     *
     * @param servers   servers to test
     * @param vpnRunning whether the sing-box core is currently running (VPN active)
     * @param coreAccess accessor that provides urlTest + outbounds stream (LibboxRunner).
     *                   May be null to force the cold path.
     * @param coreTags  map of server.id → outbound tag known to the running core config.
     *                  Required only when [vpnRunning] == true.
     * @param timeoutMs per-server timeout for the cold TCP fallback (core url-test
     *                  timeout is governed by the sing-box config, not this value).
     * @param onResult  suspend callback called for each finished probe (completion
     *                  order ≠ server order); called on the probe's coroutine.
     */
    suspend fun probeAll(
        servers: List<Server>,
        vpnRunning: Boolean,
        coreAccess: CoreAccess? = null,
        coreTags: Map<Long, String> = emptyMap(),
        timeoutMs: Long = 15_000,
        onResult: suspend (ProbeResult) -> Unit,
    ) {
        if (servers.isEmpty()) return

        if (vpnRunning && coreAccess != null && coreTags.isNotEmpty()) {
            probeViaCore(servers, coreAccess, coreTags, onResult)
        } else {
            probeCold(servers, timeoutMs, onResult)
        }
    }

    // ── Core path — libbox urlTest ──────────────────────────────────

    private suspend fun probeViaCore(
        servers: List<Server>,
        core: CoreAccess,
        coreTags: Map<Long, String>,
        onResult: suspend (ProbeResult) -> Unit,
    ) = withContext(Dispatchers.IO) {
        // Concurrent url-test: 10 at a time like Karing / SFA.
        val sem = Semaphore(10)
        val jobs = servers.map { srv ->
            val tag = coreTags[srv.id] ?: srv.address
            async(Dispatchers.IO + CoroutineName("urltest:${srv.id}")) {
                sem.withPermit {
                    probeOneViaCore(core, srv, tag, onResult)
                }
            }
        }
        jobs.awaitAll()
    }

    private suspend fun probeOneViaCore(
        core: CoreAccess,
        srv: Server,
        tag: String,
        onResult: suspend (ProbeResult) -> Unit,
    ) {
        try {
            val res = core.urlTest(tag)
            if (res.isSuccess) {
                // After urlTest() returns, the core has pushed the latest delay for
                // this tag into the outbounds stream — read the most recent snapshot.
                val histMs = core.outbounds.value
                    .lastOrNull { it.tag == tag }
                    ?.delayMs ?: 0
                onResult(ProbeResult(srv.id, histMs, true))
            } else {
                val err = res.exceptionOrNull()
                onResult(ProbeResult(srv.id, 0, true, error = err?.message ?: err.toString()))
            }
        } catch (e: Exception) {
            onResult(ProbeResult(srv.id, 0, true, error = e.message ?: e.toString()))
        }
    }

    // ── Cold path — TCP connect ping ────────────────────────────────

    private suspend fun probeCold(
        servers: List<Server>,
        timeoutMs: Long,
        onResult: suspend (ProbeResult) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val concurrency = min(10, servers.size)
        val sem = Semaphore(concurrency)
        val jobs = servers.map { srv ->
            async(Dispatchers.IO + CoroutineName("tcp:${srv.id}")) {
                sem.withPermit {
                    probeOneCold(srv, timeoutMs, onResult)
                }
            }
        }
        jobs.awaitAll()
    }

    private suspend fun probeOneCold(
        srv: Server,
        timeoutMs: Long,
        onResult: suspend (ProbeResult) -> Unit,
    ) {
        try {
            val nano = measureNanoTime {
                Socket().use { sock ->
                    sock.connect(InetSocketAddress(srv.host, srv.port.coerceIn(1, 65535)), timeoutMs.toInt())
                }
            }
            val ms = (nano / 1_000_000).toInt().coerceAtLeast(1)
            onResult(ProbeResult(srv.id, ms, isCoreTest = false))
        } catch (e: Exception) {
            onResult(ProbeResult(srv.id, 0, isCoreTest = false, error = e.message ?: e.toString()))
        }
    }

    // ── Semaphore helper ────────────────────────────────────────────

    private suspend inline fun <T> Semaphore.withPermit(crossinline block: suspend () -> T): T {
        acquire()
        try { return block() } finally { release() }
    }
}
