package com.zenmax.vpn.engine

import com.zenmax.vpn.data.Server
import com.zenmax.vpn.log.LogCollector
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Semaphore
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import kotlin.math.min
import kotlin.system.measureNanoTime

/**
 * LatencyProbeService v3 — batch-Thread probing, zero coroutine blocking.
 *
 * Root cause of stuck probing: Socket.connect() and DNS resolution block JVM threads
 * and do NOT respond to coroutine cancellation (withTimeoutOrNull is cooperative).
 * Even raw Thread + interrupt doesn't always work on Android's blocking I/O.
 *
 * Fix: All blocking I/O runs on raw Java Threads with Thread.join(deadline).
 * Results are collected in a thread-safe ConcurrentLinkedQueue.
 * After each batch, results are delivered via the suspend onResult callback.
 * A global deadline ensures the entire sweep finishes in bounded time.
 */
class LatencyProbeService {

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
        onResult: suspend (ProbeResult) -> Unit,
    ) {
        if (servers.isEmpty()) return
        if (vpnRunning && coreAccess != null && coreTags.isNotEmpty()) {
            probeViaCore(servers, coreAccess, coreTags, onResult)
        } else {
            probeCold(servers, timeoutMs, onResult)
        }
    }

    // ── Core path (VPN running) ────────────────────────────────────────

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
            val res = withTimeoutOrNull(8_000L) { core.urlTest(tag) }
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
        } catch (e: Exception) {
            onResult(ProbeResult(srv.id, 0, true, error = e.message ?: e.toString()))
        }
    }

    // ── Cold path — batch threads, guaranteed completion ────────────────

    private suspend fun probeCold(
        servers: List<Server>,
        timeoutMs: Long,
        onResult: suspend (ProbeResult) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val batchSize = min(20, servers.size)
        val perServerTimeout = timeoutMs + 1_500L  // thread.join limit per server
        val globalDeadline = System.currentTimeMillis() + (servers.size.toLong() / batchSize + 1) * (perServerTimeout + 500) + 10_000

        servers.chunked(batchSize).forEach { batch ->
            if (System.currentTimeMillis() > globalDeadline) return@forEach
            val results = ConcurrentLinkedQueue<ProbeResult>()
            val threads = batch.map { srv ->
                Thread({
                    results.add(probeServerSync(srv, perServerTimeout))
                }, "probe:${srv.id}:${srv.host}").also { it.isDaemon = true; it.start() }
            }
            // Join all threads — each gets per-server timeout, global deadline is hard cap
            threads.forEach { t ->
                val remaining = (globalDeadline - System.currentTimeMillis()).coerceIn(1000, perServerTimeout + 500)
                t.join(remaining)
                if (t.isAlive) {
                    t.interrupt()
                }
            }
            // Deliver all results from this batch
            for (r in results) {
                onResult(r)
            }
        }
    }

    /**
     * Runs entirely on a raw Thread. No coroutines, no suspend, no blocking the caller.
     * Returns a ProbeResult. Thread.join(timeout) in the caller guarantees this returns.
     */
    private fun probeServerSync(srv: Server, timeoutMs: Long): ProbeResult {
        val host = srv.host
        val port = srv.port.coerceIn(1, 65535)
        val proto = srv.normalizedProtocol.lowercase()

        // HY2/TUIC — try UDP first, fallback TCP
        if (proto == "hysteria2" || proto == "hy2" || proto == "tuic") {
            val nano = measureNanoTime {
                val ok = syncUdpProbe(host, port, timeoutMs)
                if (!ok) {
                    val tcpOk = syncTcpConnect(host, port, timeoutMs)
                    if (!tcpOk) throw java.io.IOException("UDP+TCP failed")
                }
            }
            val ms = (nano / 1_000_000).toInt().coerceAtLeast(1)
            return if (ms > timeoutMs) ProbeResult(srv.id, 0, false, "slow:${ms}ms")
            else ProbeResult(srv.id, ms, false)
        }

        // TCP + optional TLS
        val needsTls = isTlsServer(srv)
        return try {
            val nano = measureNanoTime {
                // TCP connect
                val sock = Socket()
                try {
                    sock.connect(InetSocketAddress(host, port), timeoutMs.toInt())
                } catch (e: Exception) {
                    try { sock.close() } catch (_: Exception) {}
                    throw java.io.IOException("TCP connect failed: ${e.message}")
                }

                if (needsTls) {
                    // TLS handshake — trust-all
                    val sni = (srv.sni?.takeIf { it.isNotBlank() }
                        ?: srv.hostHeader?.takeIf { it.isNotBlank() }
                        ?: host)
                    var tlsSock: SSLSocket? = null
                    try {
                        val trustAll = arrayOf<javax.net.ssl.TrustManager>(object : javax.net.ssl.X509TrustManager {
                            override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
                            override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
                            override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = arrayOf()
                        })
                        val ctx = SSLContext.getInstance("TLS")
                        ctx.init(null, trustAll, java.security.SecureRandom())
                        tlsSock = ctx.socketFactory.createSocket(sock, sni, port, true) as SSLSocket
                        tlsSock.soTimeout = timeoutMs.coerceAtLeast(2000).toInt()
                        try {
                            val params = tlsSock.sslParameters
                            params.serverNames = listOf(javax.net.ssl.SNIHostName(sni))
                            params.endpointIdentificationAlgorithm = null
                            tlsSock.sslParameters = params
                        } catch (_: Exception) {}
                        tlsSock.startHandshake()
                    } catch (e: Exception) {
                        // TLS failed — but TCP is up, keep TCP latency
                        LogCollector.w("LatencyProbe", "TLS failed ${srv.address}: ${e.message}, using TCP")
                    } finally {
                        try { tlsSock?.close() } catch (_: Exception) {}
                    }
                }
                try { sock.close() } catch (_: Exception) {}
            }
            val ms = (nano / 1_000_000).toInt().coerceAtLeast(1)
            if (ms > timeoutMs) ProbeResult(srv.id, 0, false, "slow:${ms}ms")
            else ProbeResult(srv.id, ms, false)
        } catch (e: Exception) {
            ProbeResult(srv.id, 0, false, error = e.message ?: "error")
        }
    }

    private fun syncTcpConnect(host: String, port: Int, timeoutMs: Long): Boolean {
        return try {
            val sock = Socket()
            try {
                sock.connect(InetSocketAddress(host, port), timeoutMs.toInt())
                val ok = sock.isConnected && !sock.isClosed
                try { sock.close() } catch (_: Exception) {}
                ok
            } catch (e: Exception) {
                try { sock.close() } catch (_: Exception) {}
                false
            }
        } catch (_: Exception) { false }
    }

    private fun syncUdpProbe(host: String, port: Int, timeoutMs: Long): Boolean {
        return try {
            val sock = DatagramSocket()
            try {
                sock.soTimeout = timeoutMs.toInt()
                sock.connect(InetAddress.getByName(host), port)
                try { sock.send(DatagramPacket(ByteArray(0), 0)) } catch (_: Exception) {}
                !sock.isClosed
            } catch (e: Exception) {
                false
            } finally {
                try { sock.close() } catch (_: Exception) {}
            }
        } catch (_: Exception) { false }
    }

    private fun isTlsServer(s: Server): Boolean {
        val sec = s.security?.lowercase() ?: ""
        if (sec == "tls" || sec == "reality") return true
        if (!s.publicKey.isNullOrBlank() || !s.sni.isNullOrBlank()) return true
        val proto = s.normalizedProtocol.lowercase()
        if (proto == "trojan" || proto == "hysteria2" || proto == "tuic") return true
        if (proto == "vless" && (!s.flow.isNullOrBlank() || !s.fingerprint.isNullOrBlank())) return true
        return false
    }

    private suspend inline fun <T> Semaphore.withPermit(crossinline block: suspend () -> T): T {
        acquire()
        try { return block() } finally { release() }
    }
}
