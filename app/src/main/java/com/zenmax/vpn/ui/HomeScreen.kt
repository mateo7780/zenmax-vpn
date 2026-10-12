package com.zenmax.vpn.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.foundation.clickable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zenmax.vpn.log.LogCollector
import com.zenmax.vpn.service.SingBoxManager
import com.zenmax.vpn.data.isAliveFresh
import com.zenmax.vpn.data.isFakeInfo
import com.zenmax.vpn.service.ZenVpnService
import com.zenmax.vpn.viewmodel.ProfilesViewModel
import com.zenmax.vpn.viewmodel.ServersViewModel
import com.zenmax.vpn.viewmodel.VpnViewModel
import kotlinx.coroutines.launch

private fun displayNameHome(s: com.zenmax.vpn.data.Server): String =
    com.zenmax.vpn.data.cleanServerName(s.name, s.rawUri, s.address)
/** Max servers in the core-side urltest pool (config size + health-check cost guard). */
private const val POOL_CAP = 50

@Composable
fun HomeScreen(
    onNavigateToServers: () -> Unit = {},
    onNavigateToProfiles: () -> Unit = {},
    serversVm: ServersViewModel = viewModel(),
    vpnVm: VpnViewModel = viewModel(),
    profilesVm: ProfilesViewModel = viewModel()
) {
    var showFullName by remember { mutableStateOf(false) }
    val ctx = LocalContext.current
    val vpnState by vpnVm.state.collectAsState()
    val isConnected = vpnState is VpnViewModel.VpnState.Connected
    val isBusy = vpnState is VpnViewModel.VpnState.Connecting || vpnState is VpnViewModel.VpnState.Disconnecting
    // Switching while the tunnel is up is NOT a busy state for the user:
    // traffic flows, so the button stays a live Disconnect.
    val liveTunnel = isConnected || vpnState is VpnViewModel.VpnState.Switching
    val switchingLive = !isConnected && vpnState is VpnViewModel.VpnState.Switching
    val otherVpn by vpnVm.otherVpnActive.collectAsState()
    val servers by serversVm.servers.collectAsState()
    val profiles by profilesVm.profiles.collectAsState()
    val probingIds by profilesVm.probingProfileIds.collectAsState()
    val singleTestingIds by serversVm.singleTestingIds.collectAsState()
    val probeIsAuto by profilesVm.probeIsAuto.collectAsState()
    val activeProfile = profiles.firstOrNull { it.isEnabled } ?: profiles.firstOrNull()
    val selected = servers.firstOrNull { it.isSelected } ?: servers.firstOrNull()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    // The ACTUAL connected server id (set at connect time in startVpnService).
    // Declared here — before effectiveServer — because local vals can't
    // forward-reference (that broke build 251).
    var connectedServerId by remember { mutableStateOf<Long?>(null) }
    // Probe errors surface here too (ProfilesScreen has its own snackbar) —
    // on Home the user otherwise never learns why auto didn't connect.
    val probeError by profilesVm.probeError.collectAsState()
    LaunchedEffect(probeError) {
        probeError?.let {
            Toast.makeText(ctx, it, Toast.LENGTH_LONG).show()
            profilesVm.clearProbeError()
        }
    }
    var autoEnabled by remember { mutableStateOf(AppSettings.isAutoConnectEnabled(ctx)) }
    // Effective server: when auto is ON pick fastest reachable, else selected
    val fastestReachable = remember(servers) { servers.filter { !it.isFakeInfo() && it.isAliveFresh() }.minByOrNull { it.latencyMs } }
    // Auto with nothing alive yet: the card must not present an arbitrary
    // untested server as "the" choice — fastestAny is just list order then.
    val untested = servers.isNotEmpty() && servers.none { it.isAliveFresh() }
    // Basket: global count without time window (alive = latency > 0)
    val basketFresh = remember(servers) { servers.count { it.latencyMs > 0 && !it.isFakeInfo() } }
    val basketCap = 20
    // A fresh auto probe shows Testing immediately (derived, no new state).
    // Manual mode stays live: tapping connect there must never wait for a test.
    // While counting with auto ON, the button locks as Connecting (q5)
    // NOTE: countingWithAuto is declared after waitingLoad below (forward-refs don't compile)
    val fastestAny = remember(servers) { servers.filterNot { it.isFakeInfo() }.minByOrNull { if (it.latencyMs < 0) Int.MAX_VALUE else it.latencyMs } }
    val effectiveServer = connectedServerId?.let { cid -> servers.firstOrNull { it.id == cid } }
        ?: if (autoEnabled) {
        when {
            fastestReachable != null -> fastestReachable
            untested -> selected
            else -> fastestAny ?: selected
        }
    } else selected
    // No-risk memo: garbled-name detection (regex + Base64) runs once per
    // server change, not on every recomposition.
    val effectiveName = remember(effectiveServer?.id, effectiveServer?.name, effectiveServer?.rawUri, effectiveServer) {
        effectiveServer?.let { displayNameHome(it) }
    }
    // Fastest-card name, memoized for the same reason.
    val fastestName: @Composable (com.zenmax.vpn.data.Server) -> String = {
        val id = it.id; val nm = it.name; val uri = it.rawUri
        remember(id, nm, uri) { displayNameHome(it) }
    }
    // Cold-start guards: flows may be empty on the very first tap.
    var waitingLoad by remember { mutableStateOf(false) }
    val countingWithAuto = autoEnabled && ((probeIsAuto && probingIds.isNotEmpty()) || waitingLoad)
    // Permission-grant signal: launcher can't call checkAndConnect directly
    // (local forward refs), so it bumps this and the effect below runs it.
    var permissionGrantNonce by remember { mutableStateOf(0) }
    // Manual-tap guard: dead (latencyMs==0) / never-tested (latencyMs==-1)
    // target asks first via dialog below; connect logic itself unchanged.
    var pendingManualTarget by remember { mutableStateOf<com.zenmax.vpn.data.Server?>(null) }

    // Declared before openVpnOrPermission (local vals can't forward-ref).
    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        LogCollector.i("HomeScreen", "VPN permission result: resultCode=${result.resultCode}")
        if (result.resultCode == Activity.RESULT_OK) {
            LogCollector.i("HomeScreen", "VPN permission GRANTED — running connect flow")
            permissionGrantNonce++
        } else {
            LogCollector.w("HomeScreen", "VPN permission DENIED by user")
            Toast.makeText(ctx, "VPN permission denied", Toast.LENGTH_SHORT).show()
        }
    }

    fun toVpnServer(s: com.zenmax.vpn.data.Server): SingBoxManager.VpnServer {
        val proto = when (s.normalizedProtocol.lowercase()) {
            "vless" -> SingBoxManager.Protocol.VLESS
            "vmess" -> SingBoxManager.Protocol.VMESS
            "trojan" -> SingBoxManager.Protocol.TROJAN
            "ss", "shadowsocks" -> SingBoxManager.Protocol.SHADOWSOCKS
            "hysteria2" -> SingBoxManager.Protocol.HYSTERIA2
            "tuic" -> SingBoxManager.Protocol.TUIC
            "wireguard", "wg" -> SingBoxManager.Protocol.WIREGUARD
            else -> SingBoxManager.Protocol.VMESS
        }
        val security = s.security?.lowercase().orEmpty()
        val isTls = security == "tls" || security == "reality" ||
            s.publicKey?.isNotEmpty() == true ||
            proto == SingBoxManager.Protocol.TROJAN ||
            proto == SingBoxManager.Protocol.HYSTERIA2 ||
            proto == SingBoxManager.Protocol.TUIC
        return SingBoxManager.VpnServer(
            name = s.name,
            address = s.host,
            port = s.port,
            protocol = proto,
            uuid = s.uuid ?: "",
            password = s.password ?: "",
            method = s.method ?: "",
            network = s.network ?: "tcp",
            headerType = s.headerType ?: "",
            hostHeader = s.hostHeader ?: "",
            path = s.path ?: "",
            tls = isTls,
            sni = s.sni ?: s.hostHeader ?: "",
            insecure = s.insecure || s.allowInsecure,
            alpn = s.alpnOverride ?: s.alpn ?: "",
            fingerprint = s.fingerprint ?: "",
            publicKey = s.publicKey ?: "",
            shortId = s.shortId ?: "",
            flow = s.flow ?: "",
            alterId = s.alterId,
            security = s.method?.takeIf { proto == SingBoxManager.Protocol.VMESS && it.isNotEmpty() } ?: "auto",
            obfs = s.obfs ?: "",
            obfsPassword = s.obfsPassword ?: "",
            congestionControl = s.congestionControl ?: "",
            udpRelayMode = s.udpRelayMode ?: "",
            rawUri = s.rawUri,
            displayName = com.zenmax.vpn.data.cleanServerName(s.name, s.rawUri, s.address)
        )
    }

    LaunchedEffect(isConnected) {
        // Only clear on disconnect. The id is set at connect time in
        // startVpnService (the ACTUAL server) — overwriting it here with
        // effectiveServer (a guess) desynced Home + notification.
        if (!isConnected) connectedServerId = null
    }

    fun startVpnService(server: com.zenmax.vpn.data.Server) {
        if (!vpnVm.canAct()) {
            Toast.makeText(ctx, "لطفاً صبر کنید...", Toast.LENGTH_SHORT).show()
            return
        }
        // Brain gate first (fail-open): explicit deny stops here with a
        // Persian message. The check runs in a coroutine; the actual start
        // continues in doStartVpn below (declared FIRST: local funs can't
        // forward-ref — same rule as vals, see connectedServerId above).
        fun doStartVpn(s: com.zenmax.vpn.data.Server) {
        // OOM invariant: never start the engine while probe cores run.
        // Post-connect ensureCoverage restarts the fill if still needed.
        try { profilesVm.cancelProbe() } catch (_: Exception) {}
        LogCollector.i("HomeScreen", "startVpnService: ${s.name} (${s.host}:${s.port}) auto=$autoEnabled")
        connectedServerId = s.id
        // Publish the pick to the DB immediately so Home's selected-server
        // card and any observer show the chosen server AT ONCE (previously
        // auto connects left isSelected stale until a later manual pick).
        serversVm.selectServer(s, isAuto = autoEnabled)
        vpnVm.setConnecting()
        val vpnServer = toVpnServer(s)
        // Karing/mihomo model: in AUTO mode the connect intent carries a pool of
        // proven servers; the LIVE config then holds a urltest group and the
        // CORE picks/hot-switches inside the tunnel (no teardown, no button
        // state churn). Manual mode keeps the clean single outbound.
        val pool = if (autoEnabled) {
            servers.asSequence()
                .filter { it.id != s.id && !it.isFakeInfo() && it.isAliveFresh() }
                .sortedWith(compareByDescending<com.zenmax.vpn.data.Server> { serversVm.successRate(it) }
                    .thenBy { it.latencyMs })
                .take(POOL_CAP - 1)
                .map { toVpnServer(it) }
                .toList()
        } else emptyList()
        val intent = ZenVpnService.connectIntent(ctx, vpnServer, pool)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(ctx, intent)
            } else {
                ctx.startService(intent)
            }
            LogCollector.i("HomeScreen", "VPN service start requested")
        } catch (e: Exception) {
            LogCollector.e("HomeScreen", "Failed to start VPN service: ${e.message}", e)
            Toast.makeText(ctx, "Failed to start VPN: ${e.message}", Toast.LENGTH_LONG).show()
        }
        } // end doStartVpn
        vpnVm.setConnecting()
        scope.launch {
            val verdict = try { com.zenmax.vpn.cloud.BrainCheck.check(ctx) }
            catch (_: Exception) { null }
            if (verdict != null) {
                try { com.zenmax.vpn.cloud.BrainCache.save(ctx, verdict) } catch (_: Exception) {}
                if (!verdict.allow) {
                    LogCollector.w("HomeScreen", "connect refused by brain: ${verdict.reason}")
                    try { vpnVm.setFailed(if (verdict.reason == "blocked") "⛔ دسترسی این دستگاه توسط مدیر قطع شده است" else "اتصال مجاز نیست") } catch (_: Exception) {}
                    Toast.makeText(ctx, if (verdict.reason == "blocked") "⛔ دسترسی این دستگاه توسط مدیر قطع شده است" else "اتصال مجاز نیست (${verdict.reason})", Toast.LENGTH_LONG).show()
                    return@launch
                }
            }
            doStartVpn(server)
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        LogCollector.i("HomeScreen", "POST_NOTIFICATIONS permission: ${if (granted) "granted" else "denied"}")
    }

    fun disconnect() {
        // Item 9: a running background fill is NOT killed — it finishes its
        // round then sleeps (fresh pool for the next tap). The timestamp
        // below stops auto-start from resurrecting right after a user kill.
        vpnVm.lastUserDisconnectMs = System.currentTimeMillis()
        // A live tunnel (Connected/Switching) must always be stoppable —
        // the old canAct busy-block stranded users mid-switch.
        if (vpnVm.state.value !is VpnViewModel.VpnState.Switching && !vpnVm.canAct()) {
            Toast.makeText(ctx, "لطفاً صبر کنید...", Toast.LENGTH_SHORT).show()
            return
        }
        LogCollector.i("HomeScreen", "Disconnecting VPN")
        vpnVm.setDisconnecting()
        val intent = ZenVpnService.disconnectIntent(ctx)
        try {
            ctx.startService(intent)
        } catch (e: Exception) {
            LogCollector.e("HomeScreen", "disconnect startService failed: ${e.message}")
            try { ctx.stopService(ZenVpnService.disconnectIntent(ctx)) } catch (_: Exception) {}
        }
    }

    /** No-server routing: Profiles (add/enable) or Servers (pick), with cause toast. */
    fun routeNoServer() {
        val anyProfile = profiles.isNotEmpty()
        val anyEnabled = profiles.any { it.isEnabled }
        when {
            !anyProfile -> {
                Toast.makeText(ctx, "پروفایل اضافه کنید", Toast.LENGTH_LONG).show()
                onNavigateToProfiles()
            }
            !anyEnabled -> {
                Toast.makeText(ctx, "پروفایلی فعال نیست — یکی رو فعال کنید", Toast.LENGTH_LONG).show()
                onNavigateToProfiles()
            }
            else -> {
                Toast.makeText(ctx, "سرور انتخاب کنید", Toast.LENGTH_SHORT).show()
                onNavigateToServers()
            }
        }
    }

    fun checkAndConnect() {
        // Explicit tap — overrides the post-disconnect quiet window in the
        // auto-start effect (item 1: a tap newer than the last disconnect is
        // a fresh request, not a resurrection).
        vpnVm.lastUserConnectTapMs = System.currentTimeMillis()
        // Internet check REMOVED: weak signal was blocked from even trying.
        // Basket-first decides honestly (known alive connects, else the
        // fill's first verified winner auto-starts).
        // Notification permission first — never gated behind verify/probe.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        // Fix D (permission FIRST): synchronous prepare check + instant dialog
        // while the user is on screen. The fill runs only after grant — requesting
        // the dialog 7s later from a background coroutine hits a dead launcher.
        val prepareIntent: android.content.Intent? = try {
            VpnService.prepare(ctx)
        } catch (e: Exception) {
            LogCollector.e("HomeScreen", "VpnService.prepare() threw: ${e.message}", e)
            null
        }
        if (prepareIntent != null) {
            Toast.makeText(ctx, "VPN permission dialog opening...", Toast.LENGTH_SHORT).show()
            try { vpnPermissionLauncher.launch(prepareIntent) } catch (e: Exception) {
                LogCollector.e("HomeScreen", "Failed to launch VPN permission: ${e.message}", e)
                Toast.makeText(ctx, "Error: ${e.message}", Toast.LENGTH_LONG).show()
            }
            return
        }
        // Basket-first (v1.1.13). Manual -> selected, straight through.
        // Auto -> any known alive connects instantly; nothing alive starts
        // the basket fill and the first verified winner auto-starts while
        // the tunnel is down. No probe-first branch, no join-waits on Home
        // beyond the searching caption — tap always acts now.
        if (!autoEnabled) {
            val target = effectiveServer
            if (target == null) {
                routeNoServer()
                return
            }
            if (target.latencyMs == 0 || target.latencyMs == -1) {
                pendingManualTarget = target
                return
            }
            startVpnService(target)
            return
        }
        // Auto: pick ordered launch candidates (proven-first, never blind-list).
        val nowC = System.currentTimeMillis()
        val cands = servers.asSequence()
            .filter { !it.isFakeInfo() }
            .sortedWith(
                compareByDescending<com.zenmax.vpn.data.Server> { serversVm.successRate(it) }
                    .thenBy { if (it.latencyMs < 0) Int.MAX_VALUE else it.latencyMs }
                    .thenBy { it.id }
            )
            .take(4)
            .toList()
        if (cands.isEmpty()) {
            // No enabled servers at all: route by cause (add / enable / pick).
            routeNoServer()
            return
        }
        // Fresh winner? Connect at once — 60s-fresh first, else any known
        // alive (even stale: zero-second connect wins, rescue heals a bad
        // guess). Basket-first below handles the nothing-alive case.
        val fresh = cands.firstOrNull { it.isAliveFresh(nowC, 60_000) }
            ?: cands.firstOrNull { it.latencyMs > 0 }
        if (fresh != null) {
            LogCollector.i("HomeScreen", "checkAndConnect: fresh ${fresh.name} — immediate connect")
            startVpnService(fresh)
            return
        }
        // Basket-first (v1.1.13): nothing alive — NO launch tries, NO
        // optimistic guess on a dead server (v1.1.12 stuck 2min on one with
        // pool=0). Start/join the basket fill; the first verified winner
        // auto-starts the tunnel via the autoTarget effect while the tunnel
        // is down, and the rest fills after connect. Repeat taps ignored.
        if (probingIds.isNotEmpty()) {
            if (waitingLoad) return
            waitingLoad = true
            LogCollector.i("HomeScreen", "checkAndConnect: fill already running — joining")
            Toast.makeText(ctx, "در حال جستجو…", Toast.LENGTH_SHORT).show()
            return
        }
        if (waitingLoad) return
        val pid = activeProfile?.id
        if (pid == null) {
            routeNoServer()
            return
        }
        waitingLoad = true
        LogCollector.i("HomeScreen", "checkAndConnect: basket empty — starting fill on ${activeProfile?.name}")
        Toast.makeText(ctx, "زنبیل خالی — جستجو شروع شد…", Toast.LENGTH_SHORT).show()
        try {
            // Item 2: fast head first — Top-10 by rate go as one small chunk
            // with no TCP prescreen, so the first verified winner arrives in
            // seconds even on giant subs. Auto-skipped when nothing has rated
            // history (first run — Repository guards on probeRuns > 0). The
            // rest fills chunk-by-chunk (screen+core per chunk) afterwards.
            profilesVm.probeProfileServers(pid, autoSelectFastest = true, isAuto = true, fastHead = 10)
        } catch (e: Exception) {
            waitingLoad = false
            LogCollector.e("HomeScreen", "fill start failed: ${e.message}")
        }
    }

    LaunchedEffect(permissionGrantNonce) {
        if (permissionGrantNonce > 0) checkAndConnect()
    }
    // q8: if auto turned OFF while AUTO counting/connecting, cancel and unlock.
    // Two guards: (1) a real ON->OFF transition only — entering Home with auto
    // already OFF must not kill anything (LaunchedEffect fires on entry too);
    // (2) auto probes only — a manual test is independent of the auto switch.
    var prevAutoEnabled by remember { mutableStateOf(autoEnabled) }
    LaunchedEffect(autoEnabled) {
        val was = prevAutoEnabled
        prevAutoEnabled = autoEnabled
        if (!was || autoEnabled) return@LaunchedEffect
        val autoCounting = (probeIsAuto && probingIds.isNotEmpty()) || waitingLoad
        if (autoCounting) {
            LogCollector.i("HomeScreen", "Auto OFF mid-connecting — cancelling probe")
            try { profilesVm.cancelProbe() } catch (_: Exception) {}
            waitingLoad = false
            Toast.makeText(ctx, "خودکار خاموش شد — شمردن لغو شد", Toast.LENGTH_SHORT).show()
        }
    }
    // Basket-first (v1.1.13): the connect-pending flag releases when the
    // fill ends or the tunnel lands — never stuck on.
    LaunchedEffect(liveTunnel) {
        if (liveTunnel) waitingLoad = false
    }
    // q7: if counting finishes with zero fresh while auto ON, tell user
    var wasCounting by remember { mutableStateOf(false) }
    LaunchedEffect(probingIds, waitingLoad) {
        val probeCounting = probingIds.isNotEmpty()
        if (wasCounting && !probeCounting) {
            waitingLoad = false
            if (autoEnabled && !liveTunnel && !isBusy) {
                val freshNow = servers.count { it.isAliveFresh() && !it.isFakeInfo() }
                if (freshNow == 0 && servers.isNotEmpty()) {
                    Toast.makeText(ctx, "هیچ لوله‌ی بازی پیدا نشد — رعد بزن یا بسته رو عوض کن", Toast.LENGTH_LONG).show()
                }
            }
        }
        wasCounting = probeCounting || waitingLoad
    }

    Column(modifier = Modifier.fillMaxSize().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(12.dp))
        Text("ZenMax VPN", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
        val statusText = when (val s = vpnState) {
            is VpnViewModel.VpnState.Connected -> "Connected"
            is VpnViewModel.VpnState.Switching -> "در حال جابه‌جایی…"
            is VpnViewModel.VpnState.Connecting -> "Connecting..."
            is VpnViewModel.VpnState.Disconnecting -> "Disconnecting..."
            is VpnViewModel.VpnState.Failed -> "ناموفق بود: ${s.msg}"
            else -> "Disconnected"
        }
        val statusColor = when (vpnState) {
            is VpnViewModel.VpnState.Connected -> MaterialTheme.colorScheme.primary
            is VpnViewModel.VpnState.Switching -> MaterialTheme.colorScheme.tertiary
            is VpnViewModel.VpnState.Connecting, is VpnViewModel.VpnState.Disconnecting -> MaterialTheme.colorScheme.secondary
            is VpnViewModel.VpnState.Failed -> MaterialTheme.colorScheme.error
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }
        Text(statusText, style = MaterialTheme.typography.titleMedium, color = statusColor)
        QuotaCard()
        Spacer(Modifier.height(16.dp))
        // Auto-connect toggle card
        if (servers.isNotEmpty()) {
            ElevatedCard(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.elevatedCardColors(
                    containerColor = if (autoEnabled) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant
                )
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
                        Column {
                            Text("اتصال خودکار — سریع‌ترین سرور", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                            Text(
                                if (autoEnabled) (fastestReachable?.let { fastestName(it) + " • " + latencyLabel(it.latencyMs) } ?: "سرور سالمی نیست — «وصل شو» را بزن تا دوباره تست شود")
                                else "Off — manual selection",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Switch(
                            checked = autoEnabled,
                            onCheckedChange = {
                                autoEnabled = it
                                AppSettings.setAutoConnectEnabled(ctx, it)
                                LogCollector.i("HomeScreen", "Auto-connect ${if (it) "enabled" else "disabled"}")
                            }
                        )
                    }
                    if (autoEnabled && servers.isNotEmpty()) {
                        val displayFresh = minOf(basketFresh, basketCap)
                        Text("زنبیل: $displayFresh از $basketCap آماده", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 14.dp, bottom = 8.dp))
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (showFullName && effectiveServer != null) AlertDialog(onDismissRequest = { showFullName = false }, title = { Text("Server name") }, text = { Text(effectiveName ?: "") }, confirmButton = { TextButton(onClick = { showFullName = false }) { Text("OK") } })
                pendingManualTarget?.let { pending ->
                    val fastest = fastestReachable
                    AlertDialog(
                        onDismissRequest = { pendingManualTarget = null },
                        title = { Text("اتصال به این سرور؟") },
                        text = { Text("این سرور تست نشده/مرده است، وصل بشم؟") },
                        confirmButton = {
                            // All actions in ONE slot: AlertDialog lays confirm +
                            // dismiss side-by-side, so a full-width Column here
                            // would starve a separate dismiss button.
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalAlignment = Alignment.End
                            ) {
                                if (fastest != null) TextButton(onClick = { pendingManualTarget = null; startVpnService(fastest) }) { Text("به‌جای آن سریع‌ترین سالم") }
                                TextButton(onClick = { pendingManualTarget = null; startVpnService(pending) }) { Text("وصل شو") }
                                TextButton(onClick = { pendingManualTarget = null }) { Text("لغو") }
                            }
                        },
                        dismissButton = null
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (autoEnabled) Badge(containerColor = MaterialTheme.colorScheme.primary) { Text("AUTO") }
                    Text(
                        effectiveName ?: "No server selected",
                        style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false).clickable { if (effectiveServer != null) showFullName = true })
                }
                // Selected-server latency: compact number only, tap to re-ping
                // (result flows back via DB touchLatency, same as rows).
                // Value is live: servers flow updates on every re-ping.
                val livePing = servers.firstOrNull { it.id == effectiveServer?.id }?.latencyMs
                val manualTesting = effectiveServer?.id?.let { singleTestingIds.contains(it) } == true
                // Unified legend (labels only): untested "—", dead "failed" —
                // never hidden silently.
                if (effectiveServer != null && livePing != null) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        if (manualTesting) "در حال تست…"
                        else latencyLabel(livePing),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable {
                            if (!manualTesting) serversVm.testSingleServer(effectiveServer.id)
                        }
                    )
                }
                Text(
                    if (autoEnabled && untested) "برای تست و اتصال خودکار، «وصل شو» را بزن"
                    else effectiveServer?.let { it.address + " (" + it.protocol + ")" } ?: "Add a subscription profile to get servers",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (autoEnabled && fastestReachable == null && servers.isNotEmpty() && !untested) {
                    Spacer(Modifier.height(6.dp))
                    Text("All known servers failed — tap Connect to re-test", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                }
                Spacer(Modifier.height(16.dp))
                // Truthful button: says what is actually happening. While the
                // tunnel is LIVE the button is always tappable disconnect —
                // background fills never lock it, they get the optimizing line.
                val showConnecting = !liveTunnel && (isBusy || countingWithAuto)
                val buttonLabel = when {
                    liveTunnel -> null // disconnected below: plain "قطع کن"
                    waitingLoad -> "در حال تست…"
                    countingWithAuto -> "در حال جستجو…"
                    isBusy -> "در حال وصل شدن…"
                    else -> null
                }
                Button(
                    onClick = {
                        if (liveTunnel) disconnect() else checkAndConnect()
                    },
                    enabled = (!showConnecting || liveTunnel),
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (liveTunnel) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    )
                ) {
                    if (buttonLabel != null) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                            Text(buttonLabel, style = MaterialTheme.typography.titleMedium)
                        }
                    } else {
                        Text(if (liveTunnel) "قطع کن" else "وصل شو", style = MaterialTheme.typography.titleMedium)
                    }
                }
                if (switchingLive || (liveTunnel && countingWithAuto)) {
                    Spacer(Modifier.height(6.dp))
                    Text("در حال بهینه‌سازی…", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                }
                if (!liveTunnel && probingIds.isNotEmpty() && !probeIsAuto) {
                    Spacer(Modifier.height(6.dp))
                    Text("تست دستی در جریانه — وصل شدن اونو قطع می‌کنه", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary)
                }
                if (otherVpn && !liveTunnel) {
                    Spacer(Modifier.height(6.dp))
                    Text("یه VPN دیگه فعاله — با اتصال، اون قطع میشه", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary)
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        OutlinedButton(onClick = onNavigateToProfiles, modifier = Modifier.fillMaxWidth()) { Text("Manage Profiles & Servers") }
        Spacer(Modifier.weight(1f))
        Text("Build ${com.zenmax.vpn.BuildConfig.VERSION_NAME} (${com.zenmax.vpn.BuildConfig.VERSION_CODE}) • gvisor MTU ${AppSettings.getMtu(ctx)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
