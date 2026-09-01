package com.zenmax.vpn.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
import com.zenmax.vpn.log.LogCollector

/**
 * In-app log viewer.
 * - Shows all collected logs with timestamps
 * - One-tap copy-all to clipboard
 * - Auto-scrolls to bottom
 */
@Composable
fun LogsScreen() {
    val context = LocalContext.current
    var refreshTrigger by remember { mutableStateOf(0) }
    val entries = remember(refreshTrigger) { LogCollector.getAll() }
    val listState = rememberLazyListState()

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
                Column {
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
                    // Copy all
                    IconButton(onClick = {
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
                        Icon(Icons.Default.Share, "Copy all logs")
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

        if (entries.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No logs yet.\nConnect to VPN to see logs.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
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

@Composable
private fun LogLine(entry: LogCollector.Entry) {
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
        maxLines = 4,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(vertical = 1.dp)
    )
}
