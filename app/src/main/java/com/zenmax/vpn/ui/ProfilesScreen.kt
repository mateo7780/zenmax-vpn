package com.zenmax.vpn.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch
import com.zenmax.vpn.data.Profile
import com.zenmax.vpn.data.Server
import com.zenmax.vpn.data.isAliveFresh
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
    val formError by profilesVm.error.collectAsState()
    // C: headers-only — server rows live on the Servers manager tab.
    // This route keeps profile headers + management (test/refresh/edit/
    // delete/add). DB isTesting is the sole spinner bit.
    var showAdd by remember { mutableStateOf(false) }
    var editTarget by remember { mutableStateOf<Profile?>(null) }
    var confirmDelete by remember { mutableStateOf<Profile?>(null) }
    val ctx = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(probeError) { probeError?.let { snackbarHostState.showSnackbar(it); profilesVm.clearProbeError() } }
    LaunchedEffect(formError) { formError?.let { snackbarHostState.showSnackbar(it); profilesVm.clearError() } }
    val switchMessage by serversVm.switchMessage.collectAsState()
    LaunchedEffect(switchMessage) { switchMessage?.let { snackbarHostState.showSnackbar(it); serversVm.clearSwitchMessage() } }

    // Scroll-to-active: ONE global 🎯 button (TopAppBar) jumps to the
    // profile header holding the selected server.
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val uiScope = rememberCoroutineScope()

    LaunchedEffect(vpnVm) { serversVm.attachVpnViewModel(vpnVm) }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Profiles", fontWeight = FontWeight.Bold) },
                actions = {
                    if (profiles.isNotEmpty() && servers.any { it.isSelected }) {
                        IconButton(onClick = {
                            val sel = servers.firstOrNull { it.isSelected } ?: return@IconButton
                            val idx = profiles.indexOfFirst { it.id == sel.profileId }
                            if (idx >= 0) uiScope.launch { listState.animateScrollToItem(idx) }
                        }) { Text("🎯", modifier = Modifier.semantics { contentDescription = "پرش به پروفایل فعال" }) }
                    }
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
                LazyColumn(state = listState, contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    profiles.forEach { profile ->
                        val profileServers = servers.filter { it.profileId == profile.id }
                        // Stale rumors never count as alive (same rule as pool/pick).
                        val alive = profileServers.count { it.isAliveFresh() }
                        val total = profileServers.size
                        val isProbing = probingIds.contains(profile.id)

                        item(key = "profile-${profile.id}") {
                            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    // Row 1 — title + enable
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Text(
                                            "${profile.name} [${alive}/${total}]",
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.weight(1f),
                                            maxLines = 1
                                        )
                                        Switch(
                                            checked = profile.isEnabled,
                                            onCheckedChange = { profilesVm.toggleProfileEnabled(profile) },
                                            modifier = Modifier.height(28.dp)
                                        )
                                    }
                                    // Row 2 — single tidy status line: counter + deep loupe
                                    // tested = ever got a verdict (excludes only NULL never-tested);
                                    // timeout (-2) is unknown, never dead.
                                    val tested = profileServers.count { it.latencyMs != null }
                                    val ok = alive
                                    val dead = profileServers.count { it.latencyMs == -1 }
                                    val timedOut = profileServers.count { it.latencyMs == -2 }
                                    // A2: DB isTesting is the sole spinner bit.
                                    val pending = profileServers.count { it.isTesting }
                                    // Queue: never-tested and not spinning — only shown
                                    // while this profile's probe runs (idle = untested, not queued).
                                    val queued = if (isProbing) profileServers.count { it.latencyMs == null && !it.isTesting } else 0
                                    if (total > 0) Text(
                                        "$tested/$total • ✅$ok ❌$dead ⏳$pending" + (if (timedOut > 0) " • ⏱️$timedOut" else "") + (if (queued > 0) " • ⌛$queued" else ""),
                                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(profile.url, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                    if (!profile.isEnabled) Text("Disabled — ignored", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                                    // Row 3 — actions, evenly spaced, never crowded
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End)
                                    ) {
                                        IconButton(
                                            onClick = { profilesVm.probeProfileServers(profile.id) },
                                            enabled = !isProbing,
                                            modifier = Modifier.semantics { contentDescription = "تست واقعی" }
                                        ) {
                                            if (probingIds.contains(profile.id)) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp) else Text("⚡", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        IconButton(onClick = { profilesVm.refreshProfile(profile) }, enabled = !isLoading) {
                                            Icon(Icons.Filled.Refresh, contentDescription = "Update")
                                        }
                                        IconButton(onClick = { editTarget = profile }) { Icon(Icons.Filled.Edit, contentDescription = "Edit") }
                                        IconButton(onClick = { confirmDelete = profile }) { Icon(Icons.Filled.Delete, contentDescription = "Delete") }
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
        EditProfileDialog(profile = p, onDismiss = { editTarget = null }, onConfirm = { n, u -> profilesVm.updateProfile(p, newName = n, newUrl = u); editTarget = null })
    }
    confirmDelete?.let { p ->
        // UI-only guard: same dialog, same delete call — warn only when the
        // profile holds the selected (= connected, see ServersScreen) server.
        val holdsCurrent = servers.any { it.profileId == p.id && it.isSelected }
        AlertDialog(onDismissRequest = { confirmDelete = null }, title = { Text("Delete profile?") }, text = { Text("Delete \"${p.name}\" and its servers?" + if (holdsCurrent) "\nاتصال فعلی قطع می‌شود." else "") }, confirmButton = { TextButton(onClick = { profilesVm.deleteProfile(p); confirmDelete = null }) { Text("Delete") } }, dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } })
    }
}

@Composable
fun AddProfileDialog(onDismiss: () -> Unit, onConfirm: (String, String) -> Unit) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Add Profile") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                label = { Text("Subscription URL") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                // Explicit paste: long-press menu is unreliable on some ROMs
                // (shows copy/cut but no paste). This always works in foreground.
                trailingIcon = {
                    TextButton(onClick = {
                        clipboard.getText()?.text?.trim()?.takeIf { it.isNotEmpty() }?.let { url = it }
                    }) { Text("📋", style = MaterialTheme.typography.titleLarge) }
                }
            )
        }
    }, confirmButton = { TextButton(onClick = { onConfirm(name.ifEmpty { "Profile" }, url) }, enabled = url.isNotBlank()) { Text("Add") } }, dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

@Composable
fun EditProfileDialog(profile: Profile, onDismiss: () -> Unit, onConfirm: (String, String) -> Unit) {
    var name by remember { mutableStateOf(profile.name) }
    var url by remember { mutableStateOf(profile.url) }
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Edit Profile") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                label = { Text("URL") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                trailingIcon = {
                    TextButton(onClick = {
                        clipboard.getText()?.text?.trim()?.takeIf { it.isNotEmpty() }?.let { url = it }
                    }) { Text("📋", style = MaterialTheme.typography.titleLarge) }
                }
            )
        }
    }, confirmButton = { TextButton(onClick = { onConfirm(name, url) }) { Text("Save") } }, dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}
