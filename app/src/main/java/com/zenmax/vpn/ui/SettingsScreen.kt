package com.zenmax.vpn.ui

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zenmax.vpn.BuildConfig
import com.zenmax.vpn.data.DnsBootstrap
import com.zenmax.vpn.service.SingBoxManager
import com.zenmax.vpn.viewmodel.HomeViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

object AppSettings {
    const val PREFS = "zenmax_settings"
    const val KEY_AGGRESSIVE_FRAGMENT = "aggressive_fragment"
    const val KEY_DPI_BYPASS = "dpi_bypass"
    const val KEY_THEME_MODE = "theme_mode" // 0 = system, 1 = light, 2 = dark

    // A4: sort toggle deleted — the list always uses the ONE score sort
    // (sortedForDisplay). The stored sort_by_ping value is ignored.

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

    fun isQuicAllowed(ctx: Context): Boolean = SingBoxManager.isQuicAllowed(ctx)

    fun setQuicAllowed(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(SingBoxManager.KEY_QUIC_ALLOWED, enabled).apply()
    }

    fun isFakeDnsEnabled(ctx: Context): Boolean = SingBoxManager.isFakeDnsEnabled(ctx)

    fun setFakeDnsEnabled(ctx: Context, enabled: Boolean) {
        SingBoxManager.setFakeDnsEnabled(ctx, enabled)
    }

    fun getDnsProvider(ctx: Context): String = DnsBootstrap.getProviderId(ctx)
    fun setDnsProvider(ctx: Context, id: String) = DnsBootstrap.setProviderId(ctx, id)
    fun getDnsCustomUrl(ctx: Context): String = DnsBootstrap.getCustomUrl(ctx)
    fun setDnsCustomUrl(ctx: Context, url: String) = DnsBootstrap.setCustomUrl(ctx, url)

    /** Single source of truth for connection-affecting flags — used by both ZenVpnService and ProbeCoreRunner. */
    data class ConnectionFlags(val enableFragment: Boolean, val enableDpiBypass: Boolean)
    fun getConnectionFlags(ctx: Context) = ConnectionFlags(
        enableFragment = isAggressiveFragmentEnabled(ctx),
        enableDpiBypass = isDpiBypassEnabled(ctx)
    )

    // C: auto-connect API deleted (always-manual).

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
fun SettingsScreen(homeVm: HomeViewModel = viewModel()) {
    val ctx = LocalContext.current
    // Manual operator override: user pick beats auto-detect until cleared
    // (null = auto). The effective operator flows from homeVm.operator.
    val opDecision by homeVm.operator.collectAsState()
    var showOperator by remember { mutableStateOf(false) }
    var opOptions by remember { mutableStateOf(com.zenmax.vpn.cloud.ConfigCloud.cachedOperators(ctx)) }
    var opPick by remember { mutableStateOf<String?>(null) }
    var opMsg by remember { mutableStateOf<String?>(null) }
    var aggressive by remember { mutableStateOf(AppSettings.isAggressiveFragmentEnabled(ctx)) }
    var dpiBypass by remember { mutableStateOf(AppSettings.isDpiBypassEnabled(ctx)) }
    var cleanHandshake by remember { mutableStateOf(AppSettings.isCleanHandshakeEnabled(ctx)) }
    var mtu by remember { mutableStateOf(AppSettings.getMtu(ctx)) }
    var recordFragment by remember { mutableStateOf(AppSettings.isRecordFragmentEnabled(ctx)) }
    var quicAllowed by remember { mutableStateOf(AppSettings.isQuicAllowed(ctx)) }
    var dnsProvider by remember { mutableStateOf(AppSettings.getDnsProvider(ctx)) }
    var dnsCustomUrl by remember { mutableStateOf(AppSettings.getDnsCustomUrl(ctx)) }
    var themeMode by remember { mutableStateOf(AppSettings.getThemeMode(ctx)) }
    var fakeDns by remember { mutableStateOf(AppSettings.isFakeDnsEnabled(ctx)) }
    // DNS test (5.3): one sample lookup through the ACTIVE system path
    // (which is the tunnel while VPN is up) + result line. Cancellable.
    var dnsTestResult by remember { mutableStateOf<String?>(null) }
    var dnsTesting by remember { mutableStateOf(false) }
    var dnsTestJob by remember { mutableStateOf<Job?>(null) }
    val dnsScope = rememberCoroutineScope()
    // Cloud operator row: current fa name + change dialog.
    // (C: operator picker UI + auto toggle deleted — see sections above.)

    // Keep local states in sync if changed from another screen (e.g. Servers toggle)
    DisposableEffect(ctx) {
        val prefs = ctx.getSharedPreferences(AppSettings.PREFS, Context.MODE_PRIVATE)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                AppSettings.KEY_THEME_MODE -> themeMode = AppSettings.getThemeMode(ctx)
                AppSettings.KEY_AGGRESSIVE_FRAGMENT -> aggressive = AppSettings.isAggressiveFragmentEnabled(ctx)
                AppSettings.KEY_DPI_BYPASS -> dpiBypass = AppSettings.isDpiBypassEnabled(ctx)
                SingBoxManager.KEY_CLEAN_HANDSHAKE -> cleanHandshake = AppSettings.isCleanHandshakeEnabled(ctx)
                SingBoxManager.KEY_MTU -> mtu = AppSettings.getMtu(ctx)
                SingBoxManager.KEY_RECORD_FRAGMENT -> recordFragment = AppSettings.isRecordFragmentEnabled(ctx)
                SingBoxManager.KEY_QUIC_ALLOWED -> quicAllowed = AppSettings.isQuicAllowed(ctx)
                DnsBootstrap.KEY_DNS_PROVIDER -> { dnsProvider = AppSettings.getDnsProvider(ctx); dnsCustomUrl = AppSettings.getDnsCustomUrl(ctx) }
                DnsBootstrap.KEY_DNS_CUSTOM_URL -> dnsCustomUrl = AppSettings.getDnsCustomUrl(ctx)
                SingBoxManager.KEY_FAKE_DNS -> fakeDns = AppSettings.isFakeDnsEnabled(ctx)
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

            // Operator section — manual override beats auto-detect until
            // cleared ("خودکار"). The effective value shows on Home.
            Text("اپراتور", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        val curName = opDecision?.faName
                            ?: com.zenmax.vpn.cloud.ConfigCloud.faNameFor(
                                com.zenmax.vpn.cloud.ConfigCloud.getOperator(ctx)
                            )
                        val isManual = (opDecision?.src == "manual") ||
                            com.zenmax.vpn.cloud.ConfigCloud.getManualOperator(ctx) != null
                        Text(
                            "اپراتور فعلی: $curName" + if (isManual) " (دستی)" else "",
                            style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "تشخیص خودکار گاهی اشتباه می‌کند — دستی انتخاب کن.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        // Carrier number behind the detected line (from the
                        // IP hint). Rename-proof: the AS org string can be
                        // re-branded overnight, the number cannot — so this
                        // is what to quote when a detection looks wrong.
                        val lineAsn = opDecision?.asn
                        val lineOrg = opDecision?.asOrg ?: ""
                        if (lineAsn != null || lineOrg.isNotEmpty()) {
                            Text(
                                "ASN خط: " + (lineAsn?.let { "AS$it" } ?: "-") +
                                    if (lineOrg.isNotEmpty()) " — $lineOrg" else "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (opMsg != null) {
                            Text(
                                opMsg!!,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                    Button(onClick = {
                        opOptions = com.zenmax.vpn.cloud.ConfigCloud.cachedOperators(ctx)
                        opPick = com.zenmax.vpn.cloud.ConfigCloud.getManualOperator(ctx)
                        dnsScope.launch {
                            try { opOptions = com.zenmax.vpn.cloud.ConfigCloud.fetchOperators(ctx) } catch (_: Exception) {}
                        }
                        showOperator = true
                    }) { Text("تغییر") }
                }
            }
            if (showOperator) {
                AlertDialog(
                    onDismissRequest = { showOperator = false },
                    title = { Text("اپراتور") },
                    text = {
                        LazyColumn(modifier = Modifier.fillMaxWidth()) {
                            item(key = "op-auto") {
                                Row(
                                    modifier = Modifier.fillMaxWidth().clickable { opPick = null }.padding(vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    RadioButton(selected = opPick == null, onClick = { opPick = null })
                                    Text("خودکار (تشخیص خودکار)", style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                            items(opOptions, key = { "op-${it.id}" }) { o ->
                                Row(
                                    modifier = Modifier.fillMaxWidth().clickable { opPick = o.id }.padding(vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    RadioButton(selected = opPick == o.id, onClick = { opPick = o.id })
                                    Text(o.nameFa, style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            com.zenmax.vpn.cloud.ConfigCloud.setManualOperator(ctx, opPick)
                            showOperator = false
                            homeVm.refreshOperator()
                            // Re-point the cloud profile at the new operator
                            // (URL only — no silent sync). The list itself
                            // changes on the next «دریافت سرورها».
                            dnsScope.launch {
                                try {
                                    val pid = CloudProfileHelper.repoint(ctx)
                                    opMsg = "ذخیره شد — «دریافت سرورها» را بزن (پروفایل $pid)"
                                } catch (_: Exception) {
                                    opMsg = "ذخیره شد — «دریافت سرورها» را بزن"
                                }
                            }
                        }) { Text("ذخیره") }
                    },
                    dismissButton = { TextButton(onClick = { showOperator = false }) { Text("انصراف") } }
                )
            }

            // C: auto-connect section deleted (always-manual).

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
                                "فقط وقتی اختلال شدید است روشن کنید: هر اتصال را کمی کندتر (۵۰ تا ۲۰۰ میلی‌ثانیه) ولی مقاوم‌تر می‌کند. در حالت عادی خاموش بماند. با گزینه‌های ضدفیلتر دیگر هم‌پوشانی دارد و تغییر آن از اتصال بعدی اعمال می‌شود.",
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
                                "اتصال را شبیه اتصال‌های معمولی نشان می‌دهد تا فیلترینگ متوجه آن نشود؛ روی همه سرورها اعمال می‌شود. با گزینه‌های دیگر هم‌پوشانی دارد و تغییر آن از اتصال بعدی اعمال می‌شود.",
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
                                "ساده‌ترین شکل اتصال بدون هیچ ترفندی، فقط برای تست و عیب‌یابی؛ وقتی روشن کنید که شبکه ترفندهای دیگر را خراب می‌کند. تغییر آن از اتصال بعدی اعمال می‌شود.",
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
                                "پیام اول اتصال را تکه‌تکه می‌فرستد تا فیلترهای ساده متوجه نشوند؛ کمی سرعت کم می‌شود و بعضی اپراتورها چنین اتصالی را قطع می‌کنند. با گزینه‌های دیگر هم‌پوشانی دارد و تغییر آن از اتصال بعدی اعمال می‌شود.",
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
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Top
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("QUIC (UDP)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                "وقتی روشن است (پیش‌فرض) ترافیک UDP مثل یوتیوب و تماس سریع می‌رود؛ وقتی نت UDP را خراب می‌کند خاموش کنید تا همه‌چیز از TCP پایدار برود.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = quicAllowed,
                            onCheckedChange = {
                                quicAllowed = it
                                AppSettings.setQuicAllowed(ctx, it)
                            }
                        )
                    }
                    Divider()
                    Text(
                        "پیش‌فرض: فقط QUIC روشن؛ بقیه خاموش (سریع‌ترین حالت). فقط چیزی را روشن کنید که شبکه شما لازم دارد؛ این گزینه‌ها با هم هم‌پوشانی دارند و تغییر آن‌ها از اتصال بعدی اعمال می‌شود.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (aggressive) {
                        Text(
                            "فعال — اتصال بعدی کمی کندتر وصل می‌شود",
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
                        onValueChange = { mtu = (it + 0.5f).toInt().coerceIn(SingBoxManager.MTU_MIN, SingBoxManager.MTU_MAX); AppSettings.setMtu(ctx, mtu) },
                        onValueChangeFinished = { AppSettings.setMtu(ctx, mtu) },
                        valueRange = SingBoxManager.MTU_MIN.toFloat()..SingBoxManager.MTU_MAX.toFloat(),
                        steps = 0
                    )
                }
            }

            // DNS provider: encrypted DNS inside the tunnel + DoH bootstrap.
            // Auto races Cloudflare vs Google once per 10 minutes.
            Text("DNS", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val dnsOptions = listOf(
                        DnsBootstrap.PROVIDER_AUTO to "خودکار (سریع‌ترین)",
                        DnsBootstrap.PROVIDER_CLOUDFLARE to "Cloudflare",
                        DnsBootstrap.PROVIDER_GOOGLE to "Google",
                        DnsBootstrap.PROVIDER_QUAD9 to "Quad9",
                        DnsBootstrap.PROVIDER_ADGUARD to "AdGuard",
                        DnsBootstrap.PROVIDER_CUSTOM to "دلخواه"
                    )
                    dnsOptions.forEach { (id, label) ->
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable {
                                dnsProvider = id
                                AppSettings.setDnsProvider(ctx, id)
                            },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = dnsProvider == id,
                                onClick = {
                                    dnsProvider = id
                                    AppSettings.setDnsProvider(ctx, id)
                                }
                            )
                            Text(label, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    if (dnsProvider == DnsBootstrap.PROVIDER_CUSTOM) {
                        OutlinedTextField(
                            value = dnsCustomUrl,
                            onValueChange = {
                                dnsCustomUrl = it
                                AppSettings.setDnsCustomUrl(ctx, it)
                            },
                            label = { Text("https://.../dns-query") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }

            // Fake DNS toggle (5.1/5.2) + in-app DNS test (5.3).
            Text("Fake DNS", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Top
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Fake DNS (مثل v2rayNG)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                "جواب واقعی DNS را از اپ‌ها قایم می‌کند و مسمومیت را خنثی می‌کند؛ اگر بانک/پرتال هتل باز نشد خاموش کن. از اتصال بعدی اعمال می‌شود.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = fakeDns,
                            onCheckedChange = {
                                fakeDns = it
                                AppSettings.setFakeDnsEnabled(ctx, it)
                            }
                        )
                    }
                    Divider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("تست DNS", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                "یک دامنه نمونه از مسیر فعال می‌پرسد: با تونل روشن از داخل تونل، وگرنه مستقیم (مقایسه).",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            dnsTestResult?.let {
                                Text(it, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
                            }
                        }
                        Button(onClick = {
                            if (dnsTesting) {
                                dnsTestJob?.cancel()
                                return@Button
                            }
                            dnsTesting = true
                            dnsTestResult = null
                            dnsTestJob = dnsScope.launch {
                                try {
                                    val viaTunnel = try {
                                        com.zenmax.vpn.service.ZenVpnService.isRunning(ctx)
                                    } catch (_: Exception) { false }
                                    val ip = kotlinx.coroutines.withTimeout(5_000) {
                                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                            okhttp3.Dns.SYSTEM.lookup("www.gstatic.com")
                                                .firstOrNull { !it.isLoopbackAddress }?.hostAddress
                                        }
                                    }
                                    val verdict = when {
                                        ip == null -> "پاسخی نیامد"
                                        ip.startsWith("198.18.") || ip.startsWith("198.19.") ->
                                            "$ip (FakeDNS فعال است)"
                                        else -> "$ip (IP واقعی)"
                                    }
                                    dnsTestResult = if (viaTunnel) verdict else "بدون تونل (مقایسه): $verdict"
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    dnsTestResult = "لغو شد"
                                } catch (_: Exception) {
                                    dnsTestResult = "خطا — ۵ ثانیه گذشت"
                                } finally {
                                    dnsTesting = false
                                }
                            }
                        }) { Text(if (dnsTesting) "لغو" else "تست") }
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
                        "gvisor + MTU $mtu | record_fragment: ${if (aggressive || recordFragment) "on" else "off"} | manual",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
