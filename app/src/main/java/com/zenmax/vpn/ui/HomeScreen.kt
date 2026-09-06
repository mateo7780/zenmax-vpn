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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.net.URLDecoder
import com.zenmax.vpn.service.SingBoxManager
import com.zenmax.vpn.data.isFakeInfo
import com.zenmax.vpn.service.ZenVpnService
import com.zenmax.vpn.viewmodel.ProfilesViewModel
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
/** Max servers in the hot-swap selector pool (config size guard). */
private const val POOL_CAP = 300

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
    val fastestReachable = remember(servers) { servers.filter { it.latencyMs > 0 && !it.isFakeInfo() }.minByOrNull { it.latencyMs } }
    // Auto with nothing alive yet: the card must not present an arbitrary
    // untested server as "the" choice — fastestAny is just list order then.
    val untested = servers.isNotEmpty() && servers.none { it.latencyMs > 0 }
    // A fresh auto probe shows Testing immediately (derived, no new state).
    // Manual mode stays live: tapping connect there must never wait for a test.
    val autoTesting = autoEnabled && probingIds.isNotEmpty() && servers.none { it.latencyMs > 0 }
    val fastestAny = remember(servers) { servers.filterNot { it.isFakeInfo() }.minByOrNull { if (it.latencyMs < 0) Int.MAX_VALUE else it.latencyMs } }
    val effectiveServer = if (autoEnabled) (fastestReachable ?: fastestAny ?: selected) else selected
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
    val uiScope = rememberCoroutineScope()
    // Cold-start guards: flows may be empty on the very first tap.
    var waitingLoad by remember { mutableStateOf(false) }
    // Ladder verify in flight (~2s) — button shows Connecting, taps ignored.
    var verifying by remember { mutableStateOf(false) }
    // verify-first failed under auto — re-entry for the SAME server probes.
    var forceProbeId by remember { mutableStateOf<Long?>(null) }
    // Auto asked for permission first — on grant, probe (never blind-connect).
    var pendingAutoProbe by remember { mutableStateOf(false) }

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
        LogCollector.i("HomeScreen", "startVpnService: ${server.name} (${server.host}:${server.port}) auto=$autoEnabled")
        connectedServerId = server.id
        vpnVm.setConnecting()
        val vpnServer = toVpnServer(server)
        // Selector pool: all alive/latency-known servers of enabled profiles first,
        // then the rest — enables Karing-style hot-swap without tunnel restart.
        // Capped to keep config size sane.
        val pool = emptyList<SingBoxManager.VpnServer>() // no selector pool — clean single outbound per user request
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

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        LogCollector.i("HomeScreen", "VPN permission result: resultCode=${result.resultCode}")
        if (result.resultCode == Activity.RESULT_OK) {
            LogCollector.i("HomeScreen", "VPN permission GRANTED — starting service")
            if (pendingAutoProbe) {
                // Auto path: permission was asked BEFORE the test — probe now,
                // never blind-connect to an untested server. Manual taps never
                // set this flag, so manual behavior is untouched.
                pendingAutoProbe = false
                val ap = profiles.firstOrNull { it.isEnabled } ?: profiles.firstOrNull()
                if (ap != null && servers.none { it.latencyMs > 0 }) {
                    LogCollector.i("HomeScreen", "post-permission auto probe on ${ap.name}")
                    profilesVm.probeProfileServers(ap.id, autoSelectFastest = true, isAuto = true)
                    Toast.makeText(ctx, "در حال پیدا کردن سریع‌ترین سرور…", Toast.LENGTH_SHORT).show()
                } else {
                    effectiveServer?.let { startVpnService(it) }
                }
            } else {
                effectiveServer?.let { startVpnService(it) }
            }
        } else {
            pendingAutoProbe = false
            LogCollector.w("HomeScreen", "VPN permission DENIED by user")
            Toast.makeText(ctx, "VPN permission denied", Toast.LENGTH_SHORT).show()
        }
    }

    fun disconnect() {
        pendingAutoProbe = false
        forceProbeId = null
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

    fun checkAndConnect() {
        val target = effectiveServer
        if (target == null) {
            LogCollector.w("HomeScreen", "No server selected — navigating to servers")
            Toast.makeText(ctx, "Select a server first", Toast.LENGTH_SHORT).show()
            onNavigateToServers()
            return
        }
        // Notification permission first — never gated behind verify/probe.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        // When VPN permission is missing we go straight to the dialog —
        // ladder verify must not intercept (it caused the no-dialog loop).
        var goPermission = false
        // Auto first-run: no HEALTHY server — probe first, auto-connect to
        // the verified winner (autoTarget effect). Never blind-connect to an
        // untested or all-dead list. Any alive server -> normal path below
        // (which verifies-first before connecting).
        // Manual mode never enters here (autoEnabled gate).
        if (autoEnabled && (servers.none { it.latencyMs > 0 } || (forceProbeId != null && effectiveServer?.id == forceProbeId))) {
            forceProbeId = null
            if (waitingLoad) return // cold-start wait already in flight — ignore repeat taps
            val ap = activeProfile
            if (ap == null) {
                // Cold start: flows not loaded yet — wait briefly for the active
                // profile instead of bouncing the user to Servers. Genuinely
                // empty (no profile at all) still navigates after the wait.
                waitingLoad = true
                Toast.makeText(ctx, "در حال بارگذاری…", Toast.LENGTH_SHORT).show()
                uiScope.launch {
                    try {
                        var waited = 0
                        var found: com.zenmax.vpn.data.Profile? = null
                        while (waited < 3000) {
                            delay(200); waited += 200
                            val ps = profilesVm.profiles.value
                            found = ps.firstOrNull { it.isEnabled } ?: ps.firstOrNull()
                            if (found != null) break
                        }
                        if (found != null) {
                            // Re-check alive on fresh data: a concurrent probe may
                            // have delivered winners while we waited — then just
                            // connect instead of firing a redundant probe.
                            val aliveNow = serversVm.servers.value.any { it.latencyMs > 0 }
                            if (aliveNow) {
                                LogCollector.i("HomeScreen", "checkAndConnect: winners arrived during load-wait — connecting")
                                checkAndConnect()
                            } else {
                                LogCollector.i("HomeScreen", "checkAndConnect: profile loaded late, probing ${found.name}")
                                profilesVm.probeProfileServers(found.id, autoSelectFastest = true, isAuto = true)
                                Toast.makeText(ctx, "در حال پیدا کردن سریع‌ترین سرور…", Toast.LENGTH_SHORT).show()
                            }
                        } else {
                            Toast.makeText(ctx, "Select a server first", Toast.LENGTH_SHORT).show()
                            onNavigateToServers()
                        }
                    } finally {
                        waitingLoad = false
                    }
                }
                return
            }
            if (probingIds.isNotEmpty()) {
                if (waitingLoad) return // join-wait already in flight — ignore repeat taps
                // Join the running probe instead of firing a blocked duplicate:
                // an auto probe's target connects us on finish; otherwise we
                // re-enter below once the run settles.
                waitingLoad = true
                Toast.makeText(ctx, "در حال تست سرورها…", Toast.LENGTH_SHORT).show()
                LogCollector.i("HomeScreen", "checkAndConnect: joining running probe $probingIds")
                uiScope.launch {
                    try {
                        var waited = 0
                        while (profilesVm.probingProfileIds.value.isNotEmpty() && waited < 150_000) {
                            delay(500); waited += 500
                        }
                        waitingLoad = false
                        if (profilesVm.probingProfileIds.value.isNotEmpty()) {
                            Toast.makeText(ctx, "تست طول کشید — دوباره تلاش کنید", Toast.LENGTH_LONG).show()
                            return@launch
                        }
                        // The finished probe may have connected us already (autoTarget).
                        val vs = vpnVm.state.value
                        if (vs is VpnViewModel.VpnState.Connected || vs is VpnViewModel.VpnState.Connecting || vs is VpnViewModel.VpnState.Switching) return@launch
                        checkAndConnect()
                    } catch (_: Exception) {
                        waitingLoad = false
                    }
                }
                return
            }
            // No VPN permission yet → ask first, probe AFTER grant (launcher
            // routes back here via pendingAutoProbe). Falls through to the
            // normal path below which opens the permission dialog.
            if (VpnService.prepare(ctx) != null) {
                LogCollector.i("HomeScreen", "checkAndConnect: auto first-run, permission first then probe")
                pendingAutoProbe = true
                goPermission = true
            } else {
                LogCollector.i("HomeScreen", "checkAndConnect: auto first-run, probing ${ap.name} before connect")
                profilesVm.probeProfileServers(ap.id, autoSelectFastest = true, isAuto = true)
                Toast.makeText(ctx, "در حال پیدا کردن سریع‌ترین سرور…", Toast.LENGTH_SHORT).show()
                return
            }
        }
        LogCollector.i("HomeScreen", "checkAndConnect: target=${target.name} auto=$autoEnabled")
        // Ladder: verify-first always (~2s) — never blind-connect, manual or
        // auto. Skipped for immediate reconnects (<30s) and while a probe owns
        // the truth (guard: no parallel cores outside it).
        if (!goPermission && !vpnVm.recentlyDisconnected() && probingIds.isEmpty()) {
            if (waitingLoad || verifying) return // wait already in flight — ignore repeat taps
            verifying = true
            val targetId = target.id
            uiScope.launch {
                try {
                    val ok = serversVm.quickVerify(targetId)
                    verifying = false
                    if (ok) {
                        val fresh = serversVm.servers.value.firstOrNull { it.id == targetId } ?: target
                        startVpnService(fresh)
                    } else {
                        LogCollector.w("HomeScreen", "ladder: ${target.name} failed verify")
                        if (autoEnabled) {
                            forceProbeId = targetId
                            checkAndConnect()
                        } else {
                            Toast.makeText(ctx, "سرور جواب نداد — یکی دیگه انتخاب کن", Toast.LENGTH_LONG).show()
                        }
                    }
                } catch (_: Exception) {
                    verifying = false
                }
            }
            return
        }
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
        } else {
            startVpnService(target)
        }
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
                Text(
                    if (autoEnabled && untested) "Tap Connect to test & auto-connect"
                    else effectiveServer?.let { it.address + " (" + it.protocol + ")" + (if (it.latencyMs >= 0) " • ${it.latencyMs}ms" else "") } ?: "Add a subscription profile to get servers",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (autoEnabled && fastestReachable == null && servers.isNotEmpty() && !untested) {
                    Spacer(Modifier.height(6.dp))
                    Text("All known servers failed — tap Connect to re-test", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                }
                Spacer(Modifier.height(16.dp))
                Button(
                    onClick = {
                        if (liveTunnel) disconnect() else checkAndConnect()
                    },
                    enabled = (!isBusy || switchingLive) && !waitingLoad && !verifying && !autoTesting,
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (liveTunnel) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    )
                ) {
                    if ((isBusy && !switchingLive) || waitingLoad || verifying || autoTesting) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                            Text(if (vpnState is VpnViewModel.VpnState.Connecting || verifying) "Connecting..." else if (waitingLoad || autoTesting) "Testing..." else "Disconnecting...", style = MaterialTheme.typography.titleMedium)
                        }
                    } else {
                        Text(if (liveTunnel) "Disconnect" else "Connect", style = MaterialTheme.typography.titleMedium)
                    }
                }
                if (switchingLive) {
                    Spacer(Modifier.height(6.dp))
                    Text("بهینه‌سازی…", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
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
        Text("Build ${com.zenmax.vpn.BuildConfig.VERSION_NAME} (${com.zenmax.vpn.BuildConfig.VERSION_CODE}) • gvisor MTU 1280", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
