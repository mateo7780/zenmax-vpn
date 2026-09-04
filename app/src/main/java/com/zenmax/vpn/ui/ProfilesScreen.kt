package com.zenmax.vpn.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zenmax.vpn.data.Profile
import com.zenmax.vpn.data.Server
import com.zenmax.vpn.viewmodel.ProfilesViewModel
import com.zenmax.vpn.viewmodel.ServersViewModel
import com.zenmax.vpn.viewmodel.VpnViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfilesScreen(
    profilesVm: ProfilesViewModel = viewModel(),
    serversVm: ServersViewModel = viewModel(),
    vpnVm: VpnViewModel = viewModel(),
    onNavigateToServers: () -> Unit = {}
) {
    val profiles by profilesVm.profiles.collectAsState()
    val servers by serversVm.servers.collectAsState()
    val isLoading by profilesVm.isLoading.collectAsState()
    val probingIds by profilesVm.probingProfileIds.collectAsState()
    val isProbing by profilesVm.isProbing.collectAsState()
    val probeError by profilesVm.probeError.collectAsState()
    val singleTestingIds by serversVm.singleTestingIds.collectAsState()
    var showAdd by remember { mutableStateOf(false) }
    var editTarget by remember { mutableStateOf<Profile?>(null) }
    var confirmDelete by remember { mutableStateOf<Profile?>(null) }
    var expandedIds by remember { mutableStateOf(setOf<Long>()) }
    val ctx = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(probeError) { probeError?.let { snackbarHostState.showSnackbar(it); profilesVm.clearProbeError() } }

    // Packet inspector dialog state
    val inspection by serversVm.inspection.collectAsState()
    val deepInspection by serversVm.deepInspection.collectAsState()
    if (deepInspection != null) {
        AlertDialog(
            onDismissRequest = { serversVm.clearDeepInspection() },
            title = { Text("🧪 ${deepInspection!!.serverName} — تست عمیق 3-URL") },
            text = {
                val clipboard = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("نتیجه عمیق", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        TextButton(onClick = { clipboard.setPrimaryClip(android.content.ClipData.newPlainText("deep", deepInspection!!.verdict)) }) { Text("کپی") }
                    }
                    SelectionContainer { Text(deepInspection!!.verdict, style = MaterialTheme.typography.bodySmall) }
                    Spacer(Modifier.height(8.dp))
                    SelectionContainer { Text("${deepInspection!!.host}:${deepInspection!!.port} • ${deepInspection!!.protocol}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("— timeline —", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        TextButton(onClick = { clipboard.setPrimaryClip(android.content.ClipData.newPlainText("deep-timeline", deepInspection!!.timeline.joinToString("\n"))) }) { Text("کپی") }
                    }
                    SelectionContainer { Column { deepInspection!!.timeline.forEach { Text(it, style = MaterialTheme.typography.labelSmall, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace) } } }
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("— outbound JSON —", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        TextButton(onClick = { clipboard.setPrimaryClip(android.content.ClipData.newPlainText("deep-json", deepInspection!!.outboundJsonPretty)) }) { Text("کپی") }
                    }
                    SelectionContainer { Text(deepInspection!!.outboundJsonPretty, style = MaterialTheme.typography.labelSmall, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace) }
                }
            },
            confirmButton = { TextButton(onClick = { serversVm.clearDeepInspection() }) { Text("بستن") } }
        )
    } else if (inspection != null) {
        AlertDialog(
            onDismissRequest = { serversVm.clearInspection() },
            title = { Text("🔍 ${inspection!!.serverName}") },
            text = {
                val clipboard = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("نتیجه", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        TextButton(onClick = {
                            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("verdict", inspection!!.verdict))
                        }) { Text("کپی") }
                    }
                    SelectionContainer { Text(inspection!!.verdict, style = MaterialTheme.typography.bodySmall) }
                    Spacer(Modifier.height(8.dp))
                    SelectionContainer {
                        Text("${inspection!!.host}:${inspection!!.port} • ${inspection!!.protocol} • delay=${if (inspection!!.delayMs>0) "${inspection!!.delayMs}ms" else "failed"}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.height(6.dp))
                    SelectionContainer {
                        Column {
                            Text("SNI=${inspection!!.sni}  net=${inspection!!.network} path=${inspection!!.path}", style = MaterialTheme.typography.labelSmall)
                            Text("utls=${inspection!!.utlsFingerprint}  record_fragment=${inspection!!.recordFragment}  fragment=${inspection!!.tcpFragment}", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("— timeline —", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        TextButton(onClick = {
                            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("timeline", inspection!!.timeline.joinToString("\n")))
                        }) { Text("کپی") }
                    }
                    SelectionContainer {
                        Column { inspection!!.timeline.forEach { Text(it, style = MaterialTheme.typography.labelSmall, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace) } }
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("— outbound JSON —", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        TextButton(onClick = {
                            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("outbound", inspection!!.outboundJsonPretty))
                        }) { Text("کپی") }
                    }
                    SelectionContainer {
                        Text(inspection!!.outboundJsonPretty, style = MaterialTheme.typography.labelSmall, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { serversVm.clearInspection() }) { Text("بستن") } }
        )
    }

    // Reactive sort toggle — SharedPreferences listener (atomic, not polling)
    var sortByPingEnabled by remember { mutableStateOf(AppSettings.isSortByPingEnabled(ctx)) }
    DisposableEffect(ctx) {
        val prefs = ctx.getSharedPreferences(AppSettings.PREFS, android.content.Context.MODE_PRIVATE)
        sortByPingEnabled = AppSettings.isSortByPingEnabled(ctx)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == AppSettings.KEY_SORT_BY_PING) sortByPingEnabled = AppSettings.isSortByPingEnabled(ctx)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    LaunchedEffect(vpnVm) { serversVm.attachVpnViewModel(vpnVm) }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Profiles", fontWeight = FontWeight.Bold) },
                actions = {
                    if (isProbing) {
                        FilledTonalButton(onClick = { profilesVm.cancelProbe() }, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) { Text("× لغو") }
                    } else if (isLoading) CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                })
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        floatingActionButton = {
            FloatingActionButton(onClick = { showAdd = true }) { Icon(Icons.Filled.Add, contentDescription = "Add") }
        }
    ) { padding ->
        Box(modifier = Modifier.padding(padding).fillMaxSize()) {
            if (profiles.isEmpty()) {
                Column(modifier = Modifier.align(Alignment.Center).padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("No profiles yet", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))
                    Text("Tap + to add your subscription URL.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = { showAdd = true }) { Text("Add Profile") }
                }
            } else {
                LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    profiles.forEach { profile ->
                        val isExpanded = expandedIds.contains(profile.id)
                        val profileServers = servers.filter { it.profileId == profile.id }
                        val alive = profileServers.count { it.latencyMs > 0 }
                        val total = profileServers.size
                        val isProbing = probingIds.contains(profile.id)

                        // Stable numbering per profile by insertion order (id ASC) — never changes with sort/ping
                        val idToStableNumber = profileServers.sortedBy { it.id }.mapIndexed { idx, s -> s.id to (idx + 1) }.toMap()

                        // Sort: OFF = insertion order (id ASC), ON = fastest first, dead last
                        val sorted = if (sortByPingEnabled) {
                            profileServers.sortedWith(compareBy({ if (it.latencyMs <= 0) 1 else 0 }, { it.latencyMs }, { it.id }))
                        } else {
                            profileServers.sortedBy { it.id }
                        }

                        item(key = "profile-${profile.id}") {
                            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().clickable {
                                        expandedIds = if (isExpanded) expandedIds - profile.id else expandedIds + profile.id
                                    }.padding(14.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("${profile.name} [${alive}/${total}]", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                        Text(profile.url, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                        if (!profile.isEnabled) Text("Disabled — ignored in Auto", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                                    }
                                    IconButton(onClick = { profilesVm.probeProfileServers(profile.id, autoSelectFastest = true, isAuto = false) }, enabled = !isProbing) {
                                        if (probingIds.contains(profile.id)) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp) else Text("⚡", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Switch(
                                        checked = profile.isEnabled,
                                        onCheckedChange = { profilesVm.toggleProfileEnabled(profile) },
                                        modifier = Modifier.height(28.dp)
                                    )
                                    IconButton(onClick = { editTarget = profile }) { Icon(Icons.Filled.Edit, contentDescription = "Edit") }
                                    IconButton(onClick = { confirmDelete = profile }) { Icon(Icons.Filled.Delete, contentDescription = "Delete") }
                                    Text(if (isExpanded) "▲" else "▼", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }

                        if (isExpanded) {
                            if (sorted.isEmpty()) {
                                item(key = "empty-${profile.id}") {
                                    Text("No servers in this profile", modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            } else {
                                items(sorted, key = { "srv-${profile.id}-${it.id}" }) { s ->
                                    val isInspecting by serversVm.inspectingIds.collectAsState()
                                    val isDeepInspecting by serversVm.deepInspectingIds.collectAsState()
                                    ServerRow(
                                        server = s,
                                        stableNumber = idToStableNumber[s.id] ?: 0,
                                        isTesting = singleTestingIds.contains(s.id),
                                        isInspecting = isInspecting.contains(s.id),
                                        isDeepInspecting = isDeepInspecting.contains(s.id),
                                        onSelect = { serversVm.selectServer(s) },
                                        onTest = { serversVm.testSingleServer(s.id) },
                                        onInspect = { serversVm.inspectPacket(s.id) },
                                        onDeepInspect = { serversVm.deepInspectPacket(s.id) }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAdd) {
        AddProfileDialog(onDismiss = { showAdd = false }, onConfirm = { name, url -> profilesVm.addProfile(name, url); showAdd = false })
    }
    editTarget?.let { p ->
        EditProfileDialog(profile = p, onDismiss = { editTarget = null }, onConfirm = { n, u -> profilesVm.updateProfile(p, newName = n, newUrl = u); editTarget = null })
    }
    confirmDelete?.let { p ->
        AlertDialog(onDismissRequest = { confirmDelete = null }, title = { Text("Delete profile?") }, text = { Text("Delete \"${p.name}\" and its servers?") }, confirmButton = { TextButton(onClick = { profilesVm.deleteProfile(p); confirmDelete = null }) { Text("Delete") } }, dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } })
    }
}

@Composable
private fun ServerRow(server: Server, stableNumber: Int, isTesting: Boolean, isInspecting: Boolean, isDeepInspecting: Boolean, onSelect: () -> Unit, onTest: () -> Unit, onInspect: () -> Unit, onDeepInspect: () -> Unit) {
    val isSelected = server.isSelected
    val latencyStr = when {
        isTesting -> "…"
        server.latencyMs > 0 -> "${server.latencyMs}ms"
        server.latencyMs == 0 -> "failed"
        else -> "—"
    }
    ElevatedCard(
        colors = CardDefaults.elevatedCardColors(
            containerColor = if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
        ),
        modifier = Modifier.fillMaxWidth().clickable { if (!isSelected) onSelect() }
    ) {
        Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            // Karing-style stable number badge — clearly separate from server name
            Box(
                modifier = Modifier.size(28.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "$stableNumber",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(server.name.ifEmpty { server.host }, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                Text("${server.host}:${server.port} • ${server.protocol}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
            if (isSelected) Badge { Text("active") }
            Spacer(Modifier.width(4.dp))
            IconButton(onClick = onInspect, enabled = !isInspecting && !isDeepInspecting, modifier = Modifier.size(30.dp)) {
                if (isInspecting) CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                else Text("🔍", style = MaterialTheme.typography.labelMedium)
            }
            IconButton(onClick = onDeepInspect, enabled = !isInspecting && !isDeepInspecting, modifier = Modifier.size(30.dp)) {
                if (isDeepInspecting) CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                else Text("🧪", style = MaterialTheme.typography.labelMedium)
            }
            FilledTonalButton(
                onClick = onTest,
                enabled = !isTesting,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
            ) {
                if (isTesting) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                } else {
                    Text(latencyStr, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
fun AddProfileDialog(onDismiss: () -> Unit, onConfirm: (String, String) -> Unit) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Add Profile") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = url, onValueChange = { url = it }, label = { Text("Subscription URL") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        }
    }, confirmButton = { TextButton(onClick = { onConfirm(name.ifEmpty { "Profile" }, url) }, enabled = url.isNotBlank()) { Text("Add") } }, dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

@Composable
fun EditProfileDialog(profile: Profile, onDismiss: () -> Unit, onConfirm: (String, String) -> Unit) {
    var name by remember { mutableStateOf(profile.name) }
    var url by remember { mutableStateOf(profile.url) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Edit Profile") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = url, onValueChange = { url = it }, label = { Text("URL") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        }
    }, confirmButton = { TextButton(onClick = { onConfirm(name, url) }) { Text("Save") } }, dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}
