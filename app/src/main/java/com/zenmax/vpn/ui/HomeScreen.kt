package com.zenmax.vpn.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zenmax.vpn.service.SingBoxManager
import com.zenmax.vpn.service.ZenVpnService
import com.zenmax.vpn.viewmodel.ServersViewModel

@Composable
fun HomeScreen(
    onNavigateToServers: () -> Unit = {},
    serversVm: ServersViewModel = viewModel()
) {
    val ctx = LocalContext.current
    var isConnected by remember { mutableStateOf(false) }
    val servers by serversVm.servers.collectAsState()
    val selected = servers.firstOrNull { it.isSelected } ?: servers.firstOrNull()

    fun toVpnServer(s: com.zenmax.vpn.data.Server): SingBoxManager.VpnServer {
        val proto = when (s.protocol.lowercase()) {
            "vless" -> SingBoxManager.Protocol.VLESS
            "trojan" -> SingBoxManager.Protocol.TROJAN
            "ss", "shadowsocks" -> SingBoxManager.Protocol.SHADOWSOCKS
            "wireguard", "wg" -> SingBoxManager.Protocol.WIREGUARD
            else -> SingBoxManager.Protocol.VMESS
        }
        return SingBoxManager.VpnServer(
            name = s.name,
            address = s.host,
            port = s.port,
            protocol = proto,
            uuid = s.uuid ?: s.password ?: ""
        )
    }

    fun startVpnService(server: com.zenmax.vpn.data.Server) {
        val vpnServer = toVpnServer(server)
        val intent = ZenVpnService.connectIntent(ctx, vpnServer)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ContextCompat.startForegroundService(ctx, intent)
        } else {
            ctx.startService(intent)
        }
        isConnected = true
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Permission result handled; proceed regardless — foreground service can run without it
    }

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            selected?.let { startVpnService(it) }
        } else {
            // VPN permission denied — stay disconnected
            isConnected = false
        }
    }

    fun disconnect() {
        val intent = ZenVpnService.disconnectIntent(ctx)
        ctx.stopService(intent)
        isConnected = false
    }

    fun checkAndConnect() {
        if (selected == null) {
            onNavigateToServers()
            return
        }
        // POST_NOTIFICATIONS permission check on Android 13+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        val prepareIntent = try {
            ZenVpnService.prepareVpn(ctx) ?: VpnService.prepare(ctx)
        } catch (e: Exception) {
            android.util.Log.e("HomeScreen", "VpnService.prepare failed", e)
            null
        }
        if (prepareIntent != null) {
            try {
                vpnPermissionLauncher.launch(prepareIntent)
            } catch (e: Exception) {
                android.util.Log.e("HomeScreen", "Failed to launch VPN permission intent", e)
            }
        } else {
            // Already have VPN permission (prepare returned null) or prepare failed safely
            try {
                startVpnService(selected)
            } catch (e: Exception) {
                android.util.Log.e("HomeScreen", "startVpnService failed", e)
            }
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
                Text(selected?.name ?: "No server selected", style = MaterialTheme.typography.titleMedium)
                Text(
                    selected?.let { it.address + ":" + it.port + " (" + it.protocol + ")" } ?: "Add a subscription profile to get servers",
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
