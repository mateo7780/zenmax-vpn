package com.zenmax.vpn.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zenmax.vpn.data.Server
import com.zenmax.vpn.ui.latencyColor
import com.zenmax.vpn.ui.latencyLabel
import com.zenmax.vpn.viewmodel.ServersViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServersScreen(vm: ServersViewModel = viewModel()) {
    val servers by vm.servers.collectAsState()
    var confirmDelete by remember { mutableStateOf<Server?>(null) }

    Scaffold(topBar = { TopAppBar(title = { Text("Servers", fontWeight = FontWeight.Bold) }) }) { padding ->
        if (servers.isEmpty()) {
            Box(modifier = Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(32.dp)) {
                    Text("No servers imported.", style = MaterialTheme.typography.titleMedium)
                    Text("Add a subscription profile first.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        } else {
            LazyColumn(modifier = Modifier.padding(padding), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(servers, key = { it.id }) { s ->
                    ServerRow(s, onTest = { vm.testLatency(s) }, onSelect = { vm.selectServer(s) }, onDelete = { confirmDelete = s })
                }
            }
        }
    }
    confirmDelete?.let { s ->
        AlertDialog(onDismissRequest = { confirmDelete = null }, title = { Text("Delete server?") }, text = { Text("Delete " + s.name + "?") },
            confirmButton = { TextButton(onClick = { vm.deleteServer(s); confirmDelete = null }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } })
    }
}

@Composable
private fun ServerRow(s: Server, onTest: () -> Unit, onSelect: () -> Unit, onDelete: () -> Unit) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(s.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    if (s.isSelected) Badge { Text("active") }
                }
                Text(s.address + ":" + s.port + "  " + s.protocol.uppercase(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (s.sni != null) Text("SNI: " + s.sni, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Badge(containerColor = latencyColor(s.latencyMs)) { Text(latencyLabel(s.latencyMs), color = MaterialTheme.colorScheme.onPrimary) }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    IconButton(onClick = onTest, modifier = Modifier.size(32.dp)) { Icon(Icons.Filled.Refresh, contentDescription = "Test", modifier = Modifier.size(18.dp)) }
                    IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) { Icon(Icons.Filled.Delete, contentDescription = "Delete", modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error) }
                }
            }
        }
        Row(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onSelect, enabled = !s.isSelected, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) { Text(if (s.isSelected) "Selected" else "Use") }
        }
    }
}
