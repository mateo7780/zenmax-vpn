package com.zenmax.vpn.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.zenmax.vpn.cloud.BrainCache

private fun fmtGB(b: Long): String {
    val g = b / 1073741824.0
    return if (g >= 10) "${g.toInt()} GB" else "${(kotlin.math.round(g * 10) / 10)} GB"
}

/**
 * QuotaCard — remaining volume + days left from the last /api/brain verdict.
 * Advisory only (gate is live at connect). Hidden until the first verdict.
 */
@Composable
fun QuotaCard() {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { try { BrainCache.load(ctx) } catch (_: Exception) {} }
    val snap by BrainCache.flow.collectAsState()
    if (snap.max <= 0) return
    val remain = (snap.max - snap.used).coerceAtLeast(0)
    val frac = (snap.used.toDouble() / snap.max.toDouble()).coerceIn(0.0, 1.0).toFloat()
    val barColor = when {
        frac >= 1.0 -> MaterialTheme.colorScheme.error
        frac >= 0.8 || snap.warn -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "حجم باقی‌مانده: ${fmtGB(remain)} از ${fmtGB(snap.max)}",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                Text("${snap.daysLeft} روز", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth(), color = barColor)
        }
    }
    Spacer(Modifier.height(12.dp))
}
