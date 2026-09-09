package com.zenmax.vpn.ui

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.zenmax.vpn.BuildConfig
import com.zenmax.vpn.service.SingBoxManager

object AppSettings {
    const val PREFS = "zenmax_settings"
    const val KEY_AGGRESSIVE_FRAGMENT = "aggressive_fragment"
    const val KEY_DPI_BYPASS = "dpi_bypass"
    const val KEY_AUTO_CONNECT = "auto_connect"
    const val KEY_SORT_BY_PING = "sort_by_ping"
    const val KEY_THEME_MODE = "theme_mode" // 0 = system, 1 = light, 2 = dark

    fun isSortByPingEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_SORT_BY_PING, true)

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

    fun isDpiBypassEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_DPI_BYPASS, false)

    fun setDpiBypassEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_DPI_BYPASS, enabled).apply()
    }

    fun isCleanHandshakeEnabled(ctx: Context): Boolean =
        SingBoxManager.isCleanHandshakeEnabled(ctx)

    fun setCleanHandshakeEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(SingBoxManager.KEY_CLEAN_HANDSHAKE, enabled).apply()
    }

    fun getMtu(ctx: Context): Int = SingBoxManager.getMtu(ctx)

    fun setMtu(ctx: Context, value: Int) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(SingBoxManager.KEY_MTU, value.coerceIn(SingBoxManager.MTU_MIN, SingBoxManager.MTU_MAX)).apply()
    }

    fun isRecordFragmentEnabled(ctx: Context): Boolean =
        SingBoxManager.isRecordFragmentEnabled(ctx)

    fun setRecordFragmentEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(SingBoxManager.KEY_RECORD_FRAGMENT, enabled).apply()
    }

    /** Single source of truth for connection-affecting flags — used by both ZenVpnService and ProbeCoreRunner. */
    data class ConnectionFlags(val enableFragment: Boolean, val enableDpiBypass: Boolean)
    fun getConnectionFlags(ctx: Context) = ConnectionFlags(
        enableFragment = isAggressiveFragmentEnabled(ctx),
        enableDpiBypass = isDpiBypassEnabled(ctx)
    )

    fun isAutoConnectEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_CONNECT, false)

    fun setAutoConnectEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AUTO_CONNECT, enabled).apply()
    }

    /** 0 = follow system, 1 = light, 2 = dark */
    fun getThemeMode(ctx: Context): Int =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_THEME_MODE, 0)

    fun setThemeMode(ctx: Context, mode: Int) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY_THEME_MODE, mode).apply()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen() {
    val ctx = LocalContext.current
    var aggressive by remember { mutableStateOf(AppSettings.isAggressiveFragmentEnabled(ctx)) }
    var dpiBypass by remember { mutableStateOf(AppSettings.isDpiBypassEnabled(ctx)) }
    var cleanHandshake by remember { mutableStateOf(AppSettings.isCleanHandshakeEnabled(ctx)) }
    var mtu by remember { mutableStateOf(AppSettings.getMtu(ctx)) }
    var recordFragment by remember { mutableStateOf(AppSettings.isRecordFragmentEnabled(ctx)) }
    var autoConnect by remember { mutableStateOf(AppSettings.isAutoConnectEnabled(ctx)) }
    var sortByPing by remember { mutableStateOf(AppSettings.isSortByPingEnabled(ctx)) }
    var themeMode by remember { mutableStateOf(AppSettings.getThemeMode(ctx)) }

    // Keep local states in sync if changed from another screen (e.g. Servers toggle)
    DisposableEffect(ctx) {
        val prefs = ctx.getSharedPreferences(AppSettings.PREFS, Context.MODE_PRIVATE)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                AppSettings.KEY_THEME_MODE -> themeMode = AppSettings.getThemeMode(ctx)
                AppSettings.KEY_SORT_BY_PING -> sortByPing = AppSettings.isSortByPingEnabled(ctx)
                AppSettings.KEY_AUTO_CONNECT -> autoConnect = AppSettings.isAutoConnectEnabled(ctx)
                AppSettings.KEY_AGGRESSIVE_FRAGMENT -> aggressive = AppSettings.isAggressiveFragmentEnabled(ctx)
                AppSettings.KEY_DPI_BYPASS -> dpiBypass = AppSettings.isDpiBypassEnabled(ctx)
                SingBoxManager.KEY_CLEAN_HANDSHAKE -> cleanHandshake = AppSettings.isCleanHandshakeEnabled(ctx)
                SingBoxManager.KEY_MTU -> mtu = AppSettings.getMtu(ctx)
                SingBoxManager.KEY_RECORD_FRAGMENT -> recordFragment = AppSettings.isRecordFragmentEnabled(ctx)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    Scaffold(topBar = {
        TopAppBar(title = { Text("Settings", fontWeight = FontWeight.Bold) })
    }) { padding ->
        Column(
            modifier = Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Appearance section
            Text("Appearance", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text("Theme", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(
                            "Choose light, dark, or follow the system setting.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    // Segmented button: System / Light / Dark — atomic apply()
                    SingleChoiceSegmentedButtonRow {
                        SegmentedButton(
                            selected = themeMode == 0,
                            onClick = { themeMode = 0; AppSettings.setThemeMode(ctx, 0) },
                            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 3),
                            label = { Text("Auto", style = MaterialTheme.typography.labelMedium) }
                        )
                        SegmentedButton(
                            selected = themeMode == 1,
                            onClick = { themeMode = 1; AppSettings.setThemeMode(ctx, 1) },
                            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 3),
                            label = { Text("Light", style = MaterialTheme.typography.labelMedium) }
                        )
                        SegmentedButton(
                            selected = themeMode == 2,
                            onClick = { themeMode = 2; AppSettings.setThemeMode(ctx, 2) },
                            shape = SegmentedButtonDefaults.itemShape(index = 2, count = 3),
                            label = { Text("Dark", style = MaterialTheme.typography.labelMedium) }
                        )
                    }
                }
            }

            // Auto-connect section
            Text("Smart Connect", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text("Auto-Connect — fastest server", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(
                            "When enabled, Connect automatically picks the fastest server (lowest ping). Updated after each test.",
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

            // Server list section
            Text("Servers", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text("Sort by ping", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(
                            "Fastest servers first in every profile's server list.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = sortByPing,
                        onCheckedChange = {
                            sortByPing = it
                            AppSettings.setSortByPingEnabled(ctx, it)
                        }
                    )
                }
            }

            // Anti-filter section — fixed text wrapping + top alignment so descriptions fully visible
            Text("Anti-Filter", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Top
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Aggressive mode (TCP Fragment)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                "Turn on only during heavy censorship — each connection is 50-200ms slower but bypasses strong DPI. Leave off in normal conditions.",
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
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Top
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("DPI Bypass (Cloudflare trick)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                "Raw TLS (no uTLS fingerprint) + common cipher list + fragment, applied to ALL servers. Overrides per-link fp. Reality untouched. Turn on for patterniha-style subs.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = dpiBypass,
                            onCheckedChange = {
                                dpiBypass = it
                                AppSettings.setDpiBypassEnabled(ctx, it)
                            }
                        )
                    }
                    Divider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Top
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Clean handshake (diagnosis)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                "Pure-Go ClientHello: no uTLS, no extra ciphers, no fragment. For networks that kill evasion signatures (test profile, default off).",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = cleanHandshake,
                            onCheckedChange = {
                                cleanHandshake = it
                                AppSettings.setCleanHandshakeEnabled(ctx, it)
                            }
                        )
                    }
                    Divider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Top
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Record fragment", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                "Splits the TLS handshake into records — hides SNI from cheap DPI, costs a little speed. Off by default since 1.1.22 (some carriers RST-kill fragmented handshakes).",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = recordFragment,
                            onCheckedChange = {
                                recordFragment = it
                                AppSettings.setRecordFragmentEnabled(ctx, it)
                            }
                        )
                    }
                    Divider()
                    Text(
                        "Defaults: all off (plain fast handshake). Turn on only what your network forces: aggressive for heavy censorship, bypass for TLS-mimicking resistance, clean for networks that kill evasion signatures.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (aggressive) {
                        Text(
                            "Active — first connection will be slower",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }

            // MTU tuning (TUN interface): 1280 = safe everywhere (IPv6 minimum,
            // fixes PMTUD black holes on carriers filtering ICMP). Higher
            // (up to 1500) can help throughput on clean networks. Applies on
            // next connect.
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("MTU: $mtu", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(
                        "Range 1280..1500 (default 1280). Raise only if 1280 is stable and you need more throughput.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Slider(
                        value = mtu.toFloat(),
                        onValueChange = { mtu = it.toInt().coerceIn(SingBoxManager.MTU_MIN, SingBoxManager.MTU_MAX) },
                        onValueChangeFinished = { AppSettings.setMtu(ctx, mtu) },
                        valueRange = SingBoxManager.MTU_MIN.toFloat()..SingBoxManager.MTU_MAX.toFloat(),
                        steps = 21
                    )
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
                        "gvisor + MTU $mtu | record_fragment: ${if (aggressive || dpiBypass || recordFragment) "on" else "off"} | auto: ${if (autoConnect) "on" else "off"}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
