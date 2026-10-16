package com.zenmax.vpn.service
import com.zenmax.vpn.BuildConfig

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.zenmax.vpn.cloud.TunnelProxy
import com.zenmax.vpn.data.DnsBootstrap
import com.zenmax.vpn.log.LogCollector
import com.zenmax.vpn.ui.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * ZenVpnService — foreground VpnService that owns the TUN interface.
 *
 * Flow:
 *  1. UI calls [startVpn] via Intent action [ACTION_CONNECT]
 *  2. Service establishes TUN via [VpnService.Builder]
 *  3. Delegates packet forwarding to [SingBoxManager] (libbox stub)
 *  4. Teardown on [ACTION_DISCONNECT] or [onRevoke]
 */
class ZenVpnService : VpnService() {

    companion object {
        private const val TAG = "ZenVpnService"

        const val ACTION_CONNECT = "com.zenmax.vpn.CONNECT"
        const val ACTION_DISCONNECT = "com.zenmax.vpn.DISCONNECT"
        const val ACTION_SWITCH_SERVER = "com.zenmax.vpn.SWITCH_SERVER"

        const val EXTRA_SERVER_JSON = "extra_server_json"
        /** JSON array of pool servers (VpnServer.toJson) for selector-based hot-swap config. */
        const val EXTRA_SERVERS_POOL_JSON = "extra_servers_pool_json"

        const val BROADCAST_STATUS = "com.zenmax.vpn.STATUS"
        const val EXTRA_STATUS = "extra_status"
        const val EXTRA_MESSAGE = "extra_message"

        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "zen_vpn_channel"

        /** Safe wrapper — returns Intent to launch if permission needed, null if already granted */
        fun prepareVpn(context: android.content.Context): Intent? = try {
            VpnService.prepare(context)
        } catch (e: Exception) {
            Log.e(TAG, "VpnService.prepare failed", e)
            LogCollector.e(TAG, "VpnService.prepare failed: ${e.message}")
            null
        }

        fun connectIntent(
            context: android.content.Context,
            server: SingBoxManager.VpnServer,
            pool: List<SingBoxManager.VpnServer> = emptyList()
        ): Intent = Intent(context, ZenVpnService::class.java).apply {
            action = ACTION_CONNECT
            // Full server descriptor as JSON — no field (TLS/SNI/transport/reality…) is lost en route
            putExtra(EXTRA_SERVER_JSON, server.toJson().toString())
            if (pool.size > 1) {
                putExtra(EXTRA_SERVERS_POOL_JSON, org.json.JSONArray().apply {
                    pool.forEach { put(it.toJson()) }
                }.toString())
            }
        }

        fun disconnectIntent(context: android.content.Context): Intent =
            Intent(context, ZenVpnService::class.java).apply { action = ACTION_DISCONNECT }

        /** True while our tunnel service process is alive (any state). */
        fun isRunning(context: android.content.Context): Boolean = try {
            val am = context.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            @Suppress("DEPRECATION")
            am.getRunningServices(Int.MAX_VALUE).any { it.service.className == ZenVpnService::class.java.name }
        } catch (_: Exception) {
            false
        }

        /** Shared suspect-gate window (3.4): ONE constant — push collector +
         * legacy watchdog share lastSuspectMs through emitSuspect(). Never
         * duplicate this literal elsewhere. */
        const val SUSPECT_COOLDOWN_MS = 90_000L

        /** Hot-swap intent: switch the LIVE tunnel to [server] without disconnecting. */
        fun switchServerIntent(
            context: android.content.Context,
            server: SingBoxManager.VpnServer,
            pool: List<SingBoxManager.VpnServer>
        ): Intent = Intent(context, ZenVpnService::class.java).apply {
            action = ACTION_SWITCH_SERVER
            putExtra(EXTRA_SERVER_JSON, server.toJson().toString())
            putExtra(EXTRA_SERVERS_POOL_JSON, org.json.JSONArray().apply {
                pool.forEach { put(it.toJson()) }
            }.toString())
        }
    }

    private var singBoxManager: SingBoxManager? = null
    /** Pool the current config was built from (for switchServer tag resolution). */
    @Volatile private var currentPool: List<SingBoxManager.VpnServer> = emptyList()
    @Volatile private var vpnJob: Job? = null
    /** Debounced notification rewrite (kills flap lag — rapid core picks coalesce). */
    @Volatile private var notifyDebounce: Job? = null
    /** One label for Home + notification: pre-cleaned at intent build time. */
    private fun notifyLabel(s: SingBoxManager.VpnServer): String =
        s.displayName.ifEmpty { s.name.ifEmpty { s.address } }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    // RC-02: dedicated scope for teardown that survives serviceScope.cancel()
    private val teardownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val vpnLock = Any()
    @Volatile private var switchJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "onCreate")
        LogCollector.i(TAG, "Service created — Build: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        singBoxManager = SingBoxManager(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        Log.i(TAG, "onStartCommand action=$action")
        LogCollector.i(TAG, "onStartCommand action=$action")
        when (action) {
            ACTION_CONNECT -> {
                val server = intentToServer(intent)
                LogCollector.i(TAG, "CONNECT: server=${server?.name ?: "null"} address=${server?.address ?: "null"}")
                // Pool travels with the intent — remember it for config generation
                val pool = intentToPool(intent)
                if (pool.isNotEmpty()) currentPool = pool
                // Item 2: a second CONNECT while the engine is up is a SWITCH,
                // not a parallel start. vpnJob is one-shot (false after start
                // completes) — only engine state is truth.
                if (singBoxManager?.isRunning() == true) {
                    LogCollector.i(TAG, "CONNECT while engine up — routing to switch path")
                    switchServer(server, pool)
                } else {
                    startVpn(server)
                }
            }
            ACTION_DISCONNECT -> {
                LogCollector.i(TAG, "DISCONNECT requested")
                stopVpn()
            }
            ACTION_SWITCH_SERVER -> {
                val server = intentToServer(intent)
                val pool = intentToPool(intent)
                LogCollector.i(TAG, "SWITCH_SERVER: ${server?.name ?: "null"} (pool=${pool.size})")
                switchServer(server, pool)
            }
            else -> {
                LogCollector.w(TAG, "Unknown action=$action — stopping service")
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        Log.i(TAG, "onRevoke — VPN permission revoked")
        LogCollector.w(TAG, "VPN permission REVOKED by system")
        stopVpn()
        super.onRevoke()
    }

    override fun onDestroy() {
        Log.i(TAG, "onDestroy")
        LogCollector.i(TAG, "Service destroyed")
        stopVpnSync()
        serviceScope.cancel()
        teardownScope.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // TUN + sing-box
    // ------------------------------------------------------------------

    private fun startVpn(server: SingBoxManager.VpnServer?) {
        // A3: no time debounce here — the engine-state guard below owns it.
        // Redundant CONNECTs while starting||running route into the switch/
        // reload path (TUN kept), never a parallel start, never a silent
        // drop. onStartCommand already routes the same way; this is defense
        // in depth for raced starts (the routing is logged in both places).
        // Defense in depth for item 2 (primary route is onStartCommand):
        // engine up here means a raced start — switch, never parallel-start
        // (LibboxRunner would early-return "Already running" and drop the
        // new config while the UI shows the new server).
        if (singBoxManager?.isRunning() == true) {
            LogCollector.i(TAG, "startVpn: engine already up — routing to switch path")
            switchServer(server, currentPool)
            return
        }

        LogCollector.i(TAG, "Starting VPN for ${server?.let { notifyLabel(it) } ?: "unknown"}...")
        startForegroundWithNotification("Connecting to ${server?.let { notifyLabel(it) } ?: "server"}...")
        broadcastStatus("connecting", server?.let { notifyLabel(it) } ?: "Connecting")

        vpnJob = serviceScope.launch(Dispatchers.IO) {
            try {
                // sing-box TUN is created via libbox PlatformInterface.openTun()
                val targetServer = server ?: SingBoxManager.VpnServer(
                    name = "Demo",
                    address = "127.0.0.1",
                    port = 1080,
                    protocol = SingBoxManager.Protocol.VMESS
                )

                val flags = AppSettings.getConnectionFlags(this@ZenVpnService)
                val enableFragment = flags.enableFragment
                if (enableFragment) LogCollector.i(TAG, "Aggressive fragment ENABLED — adding tls.fragment")
                if (flags.enableDpiBypass) LogCollector.i(TAG, "DPI Bypass ENABLED — raw TLS + ciphers + fragment")
                val pool = currentPool
                LogCollector.i(TAG, "Generating sing-box config for ${targetServer.name} (fragment=$enableFragment, dpiBypass=${flags.enableDpiBypass}, pool=${pool.size})...")
                // DoH bootstrap + tunnel DNS provider (fail-open; cached).
                val dnsProv = DnsBootstrap.tunnelProvider(this@ZenVpnService)
                val dialProvs = listOf(dnsProv)
                // Item A revision: tiered, NEVER fail-closed. doh_ok /
                // tainted / passthrough counted per connect below.
                val tierCounts = mutableMapOf<DnsBootstrap.DnsTier, Int>()
                suspend fun resolveVpn(s: SingBoxManager.VpnServer): SingBoxManager.VpnServer {
                    if (DnsBootstrap.isIpLiteral(s.address)) return s
                    val r = DnsBootstrap.resolveHostTiered(s.address, dialProvs, this@ZenVpnService)
                    tierCounts[r.tier] = (tierCounts[r.tier] ?: 0) + 1
                    return s.copy(address = r.address)
                }
                val resolvedTarget = resolveVpn(targetServer)
                val resolvedPool = coroutineScope {
                    pool.map { s -> async { resolveVpn(s) } }.awaitAll()
                }
                LogCollector.i(TAG, "bootstrap tiers: doh_ok=${tierCounts[DnsBootstrap.DnsTier.DOH_OK] ?: 0} tainted=${tierCounts[DnsBootstrap.DnsTier.SYSTEM_TAINTED] ?: 0} passthrough=${tierCounts[DnsBootstrap.DnsTier.PASSTHROUGH] ?: 0}")
                // Pool contract (always-manual): every config carries the
                // proven pool as an in-tunnel urltest group (silent
                // core-owned failover for survival).
                val effPool = resolvedPool
                // Item 1: currentPool is the RESOLVED source the config was
                // built from — the core's live tags embed resolved addresses,
                // so matching them against unresolved intent hostnames could
                // never hit and the notification stuck on the launch server.
                currentPool = listOf(resolvedTarget) + effPool
                val fakeIp = try { SingBoxManager.isFakeDnsEnabled(this@ZenVpnService) } catch (_: Exception) { true }
                // Hidden delivery (TunnelProxy): a loopback listener on the
                // core so the app's OWN worker fetches ride the tunnel when the
                // operator blocks the direct path (see TunnelProxy). If the
                // extra inbound is what breaks startup, the retry below runs
                // without it — a VPN that connects matters more than the
                // hidden channel.
                val hiddenPort = TunnelProxy.allocatePort()
                LogCollector.i(TAG, "Starting sing-box (libbox)...")
                var hiddenOk = false
                try {
                    val cfg = singBoxManager!!.generateConfig(
                        resolvedTarget, enableFragment, effPool, flags.enableDpiBypass, dnsProv,
                        autoPool = false, enableFakeIp = fakeIp, hiddenProxyPort = hiddenPort)
                    singBoxManager!!.start(cfg, this@ZenVpnService)
                    hiddenOk = hiddenPort > 0
                } catch (eH: Exception) {
                    if (hiddenPort <= 0) throw eH
                    LogCollector.w(TAG, "start failed WITH hidden-proxy inbound (${eH.message}) — retrying without it")
                    val cfg = singBoxManager!!.generateConfig(
                        resolvedTarget, enableFragment, effPool, flags.enableDpiBypass, dnsProv,
                        autoPool = false, enableFakeIp = fakeIp, hiddenProxyPort = 0)
                    singBoxManager!!.start(cfg, this@ZenVpnService)
                }
                if (hiddenOk) TunnelProxy.setUp(hiddenPort) else TunnelProxy.setDown()
                TunnelProbeBridge.attach(singBoxManager!!.currentRunner())
                LogCollector.resetFakeipHits()

                launch(Dispatchers.Main) {
                    updateNotification("Connected — ${notifyLabel(targetServer)}")
                }
                broadcastStatus("connected", notifyLabel(targetServer))
                LogCollector.i(TAG, "VPN CONNECTED: ${notifyLabel(targetServer)}")
                startWatchdog()
                // Notification sync with the CORE's live pick: the urltest pool
                // hot-switches inside the tunnel. Tags are stableTag hashes
                // (NOT p<id>), so match EXACTLY against the pool — the old
                // fuzzy match printed raw hashes. Rapid picks are debounced
                // (1.5s) so the notification never flaps/lags.
                launch {
                    singBoxManager?.currentRunner()?.let { r ->
                        var last: String? = r.selectedTag.value
                        r.selectedTag.collect { tag ->
                            if (tag == null || tag == last) return@collect
                            last = tag
                            val member = currentPool.firstOrNull { SingBoxManager.stableTag(it) == tag }
                            val pretty = member?.let { notifyLabel(it) } ?: return@collect
                            notifyDebounce?.cancel()
                            notifyDebounce = serviceScope.launch {
                                kotlinx.coroutines.delay(1500)
                                launch(Dispatchers.Main) { updateNotification("Connected — $pretty") }
                                LogCollector.i(TAG, "notification synced to core pick: $pretty")
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "VPN start failed", e)
                LogCollector.e(TAG, "VPN start FAILED: ${e.message}", e)
                broadcastStatus("failed", e.message ?: "Unknown error")
                stopVpn()
            }
        }
    }

    private fun stopVpn() {
        Log.i(TAG, "stopVpn")
        // Kill hidden delivery FIRST: the listener dies with the core, and a
        // fetch that raced it would otherwise sit on a dead loopback port.
        TunnelProxy.setDown()
        try { notifyDebounce?.cancel() } catch (_: Exception) {}
        notifyDebounce = null
        synchronized(vpnLock) {
            if (vpnJob == null) {
                LogCollector.w(TAG, "stopVpn: already stopped — ignoring")
                broadcastStatus("disconnected", "Disconnected")
                stopForegroundCompat()
                stopSelf()
                return
            }
            LogCollector.i(TAG, "Stopping VPN...")
            vpnJob?.cancel()
            vpnJob = null
            currentPool = emptyList()
            stopWatchdog()
        }
        // RC-02: use teardownScope so cleanup survives serviceScope.cancel() from onDestroy
        teardownScope.launch {
            // Cloud usage: flush unsent window before engine stops (best-effort).
            try {
                val mgr = singBoxManager
                val st = try { mgr?.tunnelStatusFlow()?.value } catch (_: Exception) { null }
                if (st != null && sentUp >= 0) {
                    val du = (st.upTotal - sentUp).coerceAtLeast(0)
                    val dd = (st.downTotal - sentDown).coerceAtLeast(0)
                    if (du > 0 || dd > 0) {
                        try { com.zenmax.vpn.cloud.ConfigCloud.sendUsage(applicationContext, du, dd) } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) { }
            finally { usageTick = 0; sentUp = -1; sentDown = -1 }
            stopEngine()
            broadcastStatus("disconnected", "Disconnected")
            stopForegroundCompat()
            stopSelf()
            LogCollector.i(TAG, "VPN fully stopped")
        }
    }

    /**
     * Synchronous teardown for onDestroy() — must NOT relaunch coroutines on a
     * scope that is about to be cancelled (the old code raced here: onDestroy →
     * stopVpn() launch(Dispatchers.IO) → scope.cancel() killed the cleanup
     * mid-flight, leaving libbox running with a dead service reference).
     */
    private fun stopVpnSync() {
        Log.i(TAG, "stopVpnSync")
        TunnelProxy.setDown()
        vpnJob?.cancel()
        vpnJob = null
        stopWatchdog()
        try {
            singBoxManager?.runnerStopBlocking()
            TunnelProbeBridge.attach(null)
        } catch (e: Exception) {
            Log.e(TAG, "stopVpnSync error", e)
            LogCollector.e(TAG, "stopVpnSync error: ${e.message}")
        }
    }

    private suspend fun stopEngine() {
        try { singBoxManager?.stop() } catch (e: Exception) { Log.e(TAG, "stop sing-box", e) }
        try {
            val mappings = LogCollector.drainFakeipHits()
            if (mappings > 0) LogCollector.i(TAG, "FakeDNS mappings this session: $mappings")
        } catch (_: Exception) {}
        try { TunnelProbeBridge.detach(singBoxManager?.currentRunner()) } catch (_: Exception) {}
        TunnelProbeBridge.attach(null)
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun intentToServer(intent: Intent): SingBoxManager.VpnServer? {
        val json = intent.getStringExtra(EXTRA_SERVER_JSON) ?: return null
        return try {
            val s = SingBoxManager.VpnServer.fromJson(org.json.JSONObject(json))
            if (s.address.isEmpty()) null else s
        } catch (e: Exception) {
            LogCollector.e(TAG, "Failed to parse server JSON: ${e.message}")
            null
        }
    }

    private fun intentToPool(intent: Intent): List<SingBoxManager.VpnServer> {
        val json = intent.getStringExtra(EXTRA_SERVERS_POOL_JSON) ?: return emptyList()
        return try {
            val arr = org.json.JSONArray(json)
            (0 until arr.length()).mapNotNull { i ->
                try {
                    val s = SingBoxManager.VpnServer.fromJson(arr.getJSONObject(i))
                    if (s.address.isEmpty()) null else s
                } catch (_: Exception) { null }
            }
        } catch (e: Exception) {
            LogCollector.e(TAG, "Failed to parse pool JSON: ${e.message}")
            emptyList()
        }
    }

    /**
     * Hot-swap the live tunnel to [server] without dropping the TUN.
     * Reloads the engine IN PLACE with the given pool (cross-sub switches
     * keep the same TUN fd — ~1s, no VPN icon drop). Falls back to a full
     * stop+start when reload fails or the engine isn't running.
     */
    private fun switchServer(server: SingBoxManager.VpnServer?, pool: List<SingBoxManager.VpnServer>) {
        if (server == null) {
            LogCollector.w(TAG, "SWITCH ignored — server null (parse failed)")
            return
        }
        // Always clean reconnect — no hot-swap. One bad outbound never breaks others.
        // vpnJob is a one-shot launch (completes after start), so isActive is NOT a reliable
        // "VPN running" check — use actual engine state. Always stop first to avoid "Already running".
        val wasRunning = singBoxManager?.isRunning() == true
        LogCollector.i(TAG, "SWITCH to ${notifyLabel(server)} (${server.address}) wasRunning=$wasRunning pool=${pool.size}")
        broadcastStatus("switching", notifyLabel(server))
        updateNotification("Switching to ${notifyLabel(server)}...")
        switchJob?.cancel()
        switchJob = serviceScope.launch(Dispatchers.IO) {
            // Path 1: reload in place (TUN kept, ~1s). Needs a running engine.
            if (wasRunning || singBoxManager?.isRunning() == true) {
                try {
                    val flags = AppSettings.getConnectionFlags(this@ZenVpnService)
                    val effPool = pool.ifEmpty { listOf(server) }
                    // DoH bootstrap + tunnel DNS provider (cached hits are instant; keeps switch ~1s).
                    val dnsProvSw = DnsBootstrap.tunnelProvider(this@ZenVpnService)
                    val tierCountsSw = mutableMapOf<DnsBootstrap.DnsTier, Int>()
                    suspend fun resolveSw(s: SingBoxManager.VpnServer): SingBoxManager.VpnServer {
                        if (DnsBootstrap.isIpLiteral(s.address)) return s
                        val r = DnsBootstrap.resolveHostTiered(s.address, listOf(dnsProvSw), this@ZenVpnService)
                        tierCountsSw[r.tier] = (tierCountsSw[r.tier] ?: 0) + 1
                        return s.copy(address = r.address)
                    }
                    val resolvedSwTarget = resolveSw(server)
                    val resolvedSwPool = coroutineScope { effPool.map { s -> async { resolveSw(s) } }.awaitAll() }
                    LogCollector.i(TAG, "switch bootstrap tiers: doh_ok=${tierCountsSw[DnsBootstrap.DnsTier.DOH_OK] ?: 0} tainted=${tierCountsSw[DnsBootstrap.DnsTier.SYSTEM_TAINTED] ?: 0} passthrough=${tierCountsSw[DnsBootstrap.DnsTier.PASSTHROUGH] ?: 0}")
                    val fakeIpSw = try { SingBoxManager.isFakeDnsEnabled(this@ZenVpnService) } catch (_: Exception) { true }
                    // Hidden delivery follows the live core across a hot-swap.
                    val hiddenPortSw = TunnelProxy.allocatePort()
                    val config = singBoxManager!!.generateConfig(
                        resolvedSwTarget, flags.enableFragment, resolvedSwPool,
                        flags.enableDpiBypass, dnsProvSw, autoPool = false, enableFakeIp = fakeIpSw,
                        hiddenProxyPort = hiddenPortSw)
                    val res = singBoxManager!!.reload(config)
                    if (res.isSuccess) {
                        if (hiddenPortSw > 0) TunnelProxy.setUp(hiddenPortSw) else TunnelProxy.setDown()
                        // Item 1: store what the config was built from
                        // (resolved), not the raw intent pool.
                        currentPool = listOf(resolvedSwTarget) + resolvedSwPool
                        LogCollector.i(TAG, "SWITCH reloaded in place, TUN kept (pool=${effPool.size})")
                        launch(Dispatchers.Main) { updateNotification("Connected — ${notifyLabel(server)}") }
                        broadcastStatus("connected", notifyLabel(server))
                        return@launch
                    }
                    LogCollector.w(TAG, "SWITCH reload failed (${res.exceptionOrNull()?.message}) — clean reconnect")
                } catch (e: Exception) {
                    LogCollector.w(TAG, "SWITCH reload threw (${e.message}) — clean reconnect")
                }
                // Path 2 (fallback): clean reconnect. For switch we MUST NOT
                // call stopVpn() — it does stopSelf() and kills the service
                // before the new start. Do engine-only stop.
                LogCollector.i(TAG, "SWITCH — stopping engine only (keep service alive)")
                // Cancel the old vpnJob without tearing down the service
                synchronized(vpnLock) {
                    vpnJob?.cancel()
                    vpnJob = null
                }
                try { singBoxManager?.stop() } catch (e: Exception) { LogCollector.w(TAG, "stop engine: ${e.message}") }
                // Wait for engine to actually stop
                var waited = 0
                while (singBoxManager?.isRunning() == true && waited < 1500) {
                    kotlinx.coroutines.delay(100)
                    waited += 100
                }
                if (singBoxManager?.isRunning() == true) {
                    LogCollector.w(TAG, "Engine still running after ${waited}ms — forcing runner stop")
                    try { singBoxManager?.runnerStopBlocking() } catch (_: Exception) {}
                    kotlinx.coroutines.delay(200)
                }
                LogCollector.i(TAG, "Engine stopped after ${waited}ms, starting new server")
            } else {
                LogCollector.i(TAG, "SWITCH — no engine to stop, starting fresh")
            }
            currentPool = pool
            startVpn(server)
        }
    }

    // ------------------------------------------------------------------
    // Watchdog: frozen engine totals => suspect dead tunnel.
    // ------------------------------------------------------------------

    private var watchdogJob: Job? = null
    @Volatile private var tunnelBornMs = 0L
    private var usageTick = 0
    private var sentUp = -1L
    private var sentDown = -1L

    // ── Push-based death detection (3-5s) ─────────────────────────────
    // The legacy 15s-pull watchdog below stays as fallback. This collector
    // listens to the core's PUSHED connStats/status instead of pulling:
    // a death wave (fast-dying connections) inside a 5s window = suspect
    // in seconds, not a minute. Frozen totals WITHOUT a wave = idle user,
    // never suspect, no log spam. Shared 90s cooldown across both paths.
    private var pushJob: Job? = null
    @Volatile private var lastSuspectMs = 0L
    @Volatile private var pushLastMoveMs = 0L
    private data class ConnSample(val t: Long, val failed: Long, val closed: Long, val bytes: Long)

    /**
     * Shared suspect gate (push + legacy fallback). 90s cooldown: at most
     * one suspect per window, so a flapping tunnel can't spam chains.
     * Same broadcast as before — Navigation needs no change to listen.
     */
    private fun emitSuspect(src: String, detail: String): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastSuspectMs < SUSPECT_COOLDOWN_MS) return false
        lastSuspectMs = now
        LogCollector.w(TAG, "Suspect ($src): $detail — broadcast watchdog_suspect")
        broadcastStatus("watchdog_suspect", "")
        return true
    }

    private fun startPushCollector() {
        pushJob?.cancel()
        pushJob = serviceScope.launch(Dispatchers.IO) {
            val mgr = singBoxManager ?: return@launch
            if (mgr.isRunning() != true) return@launch
            val runner = mgr.currentRunner() ?: return@launch
            LogCollector.i(TAG, "PushCollector live — 5s death-wave window")
            // Traffic-movement tracker: any totals change = the tunnel carried
            // traffic at least once (distinguishes dead from idle).
            launch {
                var lastUp = -1L
                var lastDown = -1L
                try {
                    runner.status.collect { st ->
                        if (st == null) return@collect
                        if (lastUp >= 0 && (st.upTotal != lastUp || st.downTotal != lastDown)) {
                            pushLastMoveMs = System.currentTimeMillis()
                        }
                        lastUp = st.upTotal
                        lastDown = st.downTotal
                    }
                } catch (_: Exception) { }
            }
            // Death-wave tracker: deltas inside a rolling 5s window.
            val window = ArrayDeque<ConnSample>()
            try {
                runner.connStats.collect { cs ->
                    if (cs == null) return@collect
                    val now = System.currentTimeMillis()
                    window.addLast(ConnSample(now, cs.failedFast, cs.closed, cs.bytes))
                    while (window.isNotEmpty() && now - window.first().t > 5_000) window.removeFirst()
                    if (window.size < 2) return@collect
                    val first = window.first()
                    val dFailed = cs.failedFast - first.failed
                    val dClosed = cs.closed - first.closed
                    val dBytes = cs.bytes - first.bytes
                    // Conservative anti-flap gate (ALL required):
                    //  - a real wave: >=4 fast deaths, or >=8 closes with ~0 bytes
                    //    (a single fail is NEVER enough)
                    //  - the tunnel had traffic before (or is still young —
                    //    stillborn tunnels never moved anything yet)
                    // Frozen totals alone (no wave) = idle, hands off.
                    val wave = dFailed >= 4 || (dClosed >= 8 && dBytes <= 8_192)
                    if (!wave) return@collect
                    val tunnelYoung = now - tunnelBornMs < 180_000
                    if (pushLastMoveMs == 0L && !tunnelYoung) return@collect
                    emitSuspect("push", "death wave failedΔ=$dFailed closedΔ=$dClosed bytesΔ=$dBytes")
                }
            } catch (_: Exception) { }
        }
    }

    /** Started after every successful connect; stopped with the tunnel. */
    private fun startWatchdog() {
        watchdogJob?.cancel()
        tunnelBornMs = System.currentTimeMillis()
        pushLastMoveMs = 0L
        startPushCollector()
        watchdogJob = serviceScope.launch(Dispatchers.IO) {
            var lastUp = -1L
            var lastDown = -1L
            var lastMoveMs = 0L
            var loggedAvail: Boolean? = null
            var prevFailedFast = -1L
            var prevClosed = -1L
            var prevConnBytes = -1L
            var prevOpened = -1L
            var loggedConn = false
            while (isActive) {
                delay(15_000)
                val mgr = singBoxManager ?: break
                if (mgr.isRunning() != true) break
                val st = try { mgr.tunnelStatusFlow()?.value } catch (_: Exception) { null }
                if (st == null) continue
                // Cloud usage: report deltas every ~5min while tunnel is up.
                // Fire-and-forget, best-effort; 403 (blocked) just stops future sends.
                // Baseline (sentUp/sentDown) only moves when a report goes out,
                // so the delta always covers the full window, not one 15s tick.
                try {
                    usageTick++
                    if (usageTick % 20 == 0) {
                        if (sentUp < 0) { sentUp = st.upTotal; sentDown = st.downTotal }
                        val du = (st.upTotal - sentUp).coerceAtLeast(0)
                        val dd = (st.downTotal - sentDown).coerceAtLeast(0)
                        if (du > 0 || dd > 0) {
                            sentUp = st.upTotal; sentDown = st.downTotal
                            val ctx = applicationContext
                            serviceScope.launch(Dispatchers.IO) {
                                try { com.zenmax.vpn.cloud.ConfigCloud.sendUsage(ctx, du, dd) } catch (_: Exception) {}
                            }
                        }
                    }
                } catch (_: Exception) { }
                // Brain mid-tunnel check every ~30min (tick 15s x 120): explicit
                // deny tears the tunnel down with a Persian broadcast; transport
                // failure = fail-open, tunnel lives.
                try {
                    if (usageTick % 120 == 0 && usageTick > 0) {
                        val ctx = applicationContext
                        serviceScope.launch(Dispatchers.IO) {
                            try {
                                val verdict = com.zenmax.vpn.cloud.BrainCheck.check(ctx)
                                try { com.zenmax.vpn.cloud.BrainCache.save(ctx, verdict) } catch (_: Exception) {}
                                if (!verdict.allow) {
                                    LogCollector.w(TAG, "mid-tunnel brain deny (${verdict.reason}) — stopping")
                                    broadcastStatus("brain_blocked", verdict.reason)
                                    stopVpn()
                                }
                            } catch (_: Exception) { }
                        }
                    }
                } catch (_: Exception) { }
                if (loggedAvail == null) {
                    loggedAvail = st.trafficAvailable
                    LogCollector.i(TAG, "Watchdog live — trafficAvailable=${st.trafficAvailable}")
                }
                // Death wave (Connections API): several fast-dying closes in
                // one tick = the tunnel is failing NOW, no 45s wait. Same
                // cooldown as the freeze path. Needs prior traffic (else idle).
                val csTick = try { mgr.connStatsFlow()?.value } catch (_: Exception) { null }
                try {
                    val cs = csTick
                    if (cs != null) {
                        if (!loggedConn) {
                            loggedConn = true
                            LogCollector.i(TAG, "Watchdog live — connection events flowing")
                        }
                        // Stillborn hole: a tunnel that NEVER carried traffic has
                        // lastMoveMs==0, so the wave below never fired on dead-
                        // on-arrival tunnels. Young tunnels (<3min) with failing
                        // dials are stillborn, not idle — suspect them too.
                        val tunnelYoung = System.currentTimeMillis() - tunnelBornMs < 180_000
                        if (prevFailedFast >= 0 && (lastMoveMs != 0L || tunnelYoung)) {
                            val dFailed = cs.failedFast - prevFailedFast
                            val dClosed = cs.closed - prevClosed
                            val dBytes = cs.bytes - prevConnBytes
                            if (dFailed >= 5 || (dClosed >= 10 && dBytes <= 0)) {
                                emitSuspect("watchdog-wave", "death wave (fast=$dFailed closed=$dClosed bytes=$dBytes)")
                            }
                        }
                        prevFailedFast = cs.failedFast
                        prevClosed = cs.closed
                        prevConnBytes = cs.bytes
                        prevOpened = cs.opened
                    }
                } catch (_: Exception) {}
                // 3.1: trafficAvailable=false must NOT kill this loop (the old
                // `break` ended usage/brain/wave forever on forked cores) —
                // skip the freeze rule this tick, keep everything else alive.
                if (!st.trafficAvailable) continue
                val now = System.currentTimeMillis()
                // 3.3: trickle is not movement. A few keepalive bytes must not
                // reset the freeze timer — only a real chunk (>8KB/tick) or a
                // newly opened connection counts. Baselines still track so a
                // slow bleed eventually trips the byte gate honestly.
                val dTickBytes = if (lastUp >= 0) {
                    (st.upTotal - lastUp).coerceAtLeast(0) + (st.downTotal - lastDown).coerceAtLeast(0)
                } else 0L
                val dTickOpened = if (csTick != null && prevOpened >= 0) {
                    (csTick.opened - prevOpened).coerceAtLeast(0)
                } else 0L
                lastUp = st.upTotal
                lastDown = st.downTotal
                if (dTickBytes > 8 * 1024 || dTickOpened > 0) {
                    lastMoveMs = now
                    prevOpened = csTick?.opened ?: prevOpened
                    continue
                }
                prevOpened = csTick?.opened ?: prevOpened
                // Frozen. Never had traffic = idle user, not a dead tunnel.
                // The old idle death probe (core health ping on idle) was
                // REMOVED per user rule: no background ping on a timer or on
                // idle. An idle tunnel is simply left alone.
                if (lastMoveMs == 0L) {
                    continue
                }
                if (now - lastMoveMs > 45_000) {
                    emitSuspect("watchdog-freeze", "totals frozen ${now - lastMoveMs}ms")
                }
            }
        }
    }

    private fun stopWatchdog() {
        try { watchdogJob?.cancel() } catch (_: Exception) {}
        watchdogJob = null
        try { pushJob?.cancel() } catch (_: Exception) {}
        pushJob = null
    }

    private fun broadcastStatus(status: String, message: String) {
        sendBroadcast(Intent(BROADCAST_STATUS).apply {
            putExtra(EXTRA_STATUS, status)
            putExtra(EXTRA_MESSAGE, message)
            setPackage(packageName)
        })
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(android.app.NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = android.app.NotificationChannel(
                CHANNEL_ID, "ZenMax VPN", android.app.NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "VPN connection status"
                enableVibration(false)
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
            LogCollector.i(TAG, "Notification channel created")
        }
    }

    private fun buildNotification(text: String): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, com.zenmax.vpn.MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return androidx.core.app.NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("ZenMax VPN")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .setVisibility(androidx.core.app.NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(androidx.core.app.NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun startForegroundWithNotification(text: String) {
        val notification = buildNotification(text)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                @Suppress("DEPRECATION")
                startForeground(NOTIFICATION_ID, notification)
            }
            LogCollector.i(TAG, "startForeground OK (type=specialUse)")
        } catch (e: SecurityException) {
            Log.w(TAG, "startForeground SecurityException", e)
            LogCollector.e(TAG, "startForeground SecurityException: ${e.message}")
            try {
                @Suppress("DEPRECATION")
                startForeground(NOTIFICATION_ID, notification)
                LogCollector.i(TAG, "startForeground OK (fallback without type)")
            } catch (e2: Exception) {
                Log.e(TAG, "All startForeground attempts failed", e2)
                LogCollector.e(TAG, "All startForeground attempts FAILED: ${e2.message}")
                broadcastStatus("failed", "Cannot start VPN foreground service")
            }
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            LogCollector.e(TAG, "startForeground failed: ${e.message}")
            broadcastStatus("failed", e.message ?: "Failed to start VPN foreground service")
        }
    }

    @Suppress("DEPRECATION")
    private fun updateNotification(text: String) {
        // Foreground service notifications are exempt from POST_NOTIFICATIONS on Android 13+;
        // skipping the update left the notification stuck on "Connecting..." causing sync drift.
        try {
            val nm = getSystemService(android.app.NotificationManager::class.java)
            nm.notify(NOTIFICATION_ID, buildNotification(text))
        } catch (e: SecurityException) {
            LogCollector.w(TAG, "notify SecurityException: ${e.message}")
            // Fallback: try updating via startForeground again
            try { startForeground(NOTIFICATION_ID, buildNotification(text)) } catch (_: Exception) {}
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }
}
