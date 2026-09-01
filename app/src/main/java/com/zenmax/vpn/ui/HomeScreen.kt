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


private fun displayNameHome(s: com.zenmax.vpn.data.Server): String {
    val n = s.name.trim()
    if (n.isEmpty()) return s.address
    val looksGarbled = n.contains("&") || n.contains("{") || n.contains("}") || n.contains("�") || n.contains("⬧") ||
        n.any { it.code < 0x20 && it != '\n' && it != '\r' && it != '\t' } ||
        n.any { it.code in 0x7F..0x9F } || (n.length > 16 && !n.contains(" ") && n.matches(Regex("^[A-Za-z0-9+/_\\-]{10,}$")))
    // Repair mojibake: try ISO first (control-byte case), then strip ð (emoji case)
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
    // Try fresh decode from rawUri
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
                    // Try ISO-8859-1 repair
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
    // Last resort: strip binary chars but keep readable Persian/emoji part
    val cleaned = n.filter { it.code >= 0x20 && it.code !in 0x7F..0x9F && it != '\uFFFD' && it != '\u25A7' }.replace("�", "").replace("⬧", "").trim()
    if (cleaned.length >= 2) return cleaned
    return s.address
}
@Composable
fun HomeScreen(
    onNavigateToServers: () -> Unit = {},
    serversVm: ServersViewModel = viewModel()
) {
    var showFullName by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    val ctx = LocalContext.current
    var isConnected by remember { mutableStateOf(false) }
    val servers by serversVm.servers.collectAsState()
    val selected = servers.firstOrNull { it.isSelected } ?: servers.firstOrNull()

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
            s.publicKey?.isNotEmpty() == true ||   // reality implies TLS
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

    fun startVpnService(server: com.zenmax.vpn.data.Server) {
        LogCollector.i("HomeScreen", "startVpnService: ${server.name} (${server.host}:${server.port})")
        val vpnServer = toVpnServer(server)
        val intent = ZenVpnService.connectIntent(ctx, vpnServer)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(ctx, intent)
            } else {
                ctx.startService(intent)
            }
            isConnected = true
            LogCollector.i("HomeScreen", "VPN service started successfully")
        } catch (e: Exception) {
            LogCollector.e("HomeScreen", "Failed to start VPN service: ${e.message}", e)
            Toast.makeText(ctx, "Failed to start VPN: ${e.message}", Toast.LENGTH_LONG).show()
            isConnected = false
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        LogCollector.i("HomeScreen", "POST_NOTIFICATIONS permission: ${if (granted) "granted" else "denied"}")
    }

    // VPN permission launcher — this shows the Android system dialog
    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        LogCollector.i("HomeScreen", "VPN permission result: resultCode=${result.resultCode}")
        if (result.resultCode == Activity.RESULT_OK) {
            LogCollector.i("HomeScreen", "VPN permission GRANTED — starting service")
            selected?.let { startVpnService(it) }
        } else {
            LogCollector.w("HomeScreen", "VPN permission DENIED by user")
            Toast.makeText(ctx, "VPN permission denied", Toast.LENGTH_SHORT).show()
            isConnected = false
        }
    }

    fun disconnect() {
        LogCollector.i("HomeScreen", "Disconnecting VPN")
        val intent = ZenVpnService.disconnectIntent(ctx)
        // Use startService so onStartCommand receives ACTION_DISCONNECT
        // stopService() kills service immediately without triggering onStartCommand
        try {
            ctx.startService(intent)
        } catch (e: Exception) {
            LogCollector.e("HomeScreen", "disconnect startService failed: ${e.message}")
            // Fallback: force stop
            ctx.stopService(ZenVpnService.disconnectIntent(ctx))
        }
        isConnected = false
    }

    fun checkAndConnect() {
        if (selected == null) {
            LogCollector.w("HomeScreen", "No server selected — navigating to servers")
            Toast.makeText(ctx, "Select a server first", Toast.LENGTH_SHORT).show()
            onNavigateToServers()
            return
        }

        LogCollector.i("HomeScreen", "checkAndConnect: selected=${selected!!.name}")

        // POST_NOTIFICATIONS permission on Android 13+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                LogCollector.i("HomeScreen", "Requesting POST_NOTIFICATIONS permission")
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        // VPN permission — VpnService.prepare() shows system dialog
        LogCollector.i("HomeScreen", "Calling VpnService.prepare()...")
        val prepareIntent: android.content.Intent? = try {
            VpnService.prepare(ctx)
        } catch (e: Exception) {
            LogCollector.e("HomeScreen", "VpnService.prepare() threw exception: ${e.message}", e)
            null
        }

        if (prepareIntent != null) {
            // Permission not yet granted — launch system VPN dialog
            LogCollector.i("HomeScreen", "VPN permission needed — launching system dialog")
            Toast.makeText(ctx, "VPN permission dialog opening...", Toast.LENGTH_SHORT).show()
            try {
                vpnPermissionLauncher.launch(prepareIntent)
            } catch (e: Exception) {
                LogCollector.e("HomeScreen", "Failed to launch VPN permission intent: ${e.message}", e)
                Toast.makeText(ctx, "Error: ${e.message}", Toast.LENGTH_LONG).show()
            }
        } else {
            // prepare() returned null = permission already granted
            LogCollector.i("HomeScreen", "VPN permission already granted — starting service directly")
            startVpnService(selected!!)
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(24.dp))
        Text("ZenMax VPN", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
        Text(
            if (isConnected) "Connected" else "Disconnected",
            style = MaterialTheme.typography.titleMedium,
            color = if (isConnected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(24.dp))
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (showFullName && selected != null) AlertDialog(onDismissRequest = { showFullName = false }, title = { Text("Server name") }, text = { Text(displayNameHome(selected)) }, confirmButton = { TextButton(onClick = { showFullName = false }) { Text("باشه") } })
                Text(selected?.let { displayNameHome(it) } ?: "No server selected", style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.clickable { if (selected != null) showFullName = true })
                Text(
                    selected?.let { it.address + " (" + it.protocol + ")" } ?: "Add a subscription profile to get servers",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(16.dp))
                Button(
                    onClick = {
                        if (isConnected) {
                            disconnect()
                        } else {
                            checkAndConnect()
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isConnected) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    )
                ) { Text(if (isConnected) "Disconnect" else "Connect", style = MaterialTheme.typography.titleMedium) }
            }
        }
        Spacer(Modifier.height(16.dp))
        if (servers.isEmpty()) {
            OutlinedButton(onClick = onNavigateToServers) { Text("Manage Profiles") }
        } else {
            TextButton(onClick = onNavigateToServers) { Text("View " + servers.size + " servers") }
        }
        Spacer(Modifier.weight(1f))
        Text("MVP stub — sing-box integration via libbox planned", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
