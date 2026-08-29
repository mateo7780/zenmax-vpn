package com.zenmax.vpn.ui

import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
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

    Column(modifier = Modifier.fillMaxSize().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(24.dp))
        Text("ZenMax VPN", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
        Text(if (isConnected) "Connected" else "Disconnected", style = MaterialTheme.typography.titleMedium, color = if (isConnected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(24.dp))
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(selected?.name ?: "No server selected", style = MaterialTheme.typography.titleMedium)
                Text(selected?.let { it.address + ":" + it.port + " (" + it.protocol + ")" } ?: "Add a subscription profile to get servers", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(16.dp))
                Button(
                    onClick = {
                        if (isConnected) {
                            ctx.startService(Intent(ctx, ZenVpnService::class.java).apply { action = ZenVpnService.ACTION_DISCONNECT })
                            isConnected = false
                        } else {
                            if (selected == null) { onNavigateToServers(); return@Button }
                            val intent = Intent(ctx, ZenVpnService::class.java).apply {
                                action = ZenVpnService.ACTION_CONNECT
                                putExtra("server_name", selected.name)
                            }
                            ctx.startService(intent)
                            isConnected = true
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = if (isConnected) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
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
