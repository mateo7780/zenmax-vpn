package com.zenmax.vpn.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Favorite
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
import com.zenmax.vpn.viewmodel.HomeViewModel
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
import com.zenmax.vpn.cloud.ConfigCloud

sealed class Screen(val route: String, val label: String, val icon: ImageVector, val selectedIcon: ImageVector) {
    data object Home : Screen("home", "Home", Icons.Outlined.Home, Icons.Filled.Home)
    data object Profiles : Screen("profiles", "Profiles", Icons.Outlined.List, Icons.Filled.List)
    data object Contribute : Screen("contribute", "مشارکت", Icons.Outlined.Favorite, Icons.Filled.Favorite)
    data object Logs : Screen("logs", "Logs", Icons.Outlined.Info, Icons.Filled.Info)
    data object Settings : Screen("settings", "Settings", Icons.Outlined.Settings, Icons.Filled.Settings)
}

val bottomNavItems = listOf(Screen.Home, Screen.Profiles, Screen.Contribute, Screen.Logs, Screen.Settings)

@Composable
fun NavigationRoot(app: ZenMaxApplication) {
    val navController = rememberNavController()
    val ctx = LocalContext.current
    val vpnVm: VpnViewModel = viewModel()
    val serversVm: ServersViewModel = viewModel()
    val profilesVm: ProfilesViewModel = viewModel()
    // 1A: single shared HomeViewModel (activity scope) — the tap-outcome
    // engine starter for every screen. Passed down; never re-created per tab.
    val homeVm: HomeViewModel = viewModel()
    val vpnState by vpnVm.state.collectAsState()
    val isConnected = vpnState is VpnViewModel.VpnState.Connected
    val servers by serversVm.servers.collectAsState()

    // CRITICAL: attach vpnVm so ServersViewModel.selectServer() can switch
    // the live tunnel from ANY tab — without this, vpnVm is null and the
    // live switch silently skips (DB-only select). homeVm attaches here too
    // so taps work even before Home ever composes (attach is idempotent).
    LaunchedEffect(vpnVm) {
        serversVm.attachVpnViewModel(vpnVm)
        homeVm.attach(serversVm, profilesVm, vpnVm)
    }

    // Manual post-connect check: REMOVED per user rule — a manual tunnel
    // lives until the user kills it. No verify, no auto-drop, no Toast.
    // (Single-card tests still score/display; they never touch the tunnel.)
    // Watchdog retry flag: a dead-tunnel signal blocked by a running probe
    // bumps this; the effect below re-checks once in 15s. A local suspend
    // fun can't launch coroutines itself on this toolchain, so the retry
    // lives in a LaunchedEffect, not inside confirmCurrentAndChain.
    var watchdogRetryNonce by remember { mutableStateOf(0) }
    // Item 2.8: serialize confirm runs; concurrent suspects coalesce.
    val confirmMutex = remember { kotlinx.coroutines.sync.Mutex() }
    // Item 2.5: bounded suspect retries (3 x 15s, one timer, never reset by
    // new arrivals) then a visible snackbar instead of a silent drop.
    var suspectAttempts by remember { mutableStateOf(0) }
    var retryArmed by remember { mutableStateOf(false) }
    var suspectSnack by remember { mutableStateOf(false) }
    val snackState = remember { SnackbarHostState() }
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
    //  3. confirmed death publishes an F3 switch SUGGESTION (tap verifies
    //     on demand, then reloads in place) — never an auto switch.
    //     Spam-gating is the service's SUSPECT_COOLDOWN_MS (kept).
    //  4. no candidate (whole pool dead): stay + log — the user opens
    //     FIND explicitly. No auto chain probe.
    // 2.8: runs serialize behind confirmMutex (concurrent suspects coalesce);
    // the chain stamp is written when a run STARTS, never as a gate.
    // (runConfirm defined before its caller — local funs need declaration order.)
    suspend fun runConfirm(src: String, suspectAtMs: Long = 0L) {
        // C: no auto gate — the watchdog confirms for manual tunnels too.
        // Every outcome is a stand-down, a sync, or an F3 suggestion.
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
        // F3: CONFIRMED DEATH only suggests — never switches by itself.
        // Best by score excluding the dead node; the [تعویض] tap verifies
        // on demand and reloads in place. In-tunnel urltest failover
        // (silent, core-owned) is untouched by this path. Spam-gating is
        // the service's SUSPECT_COOLDOWN_MS (single constant, kept).
        // F: best by the net-aware rate excluding the dead node.
        val cands = try {
            serversVm.servers.value
                .filter { it.id != cur.id && !it.isFakeInfo() && (it.latencyMs ?: 0) > 0 }
        } catch (_: Exception) { null }
        val best = cands?.associateWith { serversVm.netRate(it) }
            ?.let { rates ->
                rates.keys.sortedWith(
                    compareByDescending<com.zenmax.vpn.data.Server> { rates[it] ?: 0.0 }
                        .thenBy { it.latencyMs ?: Int.MAX_VALUE }
                ).firstOrNull()
            }
        if (best != null) {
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
    // 1A SuggestNext outcomes (any tab's rows): one global snackbar with
    // a one-tap [اتصال] action. Stale (>30s, tab was elsewhere) drops.
    // Engine start reuses the shared homeVm; a missing VPN permission is
    // refused honestly (user connects from Home once) — never silent.
    val tapOutcome by serversVm.tapOutcome.collectAsState()
    LaunchedEffect(tapOutcome) {
        val o = tapOutcome as? ServersViewModel.TapOutcome.SuggestNext ?: return@LaunchedEffect
        serversVm.clearTapOutcome()
        if (System.currentTimeMillis() - o.atMs > 30_000) return@LaunchedEffect
        if (o.next == null) {
            snackState.showSnackbar("${o.why} جایگزینی نیست")
            return@LaunchedEffect
        }
        val res = snackState.showSnackbar(
            message = "${o.why} ${o.next.name.ifEmpty { o.next.host }}؟",
            actionLabel = "اتصال",
            withDismissAction = true
        )
        if (res == SnackbarResult.ActionPerformed) {
            if (android.net.VpnService.prepare(ctx) != null) {
                snackState.showSnackbar("برای اتصال، مجوز VPN را تأیید کنید")
            } else {
                homeVm.startEngine(o.next)
            }
        }
    }
    // F3 suggestion (unchanged owner): confirmed dead tunnel offers the
    // verified standby path via [تعویض].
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
    // Periodic fallback: 1 cheap confirm per 5 min while connected.
    // Ends in a suggestion at most (F3) — never an auto switch.
    LaunchedEffect(isConnected) {
        if (!isConnected) return@LaunchedEffect
        while (true) {
            kotlinx.coroutines.delay(300_000)
            if (vpnVm.state.value !is VpnViewModel.VpnState.Connected) break
            confirmCurrentAndChain("periodic")
        }
    }

    // First run: the operator question is a hard gate. Until it is answered
    // there is no Scaffold at all — the picker owns the screen, so Home (and
    // therefore the first /api/mix) can never run against a wrong operator.
    var opChosen by remember { mutableStateOf(ConfigCloud.isOperatorChosen(ctx)) }
    if (!opChosen) {
        OperatorPickScreen(onDone = { opChosen = true })
        return
    }

    Scaffold(
        bottomBar = { ZenBottomBar(navController) },
        snackbarHost = { SnackbarHost(snackState) }
    ) { innerPadding ->
        Box(modifier = Modifier.padding(innerPadding)) {
            AppNavHost(navController, vpnVm, serversVm, profilesVm, homeVm)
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
    homeVm: HomeViewModel,
    startDestination: String = Screen.Home.route
) {
    NavHost(navController = navController, startDestination = startDestination) {
        composable(Screen.Home.route) {
            HomeScreen(
                onNavigateToProfiles = { navigateToTab(navController, Screen.Profiles.route) },
                serversVm = serversVm,
                vpnVm = vpnVm,
                profilesVm = profilesVm,
                homeVm = homeVm
            )
        }
        composable(Screen.Profiles.route) { ProfilesScreen(profilesVm = profilesVm, serversVm = serversVm, vpnVm = vpnVm) }
        composable(Screen.Contribute.route) { ContributeScreen() }
        composable(Screen.Logs.route) { LogsScreen(vpnVm = vpnVm) }
        composable(Screen.Settings.route) { SettingsScreen(homeVm = homeVm) }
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
