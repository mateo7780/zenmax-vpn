package com.zenmax.vpn.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.foundation.clickable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zenmax.vpn.data.Server
import com.zenmax.vpn.data.isFakeInfo
import com.zenmax.vpn.ui.latencyColor
import com.zenmax.vpn.ui.latencyLabel
import java.net.URLDecoder
import com.zenmax.vpn.log.LogCollector
import com.zenmax.vpn.service.ZenVpnService
import com.zenmax.vpn.viewmodel.ProfilesViewModel
import com.zenmax.vpn.viewmodel.ServersViewModel
import com.zenmax.vpn.viewmodel.VpnViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServersScreen(vm: ServersViewModel = viewModel(), vpnVm: VpnViewModel = viewModel(), profilesVm: ProfilesViewModel = viewModel()) {
    val servers by vm.servers.collectAsState()
    LaunchedEffect(vpnVm) { vm.attachVpnViewModel(vpnVm) }
    val vpnState by vpnVm.state.collectAsState()
    // Same family as the Home connect bug: no selection change while the tunnel is in flight.
    val vpnBusy = vpnState is VpnViewModel.VpnState.Connecting || vpnState is VpnViewModel.VpnState.Disconnecting || vpnState is VpnViewModel.VpnState.Switching
    val switchMessage by vm.switchMessage.collectAsState()
    var confirmDelete by remember { mutableStateOf<Server?>(null) }
    val ctx = LocalContext.current
    var autoEnabled by remember { mutableStateOf(AppSettings.isAutoConnectEnabled(ctx)) }
    var sortByPing by remember { mutableStateOf(AppSettings.isSortByPingEnabled(ctx)) }
    val fastest = remember(servers) { servers.filter { it.latencyMs > 0 && !it.isFakeInfo() }.minByOrNull { it.latencyMs } }

    DisposableEffect(ctx) {
        val prefs = ctx.getSharedPreferences(AppSettings.PREFS, android.content.Context.MODE_PRIVATE)
        sortByPing = AppSettings.isSortByPingEnabled(ctx)
        autoEnabled = AppSettings.isAutoConnectEnabled(ctx)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                AppSettings.KEY_SORT_BY_PING -> sortByPing = AppSettings.isSortByPingEnabled(ctx)
                AppSettings.KEY_AUTO_CONNECT -> autoEnabled = AppSettings.isAutoConnectEnabled(ctx)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    // Stable per-profile numbering: each profile's servers numbered 1..N by id ASC, stable across sorts
    val idToStableNumber = remember(servers) {
        servers.groupBy { it.profileId }.flatMap { (_, group) ->
            group.sortedBy { it.id }.mapIndexed { idx, s -> s.id to (idx + 1) }
        }.toMap()
    }

    // Sort toggle — OFF: insertion order (id ASC), ON: lowest ping first, untested last
    val displayedServers = remember(servers, sortByPing) {
        if (!sortByPing) servers.sortedBy { it.id }
        else servers.sortedWith(compareBy(
            { if (it.latencyMs <= 0) 1 else 0 },
            { if (it.latencyMs <= 0) Int.MAX_VALUE else it.latencyMs },
            { it.name.lowercase() }
        ))
    }

    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(switchMessage) {
        switchMessage?.let {
            snackbarHostState.showSnackbar(it)
            vm.clearSwitchMessage()
        }
    }
    Scaffold(
        topBar = { TopAppBar(title = { Text("Servers", fontWeight = FontWeight.Bold) }) },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        if (servers.isEmpty()) {
            Box(modifier = Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(32.dp)) {
                    Text("No servers imported.", style = MaterialTheme.typography.titleMedium)
                    Text("Add a subscription profile first.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        } else {
            LazyColumn(modifier = Modifier.padding(padding), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item(key = "auto_header") {
                    ElevatedCard(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.elevatedCardColors(
                            containerColor = if (autoEnabled) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant
                        )
                    ) {
                        Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("⚡", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                                    Text("⚡ Auto — Best Server", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                    if (autoEnabled) Badge(containerColor = MaterialTheme.colorScheme.primary) { Text("ON") }
                                }
                                Text(
                                    fastest?.let { displayName(it) + " • ${it.latencyMs}ms • ${it.protocol}" } ?: "Turn on Auto to select fastest automatically",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1
                                )
                            }
                            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Switch(checked = autoEnabled, onCheckedChange = {
                                    autoEnabled = it
                                    AppSettings.setAutoConnectEnabled(ctx, it)
                                    LogCollector.i("ServersScreen", "Auto-connect ${if (it) "enabled" else "disabled"}")
                                    if (!it) {
                                        // Same contract as Home: switch OFF cancels auto's
                                        // own work only — live tunnel and manual attempts stay.
                                        val hadTarget = profilesVm.autoTarget.value != null
                                        val autoProbe = profilesVm.isAutoProbeRunning
                                        profilesVm.clearAutoTarget()
                                        profilesVm.clearGatedWinner()
                                        if (autoProbe) {
                                            try { profilesVm.cancelProbe() } catch (_: Exception) {}
                                        } else if (hadTarget && (vpnState is VpnViewModel.VpnState.Connecting || vpnState is VpnViewModel.VpnState.Switching)) {
                                            vpnVm.resetToDisconnected()
                                            try { ctx.startService(ZenVpnService.disconnectIntent(ctx)) } catch (_: Exception) {}
                                        }
                                    }
                                })
                                if (fastest != null) {
                                    Button(
                                        onClick = { vm.selectServer(fastest) },
                                        enabled = !fastest.isSelected && !vpnBusy,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                    ) { Text(if (fastest.isSelected) "Selected" else "Use Fastest", style = MaterialTheme.typography.labelSmall) }
                                }
                            }
                        }
                    }
                }
                item(key = "sort_toggle") {
                    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                Text("مرتب‌سازی بر اساس پینگ", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                Text(
                                    if (sortByPing) "Lowest ping first • Untested last" else "Default order",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(checked = sortByPing, onCheckedChange = {
                                sortByPing = it
                                AppSettings.setSortByPingEnabled(ctx, it)
                            })
                        }
                    }
                }
                items(displayedServers, key = { it.id }) { s ->
                    ServerRow(s, stableNumber = idToStableNumber[s.id] ?: 0, selectEnabled = !vpnBusy, onSelect = { vm.selectServer(s) }, onDelete = { confirmDelete = s })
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

@Composable
private fun ServerRow(s: Server, stableNumber: Int, selectEnabled: Boolean = true, onSelect: () -> Unit, onDelete: () -> Unit) {
    var showFullName by remember { mutableStateOf(false) }
    if (showFullName) {
        AlertDialog(onDismissRequest = { showFullName = false }, title = { Text("Server name") }, text = { Text(displayName(s)) },
            confirmButton = { TextButton(onClick = { showFullName = false }) { Text("OK") } })
    }
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            // Stable number badge — Karing-style separate indicator before name
            Box(
                modifier = Modifier.size(28.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center
            ) {
                Text("$stableNumber", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(displayName(s), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false).clickable { showFullName = true })
                    if (s.isSelected) Badge { Text("active") }
                    if (s.isTesting) CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                }
                Text(s.address + "  " + s.protocol.uppercase(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (s.isFakeInfo()) Text("Info — not connectable", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                if (s.sni != null) Text("SNI: " + s.sni, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Badge(containerColor = latencyColor(s.latencyMs)) { Text(latencyLabel(s.latencyMs), color = MaterialTheme.colorScheme.onPrimary) }
                IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) { Icon(Icons.Filled.Delete, contentDescription = "Delete", modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error) }
            }
        }
        Row(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onSelect, enabled = !s.isSelected && selectEnabled, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) { Text(if (s.isSelected) "Selected" else "Use") }
        }
    }
}
