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
    val vpnVm: VpnViewModel = viewModel()
    val serversVm: ServersViewModel = viewModel()
    val profilesVm: ProfilesViewModel = viewModel()
    val vpnState by vpnVm.state.collectAsState()
    val isConnected = vpnState is VpnViewModel.VpnState.Connected
    val servers by serversVm.servers.collectAsState()
    val profiles by profilesVm.profiles.collectAsState()
    val probingIds by profilesVm.probingProfileIds.collectAsState()
    val verifiedIds by profilesVm.verifiedIds.collectAsState()
    val gatedWinner by profilesVm.gatedWinner.collectAsState()
    val fastestReachable = remember(servers) { servers.filter { it.latencyMs > 0 && !it.isFakeInfo() }.minByOrNull { it.latencyMs } }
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
    LaunchedEffect(vpnVm) { serversVm.attachVpnViewModel(vpnVm) }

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
        // full probe right after an auto-probe auto-connected us.
        if (System.currentTimeMillis() - profilesVm.lastProbeStartMs < 30_000) {
            LogCollector.i("AutoProbe", "Fresh probe (<30s) — skip auto-probe for ${active.name}")
            return@LaunchedEffect
        }
        // Scenario 1: Auto OFF->ON while VPN already Connected
        if (!wasAuto && isAutoEnabled && isConnected) {
            LogCollector.i("AutoProbe", "Scenario 1: Auto ON while VPN Connected -> probing ${active.name} [${active.id}]")
            profilesVm.probeProfileServers(active.id, autoSelectFastest = true, isAuto = true)
            return@LaunchedEffect
        }
        // Scenario 3: VPN OFF->ON while Auto ON
        if (!wasConnected && isConnected && isAutoEnabled) {
            LogCollector.i("AutoProbe", "Scenario 3: VPN Connected with Auto ON -> probing ${active.name} [${active.id}]")
            profilesVm.probeProfileServers(active.id, autoSelectFastest = true, isAuto = true)
        }
    }

    // Single auto-switch point: verified gate winner wins immediately.
    // Ping-fastest (AutoSwap below) only fires for ✅ deep-verified targets,
    // so the two paths never fight over the tunnel.
    // The winner ALWAYS sticks in DB — selectServer hot-swaps when the tunnel
    // is live and only re-marks selection when disconnected (used to drop it).
    LaunchedEffect(gatedWinner) {
        val w = gatedWinner ?: return@LaunchedEffect
        profilesVm.clearGatedWinner()
        if (!isAutoEnabled) return@LaunchedEffect
        if (!com.zenmax.vpn.ui.AppSettings.isAutoConnectEnabled(ctx)) return@LaunchedEffect
        LogCollector.i("AutoSwap", "Gate winner verified: ${w.name} — selecting")
        serversVm.selectServer(w, isAuto = true)
    }
    // Auto-connect: verified auto-probe target while the tunnel is DOWN.
    // First-run fix — previously nothing ever started the VPN after an
    // auto-probe found its winner while disconnected (user had to tap).
    val autoTarget by profilesVm.autoTarget.collectAsState()
    LaunchedEffect(autoTarget, vpnState, isAutoEnabled) {
        val t = autoTarget ?: return@LaunchedEffect
        if (!isAutoEnabled) return@LaunchedEffect
        if (!com.zenmax.vpn.ui.AppSettings.isAutoConnectEnabled(ctx)) return@LaunchedEffect
        if (vpnState is VpnViewModel.VpnState.Connected || vpnState is VpnViewModel.VpnState.Switching) {
            profilesVm.clearAutoTarget()
            if (t.isSelected) return@LaunchedEffect
            LogCollector.i("AutoSwap", "Auto-target verified while live: ${t.name} — selecting")
            serversVm.selectServer(t, isAuto = true)
            return@LaunchedEffect
        }
        // Tunnel in flight — keep the target, settle on next state change.
        if (vpnState is VpnViewModel.VpnState.Connecting || vpnState is VpnViewModel.VpnState.Disconnecting) return@LaunchedEffect
        profilesVm.clearAutoTarget()
        serversVm.selectServer(t, isAuto = true) // DB always follows the verified winner
        if (android.net.VpnService.prepare(ctx) != null) return@LaunchedEffect // no VPN permission yet — user taps once
        if (!vpnVm.canAct()) return@LaunchedEffect
        LogCollector.i("AutoSwap", "Auto-starting VPN to verified ${t.name}")
        serversVm.connectToServer(t)
    }
    // Manual post-connect check: optimistic connect, then verify once.
    // Auto is covered by scenario 3 + gate winner; manual has no auto-switch,
    // so a dead server is dropped honestly instead of fake-Connected.
    LaunchedEffect(isConnected) {
        if (!isConnected) return@LaunchedEffect
        if (isAutoEnabled || com.zenmax.vpn.ui.AppSettings.isAutoConnectEnabled(ctx)) return@LaunchedEffect
        val cur = servers.firstOrNull { it.isSelected } ?: return@LaunchedEffect
        kotlinx.coroutines.delay(1500) // let TUN settle
        if (com.zenmax.vpn.ui.AppSettings.isAutoConnectEnabled(ctx)) return@LaunchedEffect
        if (vpnVm.state.value !is VpnViewModel.VpnState.Connected) return@LaunchedEffect
        val ok = try { serversVm.quickVerify(cur.id) } catch (_: Exception) { false }
        if (!ok) {
            LogCollector.w("ManualCheck", "${cur.name} dead after connect — dropping")
            try { ctx.startService(com.zenmax.vpn.service.ZenVpnService.disconnectIntent(ctx)) } catch (_: Exception) {}
            vpnVm.setFailed("سرور جواب نداد")
        }
    }
    // Always-active Auto hot-swap: uses the SAME serversVm.selectServer() path as manual tap
    // — guaranteed to work because the pool/intent/serialization logic is identical.
    var lastAutoSwitchedId by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(fastestReachable?.id, isConnected, isAutoEnabled) {
        val target = fastestReachable ?: return@LaunchedEffect
        if (!isConnected) return@LaunchedEffect
        // Don't auto-switch while a manual/auto switch is in flight (Switching state)
        if (vpnState is VpnViewModel.VpnState.Switching) {
            LogCollector.i("AutoSwap", "Auto suppressed — switching in progress")
            return@LaunchedEffect
        }
        // Global switch cooldown: any switch (manual or auto) blocks next auto for 3s
        if (System.currentTimeMillis() - serversVm.lastSwitchMs < 3000) {
            LogCollector.i("AutoSwap", "Auto suppressed — switch cooldown ${System.currentTimeMillis() - serversVm.lastSwitchMs}ms")
            return@LaunchedEffect
        }
        if (!com.zenmax.vpn.ui.AppSettings.isAutoConnectEnabled(ctx)) return@LaunchedEffect
        if (target.latencyMs <= 0) return@LaunchedEffect
        if (target.isSelected) return@LaunchedEffect
        // Verified-only: never chase an unverified ping (gate winner has its own path above).
        // Proof-verified (verify + 32KB on one core) replaces the old deep-✅ labels.
        if (target.id !in verifiedIds) {
            LogCollector.i("AutoSwap", "Auto suppressed — ${target.name} not proof-verified yet")
            return@LaunchedEffect
        }
        if (target.id == lastAutoSwitchedId) return@LaunchedEffect
        // debounce: let probe chunk settle
        kotlinx.coroutines.delay(700)
        // re-check after debounce
        if (!com.zenmax.vpn.ui.AppSettings.isAutoConnectEnabled(ctx)) return@LaunchedEffect
        if (!isConnected) return@LaunchedEffect
        val curFastest = servers.filter { it.latencyMs > 0 && !it.isFakeInfo() }.minByOrNull { it.latencyMs } ?: return@LaunchedEffect
        if (curFastest.id != target.id) return@LaunchedEffect
        // Tolerance: only switch if new is meaningfully faster (avoid flapping for 5-10ms)
        val currentSelected = servers.firstOrNull { it.isSelected }
        if (currentSelected != null && currentSelected.latencyMs > 0 && target.latencyMs > 0) {
            val improvement = currentSelected.latencyMs - target.latencyMs
            if (improvement < 30) {
                LogCollector.i("AutoSwap", "Auto suppressed — improvement only ${improvement}ms (<30)")
                return@LaunchedEffect
            }
        }
        // Manual now turns Auto OFF, so no 15s cooldown needed
        LogCollector.i("AutoSwap", "Auto: ${target.name} ${target.latencyMs}ms — calling selectServer (same path as manual)")
        lastAutoSwitchedId = target.id
        serversVm.selectServer(target, isAuto = true)
    }
    // reset tracking when VPN disconnects
    LaunchedEffect(isConnected) { if (!isConnected) lastAutoSwitchedId = null }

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
        composable(Screen.Servers.route) { ServersScreen(vm = serversVm, vpnVm = vpnVm) }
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
