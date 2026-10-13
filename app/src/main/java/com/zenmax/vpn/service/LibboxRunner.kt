package com.zenmax.vpn.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import com.zenmax.vpn.log.LogCollector
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.NetworkInterface as LibboxNetworkInterface
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.RoutePrefixIterator
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import java.net.InetAddress
import java.net.NetworkInterface as JavaNetworkInterface
import java.util.concurrent.atomic.AtomicBoolean

/**
 * LibboxRunner — wraps the sing-box libbox (gomobile) API.
 * Implements PlatformInterface so libbox creates TUN via VpnService.Builder.
 */
class LibboxRunner(
    private val context: Context,
    private val vpnService: VpnService
) : PlatformInterface, CommandServerHandler {

    /**
     * Tunnel urlTest abstraction (used by VPN core CommandClient) so the
     * probe layer can read live outbound delay snapshots pushed by the sing-box
     * core, without coupling to the libbox CommandClient internals.
     */
    data class OutboundInfo(val tag: String, val delayMs: Int)

    /**
     * Callback so the UI / SingBoxManager can be notified of live outbound probe
     * delays pushed by the core over SubscribeOutbounds.
     */
    interface ProbeListener { fun onProbeProgress(tag: String, delayMs: Int) }
    private val probeListeners = java.util.concurrent.CopyOnWriteArraySet<ProbeListener>()

    companion object {
        private const val TAG = "LibboxRunner"
        private const val CONFIG_FILE = "sing-box-config.json"
    }

    private var commandServer: CommandServer? = null
    private var commandClient: io.nekohasekai.libbox.CommandClient? = null
    private var commandClientConnected = false
    private var tunPfd: android.os.ParcelFileDescriptor? = null
    private val running = java.util.concurrent.atomic.AtomicBoolean(false)
    private var libboxInitialized = false

    /** Live snapshot of outbound delays, updated by the core via writeOutbounds. */
    private val _outbounds = kotlinx.coroutines.flow.MutableStateFlow<List<OutboundInfo>>(emptyList())
    val outbounds: kotlinx.coroutines.flow.StateFlow<List<OutboundInfo>> = _outbounds

    /** Live tunnel traffic snapshot (copied primitives — never hold the gobind proxy). */
    data class TunnelStatus(
        val atMs: Long,
        val upTotal: Long,
        val downTotal: Long,
        val connIn: Int,
        val connOut: Int,
        val trafficAvailable: Boolean,
    )
    private val _status = kotlinx.coroutines.flow.MutableStateFlow<TunnelStatus?>(null)
    val status: kotlinx.coroutines.flow.StateFlow<TunnelStatus?> = _status

    /** Currently selected tag inside the `proxy` selector group (hot-swap state, from writeGroups). */
    private val _selectedTag = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val selectedTag: kotlinx.coroutines.flow.StateFlow<String?> = _selectedTag

    private val interfaceListeners = java.util.concurrent.CopyOnWriteArraySet<InterfaceUpdateListener>()
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val connectivityManager by lazy {
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }

    /** Cumulative per-connection counters (copied primitives). failedFast =
     * closed connections that carried <2KB total (handshake deaths, resets —
     * the death-wave signal). Healthy closes carry real bytes. */
    data class ConnStats(
        val atMs: Long,
        val opened: Long,
        val closed: Long,
        val failedFast: Long,
        val bytes: Long,
    )
    private val _connStats = kotlinx.coroutines.flow.MutableStateFlow<ConnStats?>(null)
    val connStats: kotlinx.coroutines.flow.StateFlow<ConnStats?> = _connStats
    private var connOpened = 0L
    private var connClosed = 0L
    private var connFailedFast = 0L
    private var connBytes = 0L

    /** Last outbound delays — writeOutbounds spam guard (log diffs only). */
    private val lastOutboundDelays = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** Lazily-attach a CommandClient (connected in start(), disconnected in stop()). */
    private fun attachCommandClient(onConnected: () -> Unit) {
        if (commandClient != null) return
        try {
            val handler = object : io.nekohasekai.libbox.CommandClientHandler {
                override fun connected() {
                    commandClientConnected = true
                    LogCollector.i(TAG, "CommandClient connected")
                    onConnected()
                }
                override fun disconnected(message: String) {
                    commandClientConnected = false
                    LogCollector.w(TAG, "CommandClient disconnected: $message")
                }
                override fun writeOutbounds(iterator: io.nekohasekai.libbox.OutboundGroupItemIterator) {
                    val list = mutableListOf<OutboundInfo>()
                    while (iterator.hasNext()) {
                        try {
                            val item = iterator.next()
                            list.add(OutboundInfo(item.tag, item.urlTestDelay))
                        } catch (_: Exception) { break }
                    }
                    _outbounds.value = list
                    // Spam guard: polls repeat the full member list — log only
                    // what actually changed (new tag or new delay).
                    val changed = list.filter { lastOutboundDelays.put(it.tag, it.delayMs) != it.delayMs }
                    if (changed.isNotEmpty()) {
                        val summary = changed.take(8).joinToString { "${it.tag}->${it.delayMs}ms" }
                        LogCollector.d(TAG, "writeOutbounds: ${changed.size} changed ($summary${if (changed.size > 8) ", …" else ""})")
                    }
                    list.forEach { probeListeners.forEach { l -> l.onProbeProgress(it.tag, it.delayMs) } }
                }
                override fun writeGroups(iterator: io.nekohasekai.libbox.OutboundGroupIterator) {
                    // Track selector state so the UI/service knows which pool member is live.
                    while (iterator.hasNext()) {
                        try {
                            val g = iterator.next()
                            if (g.tag == "proxy") _selectedTag.value = g.selected
                        } catch (_: Exception) { break }
                    }
                }
                override fun writeStatus(status: io.nekohasekai.libbox.StatusMessage) {
                    // Copy primitives out — the proxy object is native-owned.
                    try {
                        _status.value = TunnelStatus(
                            atMs = System.currentTimeMillis(),
                            upTotal = status.uplinkTotal,
                            downTotal = status.downlinkTotal,
                            connIn = status.connectionsIn,
                            connOut = status.connectionsOut,
                            trafficAvailable = status.trafficAvailable,
                        )
                    } catch (_: Exception) {}
                }
                override fun writeLogs(logs: io.nekohasekai.libbox.LogIterator) {}
                override fun clearLogs() {}
                override fun setDefaultLogLevel(level: Int) {}
                override fun initializeClashMode(m: io.nekohasekai.libbox.StringIterator, mode: String) {}
                override fun updateClashMode(mode: String) {}
                override fun writeConnectionEvents(events: io.nekohasekai.libbox.ConnectionEvents) {
                    // Copy primitives out — proxies are native-owned. Closed
                    // with ~0 bytes = died fast (error/reset), not a real close.
                    try {
                        val it = events.iterator()
                        var opened = 0L
                        var closed = 0L
                        var failed = 0L
                        var bytes = 0L
                        while (it.hasNext()) {
                            val ev = try { it.next() } catch (_: Exception) { break }
                            val upD = try { ev.uplinkDelta } catch (_: Exception) { 0L }
                            val downD = try { ev.downlinkDelta } catch (_: Exception) { 0L }
                            val closedAt = try { ev.closedAt } catch (_: Exception) { 0L }
                            bytes += upD + downD
                            if (closedAt > 0) {
                                closed++
                                try {
                                    val c = ev.connection
                                    val total = (try { c.uplinkTotal } catch (_: Exception) { 0L }) +
                                        (try { c.downlinkTotal } catch (_: Exception) { 0L })
                                    if (total < 2048) failed++
                                } catch (_: Exception) {
                                    failed++
                                }
                            } else {
                                opened++
                            }
                        }
                        if (opened + closed > 0) {
                            connOpened += opened
                            connClosed += closed
                            connFailedFast += failed
                            connBytes += bytes
                            _connStats.value = ConnStats(
                                System.currentTimeMillis(), connOpened, connClosed, connFailedFast, connBytes
                            )
                        }
                    } catch (_: Exception) {}
                }
            }
            val opts = io.nekohasekai.libbox.CommandClientOptions()
            // Subscribe to Group (selector state → writeGroups), Outbounds
            // (delays → writeOutbounds), Status (traffic totals → watchdog)
            // and Connections (per-connection death wave → watchdog).
            opts.addCommand(io.nekohasekai.libbox.Libbox.CommandGroup)
            opts.addCommand(io.nekohasekai.libbox.Libbox.CommandOutbounds)
            opts.addCommand(io.nekohasekai.libbox.Libbox.CommandStatus)
            opts.addCommand(io.nekohasekai.libbox.Libbox.CommandConnections)
            val client = io.nekohasekai.libbox.CommandClient(handler, opts)
            client.connect()
            commandClient = client
            LogCollector.i(TAG, "CommandClient created + connected")
        } catch (e: Exception) {
            LogCollector.e(TAG, "attachCommandClient failed: ${e.message}")
        }
    }

    private fun detachCommandClient() {
        try { commandClient?.disconnect() } catch (_: Exception) {}
        commandClient = null
        commandClientConnected = false
    }

    fun addProbeListener(l: ProbeListener) { probeListeners.add(l) }
    fun removeProbeListener(l: ProbeListener) { probeListeners.remove(l) }

    /**
     * Issue a real url-test against the running sing-box core for the outbound
     * with the given tag.  Delegates to [commandClient.urlTest].
     *
     * Should be called on a background thread — the core performs a real HTTP
     * request to `https://www.gstatic.com/generate_204` through the outbound.
     */
    fun urlTest(tag: String): Result<Unit> = try {
        val client = commandClient
        if (client == null || !commandClientConnected) {
            Result.failure(IllegalStateException("CommandClient not connected"))
        } else {
            client.urlTest(tag)
            Result.success(Unit)
        }
    } catch (e: Exception) {
        Result.failure(e)
    }

    /**
     * Live health snapshot of the `proxy` group, measured by the core itself.
     *
     * Runs on the caller's coroutine (the live tunnel's context — never a new
     * core, never a bulk slot, never throws). Triggers one core-side url-test
     * of the `proxy` group and returns the pushed outbounds + selectedTag
     * snapshot, waiting at most ~1s for the push callbacks to land.
     *
     * Failure (tunnel not live, client down, timeout) = caller falls back to
     * the isolated verify lane — never guess, always verify.
     */
    data class ProxyHealth(val outbounds: List<OutboundInfo>, val selectedTag: String?)

    suspend fun refreshProxyHealth(): Result<ProxyHealth> {
        val client = commandClient
        if (client == null || !commandClientConnected || !running.get()) {
            return Result.failure(IllegalStateException("tunnel not live"))
        }
        return try {
            val snap = kotlinx.coroutines.withTimeoutOrNull(1_000) {
                try {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        client.urlTest("proxy")
                    }
                } catch (_: Exception) { /* urlTest throw = still return last snapshot */ }
                // Let the writeOutbounds/writeGroups pushes land.
                try { kotlinx.coroutines.delay(250) } catch (_: Exception) {}
                ProxyHealth(_outbounds.value.toList(), _selectedTag.value)
            }
            if (snap == null) Result.failure(java.util.concurrent.TimeoutException("proxy health timeout"))
            else Result.success(snap)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
    /**
     * Hot-swap: switch the selected member of a selector group WITHOUT
     * restarting the tunnel (Karing-style node switch). No-op failure when
     * the CommandClient is not connected (e.g. engine stopped mid-call).
     */
    fun selectOutbound(group: String, tag: String): Result<Unit> = try {
        val client = commandClient
        if (client == null || !commandClientConnected) {
            Result.failure(IllegalStateException("CommandClient not connected"))
        } else {
            client.selectOutbound(group, tag)
            _selectedTag.value = tag
            Result.success(Unit)
        }
    } catch (e: Exception) {
        Result.failure(e)
    }

    /** True when [tag] names a member of the `proxy` selector pool (i.e. config was built with a pool). */
    fun isPoolTag(tag: String): Boolean = tag.matches(Regex("s[0-9a-f]{8}"))

    fun start(configJson: String) {
        if (running.get()) {
            LogCollector.w(TAG, "Already running")
            return
        }
        val configFile = java.io.File(context.filesDir, CONFIG_FILE)
        configFile.writeText(configJson)
        LogCollector.i(TAG, "Config written: ${configFile.absolutePath} (${configJson.length} bytes)")
        try {
            ensureInitialized()
            // A3: seed the platform DNS transport with the CURRENT default
            // network — the monitor only refreshes on CHANGES, and early
            // `local` lookups with a null network SERVFAIL/NXDOMAIN.
            try {
                ZenLocalResolver.defaultNetwork = connectivityManager.activeNetwork
                LogCollector.i(TAG, "defaultNetwork seeded: ${ZenLocalResolver.defaultNetwork}")
            } catch (e: Exception) {
                LogCollector.w(TAG, "defaultNetwork seed failed: ${e.message}")
            }
            // Validate config before native start — prevents SIGSEGV on bad uuid/json
            try {
                Libbox.checkConfig(configJson)
                LogCollector.d(TAG, "checkConfig OK")
            } catch (e: Exception) {
                LogCollector.e(TAG, "checkConfig FAILED: ${e.message}", e)
                LogCollector.e(TAG, "Bad config: ${configJson.take(2000)}")
                throw e
            }
            if (commandServer == null) {
                commandServer = CommandServer(this, this)
                commandServer!!.start()
                LogCollector.i(TAG, "CommandServer started")
            }
            LogCollector.i(TAG, "Calling startOrReloadService...")
            commandServer!!.startOrReloadService(configJson, OverrideOptions())
            running.set(true)
            // attach CommandClient (libbox 1.14 in-process gRPC) for url-test probing
            attachCommandClient { _outbounds.value = emptyList() }
            LogCollector.i(TAG, "libbox sing-box STARTED ✓")
        } catch (e: Exception) {
            running.set(false)
            cleanup()
            LogCollector.e(TAG, "START FAILED: ${e.message}", e)
            throw e
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        LogCollector.i(TAG, "Stopping...")
        detachCommandClient()
        try { commandServer?.closeService() } catch (e: Exception) {
            LogCollector.e(TAG, "Error closing service: ${e.message}")
        }
        cleanup()
        LogCollector.i(TAG, "libbox sing-box STOPPED ✓")
    }

    /**
     * Reload the LIVE engine with a new config WITHOUT stopping (no TUN
     * teardown, no VPN icon drop). Used for cross-pool switches (sub to
     * sub): same TUN fd, new outbounds; old connections die, new ones flow.
     * checkConfig runs FIRST so a bad config never kills a working engine.
     */
    fun reload(configJson: String): Result<Unit> {
        val cs = commandServer ?: return Result.failure(IllegalStateException("No command server"))
        if (!running.get()) return Result.failure(IllegalStateException("Engine not running"))
        try {
            Libbox.checkConfig(configJson)
        } catch (e: Exception) {
            LogCollector.e(TAG, "reload refused — bad config: ${e.message}")
            return Result.failure(e)
        }
        return try {
            cs.startOrReloadService(configJson, OverrideOptions())
            LogCollector.i(TAG, "Engine reloaded in place (${configJson.length} bytes)")
            Result.success(Unit)
        } catch (e: Exception) {
            LogCollector.e(TAG, "reload FAILED: ${e.message}")
            Result.failure(e)
        }
    }

    fun isRunning(): Boolean = running.get()

    private fun ensureInitialized() {
        if (libboxInitialized) return
        val basePath = context.filesDir.absolutePath
        val workingPath = context.getExternalFilesDir(null)?.absolutePath ?: basePath
        try { java.io.File(workingPath).mkdirs() } catch (_: Exception) {}
        val tempPath = context.cacheDir.absolutePath
        try {
            val options = SetupOptions().apply {
                setBasePath(basePath)
                setWorkingPath(workingPath)
                setTempPath(tempPath)
                setFixAndroidStack(true)
                setDebug(true)
            }
            Libbox.setup(options)
            libboxInitialized = true
            LogCollector.i(TAG, "libbox initialized: basePath=$basePath version=${Libbox.version()}")
        } catch (e: Exception) {
            // Probe core (ProbeCoreRunner) may have set up libbox earlier in this
            // process (user tested BEFORE connecting). setup() then fails with
            // "already" — that's fine, the engine is ready either way.
            val msg = e.message ?: ""
            if (msg.contains("already", ignoreCase = true)) {
                libboxInitialized = true
                LogCollector.i(TAG, "libbox already set up (probe path)")
            } else {
                LogCollector.e(TAG, "libbox setup FAILED: ${e.message}", e)
                throw e
            }
        }
    }

    private fun cleanup() {
        try { tunPfd?.close() } catch (_: Exception) {}
        tunPfd = null
        try { commandServer?.close() } catch (_: Exception) {}
        commandServer = null
        unregisterNetworkMonitor()
        // Item E: the monitor owned defaultNetwork while up — a stale
        // non-null network would SERVFAIL probes after stop. Clear it so the
        // next VPN start (LibboxRunner seed) or probe attach re-seeds fresh.
        ZenLocalResolver.defaultNetwork = null
        LogCollector.i(TAG, "Cleanup complete")
    }

    // PlatformInterface

    override fun openTun(options: TunOptions): Int {
        LogCollector.i(TAG, "openTun() — creating VPN TUN interface")
        try {
            val builder = vpnService.Builder()
                .setSession("ZenMax VPN")
                // Item 4 — ONE rule: the user's MTU setting (1280..1500,
                // default 1280) is honored, clamped to the same range the
                // Settings slider promises. No silent second cap here: the
                // old `<= 1280 else 1280` made 1500 a dead promise.
                .setMtu(options.getMTU().let { m -> if (m in 1280..1500) m else 1280 }.also {
                    LogCollector.i(TAG, "TUN MTU $it (setting ${options.getMTU()}, clamped 1280..1500)")
                })

            forEachPrefix(options.getInet4Address()) { prefix ->
                builder.addAddress(prefix.address(), prefix.prefix())
                LogCollector.d(TAG, "  addAddress v4: ${prefix.address()}/${prefix.prefix()}")
            }
            forEachPrefix(options.getInet6Address()) { prefix ->
                builder.addAddress(prefix.address(), prefix.prefix())
            }

            if (options.getAutoRoute()) {
                var hasDefaultV4 = false
                var hasDefaultV6 = false
                forEachPrefix(options.getInet4RouteAddress()) { prefix ->
                    if (prefix.prefix() == 0) hasDefaultV4 = true
                    builder.addRoute(prefix.address(), prefix.prefix())
                }
                forEachPrefix(options.getInet6RouteAddress()) { prefix ->
                    if (prefix.prefix() == 0) hasDefaultV6 = true
                    builder.addRoute(prefix.address(), prefix.prefix())
                }
                if (!hasDefaultV4) builder.addRoute("0.0.0.0", 0)
                if (!hasDefaultV6) builder.addRoute("::", 0)

                // TUN DNS advertisement (A2): log exactly what the core pushes.
                // Empty = Android falls back to physical (poisonable) DNS while
                // hijack-dns only covers :53 — so point Android at the TUN
                // itself; :53 is hijacked into the core, :853 is route-rejected.
                val pushedDns = mutableListOf<String>()
                try {
                    val dnsIter = options.getDNSServerAddress()
                    while (dnsIter.hasNext()) {
                        try {
                            val d = dnsIter.next()
                            builder.addDnsServer(d)
                            pushedDns.add(d)
                        } catch (_: Exception) {}
                    }
                } catch (e: Exception) {
                    LogCollector.w(TAG, "Failed to add DNS: ${e.message}")
                }
                if (pushedDns.isEmpty()) {
                    try {
                        builder.addDnsServer("172.19.0.1")
                        pushedDns.add("172.19.0.1 (fallback)")
                        LogCollector.w(TAG, "Core advertised no DNS — TUN fallback 172.19.0.1 pushed")
                    } catch (e: Exception) {
                        LogCollector.e(TAG, "TUN DNS fallback failed: ${e.message}")
                    }
                }
                LogCollector.i(TAG, "TUN DNS: ${pushedDns.joinToString()}")

                forEachPrefix(options.getInet4RouteExcludeAddress()) { prefix ->
                    try { builder.excludeRoute(toIpPrefix(prefix.address(), prefix.prefix())) } catch (e: Exception) {
                        LogCollector.w(TAG, "excludeRoute v4 failed: ${e.message}")
                    }
                }
                forEachPrefix(options.getInet6RouteExcludeAddress()) { prefix ->
                    try { builder.excludeRoute(toIpPrefix(prefix.address(), prefix.prefix())) } catch (e: Exception) {
                        LogCollector.w(TAG, "excludeRoute v6 failed: ${e.message}")
                    }
                }
            }

            forEachString(options.getIncludePackage()) { pkg ->
                try { builder.addAllowedApplication(pkg) } catch (e: Exception) {
                    LogCollector.w(TAG, "include pkg failed: $pkg")
                }
            }
            forEachString(options.getExcludePackage()) { pkg ->
                try { builder.addDisallowedApplication(pkg) } catch (e: Exception) {
                    LogCollector.w(TAG, "exclude pkg failed: $pkg")
                }
            }
            try { builder.addDisallowedApplication(context.packageName) } catch (_: Exception) {}

            val pfd = builder.establish() ?: error("VPN permission not granted or TUN setup failed")
            LogCollector.i(TAG, "TUN established: fd=${pfd.fd}")
            tunPfd?.let { try { it.close() } catch (_: Exception) {} }
            tunPfd = pfd
            return pfd.fd
        } catch (e: Exception) {
            LogCollector.e(TAG, "openTun FAILED: ${e.message}", e)
            throw e
        }
    }

    private fun toIpPrefix(address: String, prefixLen: Int): IpPrefix {
        return IpPrefix(InetAddress.getByName(address), prefixLen)
    }

    /**
     * ROOT-CAUSE FIX #3 (WiFi crash — netip.ParsePrefix zone panic):
     * Java's Inet6Address.hostAddress includes a zone for link-local addresses:
     * "fe80::9c36:3dff:fe07:f313%wlan0" → Go's netip.MustParsePrefix (service.go:142)
     * panics: "IPv6 zones cannot be present in a prefix".
     * SFA's InterfaceAddress.toPrefix() rebuilds the address from raw bytes via
     * Inet6Address.getByAddress(address.address) — same bytes, NO zone.
     */
    private fun toPrefix(ia: java.net.InterfaceAddress): String? {
        val addr = ia.address ?: return null
        return if (addr is java.net.Inet6Address) {
            "${java.net.Inet6Address.getByAddress(addr.address).hostAddress}/${ia.networkPrefixLength}"
        } else {
            "${addr.hostAddress}/${ia.networkPrefixLength}"
        }
    }

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    override fun autoDetectInterfaceControl(fd: Int) {
        try {
            vpnService.protect(fd)
            LogCollector.d(TAG, "protected socket fd=$fd")
        } catch (e: Exception) {
            LogCollector.e(TAG, "protect() failed for fd=$fd: ${e.message}")
        }
    }

    override fun useProcFS(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q

    /**
     * ROOT-CAUSE FIX #2 (SIGABRT 150ms after first DNS packet, build 1.0.10):
     * On Android, sing-box ALWAYS enables process finding (route/router.go:
     * `if C.IsAndroid && r.platformInterface != nil { needFindProcess = true }`)
     * and calls platformInterfaceWrapper.FindConnectionOwner → our method.
     * Returning null panicked Go at service.go:226 (`result.UserId` on nil).
     * SFA implements it with ConnectivityManager.getConnectionOwnerUid() —
     * the official API for VPN apps to map a socket to an app UID (no special permission).
     */
    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int
    ): io.nekohasekai.libbox.ConnectionOwner {
        return try {
            val uid = connectivityManager.getConnectionOwnerUid(
                ipProtocol,
                java.net.InetSocketAddress(sourceAddress, sourcePort),
                java.net.InetSocketAddress(destinationAddress, destinationPort)
            )
            if (uid == android.os.Process.INVALID_UID) {
                // Not found — return a ConnectionOwner with userId -1 instead of null/throw
                // (Go treats error return as "not found"; a nil object would panic again)
                LogCollector.w(TAG, "findConnectionOwner: owner not found for $sourceAddress:$sourcePort → $destinationAddress:$destinationPort")
                return io.nekohasekai.libbox.ConnectionOwner().apply { userId = -1 }
            }
            val packages = context.packageManager.getPackagesForUid(uid)
            val owner = io.nekohasekai.libbox.ConnectionOwner()
            owner.userId = uid
            owner.userName = packages?.firstOrNull() ?: ""
            owner.setAndroidPackageNames(
                StringArrayIterator((packages?.toList() ?: emptyList()).iterator())
            )
            LogCollector.d(TAG, "findConnectionOwner: $sourceAddress:$sourcePort→$destinationAddress:$destinationPort uid=$uid pkg=${packages?.firstOrNull()}")
            owner
        } catch (e: Exception) {
            // NEVER return null — Go wrapper dereferences the result unconditionally (service.go:226)
            LogCollector.e(TAG, "findConnectionOwner FAILED: ${e.message}")
            io.nekohasekai.libbox.ConnectionOwner().apply { userId = -1 }
        }
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener?) {
        listener ?: return
        interfaceListeners.add(listener)
        registerNetworkMonitor()
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener?) {
        listener ?: return
        interfaceListeners.remove(listener)
        if (interfaceListeners.isEmpty()) unregisterNetworkMonitor()
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        val interfaces = mutableListOf<LibboxNetworkInterface>()
        try {
            val allNetworks = connectivityManager.allNetworks
            val systemInterfaces = JavaNetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()
            for (network in allNetworks) {
                val linkProps = connectivityManager.getLinkProperties(network) ?: continue
                val netCaps = connectivityManager.getNetworkCapabilities(network) ?: continue
                val ifName = linkProps.interfaceName ?: continue
                if (ifName.startsWith("tun")) continue
                val ni = systemInterfaces.find { it.name == ifName } ?: continue

                val boxIf = LibboxNetworkInterface()
                boxIf.setName(ifName)
                boxIf.setIndex(ni.index)
                try { boxIf.setMTU(ni.mtu) } catch (_: Exception) {}
                boxIf.setType(
                    when {
                        netCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                        netCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                        netCaps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                        else -> Libbox.InterfaceTypeOther
                    }
                )
                // Flags like SFA: IFF_UP etc. — critical for Go to not panic on route update
                try {
                    var dumpFlags = 0
                    if (netCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        dumpFlags = android.system.OsConstants.IFF_UP or android.system.OsConstants.IFF_RUNNING
                    }
                    if (ni.isLoopback) dumpFlags = dumpFlags or android.system.OsConstants.IFF_LOOPBACK
                    if (ni.isPointToPoint) dumpFlags = dumpFlags or android.system.OsConstants.IFF_POINTOPOINT
                    if (ni.supportsMulticast()) dumpFlags = dumpFlags or android.system.OsConstants.IFF_MULTICAST
                    boxIf.setFlags(dumpFlags)
                } catch (_: Exception) {}
                boxIf.setAddresses(StringArrayIterator(
                    ni.interfaceAddresses.mapNotNull { ia -> toPrefix(ia) }.iterator()
                ))
                // Gateway: libbox 1.14.0 AAR has NO setGateway (dropped from gomobile binding)
                // — Go reads gateways elsewhere; skip entirely like the binding expects.
                boxIf.setDNSServer(StringArrayIterator(
                    linkProps.dnsServers.mapNotNull { it.hostAddress }.iterator()
                ))
                boxIf.setMetered(!netCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
                interfaces.add(boxIf)
            }
        } catch (e: Exception) {
            LogCollector.e(TAG, "getInterfaces() failed: ${e.message}")
        }
        return object : NetworkInterfaceIterator {
            val it = interfaces.iterator()
            override fun hasNext(): Boolean = it.hasNext()
            override fun next(): LibboxNetworkInterface = it.next()
        }
    }

    override fun underNetworkExtension(): Boolean = false
    override fun includeAllNetworks(): Boolean = false
    override fun readWIFIState(): WIFIState? = null
    override fun clearDNSCache() {}
    override fun localDNSTransport(): io.nekohasekai.libbox.LocalDNSTransport {
        // ROOT-CAUSE FIX (SIGABRT on first DNS packet, builds 1.0.7–1.0.9):
        // libbox only registers the Android platform DNS transport when this returns non-null
        // (sing-box experimental/libbox/config.go → baseContext). Returning null made
        // `dns local` fall back to Go's pure-Go resolver → /etc/resolv.conf (absent on Android)
        // → panic ~125ms after the first inbound DNS packet.
        // SFA ships bg/LocalResolver.kt (android.net.DnsResolver) for exactly this reason.
        return ZenLocalResolver
    }
    override fun sendNotification(notification: io.nekohasekai.libbox.Notification?) {
        LogCollector.d(TAG, "sendNotification: ${notification?.title ?: "null"}")
    }

    // libbox 1.14.0 new PlatformInterface methods — stubs
    override fun cancelNotification(identifier: String, typeID: Int) {}
    override fun checkPlatformShell() {}
    override fun closeNeighborMonitor(listener: io.nekohasekai.libbox.NeighborUpdateListener?) {}
    override fun startNeighborMonitor(listener: io.nekohasekai.libbox.NeighborUpdateListener?) {}
    override fun createBridge(options: io.nekohasekai.libbox.BridgeOptions?): io.nekohasekai.libbox.BridgeSession? = null
    override fun lookupSFTPServer(): String = ""
    override fun lookupUser(username: String?): io.nekohasekai.libbox.PlatformUser? = null
    override fun openShellSession(user: io.nekohasekai.libbox.PlatformUser?, sessionType: String?, command: io.nekohasekai.libbox.StringIterator?, term: String?, height: Int, width: Int): io.nekohasekai.libbox.ShellSession? = null
    override fun readSystemSSHHostKey(): String = ""
    override fun registerMyInterface(interfaceName: String?) {}
    override fun tailscaleHostname(): String = ""
    override fun usePlatformBridge(): Boolean = false
    override fun usePlatformShell(): Boolean = false

    // CommandServerHandler — libbox 1.14.0: connectSSHAgent + triggerNativeCrash required

    override fun connectSSHAgent(): Int = -1

    override fun triggerNativeCrash() {}

    override fun serviceStop() {
        LogCollector.i(TAG, "serviceStop() called by libbox")
        vpnService.stopSelf()
    }

    override fun serviceReload() {
        LogCollector.i(TAG, "serviceReload() called by libbox")
    }

    override fun getSystemProxyStatus(): SystemProxyStatus? = null
    override fun setSystemProxyEnabled(enabled: Boolean) {}
    override fun writeDebugMessage(message: String) {
        LogCollector.d(TAG, "[libbox] $message")
    }

    // Helpers

    private inline fun forEachPrefix(iter: RoutePrefixIterator?, action: (io.nekohasekai.libbox.RoutePrefix) -> Unit) {
        if (iter == null) return
        while (iter.hasNext()) action(iter.next())
    }

    private inline fun forEachString(iter: StringIterator?, action: (String) -> Unit) {
        if (iter == null) return
        while (iter.hasNext()) action(iter.next())
    }

    private fun registerNetworkMonitor() {
        if (networkCallback != null) return
        // Like SFA DefaultNetworkMonitor: report actual interfaceName + index, dedup + no sleep on main thread
        var lastIfName: String? = null
        var lastIdx: Int = -2
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { notifyDefaultInterface(network) }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { notifyDefaultInterface(network) }
            override fun onLinkPropertiesChanged(network: Network, linkProps: android.net.LinkProperties) { notifyDefaultInterface(network) }
            override fun onLost(network: Network) {
                val active = connectivityManager.activeNetwork
                if (active != null) notifyDefaultInterface(active) else {
                    lastIfName = ""
                    lastIdx = -1
                    interfaceListeners.forEach { l -> try { l.updateDefaultInterface("", -1, false, false) } catch (_: Exception) {} }
                }
            }
            private fun notifyDefaultInterface(network: Network) {
                // Don't block callback thread — run check off-thread and dedup
                Thread {
                    try {
                        val linkProps = connectivityManager.getLinkProperties(network) ?: return@Thread
                        val ifName = linkProps.interfaceName ?: return@Thread
                        var idx = -1
                        try { idx = JavaNetworkInterface.getByName(ifName)?.index ?: -1 } catch (_: Exception) { return@Thread }
                        if (idx == -1) return@Thread
                        if (ifName == lastIfName && idx == lastIdx) return@Thread
                        lastIfName = ifName
                        lastIdx = idx
                        // Keep ZenLocalResolver pointed at the real default network (like SFA DefaultNetworkMonitor)
                        ZenLocalResolver.defaultNetwork = network
                        val caps = connectivityManager.getNetworkCapabilities(network)
                        val notMetered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ?: false
                        interfaceListeners.forEach { l -> try { l.updateDefaultInterface(ifName, idx, notMetered, false) } catch (_: Exception) {} }
                        LogCollector.d(TAG, "updateDefaultInterface: $ifName idx=$idx notMetered=$notMetered")
                    } catch (_: Exception) {}
                }.start()
            }
        }
        networkCallback = callback
        try {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            connectivityManager.registerNetworkCallback(request, callback)
            // Immediately notify with current activeNetwork like SFA does
            connectivityManager.activeNetwork?.let {
                ZenLocalResolver.defaultNetwork = it
                callback.onAvailable(it)
            }
        } catch (e: Exception) {
            LogCollector.e(TAG, "registerNetworkCallback failed: ${e.message}")
        }
    }

    private fun unregisterNetworkMonitor() {
        networkCallback?.let { cb ->
            try { connectivityManager.unregisterNetworkCallback(cb) } catch (_: Exception) {}
        }
        networkCallback = null
    }

    private class StringArrayIterator(private val delegate: Iterator<String>) : StringIterator {
        override fun len(): Int = 0
        override fun hasNext(): Boolean = delegate.hasNext()
        override fun next(): String = delegate.next()
    }
}
