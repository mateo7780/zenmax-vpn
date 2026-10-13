package com.zenmax.vpn.service

import android.content.Context
import com.zenmax.vpn.log.LogCollector
import com.zenmax.vpn.ui.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
 * Lifecycle: pooled persistent cores (companion use()) — attach reuses the
 * warm core when the config matches, reloads in place when it differs, and
 * full-starts otherwise. No temp core per call. Can run while the VPN is OFF
 * (VPN TUN must be OFF because both would install routes — we probe from the
 * plain network here).
 */
class ProbeCoreRunner(private val context: Context) {

    companion object {
        private const val TAG = "ProbeCoreRunner"
        private const val URLTEST_TIMEOUT_MS = 5_000L
        private const val MAX_SERVERS_PER_RUN = 30
        private const val PARALLEL_URLTEST = 8
        @Volatile private var libboxSetupDone = false
        private val libboxSetupLock = Any()
        // Port allocator: parallel cores must never share a SOCKS port.
        // findFreePort has a TOCTOU race (socket closed before the core
        // binds); reserve until released so concurrent runners can't collide.
        private val reservedPorts = mutableSetOf<Int>()
        @Synchronized
        fun allocatePort(): Int {
            repeat(20) {
                val p = try { java.net.ServerSocket(0).use { it.localPort } } catch (_: Exception) { 20808 }
                if (p !in reservedPorts) {
                    reservedPorts.add(p)
                    return p
                }
            }
            var fallback = 22000 + (Math.random() * 1000).toInt()
            while (fallback in reservedPorts) fallback++
            reservedPorts.add(fallback)
            return fallback
        }
        @Synchronized
        fun releasePort(p: Int) {
            reservedPorts.remove(p)
        }

        // ---- Persistent core pool (Clash-model: one warm core serves all tests)
        //
        // Temp cores are gone: every probe/verify/proof/deep runs on a pooled
        // core via use(). A slot is reused as-is when the config matches, else
        // reloaded in place (startOrReloadService — cheaper than a restart).
        // Pool size 2 for 1GB/500MB devices (was 3).
        private const val POOL_SIZE = 2
        private const val IDLE_MS = 10 * 60 * 1000L
        private data class Slot(
            val runner: ProbeCoreRunner,
            val mutex: Mutex = Mutex(),
            var config: String? = null,
            var lastUseMs: Long = 0L,
        )
        private val poolLock = Any()
        private val slots = mutableListOf<Slot>()
        // Cold starts bind the command socket — two concurrent fullStarts
        // collide (bind: address already in use). Serialize ONLY the cold
        // path; reloads and settled cores stay parallel.
        private val fullStartMutex = Mutex()

        suspend fun <T> use(ctx: Context, config: String, block: suspend (ProbeCoreRunner) -> T): T {
            // OOM guard (#3): when VPN tunnel is up, cap to 1 probe core — 3+VPN = 4 engines = LMK kill on 3GB RAM
            val vpnUp = try { ZenVpnService.isRunning(ctx) } catch (_: Exception) { false }
            val slot = synchronized(poolLock) {
                val now = System.currentTimeMillis()
                val found = if (vpnUp && slots.isNotEmpty()) {
                    // Reuse the single live slot deterministically — no new cores while VPN holds RAM
                    slots.firstOrNull { it.config == config && now - it.lastUseMs < IDLE_MS && it.runner.isAlive() } ?: slots.minByOrNull { it.lastUseMs }!!
                } else slots.firstOrNull { it.config == config && now - it.lastUseMs < IDLE_MS && it.runner.isAlive() }
                    ?: run {
                        if (slots.size < POOL_SIZE) {
                            Slot(ProbeCoreRunner(ctx.applicationContext)).also { slots.add(it) }
                        } else {
                            slots.minByOrNull { it.lastUseMs }!!
                        }
                    }
                // Claim NOW, not at completion — otherwise concurrent pickers
                // all pile onto the same LRU slot and serialize behind one
                // mutex (11s for 3 tries instead of ~4s parallel).
                found.lastUseMs = now
                found
            }
            return slot.mutex.withLock {
                if (System.currentTimeMillis() - slot.lastUseMs > IDLE_MS) {
                    slot.runner.emergencyStop()
                    slot.config = null
                }
                slot.runner.attach(config)
                slot.config = config
                slot.lastUseMs = System.currentTimeMillis()
                try {
                    block(slot.runner)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    slot.runner.emergencyStop()
                    slot.config = null
                    throw e
                }
            }
        }

        fun closeAll() {
            synchronized(poolLock) {
                for (s in slots) {
                    try { s.runner.emergencyStop() } catch (_: Exception) {}
                    s.config = null
                }
            }
            // The verify lane has its own runner — stop it too.
            synchronized(verifyPoolLock) {
                try { verifySlot?.runner?.emergencyStop() } catch (_: Exception) {}
                verifySlot = null
            }
            LogCollector.i(TAG, "probe pool closed")
            try { cleanupOldProbeCaches() } catch (_: Exception) {}
        }
        // ---- Dedicated verify lane (root fix): single-server verify/proof
        // (early-connect, gate, watchdog, single tests) run on their OWN
        // runner, never on the bulk slots. Bulk chunks hold their slots
        // across streaming callbacks, so a verify sharing those slots could
        // wait forever behind the very chunk that triggered it — that was
        // the wedge. One extra transient core is the accepted price; it is
        // brief (seconds) and serialized here, so max 1 verify core ever.
        private val verifyPoolLock = Any()
        private var verifySlot: Slot? = null

        suspend fun <T> useVerify(ctx: Context, config: String, block: suspend (ProbeCoreRunner) -> T): T {
            val slot = synchronized(verifyPoolLock) {
                val s = verifySlot ?: Slot(ProbeCoreRunner(ctx.applicationContext)).also { verifySlot = it }
                s.lastUseMs = System.currentTimeMillis()
                s
            }
            return slot.mutex.withLock {
                if (System.currentTimeMillis() - slot.lastUseMs > IDLE_MS) {
                    slot.runner.emergencyStop()
                    slot.config = null
                }
                slot.runner.attach(config)
                slot.config = config
                slot.lastUseMs = System.currentTimeMillis()
                try {
                    block(slot.runner)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    slot.runner.emergencyStop()
                    slot.config = null
                    throw e
                }
            }
        }
        private fun cleanupOldProbeCaches() {
            try {
                val dir = java.io.File("/data/data/com.zenmax.vpn/cache")
                // fallback: use app context cache via last slot if possible; else scan via file list
                val files = dir.listFiles()?.filter { it.name.startsWith("probe-cache-") || it.name.startsWith("probe-nocache-") } ?: return
                val cutoff = System.currentTimeMillis() - 60*60*1000L
                for (f in files) if (f.lastModified() < cutoff) try { f.delete() } catch (_: Exception) {}
            } catch (_: Exception) {}
        }
    }

    data class ProbeOutcome(
        val serverId: Long,
        val delayMs: Int,      // 0 = failed (protocol handshake failed / timeout)
        val error: String? = null,
    )

    @Volatile private var commandServer: io.nekohasekai.libbox.CommandServer? = null
    @Volatile private var commandClient: io.nekohasekai.libbox.CommandClient? = null
    private val clientConnected = AtomicBoolean(false)
    // Fail-fast flag (#6): attach failure (e.g. pool closed, sock gone)
    // must NOT burn the 3s waitClient stall — throw immediately instead.
    private val clientAttachFailed = AtomicBoolean(false)
    // Concurrent map tag -> delay, updated by writeOutbounds on the Go thread
    private val delayMap = java.util.concurrent.ConcurrentHashMap<String, Int>()
    // Kept for debugging: last raw snapshot
    private val outboundsSnapshot = AtomicReference<List<Pair<String, Int>>>(emptyList())

    /**
     * Probe [servers] via real sing-box core(s).
     * All servers are covered by chunking into MAX_SERVERS_PER_RUN per core run.
     * Inside each chunk urlTests run with PARALLEL_URLTEST concurrency.
     * Returns results in the same order as input.
     */
    suspend fun probe(
        servers: List<ProbeTarget>,
        timeoutMs: Long = URLTEST_TIMEOUT_MS,
        adaptiveExit: Boolean = true,
        // Streaming: fired ONCE per server the moment its delay first appears
        // in the poll loop (alive only — dead is only known at chunk end).
        // Lets the UI/DB update live instead of one jump at chunk end.
        onFirstSeen: (suspend (serverId: Long, delayMs: Int) -> Unit)? = null,
    ): List<ProbeOutcome> = withContext(Dispatchers.IO) {
        if (servers.isEmpty()) return@withContext emptyList()
        val allResults = mutableListOf<ProbeOutcome>()
        for (chunk in servers.chunked(MAX_SERVERS_PER_RUN)) {
            val config = buildProbeConfig(chunk)
            LogCollector.i(TAG, "Probe config: ${config.length} bytes, ${chunk.size} outbounds")
            // Pooled core: reuse/reload in place, no temp core per chunk.
            val chunkResults = use(context, config) { r ->
                r.pollChunk(chunk, timeoutMs, adaptiveExit, onFirstSeen)
            }
            allResults.addAll(chunkResults)
        }
        allResults
    }

    /**
     * urlTest + poll on the pool-attached core (config already loaded by
     * attach, delayMap cleared on (re)load). No lifecycle here.
     */
    private suspend fun pollChunk(
        chunk: List<ProbeTarget>,
        timeoutMs: Long,
        adaptiveExit: Boolean,
        onFirstSeen: (suspend (serverId: Long, delayMs: Int) -> Unit)? = null,
    ): List<ProbeOutcome> = withContext(Dispatchers.IO) {
            // Fresh results only: a reused warm core still holds the PREVIOUS
            // run's delays — without this clear, dead servers read as alive
            // from stale entries before the new urlTest reports.
            delayMap.clear()
            outboundsSnapshot.set(emptyList())
            // Single group urlTest — the urltest group will test all members in parallel
            // and push per-outbound delays via writeOutbounds. Poll until all tags appear or timeout.
            val client = commandClient
            if (client == null) {
                return@withContext chunk.map { ProbeOutcome(it.serverId, 0, "client null") }
            }
            try {
                client.urlTest("probe-group")
                LogCollector.i(TAG, "urlTest probe-group triggered for ${chunk.size} servers")
            } catch (e: Exception) {
                LogCollector.e(TAG, "urlTest probe-group failed: ${e.message}")
            }
            val startMs = System.currentTimeMillis()
            val deadline = startMs + timeoutMs + 2000L
            var lastLog = 0L
            var lastAlive = -1
            var lastChangeMs = startMs
            val streamed = mutableSetOf<Long>()
            while (System.currentTimeMillis() < deadline) {
                ensureActive()
                val alive = chunk.count { (delayMap["p${it.serverId}"] ?: 0) > 0 }
                // Stream newly-appeared alive results NOW (callback failures
                // must never break the poll — the chunk-end write is the
                // backstop, so swallow and continue).
                if (onFirstSeen != null) {
                    for (t in chunk) {
                        if (t.serverId in streamed) continue
                        val d = delayMap["p${t.serverId}"] ?: 0
                        if (d > 0) {
                            streamed.add(t.serverId)
                            try { onFirstSeen(t.serverId, d) } catch (_: Exception) {}
                        }
                    }
                }
                val now = System.currentTimeMillis()
                if (alive != lastAlive) { lastAlive = alive; lastChangeMs = now }
                if (now - lastLog > 1500) {
                    LogCollector.d(TAG, "poll: $alive/${chunk.size} alive so far")
                    lastLog = now
                }
                if (alive == chunk.size && alive > 0) break
                // Adaptive exit: after 4s, if no new alive for 1.2s, dead ones won't come.
                // Skipped for the patient second pass (adaptiveExit=false) which waits
                // the full deadline so slow weak-signal servers get their ping.
                if (adaptiveExit && now - startMs > 4000 && now - lastChangeMs > 1200) break
                delay(250)
            }
            // Build results from delayMap / snapshot
            chunk.map { t ->
                val tag = "p${t.serverId}"
                val d = delayMap[tag] ?: outboundsSnapshot.get().firstOrNull { it.first == tag }?.second
                when {
                    d == null -> ProbeOutcome(t.serverId, 0, "no result (timeout)")
                    d > 0 -> ProbeOutcome(t.serverId, d)
                    else -> ProbeOutcome(t.serverId, 0, "delay=0")
                }
            }
    }

    /** True while this runner's core is up and its client connected. */
    fun isAlive(): Boolean = commandServer != null && clientConnected.get()

    /** Stop unconditionally and forget the config (failure / cancel / idle). */
    fun emergencyStop() {
        try { stopCore() } catch (_: Exception) {}
        activeConfig = null

    }


    @Volatile private var activeConfig: String? = null

    /**
     * Attach this runner to [config]: reuse when identical and alive, reload
     * in place when alive with a different config, full start otherwise.
     * checkConfig runs BEFORE touching a live core, so a bad config never
     * kills a working one. Throws on failure (pool detaches the slot).
     */
    suspend fun attach(config: String) {
        // Item E: probe cores have no VPN network monitor — without this,
        // `local` DNS SERVFAILs while the VPN is down and poisons urlTests
        // toward dead. Seed from the current active network when unset.
        if (ZenLocalResolver.defaultNetwork == null) {
            try {
                val cm = context.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
                    as android.net.ConnectivityManager
                ZenLocalResolver.defaultNetwork = cm.activeNetwork
                LogCollector.d(TAG, "defaultNetwork seeded for probe: ${ZenLocalResolver.defaultNetwork}")
            } catch (e: Exception) {
                LogCollector.w(TAG, "probe defaultNetwork seed failed: ${e.message}")
            }
        }
        if (config == activeConfig && isAlive()) return
        // Drop stale per-config state before (re)load.
        delayMap.clear()
        outboundsSnapshot.set(emptyList())
        if (isAlive()) {
            try {
                ensureLibboxSetup()
                try {
                    io.nekohasekai.libbox.Libbox.checkConfig(config)
                } catch (e: Exception) {
                    throw IllegalStateException("Probe config invalid: ${e.message}", e)
                }
                commandServer!!.startOrReloadService(config, io.nekohasekai.libbox.OverrideOptions())
                if (!clientConnected.get()) {
                    attachClient()
                    waitClient()
                }
                activeConfig = config
                LogCollector.i(TAG, "probe core reloaded in place (${config.length} bytes)")
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogCollector.w(TAG, "probe reload failed (${e.message}) — full restart")
                emergencyStop()
            }
        }
        // Cold start under the global mutex (bind collision); reload path above stays parallel.
        // Retry-once on cache-file timeout: a sibling core's init can hold the
        // shared file for seconds; by the retry it is almost always free.
        fullStartMutex.withLock {
            try {
                fullStart(config)
            } catch (e: Exception) {
                if (e.message?.contains("cache-file", ignoreCase = true) == true) {
                    LogCollector.w(TAG, "cache-file timeout — retry once after 500ms")
                    delay(500)
                    fullStart(config)
                } else throw e
            }
        }
        activeConfig = config
    }

    private fun waitClient() {
        val waitStart = System.currentTimeMillis()
        while (!clientConnected.get() && !clientAttachFailed.get() && System.currentTimeMillis() - waitStart < 3000) {
            Thread.sleep(50)
        }
        if (!clientConnected.get()) {
            stopCore()
            throw IllegalStateException("Probe CommandClient did not connect in 3s")
        }
    }

    private fun fullStart(config: String) {
        // Ensure libbox is initialized (Libbox.setup may or may not have run
        // depending on whether the VPN service has ever started this process).
        ensureLibboxSetup()

        LogCollector.i(TAG, "Probe core full start (${config.length} bytes)")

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
        waitClient()
    }

    private fun ensureLibboxSetup() {
        if (libboxSetupDone) return
        synchronized(libboxSetupLock) {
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
        clientAttachFailed.set(false)
        try {
            val handler = object : io.nekohasekai.libbox.CommandClientHandler {
                override fun connected() {
                    clientConnected.set(true)
                    clientAttachFailed.set(false)
                    LogCollector.i(TAG, "probe CommandClient connected")
                }
                override fun disconnected(message: String) {
                    clientConnected.set(false)
                    LogCollector.w(TAG, "probe CommandClient disconnected: $message")
                }
                override fun writeOutbounds(iterator: io.nekohasekai.libbox.OutboundGroupItemIterator) {
                    val list = mutableListOf<Pair<String, Int>>()
                    val changed = mutableListOf<Pair<String, Int>>()
                    while (iterator.hasNext()) {
                        try {
                            val item = iterator.next()
                            list.add(item.tag to item.urlTestDelay)
                            // Keep ConcurrentHashMap hot — O(1) lookup per urlTest.
                            // Spam guard: log only new/changed delays.
                            if (delayMap.put(item.tag, item.urlTestDelay) != item.urlTestDelay) {
                                changed.add(item.tag to item.urlTestDelay)
                            }
                        } catch (_: Exception) { break }
                    }
                    if (changed.isNotEmpty()) {
                        val summary = changed.take(8).joinToString { "${it.first}->${it.second}ms" }
                        LogCollector.d(TAG, "writeOutbounds: ${changed.size} changed ($summary${if (changed.size > 8) ", …" else ""})")
                    }
                    outboundsSnapshot.set(list)
                }
                override fun writeGroups(iterator: io.nekohasekai.libbox.OutboundGroupIterator) {
                    // Some libbox builds push urltest results via groups stream
                    while (iterator.hasNext()) {
                        try {
                            val g = iterator.next()
                            // g.tag is the group tag (probe-group), not individual members
                            // Individual member delays still come via writeOutbounds, but log for debugging
                            LogCollector.d(TAG, "writeGroups: ${g.tag}")
                        } catch (_: Exception) { break }
                    }
                }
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
            clientAttachFailed.set(true)
            LogCollector.e(TAG, "attachClient failed: ${e.message}")
        }
    }

    private fun findFreePort(): Int {
        return try { java.net.ServerSocket(0).use { it.localPort } } catch (_: Exception) { 20808 }
    }

    private fun buildProbeConfig(targets: List<ProbeTarget>, inboundPort: Int = 0): String {
        return buildProbeConfigInternal(targets, inboundPort)
    }
    private fun buildProbeConfigInternal(targets: List<ProbeTarget>, inboundPort: Int): String {
        val outbounds = JSONArray()
        val probeTags = mutableListOf<String>()
        // Item D: same skip-bad discipline as the VPN pool path — one bad
        // node (bad key, bad uuid, unknown fp) must never fail checkConfig
        // for its whole chunk. Tags only added on success.
        for (t in targets) {
            try {
                outbounds.put(buildOutbound(t))
                probeTags.add("p${t.serverId}")
            } catch (e: Exception) {
                LogCollector.w(TAG, "Probe skips bad node ${t.serverId} (${t.name}): ${e.message}")
            }
        }
        // All-invalid chunk: fail loudly here (per-chunk catch isolates the
        // run) instead of a cryptic empty-group checkConfig failure.
        if (probeTags.isEmpty()) {
            throw IllegalStateException("Probe chunk: all ${targets.size} nodes invalid, skipped")
        }
        // urltest group that wraps all probe outbounds — this is what urlTest() actually tests.
        // Without it, calling urlTest on a single vmess/vless outbound has no URL to fetch
        // and never produces a delay (hence 0 alive).
        outbounds.put(JSONObject().apply {
            put("type", "urltest")
            put("tag", "probe-group")
            put("outbounds", JSONArray(probeTags))
            put("url", "https://www.gstatic.com/generate_204")
            put("interval", "10m")
            put("tolerance", 50)
        })
        outbounds.put(JSONObject().apply { put("type", "direct"); put("tag", "direct") })
        outbounds.put(JSONObject().apply { put("type", "block"); put("tag", "block") })

        val config = JSONObject().apply {
            put("log", JSONObject().apply { put("level", "warn"); put("timestamp", true) })
            // FIX cache-file timeout (#1b): enabled=false does NOT stop sing-box
            // from touching a cache file — pooled cores still serialize on one
            // shared file (~9.6s) and time out. The VPN core never fails because
            // it uses a UNIQUE file per start: mirror that (unique file each).
            // clash_api is not needed for probe (unix-socket CommandClient).
            put("experimental", JSONObject().apply {
                put("cache_file", JSONObject().apply {
                    put("enabled", false)
                    put("path", java.io.File(context.cacheDir, "probe-nocache-${System.nanoTime()}.db").absolutePath)
                    put("store_fakeip", false)
                })
            })
            // DNS for urlTest: system/local resolver is enough — probe has no TUN.
            put("dns", JSONObject().apply {
                put("servers", JSONArray().apply {
                    put(JSONObject().apply { put("type", "local"); put("tag", "local") })
                })
                put("strategy", "ipv4_only")
            })
            // Local-only inbound — the core requires at least one inbound to boot.
            put("inbounds", JSONArray().apply {
                put(JSONObject().apply {
                    put("type", "mixed")
                    put("tag", "probe-in")
                    put("listen", "127.0.0.1")
                    put("listen_port", inboundPort) // 0 = random, or fixed for SOCKS real fetch
                })
            })
            put("outbounds", outbounds)
            put("route", JSONObject().apply {
                put("default_domain_resolver", JSONObject().apply { put("server", "local") })
            })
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
        val flags = AppSettings.getConnectionFlags(context)
        val json = sb.buildOutboundPublic(t.toVpnServer(), enableFragment = flags.enableFragment, enableDpiBypass = flags.enableDpiBypass)
        // Override the hardcoded "proxy" tag with a unique per-server tag.
        // Without this, N servers produce N outbounds all tagged "proxy" →
        // sing-box rejects the config with "duplicate outbound/endpoint tag".
        json.put("tag", "p${t.serverId}")
        return json
    }
    /** Probe input — decoupled from the DB layer. */
    /** Verify outcome: liveness + proof bytes + error + latency sample (ms) for cards. */
    data class VerifyOutcome(
        val ok: Boolean,
        val bytes: Long,
        val error: String?,
        val delayMs: Int,
    )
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
        val rawUri: String = "",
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
                rawUri = rawUri,
            )
        }
    }

    /** Deep 10s test — keeps tunnel open and samples every 1s to catch DPI's delayed RST/throttle. */
    data class DeepInspection(
        val serverId: Long,
        val serverName: String,
        val host: String,
        val port: Int,
        val protocol: String,
        val verdict: String,
        val outboundJsonPretty: String,
        val samples: List<Sample>,
        val timeline: List<String>,
    ) {
        data class Sample(val second: Int, val url: String, val delayMs: Int, val error: String?)
    }

    /** 3 URLs from 3 different networks — catches half-dead servers that only pass the probe URL (tgfree case). */
    private val DEEP_URLS = listOf(
        Triple("gstatic", "https://www.gstatic.com/generate_204", 204),
        Triple("example", "https://example.com", 200),
        Triple("cloudflare", "https://www.cloudflare.com/cdn-cgi/trace", 200),
    )

    suspend fun deepInspect(target: ProbeTarget, durationSec: Int = 10): DeepInspection = withContext(Dispatchers.IO) {
        val flags = AppSettings.getConnectionFlags(context)
        val sb = SingBoxManager(context)
        val vpnServer = target.toVpnServer()
        val outboundJson = sb.buildOutboundPublic(vpnServer, enableFragment = flags.enableFragment, enableDpiBypass = flags.enableDpiBypass)
        val pretty = try { outboundJson.toString(2) } catch (_: Exception) { outboundJson.toString() }
        val timeline = mutableListOf<String>()
        fun log(msg: String) { timeline.add("[${System.currentTimeMillis() % 100000}] $msg"); LogCollector.i(TAG, "[deep] $msg") }
        log("deepInspect SOCKS ${target.protocol}/${target.host}:${target.port} sni=${target.sni.ifEmpty{target.hostHeader}} for ${durationSec}s")
        log("fragment=${flags.enableFragment} reality=${target.publicKey.isNotEmpty()} — real SOCKS fetch via OkHttp, 3 URLs rotating: ${DEEP_URLS.joinToString("+"){it.first}} (same path as VPN)")
        val socksPort = allocatePort()
        log("SOCKS port=$socksPort")
        val config = buildProbeConfig(listOf(target), socksPort)

        val samples = mutableListOf<DeepInspection.Sample>()
        // OkHttp via SOCKS — same path as real VPN TUN, catches DPI that lets urlTest pass but kills real traffic
        // Quick bulk mode (durationSec<=3): shorter timeouts so dead servers fail fast
        val isQuick = durationSec <= 3
        val proxy = java.net.Proxy(java.net.Proxy.Type.SOCKS, java.net.InetSocketAddress("127.0.0.1", socksPort))
        val okClient = okhttp3.OkHttpClient.Builder()
            .proxy(proxy)
            .connectTimeout(if (isQuick) 3 else 5, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(if (isQuick) 4 else 7, java.util.concurrent.TimeUnit.SECONDS)
            .writeTimeout(if (isQuick) 4 else 7, java.util.concurrent.TimeUnit.SECONDS)
            .proxyAuthenticator { _, response -> null }
            .build()

        try {
            // Verify lane: never the bulk slots (root fix — see useVerify).
            useVerify(context, config) {
                delay(if (isQuick) 300 else 800) // let core settle
                var consecutiveFails = 0
                for (sec in 1..durationSec) {
                    ensureActive()
                    val (urlName, url, expect) = DEEP_URLS[(sec - 1) % DEEP_URLS.size]
                    val t0 = System.currentTimeMillis()
                    var delayMs = 0
                    var err: String? = null
                    try {
                        val req = okhttp3.Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").build()
                        val resp = okClient.newCall(req).execute()
                        val code = resp.code
                        resp.close()
                        if (code == expect) delayMs = (System.currentTimeMillis() - t0).toInt()
                        else { err = "http $code"; delayMs = 0 }
                    } catch (e: Exception) {
                        err = e.message?.take(120) ?: e.toString().take(120)
                        // classify
                        if (err.contains("timeout", true) || err.contains("timed out", true)) err = "timeout/RST"
                        else if (err.contains("refused", true) || err.contains("failed to connect", true)) err = "RST/timeout"
                    }
                    val took = System.currentTimeMillis() - t0
                    if (delayMs == 0 && err == null) err = "timeout/RST"
                    samples.add(DeepInspection.Sample(sec, urlName, delayMs, err))
                    log("sec $sec [$urlName] → ${if(delayMs>0) "${delayMs}ms" else "FAIL(${err?: "timeout"})"} (took ${took}ms) via SOCKS")
                    if (delayMs > 0) consecutiveFails = 0 else consecutiveFails++
                    // Quick mode early exit: 2 consecutive FAILs = dead, skip remaining samples
                    if (isQuick && consecutiveFails >= 2 && sec >= 2) {
                        log("early exit: $consecutiveFails consecutive FAILs — server dead, skipping rest")
                        break
                    }
                    if (sec < durationSec) delay(if (isQuick) 300 else 1000)
                }
            }
        } catch (e: Exception) {
            log("deepInspect exception: ${e.message}")
            if (samples.isEmpty()) samples.add(DeepInspection.Sample(0, "core", 0, e.message?.take(120)))
        } finally {
            try { okClient.dispatcher.executorService.shutdown() } catch (_: Exception) {}
            releasePort(socksPort)
        }

        // Verdict — per-URL breakdown catches half-dead servers (pass gstatic, fail example/cloudflare)
        val coreCrashed = samples.size == 1 && samples[0].url == "core" // startOrReloadService failed — probe itself broke, NOT the server
        val fails = samples.count { it.delayMs == 0 }
        val urlStats = DEEP_URLS.map { (name, _, _) ->
            val mine = samples.filter { it.url == name }
            name to (mine.size - mine.count { it.delayMs == 0 }) to mine.size // (name, pass) to total
        }
        val deadUrls = urlStats.filter { it.first.second == 0 }.map { it.first.first } // URL name whose pass-count is 0
        val firstFailAt = samples.firstOrNull { it.delayMs == 0 }?.second
        val maxDelay = samples.filter { it.delayMs>0 }.maxOfOrNull { it.delayMs } ?: 0
        val minDelay = samples.filter { it.delayMs>0 }.minOfOrNull { it.delayMs } ?: 0
        val perUrl = urlStats.joinToString("  ") { (np, total) -> "${np.first}=${np.second}/${total}" }
        val verdict = buildString {
            append("— تستِ عمیقِ واقعی (SOCKS×3URL) ${durationSec}s —\n")
            samples.forEach { append("  s${it.second} [${it.url}]: ${if(it.delayMs>0) "${it.delayMs}ms" else "FAIL"}${it.error?.let{ " ($it)" } ?: ""}\n") }
            append("\n")
            when {
                coreCrashed -> append("⚙️ خطایِ خودِ تست — هسته‌ی probe بالا نیامد (cache-file timeout / تداخل با هسته‌ی VPN).\nهیچ پکتی زده نشد — در باره‌ی سرور نظری نمیدیم. یه بار دیگه 🧪 بزن (یا VPN رو قطع کن و تست کن). ${samples[0].error ?: ""}\n")
                deadUrls.isNotEmpty() -> append("❌ سرورِ نصفه-مرده — این URLها کلا بلاک‌ن: ${deadUrls.joinToString()} ($perUrl)\nهمون فریبِ tgfree: probe رو پاس میده ولی وبِ واقعی رو می‌کُشه. سرور رو حذف کن.\n")
                fails == 0 && maxDelay < 800 -> append("✅ سالمِ تضمینی (SOCKS×3URL) — هر ۳ شبکه (گوگل+IANA+کلودفلر) پاس شد. $perUrl\nDPI هیچ ثانیه‌ای نزد — این سرور واقعاً کار می‌کنه.\n")
                fails == 0 && maxDelay in 800..2000 -> append("⚠️ پایدار ولی کند — throttle (max ${maxDelay}ms). $perUrl\n")
                fails == 0 && maxDelay > 2000 -> append("⚠️ throttle شدید (max ${maxDelay}ms). $perUrl\n")
                fails in 1..2 -> {
                    val everyUrlPassed = urlStats.all { it.first.second > 0 }
                    if (everyUrlPassed && minDelay in 1..399)
                        append("✅ سالم — ${fails} لغزشِ اولیه (گرم‌شدن تونل/اولین DNS) که فوری جبران شد. $perUrl\nهمه‌ی ۳ شبکه حداقل یک بار پاس شدند و tail سریعه (min=${minDelay}ms) — این سرور usable ـه.\n")
                    else
                        append("⚠️ DPI تأخیری — $fails FAIL از ثانیه $firstFailAt. $perUrl\n")
                }
                fails == durationSec && samples.all { it.error?.contains("timeout", true) == true } ->
                    append("☠️ تونل اصلاً بالا نیامد — سرور/پورت مرده یا بلاک (همه timeout). پینگ هم نخورده؛ حذفش کن.\n($perUrl)\n")
                else -> append("❌ ناپایدار — $fails/${durationSec} FAIL از ثانیه $firstFailAt. $perUrl\nسرور مرده‌ست، حذفش کن.\n")
            }
            append("min=${if(minDelay>0) "${minDelay}ms" else "-"} max=${if(maxDelay>0) "${maxDelay}ms" else "-"} fails=$fails/$durationSec via SOCKS 127.0.0.1:$socksPort\n")
        }

        DeepInspection(
            serverId = target.serverId,
            serverName = target.name,
            host = target.host,
            port = target.port,
            protocol = target.protocol,
            verdict = verdict,
            outboundJsonPretty = pretty,
            samples = samples.toList(),
            timeline = timeline.toList(),
        )
    }

    /**
     * Fetch [url] through [target]'s own probe core (SOCKS) and read up to
     * [maxBytes]. Returns (bytesRead, elapsedMs). bytesRead==0 means nothing
     * flowed (dead/stall). Same path as deepInspect, single object download —
     * used as liveness proof (32KB) and speed test (512KB) on the winner only.
     */
    suspend fun fetchViaProxy(
        target: ProbeTarget,
        url: String = "https://www.cloudflare.com/cdn-cgi/trace",
        maxBytes: Int = 32 * 1024,
        timeoutSec: Long = 8,
    ): Pair<Long, Long> = withContext(Dispatchers.IO) {
        val socksPort = allocatePort()
        val config = buildProbeConfig(listOf(target), socksPort)
        val proxy = java.net.Proxy(java.net.Proxy.Type.SOCKS, java.net.InetSocketAddress("127.0.0.1", socksPort))
        val okClient = okhttp3.OkHttpClient.Builder()
            .proxy(proxy)
            .connectTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)
            .writeTimeout(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)
            .proxyAuthenticator { _, _ -> null }
            .build()
        try {
            // Verify lane: never the bulk slots (root fix — see useVerify).
            useVerify(context, config) {
                delay(300) // let core settle
                val t0 = System.currentTimeMillis()
                var read = 0L
                try {
                    val req = okhttp3.Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").header("Range", "bytes=0-${maxBytes - 1}").build()
                    okClient.newCall(req).execute().use { resp ->
                        val body = resp.body ?: return@useVerify 0L to (System.currentTimeMillis() - t0)
                        val buf = ByteArray(16 * 1024)
                        while (read < maxBytes) {
                            val n = body.byteStream().read(buf, 0, minOf(buf.size, (maxBytes - read).toInt()))
                            if (n <= 0) break
                            read += n
                        }
                    }
                } catch (e: Exception) {
                    LogCollector.e(TAG, "fetchViaProxy failed: ${e.message}")
                    return@useVerify 0L to (System.currentTimeMillis() - t0)
                }
                read to (System.currentTimeMillis() - t0)
            }
        } finally {
            try { okClient.dispatcher.executorService.shutdown() } catch (_: Exception) {}
            releasePort(socksPort)
        }
    }

    /**
     * CAREFUL-SPEED: verify + proof on ONE core instead of two.
     * Same verdict semantics as deepInspect(durationSec=1) followed by
     * fetchViaProxy: a single quick SOCKS sample first (same URL, same
     * quick timeouts, same error classification), proof only if alive.
     * Saves one full core startup (~0.5-1.5s) per candidate.
     * Returns (verified, proofBytes, verifyError).
     */
    suspend fun verifyAndProof(
        target: ProbeTarget,
        url: String = "https://speed.cloudflare.com/__down?bytes=32768",
        maxBytes: Int = 32 * 1024,
    ): VerifyOutcome = withContext(Dispatchers.IO) {
        val socksPort = allocatePort()
        val config = buildProbeConfig(listOf(target), socksPort)
        val proxy = java.net.Proxy(java.net.Proxy.Type.SOCKS, java.net.InetSocketAddress("127.0.0.1", socksPort))
        val okClient = okhttp3.OkHttpClient.Builder()
            .proxy(proxy)
            .connectTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
            .writeTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
            .proxyAuthenticator { _, _ -> null }
            .build()
        try {
            // Verify lane: never the bulk slots (root fix — see useVerify).
            useVerify(context, config) {
                delay(300) // let core settle
                // Step 1 (verify): single quick sample, same as deepInspect sec-1.
                // Timed: doubles as the latency sample for single-test cards.
                val (_, durl, expect) = DEEP_URLS[0]
                var verified = false
                var verr: String? = null
                var verifyMs = 0
                try {
                    val tV = System.currentTimeMillis()
                    val req = okhttp3.Request.Builder().url(durl).header("User-Agent", "Mozilla/5.0").build()
                    val resp = okClient.newCall(req).execute()
                    val code = resp.code
                    resp.close()
                    verifyMs = (System.currentTimeMillis() - tV).toInt()
                    if (code == expect) verified = true else verr = "http $code"
                } catch (e: Exception) {
                    var err = e.message?.take(120) ?: e.toString().take(120)
                    if (err.contains("timeout", true) || err.contains("timed out", true)) err = "timeout/RST"
                    else if (err.contains("refused", true) || err.contains("failed to connect", true)) err = "RST/timeout"
                    verr = err
                }
                if (!verified) {
                    if (verr == null) verr = "timeout/RST"
                    return@useVerify VerifyOutcome(false, 0L, verr, 0)
                }
                // Step 2 (proof): same download as fetchViaProxy, same SOCKS core.
                val t0 = System.currentTimeMillis()
                var read = 0L
                try {
                    val req = okhttp3.Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").header("Range", "bytes=0-${maxBytes - 1}").build()
                    okClient.newCall(req).execute().use { resp ->
                        val body = resp.body ?: return@useVerify VerifyOutcome(true, 0L, null, verifyMs)
                        val buf = ByteArray(16 * 1024)
                        while (read < maxBytes) {
                            ensureActive()
                            val n = body.byteStream().read(buf, 0, minOf(buf.size, (maxBytes - read).toInt()))
                            if (n <= 0) break
                            read += n
                        }
                    }
                } catch (e: Exception) {
                    LogCollector.e(TAG, "verifyAndProof proof failed: ${e.message}")
                    return@useVerify VerifyOutcome(true, 0L, null, verifyMs)
                }
                VerifyOutcome(true, read, null, verifyMs)
            }
        } finally {
            try { okClient.dispatcher.executorService.shutdown() } catch (_: Exception) {}
            releasePort(socksPort)
        }
    }
}
