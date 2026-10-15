package com.zenmax.vpn.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.zenmax.vpn.cloud.ConfigCloud
import com.zenmax.vpn.log.LogCollector
import kotlinx.coroutines.launch

/**
 * First-run operator picker. The ONE place that writes
 * `cloud_operator_chosen` — Home is unreachable until the user answers, so
 * the worker's first `/api/mix` already carries the right operator.
 *
 * Flow: pick (or «خودکار») → confirm → the chosen operator is written as the
 * manual override when explicit, else detection runs → the cloud profile is
 * created for it and the FIRST mix batch (proven healthy + untested) is
 * pulled. A failed pull never traps the user: the error shows and «ادامه
 * بدون کانفیگ» still goes to Home, where «دریافت سرورها» retries.
 */
@Composable
fun OperatorPickScreen(onDone: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var options by remember { mutableStateOf(ConfigCloud.cachedOperators(ctx)) }
    // null = «خودکار»; an id = explicit pick.
    var picked by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        // Server-driven list; the baked-in fallback is already on screen, so
        // a failure here changes nothing visually.
        val fresh = ConfigCloud.fetchOperators(ctx)
        if (fresh.isNotEmpty()) options = fresh
    }

    val go: () -> Unit = {
        scope.launch {
            busy = true
            err = null
            try {
                val explicit = picked
                if (explicit != null) {
                    ConfigCloud.setManualOperator(ctx, explicit)
                    ConfigCloud.setOperator(ctx, explicit)
                } else {
                    ConfigCloud.setManualOperator(ctx, null)
                    // Auto: run the real detection chain now so the very first
                    // mix already matches this SIM/network.
                    try {
                        val d = ConfigCloud.detectOperator(ctx)
                        LogCollector.i("OperatorPick", "auto detected ${d.operator} src=${d.src}")
                    } catch (_: Exception) {}
                }
                ConfigCloud.markOperatorChosen(ctx)
                val r = CloudProfileHelper.syncCurrent(ctx)
                if (r.isFailure) {
                    err = "دریافت کانفیگ‌ها ناموفق بود — می‌توانی از خانه «دریافت سرورها» را بزنی"
                }
                LogCollector.i(
                    "OperatorPick",
                    "done: op=${ConfigCloud.getOperator(ctx)} first=${r.getOrNull() ?: -1}"
                )
            } catch (e: Exception) {
                LogCollector.w("OperatorPick", "failed: ${e.message}")
                err = "خطا: ${e.message}"
            } finally {
                busy = false
                onDone()
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(20.dp)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Spacer(Modifier.height(28.dp))
            Text(
                "اپراتورت را انتخاب کن",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "کانفیگ‌ها بر اساس اپراتورت داده می‌شوند؛ بعداً در تنظیمات عوض می‌شود.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(14.dp))

            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                item {
                    OpRow(
                        title = "خودکار (تشخیص خودکار)",
                        selected = picked == null,
                        onClick = { picked = null },
                    )
                }
                items(options.filter { it.enabled }, key = { it.id }) { o ->
                    OpRow(
                        title = o.nameFa,
                        selected = picked == o.id,
                        onClick = { picked = o.id },
                    )
                }
            }

            if (err != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                    err!!,
                    color = Color(0xFFB3261E),
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Start,
                )
                Spacer(Modifier.height(8.dp))
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(onClick = { if (!busy) go() }, enabled = !busy, modifier = Modifier.weight(1f)) {
                    if (busy) {
                        CircularProgressIndicator(
                            modifier = Modifier.height(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                    } else Text("ادامه")
                }
                OutlinedButton(onClick = { if (!busy) onDone() }, enabled = !busy) {
                    Text("رد کردن")
                }
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}

@Composable
private fun OpRow(title: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                RoundedCornerShape(12.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Text(title, style = MaterialTheme.typography.bodyLarge)
    }
}