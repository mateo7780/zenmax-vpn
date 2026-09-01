package com.zenmax.vpn.ui

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.zenmax.vpn.BuildConfig

object AppSettings {
    const val PREFS = "zenmax_settings"
    const val KEY_AGGRESSIVE_FRAGMENT = "aggressive_fragment"
    const val KEY_AUTO_CONNECT = "auto_connect"
    const val KEY_SORT_BY_PING = "sort_by_ping"

    fun isSortByPingEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_SORT_BY_PING, false)

    fun setSortByPingEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_SORT_BY_PING, enabled).apply()
    }

    fun isAggressiveFragmentEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_AGGRESSIVE_FRAGMENT, false)

    fun setAggressiveFragmentEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AGGRESSIVE_FRAGMENT, enabled).apply()
    }

    fun isAutoConnectEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_CONNECT, false)

    fun setAutoConnectEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AUTO_CONNECT, enabled).apply()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen() {
    val ctx = LocalContext.current
    var aggressive by remember {
        mutableStateOf(AppSettings.isAggressiveFragmentEnabled(ctx))
    }
    var autoConnect by remember {
        mutableStateOf(AppSettings.isAutoConnectEnabled(ctx))
    }

    Scaffold(topBar = {
        TopAppBar(title = { Text("Settings", fontWeight = FontWeight.Bold) })
    }) { padding ->
        Column(
            modifier = Modifier.padding(padding).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Auto-connect section
            Text("اتصال هوشمند", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text("⚡ اتوکانکت — سریع‌ترین سرور", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(
                            "وقتی روشنه، دکمه Connect خودکار بهترین سرور (کمترین ping) رو انتخاب می‌کنه. بعد از هر تست ⚡ هم به‌روزرسانی میشه.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = autoConnect,
                        onCheckedChange = {
                            autoConnect = it
                            AppSettings.setAutoConnectEnabled(ctx, it)
                        }
                    )
                }
            }

            // Anti-filter section
            Text("Anti-Filter", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("حالت تهاجمی (TCP Fragment)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                "فقط در اختلال سراسری روشن کنید — هر اتصال ۵۰-۲۰۰ms کندتر ولی DPI قوی را دور می‌زند. در حالت عادی خاموش بگذارید.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = aggressive,
                            onCheckedChange = {
                                aggressive = it
                                AppSettings.setAggressiveFragmentEnabled(ctx, it)
                            }
                        )
                    }
                    Divider()
                    Text(
                        "پیش‌فرض: خاموش | record_fragment همیشه روشن است (سریع، برای SNI-throttle کافی)",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (aggressive) {
                        Text(
                            "⚠️ فعال — اتصال اول کندتر خواهد بود",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }

            // App info
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("App Info", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(
                        "ZenMax VPN ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        "gvisor + MTU 1280 | record_fragment: on | fragment: ${if (aggressive) "on" else "off"} | auto: ${if (autoConnect) "on" else "off"}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
