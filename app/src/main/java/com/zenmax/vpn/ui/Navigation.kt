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
import kotlinx.coroutines.launch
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

val bottomNavItems = listOf(Screen.Home, Screen.Servers, Screen.Profiles, Screen.Logs, Screen.Settings)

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
        // A6: freshness-gated count — a stale ping never counts as ready.
        val nowBasket = System.currentTimeMillis()
        val basketCount = servers.count { it.isAliveFresh(nowBasket) && !it.isFakeInfo() }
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
    // Item F: per-server last cheap-rescue timestamp (rescue-to-self guard).
    val selfRescueAt = remember { mutableMapOf<Long, Long>() }
    // Item 2.8: serialize confirm runs; concurrent suspects coalesce.
    val confirmMutex = remember { kotlinx.coroutines.sync.Mutex() }
    // Item 2.5: bounded suspect retries (3 x 15s, one timer, never reset by
    // new arrivals) then a visible snackbar instead of a silent drop.
    var suspectAttempts by remember { mutableStateOf(0) }
    var retryArmed by remember { mutableStateOf(false) }
    var suspectSnack by remember { mutableStateOf(false) }
    val snackState = remember { SnackbarHostState() }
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
                if (w != null && w.isAliveFresh(nowA) && ((sel.latencyMs ?: 0) - (w.latencyMs ?: 0)) >= 40) {
                    // A3: while the user pin holds, auto never preempts for
                    // BETTER (40ms margin rule stays) — the drop is logged,
                    // never silent. Verified DEATH still rescues (watchdog).
                    if (nowA < serversVm.pinnedUntil) {
                        LogCollector.i("AutoSwap", "better-real ${w.name} suppressed — user pin holds")
                    } else {
                        LogCollector.i("AutoSwap", "better-real ${w.name} (${w.latencyMs}ms) vs ${sel.name} (${sel.latencyMs}ms) — reload")
                        serversVm.selectServer(t, isAuto = true)
                        return@LaunchedEffect
                    }
                }
                LogCollector.i("AutoSwap", "Auto-target arrived while live — core pool owns switching, no app switch")
                return@LaunchedEffect
            }
            // Item F: rescue-to-self — the winner IS the (dead) selected node.
            // Reloading to the same id is the EPODONIOS loop. Skip the reload;
            // at most one cheap re-verify per 5 min per server, never a switch.
            if (t.id == sel?.id) {
                val nowF = System.currentTimeMillis()
                val lastSelf = selfRescueAt[t.id] ?: 0L
                if (nowF - lastSelf < 300_000) {
                    LogCollector.i("AutoSwap", "rescue-to-self suppressed for ${t.name} (checked recently)")
                } else {
                    selfRescueAt[t.id] = nowF
                    LogCollector.i("AutoSwap", "rescue target is selected ${t.name} — cheap re-verify only, no reload")
                    launch { try { serversVm.verifyAndScore(t.id) } catch (_: Exception) {} }
                }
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
        // DB always follows the verified winner. Item 2.7: the TARGET clears
        // only after the start intent goes out (see below) — refusals keep it.
        serversVm.selectServer(t, isAuto = true) // DB always follows the verified winner
        if (android.net.VpnService.prepare(ctx) != null) {
            // Item 2.7: refusal keeps the target (no early consume) — the
            // next state change retries instead of silently dropping it.
            LogCollector.i("AutoSwap", "auto-start deferred — no VPN permission yet")
            return@LaunchedEffect
        }
        if (!vpnVm.canAct("connect")) return@LaunchedEffect
        // OOM guard: the winner may arrive mid-probe (unified early trigger)
        // while bulk + verify cores run. VPN engine + bulk(2) + verify(1) =
        // 4 engines -> LMK kill ("app exits" on first connect, manual retry
        // works). Winner is verified + persisted, so stop the bulk before
        // starting the tunnel.
        LogCollector.i("AutoSwap", "Auto-starting VPN to verified ${t.name} — stopping bulk probe first")
        try { profilesVm.cancelProbe() } catch (_: Exception) {}
        // Item 2.7: consume-after-success — the target clears only when the
        // start intent actually went out (refusals keep it for the next run).
        if (serversVm.connectToServer(t)) profilesVm.clearAutoTarget()
    }
    // Manual post-connect check: REMOVED per user rule — a manual tunnel
    // lives until the user kills it. No verify, no auto-drop, no Toast.
    // (Single-card tests still score/display; they never touch the tunnel.)
    // Watchdog retry flag: a dead-tunnel signal blocked by a running fill
    // bumps this; the effect below re-checks once in 15s. A local suspend
    // fun can't launch coroutines itself on this toolchain, so the retry
    // lives in a LaunchedEffect, not inside confirmCurrentAndChain.
    var watchdogRetryNonce by remember { mutableStateOf(0) }
    // Chain stamp (2.8): written when a run STARTS, observability only — the
    // shared service gate owns suspect rate-limiting; confirmed death
    // bypasses app-side cooldowns (2.3).
    var lastChainMs by remember { mutableStateOf(0L) }
    // Watchdog: service suspects a dead tunnel (push death-wave in ~3-5s, or
    // legacy frozen-totals fallback, or idle-check). Decision order:
    //  1. core-side fast path — did sing-box already re-pick inside the pool?
    //     If so, only sync UI, NEVER app-switch over it.
    //  2. verify the active node on the isolated lane (useVerify). Success =
    //     stand down. Ambiguous = EXACTLY ONE immediate re-verify (2.6);
    //     chain on the second clean-fail, stand down on double-ambiguous.
    //  3. confirmed death BYPASSES the user pin (A3 — the pin exists for
    //     better-server preemption, never for death) but honors the 30s
    //     RESCUE cooldown: F3 publishes a switch SUGGESTION (tap verifies
    //     on demand, then reloads in place) — never an auto switch.
    //  4. no candidate (whole pool dead): stay + log — the user opens
    //     FIND explicitly. No auto chain probe (deleted in F3).
    // 2.8: runs serialize behind confirmMutex (concurrent suspects coalesce);
    // the chain stamp is written when a run STARTS, never as a gate.
    // (runConfirm defined before its caller — local funs need declaration order.)
    suspend fun runConfirm(src: String, suspectAtMs: Long = 0L) {
        if (!isAutoEnabled || !com.zenmax.vpn.ui.AppSettings.isAutoConnectEnabled(ctx)) return
        if (vpnVm.state.value !is VpnViewModel.VpnState.Connected) return
        if (profilesVm.probingProfileIds.value.isNotEmpty()) {
            // 2.5: bounded retries on ONE timer. Arrivals while armed don't
            // re-arm (the timer never resets); after the 3rd the snackbar
            // surfaces instead of a silent drop. The budget resets only when
            // a real run starts below — never on this path.
            if (suspectAttempts < 3) {
                suspectAttempts++
                if (!retryArmed) {
                    retryArmed = true
                    LogCollector.i("Watchdog", "confirm ($src) blocked — probe running, retry ${suspectAttempts}/3 in 15s")
                    watchdogRetryNonce++
                } else {
                    LogCollector.i("Watchdog", "confirm ($src) blocked — retry armed (${suspectAttempts}/3)")
                }
            } else {
                suspectAttempts = 0
                retryArmed = false
                suspectSnack = true
                LogCollector.w("Watchdog", "confirm ($src) blocked 3x — snackbar, manual retry offered")
            }
            return
        }
        // A real run starts: budget resets, timer disarms, chain stamp (2.8).
        suspectAttempts = 0
        retryArmed = false
        lastChainMs = System.currentTimeMillis()
        val nowC = lastChainMs
        // A3: user pin replaces the manual-tap window. Death bypasses it
        // below; better-preemption honors it in the auto-start effect.
        val pinned = nowC < serversVm.pinnedUntil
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
        // Step 2: confirm on the isolated verify lane (never bulk).
        val ok1 = try { serversVm.verifyAndScore(cur.id) } catch (_: Exception) { false }
        if (ok1) {
            LogCollector.i("Watchdog", "confirm ($src): ${cur.name} still alive — standing down")
            return
        }
        var card = serversVm.servers.value.firstOrNull { it.id == cur.id }
        var dead = card == null || card.latencyMs == -1
        if (!dead) {
            // 2.6: ambiguous (Iranian timeouts read as unknown) gets EXACTLY
            // ONE immediate re-verify — then we commit to a verdict.
            LogCollector.i("Watchdog", "confirm ($src): ambiguous — one immediate re-verify")
            val ok2 = try { serversVm.verifyAndScore(cur.id) } catch (_: Exception) { false }
            if (ok2) {
                LogCollector.i("Watchdog", "confirm ($src): alive on 2nd attempt — standing down")
                return
            }
            card = serversVm.servers.value.firstOrNull { it.id == cur.id }
            dead = card == null || card.latencyMs == -1
            if (dead) {
                LogCollector.w("Watchdog", "confirm ($src): clean fail on 2nd attempt — chaining")
            } else {
                LogCollector.i("Watchdog", "confirm ($src): double-ambiguous — standing down")
                return
            }
        }
        // Step 3+4: CONFIRMED DEATH bypasses the user pin (A3 — the pin
        // exists for better-server preemption, never for death): instant
        // switch to the verified standby (reload in place, ~1s), then repair
        // the pool in the background. The 30s RESCUE cooldown below still
        // applies (it is armed only by fired actions, never by drops).
        if (pinned) {
            LogCollector.w("Watchdog", "confirm ($src): death bypasses user pin")
        }
        // A3: 30s RESCUE cooldown — at most one fired rescue per window.
        // This check DROPS (never arms); only a fired switch/probe arms it.
        if (System.currentTimeMillis() - serversVm.lastRescueMs < ServersViewModel.RESCUE_COOLDOWN_MS) {
            LogCollector.i("Watchdog", "confirm ($src): rescue cooldown holds — standing down")
            return
        }
        // F3: CONFIRMED DEATH only suggests — never switches by itself.
        // Best by score excluding the dead node; the [تعویض] tap verifies
        // on demand and reloads in place. In-tunnel urltest failover
        // (silent, core-owned) is untouched by this path.
        val best = try {
            serversVm.servers.value
                .filter { it.id != cur.id && !it.isFakeInfo() && (it.latencyMs ?: 0) > 0 }
                .sortedWith(
                    compareByDescending<com.zenmax.vpn.data.Server> { serversVm.successRate(it) }
                        .thenBy { it.latencyMs ?: Int.MAX_VALUE }
                )
                .firstOrNull()
        } catch (_: Exception) { null }
        if (best != null) {
            serversVm.lastRescueMs = System.currentTimeMillis()
            serversVm.suggestDeathSwitch(cur.id, cur.name.ifEmpty { cur.host }, best)
        } else {
            LogCollector.w("Watchdog", "confirm ($src): ${cur.name} dead, no candidate — staying (open FIND)")
        }
    }

    suspend fun confirmCurrentAndChain(src: String, suspectAtMs: Long = 0L) {
        if (!confirmMutex.tryLock()) {
            LogCollector.i("Watchdog", "confirm ($src) coalesced — run in flight")
            return
        }
        try {
            runConfirm(src, suspectAtMs)
        } finally {
            try { confirmMutex.unlock() } catch (_: Exception) {}
        }
    }
    val watchdogSuspect by vpnVm.watchdogSuspect.collectAsState()
    LaunchedEffect(watchdogSuspect) {
        if (watchdogSuspect == null) return@LaunchedEffect
        val at = watchdogSuspect ?: 0L
        vpnVm.clearWatchdogSuspect()
        confirmCurrentAndChain("stall", at)
    }
    // Watchdog retry (2.5): ONE timer per blocked run; arrivals while armed
    // coalesce instead of restarting it. Still blocked after 15s counts as
    // the next attempt inside the run (max 3, then snackbar).
    LaunchedEffect(watchdogRetryNonce) {
        if (watchdogRetryNonce == 0) return@LaunchedEffect
        kotlinx.coroutines.delay(15_000)
        retryArmed = false
        confirmCurrentAndChain("stall-retry")
    }
    // F3 suggestion: a confirmed dead tunnel surfaces as an explicit
    // [تعویض] action — never an auto switch. The tap verifies the
    // candidate on demand, then reloads in place.
    val deathSuggest by serversVm.deathSuggest.collectAsState()
    LaunchedEffect(deathSuggest) {
        val sug = deathSuggest ?: return@LaunchedEffect
        serversVm.clearDeathSuggest()
        val res = snackState.showSnackbar(
            message = "سرور مرد — تعویض به ${sug.bestName}؟",
            actionLabel = "تعویض",
            withDismissAction = true
        )
        if (res == SnackbarResult.ActionPerformed) serversVm.confirmDeathSwitch()
    }
    // Suspect snackbar (2.5): after 3 blocked attempts the tunnel is
    // suspicious and the user gets a visible manual retry — never silence.
    LaunchedEffect(suspectSnack) {
        if (!suspectSnack) return@LaunchedEffect
        suspectSnack = false
        val res = snackState.showSnackbar(
            message = "تونل مشکوک است",
            actionLabel = "تلاش مجدد",
            withDismissAction = true
        )
        if (res == SnackbarResult.ActionPerformed) confirmCurrentAndChain("snackbar-retry")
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

    Scaffold(
        bottomBar = { ZenBottomBar(navController) },
        snackbarHost = { SnackbarHost(snackState) }
    ) { innerPadding ->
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
