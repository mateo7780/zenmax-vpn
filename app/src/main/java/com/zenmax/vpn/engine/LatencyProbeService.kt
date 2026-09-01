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
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import kotlin.math.min
import kotlin.system.measureNanoTime

/**
 * LatencyProbeService — ریشه گیر کردن تست (تموم نشدن) فیکس شد:
 * DNS + Socket.connect بلوکه هستند و withTimeout به تنهایی قطعشان نمی‌کند.
 * حالا هر connect/resolve در async جدا با withTimeoutOrNull و بستن سوکت در تایم‌اوت انجام می‌شود
 * تا هیچ سروری برای همیشه isTesting=1 نماند.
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

    private suspend fun probeCold(
        servers: List<Server>,
        timeoutMs: Long,
        onResult: suspend (ProbeResult) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val concurrency = min(20, servers.size)
        val sem = Semaphore(concurrency)
        val jobs = servers.map { srv ->
            async(Dispatchers.IO + CoroutineName("tcp:${srv.id}")) {
                sem.withPermit {
                    probeOneCold(srv, timeoutMs, onResult)
                }
            }
        }
        // کل sweep هم با تایم‌اوت کلی محافظت می‌شود تا هیچوقت برای همیشه گیر نکند
        try {
            withTimeoutOrNull(timeoutMs * 4 + 10_000L) {
                jobs.awaitAll()
            } ?: run {
                // اگر کلی تایم‌اوت خورد، باقی jobها را کنسل و هر سرور باقی‌مانده را 0 کن
                jobs.forEach { it.cancel() }
                val doneIds = mutableSetOf<Long>()
                // onResult برای باقی‌مانده‌ها قبلا صدا نشده — اینجا چیزی نمی‌کنیم چون هر probeOneCold خودش 0 برمی‌گرداند
                LogCollector.w("LatencyProbe", "probeCold global timeout — cancelled remaining")
            }
        } catch (_: Exception) {
            jobs.forEach { it.cancel() }
        }
    }

    private suspend fun probeOneCold(
        srv: Server,
        timeoutMs: Long,
        onResult: suspend (ProbeResult) -> Unit,
    ) {
        try {
            val result = doColdProbe(srv, timeoutMs)
            onResult(result)
        } catch (e: Exception) {
            onResult(ProbeResult(srv.id, 0, false, error = e.message ?: e.toString()))
        }
    }

    private suspend fun doColdProbe(srv: Server, timeoutMs: Long): ProbeResult = withContext(Dispatchers.IO) {
        val host = srv.host
        val port = srv.port.coerceIn(1, 65535)
        val proto = srv.normalizedProtocol.lowercase()
        if (proto == "hysteria2" || proto == "hy2" || proto == "tuic") {
            var ms: Int
            val nano = measureNanoTime {
                val ok = udpProbeWithTimeout(host, port, timeoutMs)
                if (!ok) {
                    val tcpOk = tcpConnectWithTimeout(host, port, timeoutMs)
                    if (!tcpOk) throw java.io.IOException("UDP+TCP failed")
                }
            }
            ms = (nano / 1_000_000).toInt().coerceAtLeast(1)
            if (ms > timeoutMs) return@withContext ProbeResult(srv.id, 0, false, "slow:${ms}ms")
            return@withContext ProbeResult(srv.id, ms, false)
        }
        val needsTls = isTlsServer(srv)
        var ms: Int
        val nano = measureNanoTime {
            if (needsTls) {
                // TCP connect با تایم‌اوت قطع‌شونده
                val tcpOk = tcpConnectWithTimeout(host, port, timeoutMs)
                if (!tcpOk) throw java.io.IOException("TCP connect timeout")
                // TLS handshake — trust-all، اگر فیل شد TCP را موفق حساب کن (false-negative قبلی)
                val sni = (srv.sni?.takeIf { it.isNotBlank() } ?: srv.hostHeader?.takeIf { it.isNotBlank() } ?: host)
                val handshakeOk = tlsHandshakeWithTimeout(host, port, sni, timeoutMs / 2 + 1500)
                if (!handshakeOk) {
                    LogCollector.w("LatencyProbe", "TLS handshake fallback for ${srv.address} sni=$sni")
                }
            } else {
                val ok = tcpConnectWithTimeout(host, port, timeoutMs)
                if (!ok) throw java.io.IOException("TCP connect timeout")
            }
        }
        ms = (nano / 1_000_000).toInt().coerceAtLeast(1)
        if (ms > timeoutMs) return@withContext ProbeResult(srv.id, 0, false, "slow:${ms}ms")
        ProbeResult(srv.id, ms, false)
    }

    // ── Interruptible helpers — با async + close روی تایم‌اوت ──────────────

    private suspend fun tcpConnectWithTimeout(host: String, port: Int, timeoutMs: Long): Boolean {
        val socket = Socket()
        // resolver + connect را در async جدا می‌بریم تا withTimeout واقعا قطع کند
        val deferred = CoroutineScope(Dispatchers.IO).async {
            try {
                // از createUnresolved استفاده نمی‌کنیم چون getByName جدا تایم‌اوت دارد
                socket.connect(InetSocketAddress(host, port), timeoutMs.toInt())
                true
            } catch (_: Exception) { false }
        }
        val result = withTimeoutOrNull(timeoutMs + 500) {
            deferred.await()
        }
        if (result == null) {
            try { socket.close() } catch (_: Exception) {}
            deferred.cancel()
            return false
        }
        try { socket.close() } catch (_: Exception) {}
        return result
    }

    private suspend fun udpProbeWithTimeout(host: String, port: Int, timeoutMs: Long): Boolean {
        val deferred = CoroutineScope(Dispatchers.IO).async {
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket()
                sock.soTimeout = timeoutMs.toInt()
                sock.connect(InetAddress.getByName(host), port)
                try { sock.send(DatagramPacket(ByteArray(0), 0, InetSocketAddress(host, port))) } catch (_: Exception) {}
                true
            } catch (_: Exception) { false } finally { try { sock?.close() } catch (_: Exception) {} }
        }
        val result = withTimeoutOrNull(timeoutMs + 500) { deferred.await() }
        if (result == null) { deferred.cancel(); return false }
        return result
    }

    private suspend fun tlsHandshakeWithTimeout(host: String, port: Int, sni: String, timeoutMs: Long): Boolean {
        val deferred = CoroutineScope(Dispatchers.IO).async {
            var tcpSocket: Socket? = null
            var sslSocket: SSLSocket? = null
            try {
                tcpSocket = Socket()
                tcpSocket.soTimeout = timeoutMs.toInt()
                tcpSocket.connect(InetSocketAddress(host, port), timeoutMs.toInt())
                val trustAll = arrayOf<javax.net.ssl.TrustManager>(object : javax.net.ssl.X509TrustManager {
                    override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
                    override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
                    override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = arrayOf()
                })
                val sslCtx = SSLContext.getInstance("TLS")
                sslCtx.init(null, trustAll, java.security.SecureRandom())
                val factory = sslCtx.socketFactory
                sslSocket = factory.createSocket(tcpSocket, sni, port, true) as SSLSocket
                sslSocket.soTimeout = timeoutMs.toInt().coerceAtLeast(2000)
                try {
                    val params = sslSocket.sslParameters
                    params.serverNames = listOf(javax.net.ssl.SNIHostName(sni))
                    params.endpointIdentificationAlgorithm = null
                    sslSocket.sslParameters = params
                } catch (_: Exception) {}
                sslSocket.startHandshake()
                true
            } catch (_: Exception) { false } finally {
                try { sslSocket?.close() } catch (_: Exception) {}
                try { tcpSocket?.close() } catch (_: Exception) {}
            }
        }
        val result = withTimeoutOrNull(timeoutMs + 500) { deferred.await() }
        if (result == null) { deferred.cancel(); return false }
        return result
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
