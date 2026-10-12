package com.zenmax.vpn.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.zenmax.vpn.cloud.ConfigCloud
import kotlinx.coroutines.launch

/**
 * OperatorPickerScreen — first-run operator choice + later switching.
 *
 * - List is SERVER-DRIVEN (/api/operators), 24h cached, offline fallback baked in.
 * - Picking an operator ensures a cloud Profile (☁ name) exists and syncs it.
 * - Switching operator only switches the enabled Profile — old lists stay.
 *
 * Callbacks keep this file dependency-light: host wires sync via ProfilesViewModel.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OperatorPickerScreen(
    onOperatorSynced: (operatorId: String, profileId: Long) -> Unit = { _, _ -> },
    onDismiss: () -> Unit = {},
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var operators by remember { mutableStateOf(ConfigCloud.cachedOperators(ctx)) }
    var selected by remember { mutableStateOf(ConfigCloud.getOperator(ctx)) }
    var loading by remember { mutableStateOf(false) }
    var syncing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(Unit) {
        loading = true
        operators = ConfigCloud.fetchOperators(ctx)
        // keep selection valid if server disabled/removed it
        if (operators.none { it.id == selected && it.enabled }) {
            selected = operators.firstOrNull { it.enabled }?.id ?: "general"
        }
        loading = false
    }
    LaunchedEffect(error) { error?.let { snackbar.showSnackbar(it); error = null } }

    Scaffold(
        topBar = { TopAppBar(title = { Text("انتخاب اپراتور", fontWeight = FontWeight.Bold) }) },
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            Button(
                onClick = {
                    val op = operators.firstOrNull { it.id == selected } ?: return@Button
                    syncing = true
                    scope.launch {
                        try {
                            ConfigCloud.setOperator(ctx, op.id)
                            val base = ConfigCloud.baseUrl(ctx)
                            val profileId = CloudProfileHelper.ensureCloudProfile(
                                ctx, op, ConfigCloud.profileUrlFor(base, op.id, ConfigCloud.deviceIdOrNull(ctx), ConfigCloud.appVersion(ctx))
                            )
                            onOperatorSynced(op.id, profileId)
                            onDismiss()
                        } catch (e: Exception) {
                            error = "همگام‌سازی ناموفق بود: ${e.message}"
                        } finally { syncing = false }
                    }
                },
                enabled = !syncing && !loading,
                modifier = Modifier.fillMaxWidth().padding(16.dp),
            ) {
                if (syncing) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("در حال دریافت لیست…")
                } else {
                    Text("تأیید و دریافت لیست")
                }
            }
        }
    ) { pad ->
        if (loading && operators.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(pad), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        } else {
            LazyColumn(Modifier.fillMaxSize().padding(pad)) {
                item {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text("لیست از سرور گرفته می‌شود", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                        IconButton(onClick = {
                            loading = true
                            scope.launch {
                                operators = ConfigCloud.fetchOperators(ctx)
                                loading = false
                            }
                        }) { Icon(Icons.Filled.Refresh, contentDescription = "تازه‌کردن") }
                    }
                }
                items(operators, key = { it.id }) { op ->
                    val en = op.enabled
                    ListItem(
                        headlineContent = { Text(op.nameFa, fontWeight = if (op.id == selected) FontWeight.Bold else null) },
                        supportingContent = { if (!en) Text("غیرفعال") },
                        trailingContent = { if (op.id == selected) Icon(Icons.Filled.Check, contentDescription = null) },
                        modifier = Modifier.clickable(enabled = en) { selected = op.id }
                    )
                    HorizontalDivider()
                }
            }
        }
    }
}
