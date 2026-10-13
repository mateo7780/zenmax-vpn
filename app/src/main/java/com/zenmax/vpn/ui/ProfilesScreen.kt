package com.zenmax.vpn.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import com.zenmax.vpn.data.sortedByPing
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
    val singleTestingIds by serversVm.singleTestingIds.collectAsState()
    var showAdd by remember { mutableStateOf(false) }
    var editTarget by remember { mutableStateOf<Profile?>(null) }
    var confirmDelete by remember { mutableStateOf<Profile?>(null) }
    var expandedIds by remember { mutableStateOf(setOf<Long>()) }
    val ctx = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(probeError) { probeError?.let { snackbarHostState.showSnackbar(it); profilesVm.clearProbeError() } }
    LaunchedEffect(formError) { formError?.let { snackbarHostState.showSnackbar(it); profilesVm.clearError() } }
    val switchMessage by serversVm.switchMessage.collectAsState()
    LaunchedEffect(switchMessage) { switchMessage?.let { snackbarHostState.showSnackbar(it); serversVm.clearSwitchMessage() } }
    // Auto-select of the verified winner lives in Navigation (single switch point).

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

    // Scroll-to-active: ONE global 🎯 button (TopAppBar), always visible when
    // profiles exist and a server is selected — regardless of expansion.
    // Tapping it expands the selected server's profile if collapsed, then
    // scrolls to it. Flat LazyColumn index helper shared by UI + click path.
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val uiScope = rememberCoroutineScope()
    fun flatIndexOfSelected(expanded: Set<Long>): Int? {
        val sel = servers.firstOrNull { it.isSelected } ?: return null
        var idx = 0
        for (profile in profiles) {
            val ps = servers.filter { it.profileId == profile.id }
            val ordered = if (sortByPingEnabled) {
                ps.sortedByPing()
            } else ps.sortedBy { it.id }
            idx++ // profile header
            if (expanded.contains(profile.id)) {
                if (ps.isEmpty()) {
                    idx++ // empty placeholder
                } else {
                    if (profile.id == sel.profileId) {
                        val pos = ordered.indexOfFirst { it.id == sel.id }
                        return if (pos >= 0) idx + pos else null
                    }
                    idx += ordered.size
                }
            }
        }
        return null
    }

    LaunchedEffect(vpnVm) { serversVm.attachVpnViewModel(vpnVm) }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Profiles", fontWeight = FontWeight.Bold) },
                actions = {
                    IconButton(onClick = { AppSettings.setSortByPingEnabled(ctx, !sortByPingEnabled) }) {
                        SortIcon(
                            tint = if (sortByPingEnabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            contentDescription = "مرتب‌سازی بر اساس پینگ"
                        )
                    }
                    if (profiles.isNotEmpty() && servers.any { it.isSelected }) {
                        IconButton(onClick = {
                            val sel = servers.firstOrNull { it.isSelected } ?: return@IconButton
                            val expanded = if (expandedIds.contains(sel.profileId)) expandedIds else expandedIds + sel.profileId
                            expandedIds = expanded
                            uiScope.launch {
                                kotlinx.coroutines.delay(200) // let expansion recompose
                                flatIndexOfSelected(expanded)?.let { listState.animateScrollToItem(it) }
                            }
                        }) { Text("🎯", modifier = Modifier.semantics { contentDescription = "پرش به سرور فعال" }) }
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
                        val isExpanded = expandedIds.contains(profile.id)
                        val profileServers = servers.filter { it.profileId == profile.id }
                        // Stale rumors never count as alive (same rule as pool/fastest/gate).
                        val alive = profileServers.count { it.isAliveFresh() }
                        val total = profileServers.size
                        val isProbing = probingIds.contains(profile.id)

                        // Stable numbering per profile by insertion order (id ASC) — never changes with sort/ping
                        val idToStableNumber = profileServers.sortedBy { it.id }.mapIndexed { idx, s -> s.id to (idx + 1) }.toMap()

                        // Sort: OFF = insertion order (id ASC), ON = shared ping sort
                        // (alive first, then timeout/untested, dead last).
                        // Selected server is NOT pinned — use 🎯 to jump to it.
                        val sorted = if (sortByPingEnabled) {
                            profileServers.sortedByPing()
                        } else {
                            profileServers.sortedBy { it.id }
                        }

                        item(key = "profile-${profile.id}") {
                            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                                Column(
                                    modifier = Modifier.fillMaxWidth().clickable {
                                        expandedIds = if (isExpanded) expandedIds - profile.id else expandedIds + profile.id
                                    }.padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    // Row 1 — title + enable + expand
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
                                        Text(if (isExpanded) "▲" else "▼", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    // Row 2 — single tidy status line: counter + deep loupe
                                    // tested = ever got a verdict (excludes only -1 never-tested);
                                    // timeout (-2) is unknown, never dead.
                                    val tested = profileServers.count { it.latencyMs != -1 }
                                    val ok = alive
                                    val dead = profileServers.count { it.latencyMs == 0 }
                                    val timedOut = profileServers.count { it.latencyMs == -2 }
                                    val pending = profileServers.count { it.isTesting || singleTestingIds.contains(it.id) }
                                    // Queue: never-tested and not spinning — only shown
                                    // while this profile's probe runs (idle = untested, not queued).
                                    val queued = if (isProbing) profileServers.count { it.latencyMs == -1 && !it.isTesting && !singleTestingIds.contains(it.id) } else 0
                                    if (total > 0) Text(
                                        "$tested/$total • ✅$ok ❌$dead ⏳$pending" + (if (timedOut > 0) " • ⏱️$timedOut" else "") + (if (queued > 0) " • ⌛$queued" else ""),
                                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(profile.url, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                    if (!profile.isEnabled) Text("Disabled — ignored in Auto", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                                    // Row 3 — actions, evenly spaced, never crowded
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End)
                                    ) {
                                        IconButton(onClick = { profilesVm.probeProfileServers(profile.id, autoSelectFastest = true, isAuto = false) }, enabled = !isProbing) {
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

                        if (isExpanded) {
                            if (sorted.isEmpty()) {
                                item(key = "empty-${profile.id}") {
                                    Text("No servers in this profile", modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            } else {
                                items(sorted, key = { "srv-${profile.id}-${it.id}" }) { s ->
                                    ServerRow(
                                        server = s,
                                        stableNumber = idToStableNumber[s.id] ?: 0,
                                        // Single spinning source (B3): group probe (DB
                                        // isTesting) OR single test — both rows alike.
                                        isTesting = s.isTesting || singleTestingIds.contains(s.id),
                                        onSelect = { serversVm.selectServer(s) },
                                        onTest = { serversVm.testSingleServer(s.id) },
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
        // UI-only guard: same dialog, same delete call — warn only when the
        // profile holds the selected (= connected, see ServersScreen) server.
        val holdsCurrent = servers.any { it.profileId == p.id && it.isSelected }
        AlertDialog(onDismissRequest = { confirmDelete = null }, title = { Text("Delete profile?") }, text = { Text("Delete \"${p.name}\" and its servers?" + if (holdsCurrent) "\nاتصال فعلی قطع می‌شود." else "") }, confirmButton = { TextButton(onClick = { profilesVm.deleteProfile(p); confirmDelete = null }) { Text("Delete") } }, dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } })
    }
}

@Composable
private fun SortIcon(tint: Color, contentDescription: String?) {
    // Hand-drawn Sort glyph (three bars + up/down arrow): material-icons-core
    // has no Sort in this BOM, and extended would bloat the APK.
    Canvas(
        modifier = Modifier.size(24.dp).semantics {
            if (contentDescription != null) this.contentDescription = contentDescription
        }
    ) {
        val w = size.width
        val h = size.height
        val barH = h * 0.09f
        drawRect(tint, topLeft = Offset(w * 0.17f, h * 0.25f), size = Size(w * 0.42f, barH))
        drawRect(tint, topLeft = Offset(w * 0.17f, h * 0.455f), size = Size(w * 0.33f, barH))
        drawRect(tint, topLeft = Offset(w * 0.17f, h * 0.66f), size = Size(w * 0.21f, barH))
        val ax = w * 0.75f
        drawLine(tint, Offset(ax, h * 0.21f), Offset(ax, h * 0.79f), strokeWidth = w * 0.08f)
        val ah = h * 0.1f
        val aw = w * 0.09f
        drawPath(Path().apply {
            moveTo(ax - aw, h * 0.21f + ah); lineTo(ax + aw, h * 0.21f + ah); lineTo(ax, h * 0.21f - ah * 0.4f); close()
        }, tint)
        drawPath(Path().apply {
            moveTo(ax - aw, h * 0.79f - ah); lineTo(ax + aw, h * 0.79f - ah); lineTo(ax, h * 0.79f + ah * 0.4f); close()
        }, tint)
    }
}

@Composable
private fun ServerRow(server: Server, stableNumber: Int, isTesting: Boolean, onSelect: () -> Unit, onTest: () -> Unit) {
    val isSelected = server.isSelected
    // Unified legend (labels only): testing "…", untested "—", timeout "timeout" (gray), dead "failed" (red).
    val latencyStr = if (isTesting) "…" else latencyLabel(server)
    ElevatedCard(
        colors = CardDefaults.elevatedCardColors(
            containerColor = if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
        ),
        modifier = Modifier.fillMaxWidth()
            .then(if (isSelected) Modifier.border(BorderStroke(2.dp, MaterialTheme.colorScheme.primary), androidx.compose.foundation.shape.RoundedCornerShape(12.dp)) else Modifier)
            .clickable { if (!isSelected) onSelect() }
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
                val rateStr = if (server.probeRuns > 0) " • ${(server.probeWins * 100) / server.probeRuns}%" else ""
                Text("${server.host}:${server.port} • ${server.protocol}$rateStr", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
            if (isSelected) Badge(containerColor = MaterialTheme.colorScheme.primary) { Text("● فعال") }
            Spacer(Modifier.width(4.dp))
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
