package com.zenmax.vpn.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.zenmax.vpn.cloud.BrainCache

private fun fmtGB(b: Long): String {
    val g = b / 1073741824.0
    return if (g >= 10) "${g.toInt()} GB" else "${(kotlin.math.round(g * 10) / 10)} GB"
}

/**
 * QuotaCard — thin fixed-height quota line under the status.
 * Same 20dp slot whether the quota is known or not (skeleton Box, never an
 * early return) so showing up never shifts the layout.
 */
private val QUOTA_HEIGHT = 20.dp

@Composable
fun QuotaCard() {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { try { BrainCache.load(ctx) } catch (_: Exception) {} }
    val snap by BrainCache.flow.collectAsState()
    Box(
        modifier = Modifier.fillMaxWidth().height(QUOTA_HEIGHT),
        contentAlignment = Alignment.Center
    ) {
        if (snap.max > 0) {
            val remain = (snap.max - snap.used).coerceAtLeast(0)
            Text(
                "حجم باقی‌مانده: ${fmtGB(remain)} از ${fmtGB(snap.max)} • ${snap.daysLeft} روز",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
