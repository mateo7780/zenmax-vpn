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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.net.URLDecoder
import com.zenmax.vpn.service.SingBoxManager
import com.zenmax.vpn.data.isAliveFresh
import com.zenmax.vpn.data.isFakeInfo
import com.zenmax.vpn.service.ZenVpnService
import com.zenmax.vpn.viewmodel.ProfilesViewModel
import com.zenmax.vpn.viewmodel.ProbeScope
import com.zenmax.vpn.viewmodel.ServersViewModel
import com.zenmax.vpn.viewmodel.VpnViewModel

private fun displayNameHome(s: com.zenmax.vpn.data.Server): String {
    val n = s.name.trim()
    if (n.isEmpty()) return s.address
    val looksGarbled = n.contains("&") || n.contains("{") || n.contains("}") || n.contains("�") || n.contains("⬧") ||
        n.any { it.code < 0x20 && it != '\n' && it != '\r' && it != '\t' } ||
        n.any { it.code in 0x7F..0x9F } || (n.length > 16 && !n.contains(" ") && n.matches(Regex("^[A-Za-z0-9+/_\\-]{10,}$")))
    if (n.contains("ð") || n.contains("Ã") || n.contains("Â")) {
        try {
            val repaired = String(n.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8).trim()
            if (repaired.isNotEmpty() && !repaired.contains("�") && !repaired.contains("⬧") && repaired.all { it.code >= 0x20 && it.code !in 0x7F..0x9F }) return repaired
        } catch (_: Exception) {}
        val stripped = n.replace("ð", "").replace("Ã", "").replace("Â", "").trim()
        val cleanedStripped = stripped.filter { it.code >= 0x20 && it.code !in 0x7F..0x9F && it != '\uFFFD' && it != '\u25A7' }.replace("�", "").replace("⬧", "").trim()
        if (cleanedStripped.length >= 2) return cleanedStripped
        if (stripped.length >= 2 && !stripped.contains("�") && !stripped.contains("⬧")) return stripped
    }
    if (!looksGarbled) return n
    val raw = s.rawUri
    if (raw.contains("#")) {
        val rawTag = raw.substringAfter("#")
        if (rawTag.isNotEmpty()) {
            try {
                val escaped = rawTag.replace("+", "%2B")
                val decoded = URLDecoder.decode(escaped, "UTF-8").trim()
                if (decoded.isNotEmpty() && !decoded.contains("�") && !decoded.contains("⬧")) {
                    if (decoded.length in 4..64 && decoded.matches(Regex("^[A-Za-z0-9+/_-]+=*$"))) {
                        try {
                            val b = android.util.Base64.decode(decoded, android.util.Base64.DEFAULT)
                            val asStr = String(b, Charsets.UTF_8).trim()
                            if (asStr.isNotEmpty() && !asStr.contains("�") && !asStr.contains("⬧")) return asStr
                        } catch (_: Exception) {}
                    }
                    if (decoded.contains("Ã") || decoded.contains("Â")) {
                        try {
                            val repaired = String(decoded.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8).trim()
                            if (repaired.isNotEmpty() && !repaired.contains("�") && !repaired.contains("⬧")) return repaired
                        } catch (_: Exception) {}
                    }
                    return decoded
                }
            } catch (_: Exception) {}
        }
    }
    val cleaned = n.filter { it.code >= 0x20 && it.code !in 0x7F..0x9F && it != '\uFFFD' && it != '\u25A7' }.replace("�", "").replace("⬧", "").trim()
    if (cleaned.length >= 2) return cleaned
    return s.address
}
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
    val probeIsAuto by profilesVm.probeIsAuto.collectAsState()
    val activeProfile = profiles.firstOrNull { it.isEnabled } ?: profiles.firstOrNull()
    val selected = servers.firstOrNull { it.isSelected } ?: servers.firstOrNull()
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
    val effectiveServer = if (autoEnabled) {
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
            rawUri = s.rawUri
        )
    }

    var connectedServerId by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(isConnected) {
        if (!isConnected) connectedServerId = null else connectedServerId = effectiveServer?.id
    }

    fun startVpnService(server: com.zenmax.vpn.data.Server) {
        if (!vpnVm.canAct()) {
            Toast.makeText(ctx, "لطفاً صبر کنید...", Toast.LENGTH_SHORT).show()
            return
        }
        // OOM invariant: never start the engine while probe cores run.
        // Post-connect ensureCoverage restarts the fill if still needed.
        try { profilesVm.cancelProbe() } catch (_: Exception) {}
        LogCollector.i("HomeScreen", "startVpnService: ${server.name} (${server.host}:${server.port}) auto=$autoEnabled")
        connectedServerId = server.id
        vpnVm.setConnecting()
        val vpnServer = toVpnServer(server)
        // Karing/mihomo model: in AUTO mode the connect intent carries a pool of
        // proven servers; the LIVE config then holds a urltest group and the
        // CORE picks/hot-switches inside the tunnel (no teardown, no button
        // state churn). Manual mode keeps the clean single outbound.
        val pool = if (autoEnabled) {
            servers.asSequence()
                .filter { it.id != server.id && !it.isFakeInfo() && it.isAliveFresh() }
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
        // Internet check REMOVED: weak signal was blocked from even trying.
        // Tries will decide honestly (2 quick verifies, then optimistic).
        // Notification permission first — never gated behind verify/probe.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        // Fix D (permission FIRST): synchronous prepare check + instant dialog
        // while the user is on screen. Tries run only after grant — requesting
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
        // Item 5: optimistic connect. Manual -> selected, straight through.
        // Auto -> up to 3 launch tries (rate, ping, list order) via fast
        // verify (~2s each); then connect to the 4th (single) if all fail.
        // Pool fills in background afterwards (item 6 engine). No probe-first
        // branch, no join-waits, no Testing states — tap always acts now.
        if (!autoEnabled) {
            val target = effectiveServer
            if (target == null) {
                routeNoServer()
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
        // Fresh winner? Skip tries, connect at once — but ONLY if tested
        // within the last 60s. isAliveFresh defaults to 10min, and a lot can
        // die in 10min (dead-on-arrival tunnel). Older verdicts go through
        // the 3 quick tries instead (~seconds, still honest).
        val fresh = cands.firstOrNull { it.isAliveFresh(nowC, 60_000) }
            ?: cands.firstOrNull { it.latencyMs > 0 }
        if (fresh != null) {
            LogCollector.i("HomeScreen", "checkAndConnect: fresh ${fresh.name} — immediate connect")
            startVpnService(fresh)
            return
        }
        // Launch tries: fast verify each, first pass wins. Repeat taps
        // ignored while tries run (waitingLoad). Fix A: NO setConnecting()
        // here — startVpnService owns the state, otherwise canAct() blocks
        // our own start and the button spins forever.
        if (waitingLoad) return
        waitingLoad = true
        // FIX scope-left-composition (#7): launch-tries must survive leaving the
        // Home screen — uiScope (rememberCoroutineScope) dies with composition and
        // kills verify mid-flight. ProbeScope is app-lifetime on Main, so state
        // writes stay legal. Auto-off still aborts inside via the enabled check.
        ProbeScope.scope.launch {
            try {
                // Parallel launch tries (1 warm pool slot each): all 3 race,
                // first passing candidate in ranking order wins. ~3s worst
                // case instead of ~9s serial. Auto-off aborts before launch.
                val trio = cands.take(2)
                // First winner in rank order connects at once — losers are
                // cancelled instead of awaited (awaitAll waited for slowest).
                val deferreds = trio.map { c ->
                    async {
                        val ok = try { serversVm.quickVerify(c.id) } catch (_: Exception) { false }
                        if (!ok) LogCollector.i("HomeScreen", "launch try failed: ${c.name} — out")
                        if (ok) c else null
                    }
                }
                var launched: com.zenmax.vpn.data.Server? = null
                try {
                    for (d in deferreds) {
                        val r = d.await()
                        if (r != null) { launched = r; break }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                } finally {
                    deferreds.forEach { if (!it.isCompleted) it.cancel() }
                }
                if (!AppSettings.isAutoConnectEnabled(ctx)) {
                    LogCollector.i("HomeScreen", "launch tries aborted — auto turned off")
                    return@launch
                }
                if (launched != null) {
                    LogCollector.i("HomeScreen", "checkAndConnect: launching ${launched.name} (verified=true)")
                    startVpnService(launched)
                    return@launch
                }
                // All 3 failed -> optimistic connect to best-rated NOW (~1s).
                // The ~10s rescue wait is GONE from the connect path: the
                // post-connect fill (scenario-3) runs in background, and if the
                // guess was dead the rescue reload / stillborn watchdog heals
                // it in place (~10s, TUN kept). Cap on waiting: ~4s, always.
                val pid = activeProfile?.id
                if (pid == null) {
                    val target = cands.getOrNull(3) ?: cands.first()
                    LogCollector.i("HomeScreen", "checkAndConnect: launching ${target.name} (verified=false, no profile)")
                    startVpnService(target)
                    return@launch
                }
                val best = cands.first()
                LogCollector.i("HomeScreen", "checkAndConnect: all tries failed — optimistic ${best.name} + background fill")
                Toast.makeText(ctx, "تست سریع جواب نداد — وصل به بهترین، جستجو در پس‌زمینه…", Toast.LENGTH_LONG).show()
                startVpnService(best)
                return@launch
            } finally {
                waitingLoad = false
            }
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
    // q7: if counting finished and still zero fresh while auto ON, tell user
    var wasCounting by remember { mutableStateOf(false) }
    LaunchedEffect(probingIds, waitingLoad) {
        val counting = probingIds.isNotEmpty() || waitingLoad
        if (wasCounting && !counting && autoEnabled && !liveTunnel && !isBusy) {
            val freshNow = servers.count { it.isAliveFresh() && !it.isFakeInfo() }
            if (freshNow == 0 && servers.isNotEmpty()) {
                Toast.makeText(ctx, "هیچ لوله‌ی بازی پیدا نشد — رعد بزن یا بسته رو عوض کن", Toast.LENGTH_LONG).show()
            }
        }
        wasCounting = counting
    }

    Column(modifier = Modifier.fillMaxSize().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(12.dp))
        Text("ZenMax VPN", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
        val statusText = when (vpnState) {
            is VpnViewModel.VpnState.Connected -> "Connected"
            is VpnViewModel.VpnState.Switching -> "Connected"
            is VpnViewModel.VpnState.Connecting -> "Connecting..."
            is VpnViewModel.VpnState.Disconnecting -> "Disconnecting..."
            is VpnViewModel.VpnState.Failed -> "Failed"
            else -> "Disconnected"
        }
        val statusColor = when (vpnState) {
            is VpnViewModel.VpnState.Connected -> MaterialTheme.colorScheme.primary
            is VpnViewModel.VpnState.Switching -> MaterialTheme.colorScheme.primary
            is VpnViewModel.VpnState.Connecting, is VpnViewModel.VpnState.Disconnecting -> MaterialTheme.colorScheme.secondary
            is VpnViewModel.VpnState.Failed -> MaterialTheme.colorScheme.error
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }
        Text(statusText, style = MaterialTheme.typography.titleMedium, color = statusColor)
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
                            Text("Auto-Connect", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                            Text(
                                if (autoEnabled) (fastestReachable?.let { fastestName(it) + " • ${it.latencyMs}ms" } ?: "Fastest server will be selected")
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
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (autoEnabled) Badge(containerColor = MaterialTheme.colorScheme.primary) { Text("AUTO") }
                    Text(
                        if (autoEnabled && untested) "Not tested yet"
                        else effectiveName ?: "No server selected",
                        style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false).clickable { if (effectiveServer != null && !(autoEnabled && untested)) showFullName = true })
                }
                // Selected-server latency as a small chip next to the name
                // (address line stays clean). Value is live: servers flow
                // updates whenever the core re-pings (free signal, no cost).
                val livePing = servers.firstOrNull { it.id == effectiveServer?.id }?.latencyMs
                if (effectiveServer != null && livePing != null && livePing > 0) {
                    Spacer(Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AssistChip(
                            onClick = {},
                            enabled = false,
                            label = { Text("${livePing}ms", style = MaterialTheme.typography.labelSmall) },
                            colors = AssistChipDefaults.assistChipColors(
                                disabledLabelColor = MaterialTheme.colorScheme.primary
                            )
                        )
                    }
                }
                Text(
                    if (autoEnabled && untested) "Tap Connect to test & auto-connect"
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
        // Live-tunnel latency card: only exists while the tunnel is up.
        // Source: the connection-stats channel the core already publishes
        // (rttMs via libbox connections) — zero extra traffic.
        if (liveTunnel) {
            Spacer(Modifier.height(16.dp))
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("⚡", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("لتنسی زنده", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        Text(
                            connectedServerId?.let { cid -> servers.firstOrNull { it.id == cid } }?.let {
                                val ms = it.latencyMs
                                if (ms > 0) "${it.name} • ${ms}ms" else "${it.name} • در حال اندازه‌گیری…"
                            } ?: "در حال اندازه‌گیری…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        OutlinedButton(onClick = onNavigateToProfiles, modifier = Modifier.fillMaxWidth()) { Text("Manage Profiles & Servers") }
        Spacer(Modifier.weight(1f))
        Text("Build ${com.zenmax.vpn.BuildConfig.VERSION_NAME} (${com.zenmax.vpn.BuildConfig.VERSION_CODE}) • gvisor MTU 1280", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
