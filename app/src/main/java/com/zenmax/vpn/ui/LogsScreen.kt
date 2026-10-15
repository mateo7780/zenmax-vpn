package com.zenmax.vpn.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zenmax.vpn.BuildConfig
import com.zenmax.vpn.cloud.ConfigCloud
import com.zenmax.vpn.log.LogCollector
import com.zenmax.vpn.viewmodel.VpnViewModel
import kotlinx.coroutines.launch

/**
 * In-app log viewer.
 * - Shows all collected logs with timestamps
 * - One-tap copy-all to clipboard
 * - Auto-scrolls to bottom
 * - «کپی لاگ اپراتور»: runs a FRESH operator detection and copies every raw
 *   telephony signal + the worker's raw hint answer to the clipboard. Stale
 *   log lines cannot explain a wrong operator (they may describe a
 *   tunnel-up moment), so this re-measures instead of replaying.
 */
@Composable
fun LogsScreen(vpnVm: VpnViewModel? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var diagBusy by remember { mutableStateOf(false) }
    var refreshTrigger by remember { mutableStateOf(0) }
    val entries = remember(refreshTrigger) { LogCollector.getAll() }
    val listState = rememberLazyListState()
    // Save-As state: body staged on tap, written when the system picker returns.
    // Launcher lives unconditionally in composition (never launch after leave).
    var pendingSaveBody by remember { mutableStateOf<String?>(null) }
    val saveLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        try {
            if (uri == null) return@rememberLauncherForActivityResult
            val body = pendingSaveBody ?: return@rememberLauncherForActivityResult
            context.contentResolver.openOutputStream(uri)?.use { it.write(body.toByteArray()) }
                ?: throw IllegalStateException("no stream")
            Toast.makeText(context, "Logs saved", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(context, "Save failed: ${e.message}", Toast.LENGTH_LONG).show()
        } finally {
            pendingSaveBody = null
        }
    }
    fun buildLogFile(): Pair<String, String>? {
        val now = java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm", java.util.Locale.US)
            .format(java.util.Date())
        val header = buildString {
            appendLine("ZenMax VPN logs — $now")
            appendLine("App v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Device ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} / Android ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})")
            appendLine("Entries: ${entries.size}")
            appendLine("─".repeat(40))
        }
        val body = header + LogCollector.getAllFormatted()
        if (body.isBlank()) {
            Toast.makeText(context, "No logs to save", Toast.LENGTH_SHORT).show()
            return null
        }
        return "zenmax-logs-$now.txt" to body
    }

    // Auto-scroll to bottom when new entries appear
    LaunchedEffect(entries.size) {
        if (entries.isNotEmpty()) {
            listState.animateScrollToItem(entries.size - 1)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Top bar with actions
        Surface(
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Weighted: the 5 action buttons always keep their space, even
                // on narrow screens (unweighted, the long texts pushed Delete off).
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Logs (${entries.size})",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // Refresh
                    IconButton(onClick = { refreshTrigger++ }) {
                        Icon(Icons.Default.Refresh, "Refresh")
                    }
                    // Copy all (text button — Share icon belongs to share sheet now)
                    TextButton(onClick = {
                        val allText = LogCollector.getAllFormatted()
                        if (allText.isBlank()) {
                            Toast.makeText(context, "No logs to copy", Toast.LENGTH_SHORT).show()
                        } else {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            val clip = ClipData.newPlainText("ZenMax Logs", allText)
                            clipboard.setPrimaryClip(clip)
                            Toast.makeText(context, "Logs copied (${entries.size} entries)", Toast.LENGTH_SHORT).show()
                        }
                    }) {
                        Text("Copy", style = MaterialTheme.typography.labelLarge)
                    }
                    // Save to file (system Save As — guaranteed on any ROM,
                    // unlike the share sheet which skips MIUI Files).
                    TextButton(onClick = {
                        val file = buildLogFile() ?: return@TextButton
                        pendingSaveBody = file.second
                        try { saveLauncher.launch(file.first) } catch (e: Exception) {
                            Toast.makeText(context, "Save failed: ${e.message}", Toast.LENGTH_LONG).show()
                        }
                    }) {
                        Text("Save", style = MaterialTheme.typography.labelLarge)
                    }
                    // Share sheet: header (date/version/device) + .txt file.
                    IconButton(onClick = {
                        try {
                            val now = java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm", java.util.Locale.US)
                                .format(java.util.Date())
                            val header = buildString {
                                appendLine("ZenMax VPN logs — $now")
                                appendLine("App v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                                appendLine("Device ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} / Android ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})")
                                appendLine("Entries: ${entries.size}")
                                appendLine("─".repeat(40))
                            }
                            val body = header + LogCollector.getAllFormatted()
                            if (body.isBlank()) {
                                Toast.makeText(context, "No logs to share", Toast.LENGTH_SHORT).show()
                                return@IconButton
                            }
                            val dir = java.io.File(context.cacheDir, "logs").apply { mkdirs() }
                            // Keep only the latest few files.
                            dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(3)
                                ?.forEach { try { it.delete() } catch (_: Exception) {} }
                            val file = java.io.File(dir, "zenmax-logs-$now.txt")
                            file.writeText(body)
                            val uri = androidx.core.content.FileProvider.getUriForFile(
                                context, "${context.packageName}.fileprovider", file
                            )
                            val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(android.content.Intent.EXTRA_SUBJECT, "ZenMax logs v${BuildConfig.VERSION_NAME}")
                                putExtra(android.content.Intent.EXTRA_TEXT, body.take(100 * 1024))
                                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(android.content.Intent.createChooser(send, "Share logs"))
                        } catch (e: Exception) {
                            Toast.makeText(context, "Share failed: ${e.message}", Toast.LENGTH_LONG).show()
                        }
                    }) {
                        Icon(Icons.Default.Share, "Share logs")
                    }
                    // Clear
                    IconButton(onClick = {
                        LogCollector.clear()
                        refreshTrigger++
                    }) {
                        Icon(Icons.Default.Delete, "Clear logs")
                    }
                }
            }
        }
        // Operator diagnostics as its OWN full-width strip: the header row already
        // carries five controls and must stay uncluttered on narrow screens.
        TextButton(
            enabled = !diagBusy,
            onClick = {
                if (diagBusy) return@TextButton
                diagBusy = true
                scope.launch {
                    val st = try { vpnVm?.state?.value } catch (_: Exception) { null }
                    val up = st is VpnViewModel.VpnState.Connected ||
                        st is VpnViewModel.VpnState.Switching ||
                        st is VpnViewModel.VpnState.Connecting
                    val body = try {
                        ConfigCloud.operatorDiagnostics(context, up)
                    } catch (e: Exception) {
                        "diagnostics failed: ${e.message}"
                    }
                    diagBusy = false
                    try {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("ZenMax operator", body))
                        Toast.makeText(context, "لاگ تشخیص اپراتور کپی شد", Toast.LENGTH_LONG).show()
                    } catch (e: Exception) {
                        Toast.makeText(context, "کپی نشد: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                    refreshTrigger++
                }
            },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        ) {
            Text(
                if (diagBusy) "در حال اندازه‌گیری…" else "کپی لاگ تشخیص اپراتور (همه سیگنال‌های خام)",
                style = MaterialTheme.typography.labelMedium,
            )
        }

        // Snapshot notice as its own thin strip (kept OUT of the header so the
        // 5 action buttons always fit on narrow screens) — pure Persian, no
        // mid-sentence Latin (bidi scramble).
        Text(
            "نمای لحظه‌ای — دکمه تازه‌سازی بالا را بزنید",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)
        )

        if (entries.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No logs yet.\nConnect to VPN to see logs.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            SelectionContainer {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFF0D1117))
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    items(entries) { entry ->
                        LogLine(entry)
                    }
                }
            }
        }
    }
}

@Composable
private fun LogLine(entry: LogCollector.Entry) {
    var expanded by remember { mutableStateOf(false) }
    val color = when (entry.level) {
        "E" -> Color(0xFFFF6B6B)
        "W" -> Color(0xFFFFD93D)
        "D" -> Color(0xFF6BCB77)
        else -> Color(0xFFE0E0E0)
    }
    Text(
        text = entry.format(),
        color = color,
        fontSize = 11.sp,
        fontFamily = FontFamily.Monospace,
        lineHeight = 14.sp,
        maxLines = if (expanded) Int.MAX_VALUE else 4,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(vertical = 1.dp).clickable { expanded = !expanded }
    )
}
