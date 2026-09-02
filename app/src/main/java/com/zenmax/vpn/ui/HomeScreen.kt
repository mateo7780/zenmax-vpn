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
import java.net.URLDecoder
import com.zenmax.vpn.service.SingBoxManager
import com.zenmax.vpn.service.ZenVpnService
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
private const val POOL_CAP = 100

@Composable
fun HomeScreen(
    onNavigateToServers: () -> Unit = {},
    onNavigateToProfiles: () -> Unit = {},
    serversVm: ServersViewModel = viewModel(),
    vpnVm: VpnViewModel = viewModel()
) {
    var showFullName by remember { mutableStateOf(false) }
    val ctx = LocalContext.current
    val vpnState by vpnVm.state.collectAsState()
    val isConnected = vpnState is VpnViewModel.VpnState.Connected
    val isBusy = vpnState is VpnViewModel.VpnState.Connecting || vpnState is VpnViewModel.VpnState.Disconnecting
    val servers by serversVm.servers.collectAsState()
    val selected = servers.firstOrNull { it.isSelected } ?: servers.firstOrNull()
    var autoEnabled by remember { mutableStateOf(AppSettings.isAutoConnectEnabled(ctx)) }
    // Effective server: when auto is ON pick fastest reachable, else selected
    val fastestReachable = remember(servers) { servers.filter { it.latencyMs > 0 }.minByOrNull { it.latencyMs } }
    val fastestAny = remember(servers) { servers.minByOrNull { if (it.latencyMs < 0) Int.MAX_VALUE else it.latencyMs } }
    val effectiveServer = if (autoEnabled) (fastestReachable ?: fastestAny ?: selected) else selected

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

    // ── Auto hot-swap: when VPN is connected + Auto ON, a new probe result
    // that changes fastestReachable should switch LIVE without reconnect ──
    var connectedServerId by remember { mutableStateOf<Long?>(null) }
    var lastAutoSwitchedId by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(isConnected) {
        if (!isConnected) { connectedServerId = null; lastAutoSwitchedId = null }
        else { connectedServerId = effectiveServer?.id }
    }
    LaunchedEffect(fastestReachable?.id) {
        val target = fastestReachable ?: return@LaunchedEffect
        if (!isConnected) return@LaunchedEffect
        val autoOn = AppSettings.isAutoConnectEnabled(ctx)
        if (!autoOn) return@LaunchedEffect
        if (target.id == connectedServerId) return@LaunchedEffect
        if (target.id == lastAutoSwitchedId) return@LaunchedEffect
        if (target.latencyMs <= 0) return@LaunchedEffect
        kotlinx.coroutines.delay(1200)
        if (!AppSettings.isAutoConnectEnabled(ctx)) return@LaunchedEffect
        val curFastest = servers.filter { it.latencyMs > 0 }.minByOrNull { it.latencyMs } ?: return@LaunchedEffect
        if (curFastest.id != target.id) return@LaunchedEffect
        LogCollector.i("HomeScreen", "Auto hot-swap: ${target.name} ${target.latencyMs}ms (was $connectedServerId)")
        val poolServers = servers
            .sortedWith(compareBy({ if (it.latencyMs <= 0) 1 else 0 }, { if (it.latencyMs <= 0) Int.MAX_VALUE else it.latencyMs }))
            .take(POOL_CAP).map { toVpnServer(it) }
        val vpnServer = toVpnServer(target)
        val pool = if (poolServers.any { it.address == vpnServer.address && it.port == vpnServer.port && it.protocol == vpnServer.protocol })
            poolServers else (listOf(vpnServer) + poolServers).take(POOL_CAP + 1)
        try {
            ctx.startService(ZenVpnService.switchServerIntent(ctx, vpnServer, pool))
            lastAutoSwitchedId = target.id
            connectedServerId = target.id
            Toast.makeText(ctx, "⚡ Auto: ${displayNameHome(target)} • ${target.latencyMs}ms", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            LogCollector.e("HomeScreen", "Auto hot-swap failed: ${e.message}")
        }
    }

    fun startVpnService(server: com.zenmax.vpn.data.Server) {
        if (!vpnVm.canAct()) {
            Toast.makeText(ctx, "لطفاً صبر کنید...", Toast.LENGTH_SHORT).show()
            return
        }
        LogCollector.i("HomeScreen", "startVpnService: ${server.name} (${server.host}:${server.port}) auto=$autoEnabled")
        connectedServerId = server.id
        lastAutoSwitchedId = null
        vpnVm.setConnecting()
        val vpnServer = toVpnServer(server)
        // Selector pool: all alive/latency-known servers of enabled profiles first,
        // then the rest — enables Karing-style hot-swap without tunnel restart.
        // Capped to keep config size sane.
        val poolServers = servers
            .sortedWith(compareBy({ if (it.latencyMs <= 0) 1 else 0 }, { if (it.latencyMs <= 0) Int.MAX_VALUE else it.latencyMs }))
            .take(POOL_CAP)
            .map { toVpnServer(it) }
        val pool = if (poolServers.any { it.address == vpnServer.address && it.port == vpnServer.port && it.protocol == vpnServer.protocol })
            poolServers else (listOf(vpnServer) + poolServers).take(POOL_CAP + 1)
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
            effectiveServer?.let { startVpnService(it) }
        } else {
            LogCollector.w("HomeScreen", "VPN permission DENIED by user")
            Toast.makeText(ctx, "VPN permission denied", Toast.LENGTH_SHORT).show()
        }
    }

    fun disconnect() {
        if (!vpnVm.canAct()) {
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
        LogCollector.i("HomeScreen", "checkAndConnect: target=${target.name} auto=$autoEnabled")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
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
            is VpnViewModel.VpnState.Connecting -> "Connecting..."
            is VpnViewModel.VpnState.Disconnecting -> "Disconnecting..."
            is VpnViewModel.VpnState.Failed -> "Failed"
            else -> "Disconnected"
        }
        val statusColor = when (vpnState) {
            is VpnViewModel.VpnState.Connected -> MaterialTheme.colorScheme.primary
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
                        Text("⚡", style = MaterialTheme.typography.titleMedium, color = if (autoEnabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                        Column {
                            Text("⚡ اتوکانکت", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                            Text(
                                if (autoEnabled) (fastestReachable?.let { displayNameHome(it) + " • ${it.latencyMs}ms" } ?: "سریع‌ترین سرور انتخاب می‌شود")
                                else "خاموش — سرور انتخابی دستی",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1
                            )
                        }
                    }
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
            Spacer(Modifier.height(12.dp))
        }
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (showFullName && effectiveServer != null) AlertDialog(onDismissRequest = { showFullName = false }, title = { Text("Server name") }, text = { Text(displayNameHome(effectiveServer)) }, confirmButton = { TextButton(onClick = { showFullName = false }) { Text("باشه") } })
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (autoEnabled) Badge(containerColor = MaterialTheme.colorScheme.primary) { Text("AUTO") }
                    Text(effectiveServer?.let { displayNameHome(it) } ?: "No server selected", style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false).clickable { if (effectiveServer != null) showFullName = true })
                }
                Text(
                    effectiveServer?.let { it.address + " (" + it.protocol + ")" + (if (it.latencyMs >= 0) " • ${it.latencyMs}ms" else "") } ?: "Add a subscription profile to get servers",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (autoEnabled && fastestReachable == null && servers.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text("هنوز تست نشده — با ⚡ در تب Profiles تست کن تا بهترین انتخاب شود", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
                Spacer(Modifier.height(16.dp))
                Button(
                    onClick = {
                        if (isConnected) disconnect() else checkAndConnect()
                    },
                    enabled = !isBusy,
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isConnected) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    )
                ) {
                    if (isBusy) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                            Text(if (vpnState is VpnViewModel.VpnState.Connecting) "Connecting..." else "Disconnecting...", style = MaterialTheme.typography.titleMedium)
                        }
                    } else {
                        Text(if (isConnected) "Disconnect" else "Connect", style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        if (servers.isEmpty()) {
            OutlinedButton(onClick = onNavigateToProfiles) { Text("Manage Profiles") }
        } else {
            TextButton(onClick = onNavigateToServers) { Text("View " + servers.size + " servers") }
        }
        Spacer(Modifier.weight(1f))
        Text("Build ${com.zenmax.vpn.BuildConfig.VERSION_NAME} (${com.zenmax.vpn.BuildConfig.VERSION_CODE}) • gvisor MTU 1280", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
