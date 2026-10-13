package com.zenmax.vpn.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.List
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zenmax.vpn.data.isAliveFresh
import com.zenmax.vpn.data.isFakeInfo
import com.zenmax.vpn.log.LogCollector
import com.zenmax.vpn.viewmodel.ProfilesViewModel
import com.zenmax.vpn.viewmodel.ServersViewModel
import com.zenmax.vpn.viewmodel.VpnViewModel
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.zenmax.vpn.ZenMaxApplication

sealed class Screen(val route: String, val label: String, val icon: ImageVector, val selectedIcon: ImageVector) {
    data object Home : Screen("home", "Home", Icons.Outlined.Home, Icons.Filled.Home)
    data object Profiles : Screen("profiles", "Profiles", Icons.Outlined.List, Icons.Filled.List)
    data object Servers : Screen("servers", "Servers", Icons.Outlined.List, Icons.Filled.List)
    data object Logs : Screen("logs", "Logs", Icons.Outlined.Info, Icons.Filled.Info)
    data object Settings : Screen("settings", "Settings", Icons.Outlined.Settings, Icons.Filled.Settings)
}

val bottomNavItems = listOf(Screen.Home, Screen.Profiles, Screen.Logs, Screen.Settings)

@Composable
fun NavigationRoot(app: ZenMaxApplication) {
    val navController = rememberNavController()
    val ctx = LocalContext.current
    // Cloud operator gate: first run (or operator reset) forces the Persian
    // picker BEFORE Home. Synced flag persists in the same prefs.
    var cloudReady by remember {
        mutableStateOf(
            ctx.getSharedPreferences(com.zenmax.vpn.ui.AppSettings.PREFS, android.content.Context.MODE_PRIVATE)
                .getBoolean("cloud_operator_synced", false)
        )
    }
    if (!cloudReady) {
        com.zenmax.vpn.ui.OperatorPickerScreen(
            onOperatorSynced = { _, _ -> },
            onDismiss = {
                ctx.getSharedPreferences(com.zenmax.vpn.ui.AppSettings.PREFS, android.content.Context.MODE_PRIVATE)
                    .edit().putBoolean("cloud_operator_synced", true).apply()
                cloudReady = true
            }
        )
        return
    }
    val vpnVm: VpnViewModel = viewModel()
    val serversVm: ServersViewModel = viewModel()
    val profilesVm: ProfilesViewModel = viewModel()
    val vpnState by vpnVm.state.collectAsState()
    val isConnected = vpnState is VpnViewModel.VpnState.Connected
    val servers by serversVm.servers.collectAsState()
    val profiles by profilesVm.profiles.collectAsState()
    val probingIds by profilesVm.probingProfileIds.collectAsState()
    var isAutoEnabled by remember { mutableStateOf(com.zenmax.vpn.ui.AppSettings.isAutoConnectEnabled(ctx)) }
    // Keep isAutoEnabled reactive — STRONG ref via DisposableEffect (fixes WeakReference GC bug)
    androidx.compose.runtime.DisposableEffect(ctx) {
        val prefs = ctx.getSharedPreferences(com.zenmax.vpn.ui.AppSettings.PREFS, android.content.Context.MODE_PRIVATE)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == com.zenmax.vpn.ui.AppSettings.KEY_AUTO_CONNECT) {
                isAutoEnabled = com.zenmax.vpn.ui.AppSettings.isAutoConnectEnabled(ctx)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        isAutoEnabled = com.zenmax.vpn.ui.AppSettings.isAutoConnectEnabled(ctx)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    // CRITICAL: attach vpnVm so ServersViewModel.selectServer() can hot-swap
    // from ANY tab — without this, vpnVm is null and hot-swap silently skips.
    // Item 3: attach profilesVm too so auto-connect joins probe teardown.
    LaunchedEffect(vpnVm) { serversVm.attachVpnViewModel(vpnVm); serversVm.attachProfilesVm(profilesVm) }

    // ── Auto-probe (scenarios 1 & 3 + guard 6) ──────────────────────
    //  1: VPN ON + Auto OFF->ON  => auto test active profile
    //  3: VPN OFF->ON + Auto ON  => auto test active profile
    //  2: VPN OFF + Auto OFF->ON => NO test (just be ready)
    //  6: guard — skip if already probing that profile
    val activeProfile = profiles.firstOrNull { it.isEnabled } ?: profiles.firstOrNull()
    var prevAuto by remember { mutableStateOf(isAutoEnabled) }
    var prevConnected by remember { mutableStateOf(isConnected) }
    LaunchedEffect(isAutoEnabled, isConnected, activeProfile?.id) {
        val active = activeProfile
        val wasAuto = prevAuto
        val wasConnected = prevConnected
        // update prev for next run before early returns (so transitions are not lost)
        prevAuto = isAutoEnabled
        prevConnected = isConnected
        if (active == null) return@LaunchedEffect
        if (probingIds.contains(active.id)) {
            LogCollector.i("AutoProbe", "Guard 6: already probing ${active.name} — skip auto-probe")
            return@LaunchedEffect
        }
        // Fresh results (<30s since last probe start) — skip, avoids a second
        // full probe right after an auto-probe auto-connected us. Item 3: a
        // cut-short fill leaves the basket low, so the post-connect fill is
        // only skipped when the basket is already healthy.
        val basketCount = servers.count { it.latencyMs > 0 && !it.isFakeInfo() }
        if (basketCount >= ProfilesViewModel.BASKET_MIN && System.currentTimeMillis() - profilesVm.lastProbeStartMs < 10_000) {
            LogCollector.i("AutoProbe", "Fresh probe (<30s) — skip auto-probe for ${active.name}")
            return@LaunchedEffect
        }
        // Scenario 1: Auto OFF->ON while VPN already Connected
        if (!wasAuto && isAutoEnabled && isConnected) {
            LogCollector.i("AutoProbe", "Scenario 1: Auto ON while VPN Connected")
            profilesVm.ensureCoverage("scenario-1")
            return@LaunchedEffect
        }
        // Scenario 3: VPN OFF->ON while Auto ON (also the post-connect fill)
        if (!wasConnected && isConnected && isAutoEnabled) {
            LogCollector.i("AutoProbe", "Scenario 3: VPN Connected with Auto ON")
            profilesVm.ensureCoverage("scenario-3")
        }
    }

    // Auto-connect: verified auto-probe target while the tunnel is DOWN.
    // First-run fix — previously nothing ever started the VPN after an
    // auto-probe found its winner while disconnected (user had to tap).
    // NOTE: while CONNECTED the core-side urltest pool owns switching —
    // app-level selectServer here would trigger a clean-reconnect teardown
    // (the exact drop the pool exists to avoid). So live arrivals only clear.
    val autoTarget by profilesVm.autoTarget.collectAsState()
    LaunchedEffect(autoTarget, vpnState, isAutoEnabled) {
        val t = autoTarget ?: return@LaunchedEffect
        if (!isAutoEnabled) return@LaunchedEffect
        if (!com.zenmax.vpn.ui.AppSettings.isAutoConnectEnabled(ctx)) return@LaunchedEffect
        if (vpnState is VpnViewModel.VpnState.Connected || vpnState is VpnViewModel.VpnState.Switching) {
            profilesVm.clearAutoTarget()
            // Cross-sub rescue: selected is dead/stale and a verified winner
            // (possibly from another sub) arrived -> select + reload in place
            // (TUN kept, ~1s). Healthy selected -> core pool owns it, unless
            // the winner is better-REAL (margin + cooldown) -> reload anyway.
            val nowA = System.currentTimeMillis()
            val sel = servers.firstOrNull { it.isSelected }
            if (sel != null && sel.isAliveFresh(nowA)) {
                val w = servers.firstOrNull { it.id == t.id }
                if (w != null && w.isAliveFresh(nowA) && (sel.latencyMs - w.latencyMs) >= 40 &&
                    nowA - serversVm.lastSwitchMs > 60_000
                ) {
                    LogCollector.i("AutoSwap", "better-real ${w.name} (${w.latencyMs}ms) vs ${sel.name} (${sel.latencyMs}ms) — reload")
                    serversVm.selectServer(t, isAuto = true)
                    return@LaunchedEffect
                }
                LogCollector.i("AutoSwap", "Auto-target arrived while live — core pool owns switching, no app switch")
                return@LaunchedEffect
            }
            LogCollector.i("AutoSwap", "Auto-target arrived, selected dead/stale — rescue via reload to ${t.name}")
            serversVm.selectServer(t, isAuto = true)
            return@LaunchedEffect
        }
        // Tunnel in flight — keep the target, settle on next state change.
        if (vpnState is VpnViewModel.VpnState.Connecting || vpnState is VpnViewModel.VpnState.Disconnecting) return@LaunchedEffect
        // Item 9: user just killed the tunnel — don't resurrect for a minute.
        // Item 1: an explicit connect tap newer than the disconnect is a
        // fresh request, not a resurrection — it bypasses the quiet window.
        if (System.currentTimeMillis() - vpnVm.lastUserDisconnectMs < 60_000 &&
            vpnVm.lastUserDisconnectMs > vpnVm.lastUserConnectTapMs) {
            LogCollector.i("AutoSwap", "auto-start suppressed — recent user disconnect")
            return@LaunchedEffect
        }
        profilesVm.clearAutoTarget()
        serversVm.selectServer(t, isAuto = true) // DB always follows the verified winner
        if (android.net.VpnService.prepare(ctx) != null) return@LaunchedEffect // no VPN permission yet — user taps once
        if (!vpnVm.canAct()) return@LaunchedEffect
        // OOM guard: the winner may arrive mid-probe (early/rate lane) while
        // 3 probe cores run. VPN engine + 3 cores = 4 engines -> LMK kill
        // ("app exits" on first connect, manual retry works). Winner is
        // verified + persisted, so stop the bulk before starting the tunnel.
        LogCollector.i("AutoSwap", "Auto-starting VPN to verified ${t.name} — stopping bulk probe first")
        try { profilesVm.cancelProbe() } catch (_: Exception) {}
        serversVm.connectToServer(t)
    }
    // Manual post-connect check: REMOVED per user rule — a manual tunnel
    // lives until the user kills it. No verify, no auto-drop, no Toast.
    // (Single-card tests still score/display; they never touch the tunnel.)
    // Watchdog retry flag: a dead-tunnel signal blocked by a running fill
    // bumps this; the effect below re-checks once in 15s. A local suspend
    // fun can't launch coroutines itself on this toolchain, so the retry
    // lives in a LaunchedEffect, not inside confirmCurrentAndChain.
    var watchdogRetryNonce by remember { mutableStateOf(0) }
    // App-side chain cooldown (90s, mirrors the service gate): one chain per
    // window, no flap-chains on a flapping tunnel.
    var lastChainMs by remember { mutableStateOf(0L) }
    // Watchdog: service suspects a dead tunnel (push death-wave in ~3-5s, or
    // legacy frozen-totals fallback). Decision order:
    //  1. core-side fast path — did sing-box already re-pick inside the pool?
    //     If so, only sync UI, NEVER app-switch over it.
    //  2. verify the active node on the isolated lane (useVerify). Success or
    //     timeout-ambiguous = stand down (prefer false negatives). Only a
    //     clean fail (card latency 0) proceeds.
    //  3. instant switch to the verified standby (reload in place, ~1s), then
    //     repair the pool in the background.
    //  4. full fallback (whole pool dead): chain a multi-sub probe as before.
    // Manual picks stick: inside MANUAL_COOLDOWN after an explicit user tap,
    // Auto never overrides.
    suspend fun confirmCurrentAndChain(src: String, suspectAtMs: Long = 0L) {
        if (!isAutoEnabled || !com.zenmax.vpn.ui.AppSettings.isAutoConnectEnabled(ctx)) return
        if (vpnVm.state.value !is VpnViewModel.VpnState.Connected) return
        val nowC = System.currentTimeMillis()
        if (nowC - lastChainMs < 90_000) {
            LogCollector.i("Watchdog", "confirm ($src) in cooldown — skip")
            return
        }
        if (nowC - serversVm.lastManualTapMs < ServersViewModel.MANUAL_COOLDOWN_MS) {
            LogCollector.i("Watchdog", "confirm ($src) skipped — recent manual pick sticks")
            return
        }
        if (profilesVm.probingProfileIds.value.isNotEmpty()) {
            if (!src.endsWith("-retry")) {
                LogCollector.i("Watchdog", "confirm ($src) blocked — probe running, retry in 15s")
                watchdogRetryNonce++
            } else {
                LogCollector.i("Watchdog", "confirm ($src) still blocked — dropping")
            }
            return
        }
        lastChainMs = nowC
        val cur = servers.firstOrNull { it.isSelected } ?: return
        // Step 1: core-side fast path (~0.5-1s). Ask the core for ITS health,
        // then read ITS pick. A changed in-pool pick = the core already
        // rescued the tunnel — sync UI only, no app switch, done.
        try {
            val health = com.zenmax.vpn.service.TunnelProbeBridge.refreshProxyHealth().getOrNull()
            val liveTag = health?.selectedTag
                ?: com.zenmax.vpn.service.TunnelProbeBridge.selectedTag()
            if (liveTag != null && liveTag != serversVm.stableTagOf(cur)) {
                val picked = servers.firstOrNull { serversVm.stableTagOf(it) == liveTag }
                if (picked != null) {
                    val lagS = if (suspectAtMs > 0) (System.currentTimeMillis() - suspectAtMs) / 1000.0 else -1.0
                    LogCollector.w("Watchdog", "death ${cur.name} -> rescued ${picked.name} by CORE auto (detect-to-notice ${"%.1f".format(lagS)}s, src=$src)")
                    serversVm.noteCorePick(picked)
                    return
                }
            }
        } catch (_: Exception) { /* core unreachable — fall through to verify */ }
        // Step 2: confirm the death on the isolated verify lane (never bulk).
        val ok = try { serversVm.verifyAndScore(cur.id) } catch (_: Exception) { false }
        if (ok) {
            LogCollector.i("Watchdog", "confirm ($src): ${cur.name} still alive — standing down")
            return
        }
        val fresh = serversVm.servers.value.firstOrNull { it.id == cur.id }
        if (fresh != null && fresh.latencyMs > 0) {
            LogCollector.i("Watchdog", "confirm ($src): ambiguous (timeout?) — no chain")
            return
        }
        // Step 3: clean fail — instant switch to the verified standby
        // (reload in place, TUN kept, ~1s), pool repair in the background.
        val t0 = System.currentTimeMillis()
        val sb = try { serversVm.ensureStandby(cur.id) } catch (_: Exception) { null }
        if (sb != null) {
            LogCollector.w("Watchdog", "death ${cur.name} -> standby ${sb.name} (switching in place, src=$src)")
            serversVm.selectServer(sb, isAuto = true)
            val base = if (suspectAtMs > 0) suspectAtMs else t0
            LogCollector.w("Watchdog", "rescued by APP-to-standby ${sb.name} (detect-to-switch ${"%.1f".format((System.currentTimeMillis() - base) / 1000.0)}s, src=$src)")
            try { profilesVm.ensureCoverage("standby-switch-repair") } catch (_: Exception) {}
            return
        }
        // Step 4: fallback (whole pool dead) — chain a multi-sub probe.
        LogCollector.w("Watchdog", "confirm ($src): ${cur.name} dead, no standby — chaining probe across subs (fallback-full)")
        val next = profilesVm.nextAutoProfileId() ?: return
        profilesVm.probeProfileServers(next, autoSelectFastest = true, isAuto = true)
    }
    val watchdogSuspect by vpnVm.watchdogSuspect.collectAsState()
    LaunchedEffect(watchdogSuspect) {
        if (watchdogSuspect == null) return@LaunchedEffect
        val at = watchdogSuspect ?: 0L
        vpnVm.clearWatchdogSuspect()
        confirmCurrentAndChain("stall", at)
    }
    // Watchdog retry (item 3): a signal blocked by a running fill re-checks
    // once after 15s instead of being lost. The retry drops if still blocked.
    LaunchedEffect(watchdogRetryNonce) {
        if (watchdogRetryNonce == 0) return@LaunchedEffect
        kotlinx.coroutines.delay(15_000)
        confirmCurrentAndChain("stall-retry")
    }
    // Periodic fallback: 1 cheap verify per 5 min while connected+auto.
    LaunchedEffect(isConnected, isAutoEnabled) {
        if (!isConnected || !isAutoEnabled) return@LaunchedEffect
        while (true) {
            kotlinx.coroutines.delay(300_000)
            if (!com.zenmax.vpn.ui.AppSettings.isAutoConnectEnabled(ctx)) break
            if (vpnVm.state.value !is VpnViewModel.VpnState.Connected) break
            confirmCurrentAndChain("periodic")
        }
    }

    Scaffold(bottomBar = { ZenBottomBar(navController) }) { innerPadding ->
        Box(modifier = Modifier.padding(innerPadding)) {
            AppNavHost(navController, vpnVm, serversVm, profilesVm)
        }
    }
}

fun navigateToTab(navController: NavHostController, route: String) {
    navController.navigate(route) {
        popUpTo(navController.graph.findStartDestination().id) {
            saveState = true
        }
        launchSingleTop = true
        restoreState = true
    }
}

@Composable
fun AppNavHost(
    navController: NavHostController,
    vpnVm: VpnViewModel,
    serversVm: ServersViewModel,
    profilesVm: ProfilesViewModel,
    startDestination: String = Screen.Home.route
) {
    NavHost(navController = navController, startDestination = startDestination) {
        composable(Screen.Home.route) {
            HomeScreen(
                onNavigateToServers = { navigateToTab(navController, Screen.Servers.route) },
                onNavigateToProfiles = { navigateToTab(navController, Screen.Profiles.route) },
                serversVm = serversVm,
                vpnVm = vpnVm,
                profilesVm = profilesVm
            )
        }
        composable(Screen.Profiles.route) { ProfilesScreen(profilesVm = profilesVm, serversVm = serversVm, vpnVm = vpnVm, onNavigateToServers = { navigateToTab(navController, Screen.Servers.route) }) }
        composable(Screen.Servers.route) { ServersScreen(vm = serversVm, vpnVm = vpnVm, onNavigateToProfiles = { navigateToTab(navController, Screen.Profiles.route) }) }
        composable(Screen.Logs.route) { LogsScreen() }
        composable(Screen.Settings.route) { SettingsScreen() }
    }
}

@Composable
fun ZenBottomBar(navController: NavHostController) {
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = navBackStackEntry?.destination
    NavigationBar {
        bottomNavItems.forEach { screen ->
            val selected = currentDestination?.hierarchy?.any { it.route == screen.route } == true
            NavigationBarItem(
                selected = selected,
                onClick = {
                    navigateToTab(navController, screen.route)
                },
                icon = { Icon(imageVector = if (selected) screen.selectedIcon else screen.icon, contentDescription = screen.label) },
                label = { Text(screen.label) }
            )
        }
    }
}
