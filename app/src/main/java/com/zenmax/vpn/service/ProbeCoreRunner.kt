package com.zenmax.vpn.service

import android.content.Context
import com.zenmax.vpn.log.LogCollector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * ProbeCoreRunner — real protocol-level latency probing (Karing-style).
 *
 * Builds a temporary sing-box config WITHOUT TUN:
 *  - one outbound per server (tag = "p<serverId>")
 *  - a mixed (socks+http) inbound on 127.0.0.1:<port> so the core is complete
 *  - no route/dns/fakeip — nothing touches the system VPN
 *
 * The core is started via libbox CommandServer (same in-process engine the VPN
 * uses), and a CommandClient issues REAL urlTest() calls per outbound tag.
 * A urlTest performs a full protocol handshake (VLESS/VMess/Trojan/…) through
 * the proxy to gstatic generate_204 — servers with a dead protocol/invalid
 * UUID/DPI block NEVER return a delay, which is exactly what we want for
 * auto-connect correctness.
 *
 * Lifecycle: probe() { start core → urlTest each tag → collect delays → stop core }.
 * Re-entrant safe via mutex; can run while the VPN is OFF (VPN TUN must be OFF
 * because both would install routes — we probe from the plain network here).
 */
class ProbeCoreRunner(private val context: Context) {

    companion object {
        private const val TAG = "ProbeCoreRunner"
        /** Per-server urlTest timeout — the core needs headroom for full handshake. */
        private const val URLTEST_TIMEOUT_MS = 8_000L
        /** Max servers per probe run — config size / core memory are bounded. */
        private const val MAX_SERVERS_PER_RUN = 100
    }

    data class ProbeOutcome(
        val serverId: Long,
        val delayMs: Int,      // 0 = failed (protocol handshake failed / timeout)
        val error: String? = null,
    )

    private val mutex = Mutex()
    private var commandServer: io.nekohasekai.libbox.CommandServer? = null
    private var commandClient: io.nekohasekai.libbox.CommandClient? = null
    private val clientConnected = AtomicBoolean(false)
    private val outboundsSnapshot = AtomicReference<List<Pair<String, Int>>>(emptyList())

    /**
     * Probe [servers] (data-layer entities) via a real sing-box core.
     * Returns results in the same order as the input list.
     */
    suspend fun probe(servers: List<ProbeTarget>): List<ProbeOutcome> = withContext(Dispatchers.IO) {
        if (servers.isEmpty()) return@withContext emptyList()
        mutex.withLock {
            try {
                startCore(servers.take(MAX_SERVERS_PER_RUN))
                val targets = servers.take(MAX_SERVERS_PER_RUN)
                val results = mutableListOf<ProbeOutcome>()
                for (t in targets) {
                    results.add(urlTestOne(t))
                }
                results
            } finally {
                stopCore()
            }
        }
    }

    private fun startCore(targets: List<ProbeTarget>) {
        // Ensure libbox is initialized (Libbox.setup may or may not have run
        // depending on whether the VPN service has ever started this process).
        ensureLibboxSetup()

        val config = buildProbeConfig(targets)
        LogCollector.i(TAG, "Probe config: ${config.length} bytes, ${targets.size} outbounds")

        try {
            io.nekohasekai.libbox.Libbox.checkConfig(config)
        } catch (e: Exception) {
            LogCollector.e(TAG, "checkConfig FAILED: ${e.message}")
            throw IllegalStateException("Probe config invalid: ${e.message}", e)
        }

        val manager = SingBoxManager(context)
        val cs = manager.newProbeRunner()
        commandServer = cs
        try {
            cs.start()
            cs.startOrReloadService(config, io.nekohasekai.libbox.OverrideOptions())
        } catch (e: Exception) {
            LogCollector.e(TAG, "core start FAILED: ${e.message}", e)
            stopCore()
            throw IllegalStateException("Probe core start failed: ${e.message}", e)
        }

        // Attach CommandClient — the CommandClient requires a unix socket provided
        // by the CommandServer in-process; use same attach path as LibboxRunner.
        attachClient()
        // Wait for client connection — bounded
        val waitStart = System.currentTimeMillis()
        while (!clientConnected.get() && System.currentTimeMillis() - waitStart < 3000) {
            Thread.sleep(50)
        }
        if (!clientConnected.get()) {
            stopCore()
            throw IllegalStateException("Probe CommandClient did not connect in 3s")
        }
    }

    private fun ensureLibboxSetup() {
        // Libbox.setup is idempotent-ish but throws if called twice with different
        // paths — use the same paths as LibboxRunner so a single call per process.
        if (libboxSetupDone) return
        synchronized(this) {
            if (libboxSetupDone) return
            try {
                val basePath = context.filesDir.absolutePath
                val workingPath = context.getExternalFilesDir(null)?.absolutePath ?: basePath
                java.io.File(workingPath).mkdirs()
                val options = io.nekohasekai.libbox.SetupOptions().apply {
                    setBasePath(basePath)
                    setWorkingPath(workingPath)
                    setTempPath(context.cacheDir.absolutePath)
                    setFixAndroidStack(true)
                    setDebug(false)
                }
                io.nekohasekai.libbox.Libbox.setup(options)
                libboxSetupDone = true
                LogCollector.i(TAG, "libbox setup OK for probe core")
            } catch (e: Exception) {
                // Already set up by LibboxRunner (VPN ran earlier) — treat as done.
                val msg = e.message ?: ""
                if (msg.contains("already", ignoreCase = true)) {
                    libboxSetupDone = true
                    LogCollector.i(TAG, "libbox already set up (VPN path)")
                } else {
                    LogCollector.e(TAG, "libbox setup FAILED: ${e.message}", e)
                    throw e
                }
            }
        }
    }
    @Volatile
    private var libboxSetupDone = false

    private fun urlTestOne(t: ProbeTarget): ProbeOutcome {
        val tag = "p${t.serverId}"
        outboundsSnapshot.set(emptyList())
        return try {
            val client = commandClient ?: return ProbeOutcome(t.serverId, 0, "client null")
            client.urlTest(tag)
            // urlTest is async — core pushes updated outbound list via writeOutbounds.
            // Poll the snapshot until the tag shows up (with delay) or timeout.
            val deadline = System.currentTimeMillis() + URLTEST_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                val snap = outboundsSnapshot.get()
                val hit = snap.firstOrNull { it.first == tag }
                if (hit != null) {
                    val d = hit.second
                    return if (d > 0) ProbeOutcome(t.serverId, d)
                    else ProbeOutcome(t.serverId, 0, "delay=0")
                }
                Thread.sleep(100)
            }
            ProbeOutcome(t.serverId, 0, "urlTest timeout")
        } catch (e: Exception) {
            ProbeOutcome(t.serverId, 0, e.message ?: e.toString())
        }
    }

    private fun stopCore() {
        try { commandClient?.disconnect() } catch (_: Exception) {}
        commandClient = null
        clientConnected.set(false)
        try { commandServer?.closeService() } catch (_: Exception) {}
        try { commandServer?.close() } catch (_: Exception) {}
        commandServer = null
        LogCollector.i(TAG, "probe core stopped")
    }

    private fun attachClient() {
        try {
            val handler = object : io.nekohasekai.libbox.CommandClientHandler {
                override fun connected() {
                    clientConnected.set(true)
                    LogCollector.i(TAG, "probe CommandClient connected")
                }
                override fun disconnected(message: String) {
                    clientConnected.set(false)
                    LogCollector.w(TAG, "probe CommandClient disconnected: $message")
                }
                override fun writeOutbounds(iterator: io.nekohasekai.libbox.OutboundGroupItemIterator) {
                    val list = mutableListOf<Pair<String, Int>>()
                    while (iterator.hasNext()) {
                        try {
                            val item = iterator.next()
                            list.add(item.tag to item.urlTestDelay)
                        } catch (_: Exception) { break }
                    }
                    outboundsSnapshot.set(list)
                }
                override fun writeGroups(iterator: io.nekohasekai.libbox.OutboundGroupIterator) {}
                override fun writeStatus(status: io.nekohasekai.libbox.StatusMessage) {}
                override fun writeLogs(logs: io.nekohasekai.libbox.LogIterator) {}
                override fun clearLogs() {}
                override fun setDefaultLogLevel(level: Int) {}
                override fun initializeClashMode(m: io.nekohasekai.libbox.StringIterator, mode: String) {}
                override fun updateClashMode(mode: String) {}
                override fun writeConnectionEvents(events: io.nekohasekai.libbox.ConnectionEvents) {}
            }
            val opts = io.nekohasekai.libbox.CommandClientOptions()
            opts.addCommand(io.nekohasekai.libbox.Libbox.CommandOutbounds)
            val client = io.nekohasekai.libbox.CommandClient(handler, opts)
            client.connect()
            commandClient = client
        } catch (e: Exception) {
            LogCollector.e(TAG, "attachClient failed: ${e.message}")
        }
    }

    /**
     * Minimal sing-box config — one outbound per target + one local inbound.
     * No TUN, no DNS rules, no route rules — pure outbounds for urlTest.
     */
    private fun buildProbeConfig(targets: List<ProbeTarget>): String {
        val outbounds = JSONArray()
        for (t in targets) {
            outbounds.put(buildOutbound(t))
        }
        outbounds.put(JSONObject().apply { put("type", "direct"); put("tag", "direct") })
        outbounds.put(JSONObject().apply { put("type", "block"); put("tag", "block") })

        val config = JSONObject().apply {
            put("log", JSONObject().apply { put("level", "warn"); put("timestamp", true) })
            // Local-only inbound — the core requires at least one inbound to boot.
            put("inbounds", JSONArray().apply {
                put(JSONObject().apply {
                    put("type", "mixed")
                    put("tag", "probe-in")
                    put("listen", "127.0.0.1")
                    put("listen_port", 0) // 0 = random free port, we never use it
                })
            })
            put("outbounds", outbounds)
            // No route/dns needed — urlTest dials the outbound directly.
        }
        return config.toString(2)
    }

    /**
     * Reuses the exact same outbound shape as SingBoxManager.buildOutbound —
     * single source of truth for protocol serialization (VLESS/VMess/Trojan/
     * SS/HY2/TUIC/WireGuard + transport + TLS/Reality).
     */
    private fun buildOutbound(t: ProbeTarget): JSONObject {
        val sb = SingBoxManager(context)
        return sb.buildOutboundPublic(t.toVpnServer(), enableFragment = false)
    }

    /** Probe input — decoupled from the DB layer. */
    data class ProbeTarget(
        val serverId: Long,
        val name: String,
        val host: String,
        val port: Int,
        val protocol: String,   // vless | vmess | trojan | ss | hysteria2 | tuic | wireguard
        val uuid: String = "",
        val password: String = "",
        val method: String = "",
        val network: String = "tcp",
        val headerType: String = "",
        val hostHeader: String = "",
        val path: String = "",
        val tls: Boolean = false,
        val sni: String = "",
        val insecure: Boolean = false,
        val alpn: String = "",
        val fingerprint: String = "",
        val publicKey: String = "",
        val shortId: String = "",
        val flow: String = "",
        val alterId: Int = 0,
        val security: String = "auto",
        val obfs: String = "",
        val obfsPassword: String = "",
        val congestionControl: String = "",
        val udpRelayMode: String = "",
    ) {
        fun toVpnServer(): SingBoxManager.VpnServer {
            val proto = when (protocol.lowercase()) {
                "vless" -> SingBoxManager.Protocol.VLESS
                "vmess" -> SingBoxManager.Protocol.VMESS
                "trojan" -> SingBoxManager.Protocol.TROJAN
                "ss", "shadowsocks" -> SingBoxManager.Protocol.SHADOWSOCKS
                "hysteria2", "hy2" -> SingBoxManager.Protocol.HYSTERIA2
                "tuic" -> SingBoxManager.Protocol.TUIC
                "wireguard", "wg" -> SingBoxManager.Protocol.WIREGUARD
                else -> SingBoxManager.Protocol.VMESS
            }
            val isTls = tls ||
                publicKey.isNotEmpty() ||
                proto == SingBoxManager.Protocol.TROJAN ||
                proto == SingBoxManager.Protocol.HYSTERIA2 ||
                proto == SingBoxManager.Protocol.TUIC
            return SingBoxManager.VpnServer(
                name = name,
                address = host,
                port = port,
                protocol = proto,
                uuid = uuid,
                password = password,
                method = method,
                network = network,
                headerType = headerType,
                hostHeader = hostHeader,
                path = path,
                tls = isTls,
                sni = sni.ifEmpty { hostHeader },
                insecure = insecure,
                alpn = alpn,
                fingerprint = fingerprint,
                publicKey = publicKey,
                shortId = shortId,
                flow = flow,
                alterId = alterId,
                security = security,
                obfs = obfs,
                obfsPassword = obfsPassword,
                congestionControl = congestionControl,
                udpRelayMode = udpRelayMode,
            )
        }
    }
}
