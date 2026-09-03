package com.zenmax.vpn.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zenmax.vpn.data.Profile
import com.zenmax.vpn.data.isFakeInfo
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
    var showAdd by remember { mutableStateOf(false) }
    var editTarget by remember { mutableStateOf<Profile?>(null) }
    var confirmDelete by remember { mutableStateOf<Profile?>(null) }
    var expandedIds by remember { mutableStateOf(setOf<Long>()) }
    val ctx = LocalContext.current

    LaunchedEffect(vpnVm) { serversVm.attachVpnViewModel(vpnVm) }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Profiles", fontWeight = FontWeight.Bold) },
                actions = { if (isLoading) CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp) })
        },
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
                LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(profiles, key = { it.id }) { profile ->
                        val isExpanded = expandedIds.contains(profile.id)
                        val profileServers = servers.filter { it.profileId == profile.id }
                        val alive = profileServers.count { it.latencyMs > 0 }
                        val total = profileServers.size
                        val isProbing = probingIds.contains(profile.id)
                        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                            Column {
                                Row(
                                    modifier = Modifier.fillMaxWidth().clickable { expandedIds = if (isExpanded) expandedIds - profile.id else expandedIds + profile.id }.padding(14.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("${profile.name} [${alive}/${total}]", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                        Text(profile.url, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                        if (!profile.isEnabled) Text("Disabled — ignored in Auto", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                                    }
                                    IconButton(onClick = { profilesVm.probeProfileServers(profile.id, autoSelectFastest = true) }, enabled = !isProbing) {
                                        if (isProbing) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp) else Icon(Icons.Filled.Refresh, contentDescription = "Test")
                                    }
                                    IconButton(onClick = { editTarget = profile }) { Icon(Icons.Filled.Edit, contentDescription = "Edit") }
                                    IconButton(onClick = { confirmDelete = profile }) { Icon(Icons.Filled.Delete, contentDescription = "Delete") }
                                    Icon(if (isExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, contentDescription = null)
                                }
                                if (isExpanded) {
                                    Divider()
                                    if (profileServers.isEmpty()) {
                                        Text("No servers in this profile", modifier = Modifier.padding(14.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    } else {
                                        Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            profileServers.sortedWith(compareBy({ if (it.latencyMs <= 0) 1 else 0 }, { if (it.latencyMs <= 0) Int.MAX_VALUE else it.latencyMs })).forEach { s ->
                                                val isSelected = s.isSelected
                                                ElevatedCard(
                                                    colors = CardDefaults.elevatedCardColors(containerColor = if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface),
                                                    modifier = Modifier.fillMaxWidth()
                                                ) {
                                                    Row(modifier = Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                                        Column(modifier = Modifier.weight(1f)) {
                                                            Text(s.name.ifEmpty { s.host }, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                                                            val latencyStr = if (s.latencyMs > 0) "${s.latencyMs}ms" else if (s.latencyMs == 0) "untested" else "failed"
                                                            Text("${s.host}:${s.port} • ${s.protocol} • $latencyStr", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                        }
                                                        if (isSelected) Badge { Text("active") }
                                                        Spacer(Modifier.width(6.dp))
                                                        Button(
                                                            onClick = { serversVm.selectServer(s) },
                                                            enabled = !isSelected,
                                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                                        ) { Text(if (isSelected) "Selected" else "Use") }
                                                    }
                                                }
                                            }
                                        }
                                    }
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
        EditProfileDialog(profile = p, onDismiss = { editTarget = null }, onConfirm = { n, u -> profilesVm.updateProfile(p.copy(name = n, url = u)); editTarget = null })
    }
    confirmDelete?.let { p ->
        AlertDialog(onDismissRequest = { confirmDelete = null }, title = { Text("Delete profile?") }, text = { Text("Delete \"${p.name}\" and its servers?") }, confirmButton = { TextButton(onClick = { profilesVm.deleteProfile(p); confirmDelete = null }) { Text("Delete") } }, dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } })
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
