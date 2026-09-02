package com.zenmax.vpn.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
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
import com.zenmax.vpn.viewmodel.ProfilesViewModel
import com.zenmax.vpn.viewmodel.VpnViewModel
import java.text.SimpleDateFormat
import java.util.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfilesScreen(
    vm: ProfilesViewModel = viewModel(),
    vpnVm: VpnViewModel = viewModel(),
    onNavigateToServers: () -> Unit = {}
) {
    val profiles by vm.profiles.collectAsState()
    val isLoading by vm.isLoading.collectAsState()
    val error by vm.error.collectAsState()
    val probingIds by vm.probingProfileIds.collectAsState()
    val probeError by vm.probeError.collectAsState()
    var showAdd by remember { mutableStateOf(false) }
    var editTarget by remember { mutableStateOf<Profile?>(null) }
    var confirmDelete by remember { mutableStateOf<Profile?>(null) }
    val ctx = LocalContext.current
    val autoEnabled = remember { AppSettings.isAutoConnectEnabled(ctx) }
    val vpnState by vpnVm.state.collectAsState()
    // RC-probe vs VPN: if VPN turns ON while probe running, cancel to avoid cache contention
    LaunchedEffect(vpnState) {
        if ((vpnState is VpnViewModel.VpnState.Connected || vpnState is VpnViewModel.VpnState.Connecting) && vm.isProbing.value) {
            vm.cancelProbe()
            vm.setProbeError("تست متوقف شد — VPN روشن شد. برای تست، VPN را خاموش کنید")
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Profiles", fontWeight = FontWeight.Bold) },
                actions = {
                    if (isLoading) CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                })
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
                        ProfileCard(
                            profile = profile,
                            isProbing = probingIds.contains(profile.id),
                            onEdit = { editTarget = profile },
                            onDelete = { confirmDelete = profile },
                            onRefresh = { vm.refreshProfile(profile) },
                            onToggle = { vm.toggleProfileEnabled(profile) },
                            onViewServers = onNavigateToServers,
                            onProbe = {
                                val vpnRunning = vpnVm.state.value is VpnViewModel.VpnState.Connected || vpnVm.state.value is VpnViewModel.VpnState.Connecting
                                if (vpnRunning) {
                                    // RC-probe vs VPN: if VPN is ON, standalone probe contends on cache.db
                                    // Show warning instead of failing silently with timeout
                                    vm.setProbeError("برای تست دقیق، VPN را خاموش کنید یا از Auto در تب Servers استفاده کنید")
                                    return@ProfileCard
                                }
                                vm.probeProfileServers(
                                    profileId = profile.id,
                                    vpnRunning = false,
                                    autoSelectFastest = autoEnabled
                                )
                            }
                        )
                    }
                }
            }
            Column(modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                error?.let {
                    Snackbar(action = { TextButton(onClick = { vm.clearError() }) { Text("Dismiss") } }) { Text(it) }
                }
                probeError?.let {
                    Snackbar(action = { TextButton(onClick = { vm.clearProbeError() }) { Text("Dismiss") } }) { Text("Probe: $it") }
                }
            }
        }
    }

    if (showAdd) {
        ProfileDialog(title = "Add Profile", onDismiss = { showAdd = false }, onSave = { n, u -> vm.addProfile(n, u); showAdd = false })
    }
    editTarget?.let { p ->
        ProfileDialog(title = "Edit Profile", initialName = p.name, initialUrl = p.url, onDismiss = { editTarget = null }, onSave = { n, u -> vm.updateProfile(p, n, u); editTarget = null })
    }
    confirmDelete?.let { p ->
        AlertDialog(onDismissRequest = { confirmDelete = null }, title = { Text("Delete profile?") },
            text = { Text("Delete \"" + p.name + "\" and its " + p.serverCount + " servers? This cannot be undone.") },
            confirmButton = { TextButton(onClick = { vm.deleteProfile(p); confirmDelete = null }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProfileCard(
    profile: Profile,
    isProbing: Boolean,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onRefresh: () -> Unit,
    onToggle: () -> Unit,
    onProbe: () -> Unit,
    onViewServers: () -> Unit
) {
    val dateStr = remember(profile.lastUpdated) {
        if (profile.lastUpdated == 0L) "Never synced"
        else SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(profile.lastUpdated))
    }
    ElevatedCard(modifier = Modifier.fillMaxWidth(), onClick = onViewServers) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(profile.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = if (profile.isEnabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(profile.url, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
                Badge(containerColor = if (profile.isEnabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline) { Text(if (profile.isEnabled) profile.serverCount.toString() + " nodes" else "off") }
            }
            Spacer(Modifier.height(6.dp))
            Text(dateStr, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(8.dp))
            // فعال/غیرفعال سوییچ
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("فعال", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    Text(if (profile.isEnabled) "روشن" else "خاموش", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = profile.isEnabled, onCheckedChange = { onToggle() })
            }
            Spacer(Modifier.height(8.dp))
            // Use FlowRow so Delete doesn't break into two lines on small screens
            androidx.compose.foundation.layout.FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(onClick = onRefresh, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) { Icon(Icons.Filled.Refresh, null, Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)); Text("Sync") }
                FilledTonalButton(
                    onClick = onProbe,
                    enabled = !isProbing && profile.serverCount > 0 && profile.isEnabled,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                ) {
                    if (isProbing) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Text("⚡")
                    }
                    Spacer(Modifier.width(4.dp))
                    Text(if (isProbing) "..." else "⚡ Test")
                }
                OutlinedButton(onClick = onEdit, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) { Icon(Icons.Filled.Edit, null, Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)); Text("Edit") }
                OutlinedButton(onClick = onDelete, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp), colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Icon(Icons.Filled.Delete, null, Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)); Text("Delete") }
            }
            if (isProbing) {
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text("Testing ${profile.serverCount} servers…", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            }
            if (!profile.isEnabled) {
                Spacer(Modifier.height(6.dp))
                Text("این پروفایل غیرفعال است — سرورهایش در Auto و لیست اصلی نادیده گرفته می‌شوند.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProfileDialog(title: String, initialName: String = "", initialUrl: String = "", onDismiss: () -> Unit, onSave: (String, String) -> Unit) {
    var name by remember { mutableStateOf(initialName) }
    var url by remember { mutableStateOf(initialUrl) }
    val valid = name.isNotBlank() && url.trim().startsWith("http")
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Name") }, placeholder = { Text("My Subscription") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = url, onValueChange = { url = it }, label = { Text("Subscription URL") }, placeholder = { Text("https://example.com/sub/xxx") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        }
    }, confirmButton = { TextButton(onClick = { onSave(name, url) }, enabled = valid) { Text("Save") } }, dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}
