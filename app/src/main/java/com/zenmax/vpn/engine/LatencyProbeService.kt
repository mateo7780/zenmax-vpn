package com.zenmax.vpn.engine

import com.zenmax.vpn.data.Server
import com.zenmax.vpn.log.LogCollector
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Semaphore
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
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
 *  2) **VPN-inactive path (cold probe):** When the service is stopped we do a
 *     stricter check than plain TCP: TCP connect + (if TLS) TLS handshake with SNI.
 *     This eliminates the false-positive where a CDN/WAF accepts TCP but rejects
 *     the VPN's TLS/Reality handshake. DNS+connect is wrapped in withTimeout so
 *     a stuck DNS never leaves isTesting=1 forever.
 */
class LatencyProbeService {

    data class ProbeResult(
        val serverId: Long,
        val latencyMs: Int,        // >=0 real round-trip, 0 = timed-out/error
        val isCoreTest: Boolean,   // true = ran through libbox urlTest (VPN running)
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
        timeoutMs: Long = 5_000,
        onResult: suspend (ProbeResult) -> Unit,
    ) {
        if (servers.isEmpty()) return
        if (vpnRunning && coreAccess != null && coreTags.isNotEmpty()) {
            probeViaCore(servers, coreAccess, coreTags, onResult)
        } else {
            probeCold(servers, timeoutMs, onResult)
        }
    }

    private suspend fun probeViaCore(
        servers: List<Server>,
        core: CoreAccess,
        coreTags: Map<Long, String>,
        onResult: suspend (ProbeResult) -> Unit,
    ) = withContext(Dispatchers.IO) {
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
            // Guard core urlTest with timeout — don't let one stuck tag block forever
            val res = withTimeoutOrNull(8_000L) { core.urlTest(tag) }
            if (res == null) {
                onResult(ProbeResult(srv.id, 0, true, error = "urlTest timeout"))
                return
            }
            if (res.isSuccess) {
                val histMs = core.outbounds.value
                    .lastOrNull { it.tag == tag }
                    ?.delayMs ?: 0
                // 0 from core means failed/unreachable — keep as 0
                onResult(ProbeResult(srv.id, histMs, true))
            } else {
                val err = res.exceptionOrNull()
                onResult(ProbeResult(srv.id, 0, true, error = err?.message ?: err.toString()))
            }
        } catch (e: Exception) {
            onResult(ProbeResult(srv.id, 0, true, error = e.message ?: e.toString()))
        }
    }

    // ── Cold path — TCP + optional TLS handshake ────────────────────────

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
            // Whole probe (DNS + TCP + TLS) is bounded — prevents stuck "testing"
            val result = withTimeoutOrNull(timeoutMs + 2_000L) {
                doColdProbe(srv, timeoutMs)
            }
            if (result == null) {
                onResult(ProbeResult(srv.id, 0, isCoreTest = false, error = "timeout"))
            } else {
                onResult(result)
            }
        } catch (e: Exception) {
            onResult(ProbeResult(srv.id, 0, isCoreTest = false, error = e.message ?: e.toString()))
        }
    }

    private suspend fun doColdProbe(srv: Server, timeoutMs: Long): ProbeResult = withContext(Dispatchers.IO) {
        val host = srv.host
        val port = srv.port.coerceIn(1, 65535)
        val needsTls = isTlsServer(srv)

        var ms: Int
        val nano = measureNanoTime {
            if (needsTls) {
                // 1) TCP connect
                val tcpSocket = Socket()
                try {
                    tcpSocket.soTimeout = timeoutMs.toInt()
                    tcpSocket.connect(InetSocketAddress(host, port), timeoutMs.toInt())
                    // 2) TLS handshake with SNI — catches false positives where TCP
                    //    is accepted by a WAF/CDN but TLS is rejected
                    val sni = (srv.sni?.takeIf { it.isNotBlank() } ?: srv.hostHeader?.takeIf { it.isNotBlank() } ?: host)
                    val sslCtx = SSLContext.getInstance("TLS")
                    sslCtx.init(null, null, null)
                    val factory = sslCtx.socketFactory
                    val sslSocket = factory.createSocket(tcpSocket, sni, port, true) as SSLSocket
                    try {
                        sslSocket.soTimeout = (timeoutMs / 2).toInt().coerceAtLeast(2000)
                        // Use SNI
                        try {
                            val params = sslSocket.sslParameters
                            params.serverNames = listOf(javax.net.ssl.SNIHostName(sni))
                            sslSocket.sslParameters = params
                        } catch (_: Exception) {}
                        sslSocket.startHandshake()
                    } finally {
                        try { sslSocket.close() } catch (_: Exception) {}
                    }
                } finally {
                    try { tcpSocket.close() } catch (_: Exception) {}
                }
            } else {
                // Plain TCP/TLS-less (e.g. some SS, plain WS) — TCP is enough
                Socket().use { sock ->
                    sock.soTimeout = timeoutMs.toInt()
                    sock.connect(InetSocketAddress(host, port), timeoutMs.toInt())
                }
            }
        }
        ms = (nano / 1_000_000).toInt().coerceAtLeast(1)
        // Sanity: if handshake took > timeoutMs, treat as failed (likely throttled)
        if (ms > timeoutMs) {
            return@withContext ProbeResult(srv.id, 0, isCoreTest = false, error = "slow:${ms}ms")
        }
        ProbeResult(srv.id, ms, isCoreTest = false)
    }

    private fun isTlsServer(s: Server): Boolean {
        val sec = s.security?.lowercase() ?: ""
        if (sec == "tls" || sec == "reality") return true
        if (!s.publicKey.isNullOrBlank() || !s.sni.isNullOrBlank()) return true
        // Trojan/Hysteria2/TUIC are always TLS
        val proto = s.normalizedProtocol.lowercase()
        if (proto == "trojan" || proto == "hysteria2" || proto == "tuic") return true
        // VLESS with flow or fingerprint implies TLS
        if (proto == "vless" && (!s.flow.isNullOrBlank() || !s.fingerprint.isNullOrBlank())) return true
        return false
    }

    private suspend inline fun <T> Semaphore.withPermit(crossinline block: suspend () -> T): T {
        acquire()
        try { return block() } finally { release() }
    }
}
