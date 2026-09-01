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
import androidx.compose.foundation.clickable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zenmax.vpn.data.Server
import com.zenmax.vpn.ui.latencyColor
import com.zenmax.vpn.ui.latencyLabel
import java.net.URLDecoder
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
        AlertDialog(onDismissRequest = { confirmDelete = null }, title = { Text("Delete server?") }, text = { Text("Delete " + displayName(s) + "?") },
            confirmButton = { TextButton(onClick = { vm.deleteServer(s); confirmDelete = null }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } })
    }
}


private fun displayName(s: Server): String {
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
private fun ServerRow(s: Server, onTest: () -> Unit, onSelect: () -> Unit, onDelete: () -> Unit) {
    var showFullName by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    if (showFullName) {
        AlertDialog(onDismissRequest = { showFullName = false }, title = { Text("Server name") }, text = { Text(displayName(s)) },
            confirmButton = { TextButton(onClick = { showFullName = false }) { Text("باشه") } })
    }
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(displayName(s), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false).clickable { showFullName = true })
                    if (s.isSelected) Badge { Text("active") }
                }
                Text(s.address + "  " + s.protocol.uppercase(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
