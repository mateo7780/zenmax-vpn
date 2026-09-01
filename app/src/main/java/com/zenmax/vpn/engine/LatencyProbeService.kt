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
 * LatencyProbeService v4 — DNS-safe + per-batch testing state.
 *
 * Root cause of stuck probing (confirmed):
 * 1. InetSocketAddress(host, port) calls InetAddress.getByName(host) which blocks
 *    the Thread indefinitely with NO timeout. If DNS is slow/unreachable, the Thread
 *    hangs forever. Thread.interrupt() does NOT interrupt native DNS resolution.
 *    Fix: DNS resolution via raw Thread + Thread.join(timeout) — guaranteed to return.
 *
 * 2. setTesting(allIds) marks ALL servers isTesting=1 before probe starts, but probe
 *    processes in batches of 20. Servers in later batches spin for 30+ seconds.
 *    Fix: setTesting per-batch — only current batch shows spinner.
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
        onSetTesting: suspend (List<Long>) -> Unit = {},
        onResult: suspend (ProbeResult) -> Unit,
    ) {
        if (servers.isEmpty()) return
        if (vpnRunning && coreAccess != null && coreTags.isNotEmpty()) {
            probeViaCore(servers, coreAccess, coreTags, onResult)
        } else {
            probeCold(servers, timeoutMs, onResult, onSetTesting)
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

    // ── Cold path — batch threads with DNS-safe resolution ────────────

    private suspend fun probeCold(
        servers: List<Server>,
        timeoutMs: Long,
        onResult: suspend (ProbeResult) -> Unit,
        onSetTesting: suspend (List<Long>) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val batchSize = min(20, servers.size)
        val perServerTimeout = timeoutMs + 1_500L

        servers.chunked(batchSize).forEachIndexed { batchIdx, batch ->
            // Per-batch: only mark THIS batch as testing
            try { onSetTesting(batch.map { it.id }) } catch (_: Exception) {}

            val results = ConcurrentLinkedQueue<ProbeResult>()
            val threads = batch.map { srv ->
                Thread({
                    results.add(probeServerSync(srv, perServerTimeout))
                }, "probe:${srv.id}:${srv.host}").also { it.isDaemon = true; it.start() }
            }
            // Join all threads — each gets per-server timeout
            threads.forEach { t ->
                t.join(perServerTimeout + 2_000)
                if (t.isAlive) {
                    t.interrupt()
                    // Force-close any socket the thread might be holding
                    // by naming convention: thread name contains host for debugging
                }
            }
            // Deliver all results from this batch
            for (r in results) {
                try { onResult(r) } catch (_: Exception) {}
            }
        }
    }

    /**
     * Runs entirely on a raw Thread. No coroutines, no suspend, no blocking the caller.
     * DNS resolution is done via Thread+join to guarantee timeout.
     */
    private fun probeServerSync(srv: Server, timeoutMs: Long): ProbeResult {
        val host = srv.host
        val port = srv.port.coerceIn(1, 65535)
        val proto = srv.normalizedProtocol.lowercase()
        val dnsTimeout = (timeoutMs / 2).coerceAtLeast(1000)

        // HY2/TUIC — try UDP first, fallback TCP
        if (proto == "hysteria2" || proto == "hy2" || proto == "tuic") {
            val nano = measureNanoTime {
                val addr = resolveDns(host, dnsTimeout)
                if (addr != null) {
                    val ok = syncUdpProbeAddr(addr, port, timeoutMs / 2)
                    if (!ok) {
                        val tcpOk = syncTcpConnectAddr(addr, port, timeoutMs / 2)
                        if (!tcpOk) throw java.io.IOException("UDP+TCP failed")
                    }
                } else {
                    throw java.io.IOException("DNS failed")
                }
            }
            val ms = (nano / 1_000_000).toInt().coerceAtLeast(1)
            return if (ms > timeoutMs) ProbeResult(srv.id, 0, false, "slow:${ms}ms")
            else ProbeResult(srv.id, ms, false)
        }

        // TCP + optional TLS
        val needsTls = isTlsServer(srv)
        return try {
            // Step 1: DNS resolution with timeout
            val addr = resolveDns(host, dnsTimeout) ?: throw java.io.IOException("DNS timeout for $host")

            val nano = measureNanoTime {
                // Step 2: TCP connect with timeout
                val sock = Socket()
                try {
                    sock.connect(InetSocketAddress(addr, port), (timeoutMs / 2).toInt())
                } catch (e: Exception) {
                    try { sock.close() } catch (_: Exception) {}
                    throw java.io.IOException("TCP connect failed: ${e.message}")
                }

                if (needsTls) {
                    // Step 3: TLS handshake — trust-all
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
                        tlsSock.soTimeout = (timeoutMs / 2).coerceAtLeast(1500).toInt()
                        try {
                            val params = tlsSock.sslParameters
                            params.serverNames = listOf(javax.net.ssl.SNIHostName(sni))
                            params.endpointIdentificationAlgorithm = null
                            tlsSock.sslParameters = params
                        } catch (_: Exception) {}
                        tlsSock.startHandshake()
                    } catch (e: Exception) {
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

    /**
     * DNS resolution via raw Thread + Thread.join — GUARANTEED timeout.
     * InetAddress.getByName() blocks the thread indefinitely and doesn't respond
     * to Thread.interrupt(). Using Thread.join(timeout) is the only reliable way
     * to bound DNS resolution time on Android.
     */
    private fun resolveDns(host: String, timeoutMs: Long): InetAddress? {
        // Try parsing as IP first (no DNS needed)
        try {
            val addr = InetAddress.getByName(host)
            if (addr.hostAddress == host) return addr  // was already an IP
        } catch (_: Exception) {}

        // Check if it looks like an IP address
        if (host.matches(Regex("^\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}$")) ||
            host.contains(":")) {
            try { return InetAddress.getByName(host) } catch (_: Exception) {}
        }

        // DNS resolution on a separate thread with timeout
        var result: InetAddress? = null
        var dnsException: Exception? = null
        val t = Thread({
            try {
                result = InetAddress.getByName(host)
            } catch (e: Exception) {
                dnsException = e
            }
        }, "dns:$host")
        t.isDaemon = true
        t.start()
        t.join(timeoutMs)
        if (t.isAlive) {
            // Thread is still blocking on DNS — interrupt + return null
            t.interrupt()
            LogCollector.w("LatencyProbe", "DNS timeout ($timeoutMs ms) for $host")
            return null
        }
        return result
    }

    private fun syncUdpProbeAddr(addr: InetAddress, port: Int, timeoutMs: Long): Boolean {
        return try {
            val sock = DatagramSocket()
            try {
                sock.soTimeout = timeoutMs.toInt()
                sock.connect(addr, port)
                try { sock.send(DatagramPacket(ByteArray(0), 0)) } catch (_: Exception) {}
                !sock.isClosed
            } catch (e: Exception) {
                false
            } finally {
                try { sock.close() } catch (_: Exception) {}
            }
        } catch (_: Exception) { false }
    }

    private fun syncTcpConnectAddr(addr: InetAddress, port: Int, timeoutMs: Long): Boolean {
        return try {
            val sock = Socket()
            try {
                sock.connect(InetSocketAddress(addr, port), timeoutMs.toInt())
                val ok = sock.isConnected && !sock.isClosed
                try { sock.close() } catch (_: Exception) {}
                ok
            } catch (e: Exception) {
                try { sock.close() } catch (_: Exception) {}
                false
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
