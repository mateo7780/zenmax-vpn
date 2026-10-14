package com.zenmax.vpn.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.zenmax.vpn.cloud.ConfigCloud

/**
 * G: مشارکت (MahsaNG-style contribute) — donate-config link, my
 * reported-verdicts count, support link, and the privacy disclosure
 * (verdicts carry ONLY config_hash / success / delay / operator /
 * device_id — no number, no location, no SSID, no phone model).
 * Link buttons hide when their URL is blank (URLs are operator-owned).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContributeScreen() {
    val ctx = LocalContext.current
    val uri = LocalUriHandler.current
    var sent by remember { mutableStateOf(ConfigCloud.sentVerdicts(ctx)) }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        sent = ConfigCloud.sentVerdicts(ctx)
    }
    Scaffold(
        topBar = { TopAppBar(title = { Text("مشارکت", fontWeight = FontWeight.Bold) }) }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.padding(padding).fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            item(key = "hero") {
                Icon(
                    Icons.Filled.Favorite, contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.height(48.dp)
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "با تست‌های تو، لیست همه سالم می‌ماند",
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold
                )
            }
            item(key = "count") {
                ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            "تاکنون $sent نتیجه تست فرستاده‌ای",
                            style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "هر تست موفق یا ناموفق، بدون هیچ دخالتی، به امتیاز جمعی اضافه می‌شود.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            item(key = "privacy") {
                ElevatedCard(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.elevatedCardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("حریم خصوصی", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(
                            "گزارش‌ها فقط شامل این‌ها هستند: شناسه کانفیگ (config_hash)، نتیجه (success)، تأخیر (delay)، اپراتور و شناسه دستگاه. بدون شماره تلفن، بدون لوکیشن، بدون نام وای‌فای، بدون مدل گوشی.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            if (ConfigCloud.DONATE_URL.isNotBlank()) {
                item(key = "donate") {
                    Button(
                        onClick = { try { uri.openUri(ConfigCloud.DONATE_URL) } catch (_: Exception) {} },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("اهدای کانفیگ") }
                }
            }
            if (ConfigCloud.SUPPORT_URL.isNotBlank()) {
                item(key = "support") {
                    OutlinedButton(
                        onClick = { try { uri.openUri(ConfigCloud.SUPPORT_URL) } catch (_: Exception) {} },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("پشتیبانی") }
                }
            }
        }
    }
}
