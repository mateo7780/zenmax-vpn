package com.zenmax.vpn.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zenmax.vpn.data.Server
import com.zenmax.vpn.data.cleanServerName
import com.zenmax.vpn.log.LogCollector
import com.zenmax.vpn.viewmodel.HomeEvent
import com.zenmax.vpn.viewmodel.HomeUiState
import com.zenmax.vpn.viewmodel.HomeViewModel
import com.zenmax.vpn.viewmodel.ProbeFilling
import com.zenmax.vpn.viewmodel.ProfilesViewModel
import com.zenmax.vpn.viewmodel.ServersViewModel
import com.zenmax.vpn.viewmodel.VpnViewModel

// Fixed slots — every block keeps its height in every state so nothing jumps.
private val STATUS_H = 32.dp
private val HERO_H = 208.dp
private val HERO_BTN = 160.dp
private val INFO_H = 24.dp
private val PROBE_H = 48.dp
private val SWITCH_H = 48.dp
private val AUTO_H = 56.dp
private val CARD_MIN_H = 76.dp

@Composable
fun HomeScreen(
    onNavigateToServers: () -> Unit = {},
    onNavigateToProfiles: () -> Unit = {},
    serversVm: ServersViewModel = viewModel(),
    vpnVm: VpnViewModel = viewModel(),
    profilesVm: ProfilesViewModel = viewModel(),
    homeVm: HomeViewModel = viewModel()
) {
    val ctx = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val st by homeVm.uiState.collectAsState()
    var showDetails by remember { mutableStateOf(false) }
    // F1/F0 sheets + explicit FIND entry (declared before the event
    // collector — OpenFind assigns them).
    val findState by serversVm.findState.collectAsState()
    val fetchState by profilesVm.fetchState.collectAsState()
    var showFind by remember { mutableStateOf(false) }
    var showFetch by remember { mutableStateOf(false) }
    var findTarget by remember { mutableStateOf(10) }

    LaunchedEffect(serversVm, profilesVm, vpnVm) {
        serversVm.attachVpnViewModel(vpnVm)
        homeVm.attach(serversVm, profilesVm, vpnVm)
    }
    LaunchedEffect(Unit) {
        homeVm.events.collect { e ->
            when (e) {
                is HomeEvent.Toast -> Toast.makeText(ctx, e.msg, Toast.LENGTH_LONG).show()
                HomeEvent.GoServers -> onNavigateToServers()
                HomeEvent.GoProfiles -> onNavigateToProfiles()
                // F2: nothing fresh — open the explicit FIND sheet, never blind.
                HomeEvent.OpenFind -> { findTarget = 10; serversVm.clearFind(); showFind = true }
            }
        }
    }
    val probeError by profilesVm.probeError.collectAsState()
    LaunchedEffect(probeError) {
        probeError?.let {
            Toast.makeText(ctx, it, Toast.LENGTH_LONG).show()
            profilesVm.clearProbeError()
        }
    }
    // Tunnel landed: release any connect-pending fill join.
    LaunchedEffect(st.liveTunnel) { if (st.liveTunnel) homeVm.onTunnelLive() }
    // Fill settled while still down (not connecting): report once.
    var wasFilling by remember { mutableStateOf(false) }
    LaunchedEffect(st.filling, st.fillingJoin, st.tunnel) {
        val active = st.filling != null || st.fillingJoin
        if (wasFilling && !active &&
            (st.tunnel is VpnViewModel.VpnState.Disconnected || st.tunnel is VpnViewModel.VpnState.Failed)
        ) {
            homeVm.onFillSettled()
        }
        wasFilling = active
    }

    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        LogCollector.i("Home", "POST_NOTIFICATIONS permission: ${if (granted) "granted" else "denied"}")
    }
    val vpnLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) homeVm.onPermissionGranted()
        else Toast.makeText(ctx, "مجوز VPN لازم است", Toast.LENGTH_SHORT).show()
    }

    fun connectTarget(t: Server) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        val prep: android.content.Intent? = try {
            VpnService.prepare(ctx)
        } catch (e: Exception) {
            LogCollector.e("Home", "VpnService.prepare() threw: ${e.message}", e)
            null
        }
        homeVm.setPending(t)
        if (prep != null) {
            Toast.makeText(ctx, "در حال باز کردن مجوز VPN…", Toast.LENGTH_SHORT).show()
            try { vpnLauncher.launch(prep) } catch (e: Exception) {
                LogCollector.e("Home", "Failed to launch VPN permission: ${e.message}", e)
                Toast.makeText(ctx, "خطا: ${e.message}", Toast.LENGTH_LONG).show()
            }
        } else {
            homeVm.connectPending()
        }
    }

    fun onPrimaryTap() {
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        when (st.tunnel) {
            is VpnViewModel.VpnState.Connected,
            is VpnViewModel.VpnState.Switching -> homeVm.disconnectFlow()
            is VpnViewModel.VpnState.Connecting -> homeVm.cancelConnect()
            is VpnViewModel.VpnState.Disconnecting -> {}
            else -> homeVm.planConnect()?.let { connectTarget(it) }
        }
    }

    HomeContent(
        st = st,
        onPrimaryTap = ::onPrimaryTap,
        onCancelFill = { homeVm.cancelFill() },
        onSwitch = { homeVm.switchServer() },
        onTestPing = { homeVm.testPing() },
        onServerTap = { if (st.hasServers) onNavigateToServers() else onNavigateToProfiles() },
        onManageTap = onNavigateToProfiles,
        onClearDead = { homeVm.clearDeadPrompt() },
        onTestDead = { homeVm.testDeadPrompt() },
        onUseFastest = { homeVm.useFastestInstead()?.let { connectTarget(it) } },
        onConfirmManual = { homeVm.confirmManualConnect()?.let { connectTarget(it) } },
        onDismissManual = { homeVm.dismissManualConfirm() },
        onFind = { findTarget = 10; serversVm.clearFind(); showFind = true },
        onFetch = { showFetch = true; profilesVm.fetchServers() },
        showDetails = showDetails,
        onToggleDetails = { showDetails = !showDetails },
        onDismissDetails = { showDetails = false },
    )
    // F1 sheet (explicit healthy hunt).
    if (showFind) {
        FindSheet(
            state = findState,
            target = findTarget,
            onTargetChange = { findTarget = it },
            onStart = { serversVm.findHealthy(findTarget) },
            onCancel = { serversVm.cancelFind() },
            onPick = { s -> showFind = false; serversVm.clearFind(); connectTarget(s) },
            onTest = { id -> serversVm.testSingleServer(id) },
            onDismiss = {
                if (findState is ServersViewModel.FindState.Running) serversVm.cancelFind()
                showFind = false
            },
        )
    }
    // F0 sheet (explicit cloud refresh + pick).
    if (showFetch) {
        FetchSheet(
            state = fetchState,
            onRetry = { profilesVm.fetchServers() },
            onPick = { s -> showFetch = false; profilesVm.clearFetch(); connectTarget(s) },
            onTest = { id -> serversVm.testSingleServer(id) },
            onDismiss = { showFetch = false },
        )
    }
}

/** Pure renderer: everything comes from [HomeUiState], no ViewModel reads. */
@Composable
fun HomeContent(
    st: HomeUiState,
    onPrimaryTap: () -> Unit = {},
    onCancelFill: () -> Unit = {},
    onSwitch: () -> Unit = {},
    onTestPing: () -> Unit = {},
    onServerTap: () -> Unit = {},
    onManageTap: () -> Unit = {},
    onClearDead: () -> Unit = {},
    onTestDead: () -> Unit = {},
    onUseFastest: () -> Unit = {},
    onConfirmManual: () -> Unit = {},
    onDismissManual: () -> Unit = {},
    onFind: () -> Unit = {},
    onFetch: () -> Unit = {},
    showDetails: Boolean = false,
    onToggleDetails: () -> Unit = {},
    onDismissDetails: () -> Unit = {},
) {
    val ctx = LocalContext.current
    val live = st.liveTunnel
    val failed = st.tunnel is VpnViewModel.VpnState.Failed

    st.deadPrompt?.let { pending ->
        // Sec A: -1 dead ("جواب نمی‌دهد"), -2 timeout, null untested.
        val isDead = pending.latencyMs == -1
        AlertDialog(
            onDismissRequest = onClearDead,
            title = { Text("اتصال به این سرور؟") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (isDead) "این سرور جواب نمی‌دهد." else "این سرور هنوز تست نشده.")
                    st.fastestName?.let {
                        TextButton(onClick = onUseFastest) { Text("سریع‌ترین سالم: $it") }
                    }
                }
            },
            confirmButton = { TextButton(onClick = onTestDead) { Text("تست کن") } },
            dismissButton = { TextButton(onClick = onClearDead) { Text("بی‌خیال") } }
        )
    }
    if (st.manualProbeConfirm) {
        AlertDialog(
            onDismissRequest = onDismissManual,
            title = { Text("تست دستی قطع می‌شود؟") },
            text = { Text("تست دستی قطع می‌شود — وصل شوم؟") },
            confirmButton = { TextButton(onClick = onConfirmManual) { Text("وصل شو") } },
            dismissButton = { TextButton(onClick = onDismissManual) { Text("انصراف") } }
        )
    }
    if (showDetails && st.failedRaw != null) {
        AlertDialog(
            onDismissRequest = onDismissDetails,
            title = { Text("جزئیات خطا") },
            text = { Text(st.failedRaw) },
            confirmButton = { TextButton(onClick = onDismissDetails) { Text("باشه") } }
        )
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp).padding(top = 12.dp, bottom = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(8.dp))
        StatusRow(tunnel = st.tunnel)
        // E: detected network, non-interactive (no SSID read, no override UI).
        st.operatorFa?.let {
            Text(
                it, style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1
            )
        }
        QuotaCard()
        Spacer(Modifier.height(8.dp))
        HeroButton(tunnel = st.tunnel, enabled = st.buttonEnabled, onTap = onPrimaryTap)
        // One 24dp info slot (error > other-VPN hint > optimizing subtitle):
        // zero shift between states.
        Box(modifier = Modifier.fillMaxWidth().height(INFO_H), contentAlignment = Alignment.Center) {
            when {
                st.failedFa != null -> Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        st.failedFa, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    TextButton(onClick = onToggleDetails, contentPadding = PaddingValues(horizontal = 8.dp)) {
                        Text("جزئیات", style = MaterialTheme.typography.labelSmall)
                    }
                }
                st.otherVpn -> Text(
                    "یک VPN دیگر فعال است", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary, maxLines = 1
                )
                st.tunnel is VpnViewModel.VpnState.Switching -> Text(
                    "در حال بهینه‌سازی…", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.secondary, maxLines = 1
                )
            }
        }
        // Probe progress leaves the button: fixed slot, spacer when idle.
        Box(modifier = Modifier.fillMaxWidth().height(PROBE_H), contentAlignment = Alignment.Center) {
            st.filling?.let { f -> ProbeBar(f = f, onCancel = onCancelFill) }
        }
        ServerHeroCard(server = st.server, hasServers = st.hasServers, onTap = onServerTap, onTestPing = onTestPing)
        Spacer(Modifier.height(8.dp))
        // F1/F0 explicit flows (Sec B): find healthy / fetch servers.
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onFind, modifier = Modifier.weight(1f)) {
                Text("پیدا کردن سرور سالم", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            OutlinedButton(onClick = onFetch, modifier = Modifier.weight(1f)) {
                Text("دریافت سرورها", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        // Secondary switch row, live-tunnel only; spacer keeps height.
        Box(modifier = Modifier.fillMaxWidth().height(SWITCH_H), contentAlignment = Alignment.Center) {
            if (live && st.switchTargetName != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = onSwitch,
                        modifier = Modifier.weight(1f).height(SWITCH_H)
                    ) { Text("تعویض سرور: ${st.switchTargetName}", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    OutlinedButton(onClick = onTestPing, modifier = Modifier.height(SWITCH_H)) { Text("تست سریع") }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        AutoRow(fastestName = st.fastestName, readyCount = st.readyCount)
        Spacer(Modifier.weight(1f))
        TextButton(onClick = onManageTap) { Text("مدیریت پروفایل‌ها و سرورها") }
        Text(
            "Build ${com.zenmax.vpn.BuildConfig.VERSION_NAME} (${com.zenmax.vpn.BuildConfig.VERSION_CODE}) • MTU ${AppSettings.getMtu(ctx)}",
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun StatusRow(tunnel: VpnViewModel.VpnState) {
    val connected = tunnel is VpnViewModel.VpnState.Connected || tunnel is VpnViewModel.VpnState.Switching
    val failed = tunnel is VpnViewModel.VpnState.Failed
    val dotColor = when {
        connected -> MaterialTheme.colorScheme.primary
        failed -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.outline
    }
    val label = when {
        connected -> "متصل"
        failed -> "ناموفق"
        else -> "قطع"
    }
    val dotDesc = when {
        connected -> "وضعیت: متصل"
        failed -> "وضعیت: ناموفق"
        else -> "وضعیت: قطع"
    }
    Row(
        modifier = Modifier.fillMaxWidth().height(STATUS_H),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier.semantics { contentDescription = dotDesc },
            contentAlignment = Alignment.Center
        ) {
            Canvas(Modifier.size(10.dp)) { drawCircle(dotColor) }
        }
        Spacer(Modifier.width(8.dp))
        AnimatedContent(targetState = label) { txt ->
            Text(txt, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, maxLines = 1)
        }
    }
}

@Composable
private fun HeroButton(
    tunnel: VpnViewModel.VpnState,
    enabled: Boolean,
    onTap: () -> Unit
) {
    val live = tunnel is VpnViewModel.VpnState.Connected || tunnel is VpnViewModel.VpnState.Switching
    val connecting = tunnel is VpnViewModel.VpnState.Connecting
    val disconnecting = tunnel is VpnViewModel.VpnState.Disconnecting
    val failed = tunnel is VpnViewModel.VpnState.Failed
    val ringTarget = when {
        live -> MaterialTheme.colorScheme.primary
        failed -> MaterialTheme.colorScheme.error
        connecting -> MaterialTheme.colorScheme.secondary
        else -> MaterialTheme.colorScheme.outline
    }
    val ring by animateColorAsState(ringTarget)
    val spin = rememberInfiniteTransition()
    val rot by spin.animateFloat(0f, 360f, infiniteRepeatable(tween(1200, easing = LinearEasing)))
    val btnColor = when {
        live -> MaterialTheme.colorScheme.error
        !enabled -> MaterialTheme.colorScheme.surfaceVariant
        else -> MaterialTheme.colorScheme.primary
    }
    val cd = when {
        live -> "قطع کن"
        connecting -> "در حال وصل شدن — برای لغو بزن"
        disconnecting -> "در حال قطع شدن"
        failed -> "تلاش مجدد"
        else -> "وصل شو"
    }
    Box(
        modifier = Modifier.fillMaxWidth().height(HERO_H),
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.size(HERO_H)) {
            if (live) {
                drawCircle(
                    brush = Brush.radialGradient(
                        0.55f to ring.copy(alpha = 0.35f),
                        1f to Color.Transparent,
                        center = center,
                        radius = size.minDimension / 2
                    )
                )
            }
            if (connecting) {
                drawArc(ring, startAngle = rot, sweepAngle = 110f, useCenter = false, style = Stroke(10.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round))
            } else {
                drawArc(ring, startAngle = -90f, sweepAngle = 360f, useCenter = false, style = Stroke(8.dp.toPx()))
            }
        }
        Button(
            onClick = onTap,
            enabled = enabled,
            shape = CircleShape,
            colors = ButtonDefaults.buttonColors(containerColor = btnColor),
            elevation = ButtonDefaults.buttonElevation(
                defaultElevation = if (live) 12.dp else 4.dp,
                pressedElevation = 8.dp,
                disabledElevation = 0.dp
            ),
            contentPadding = PaddingValues(8.dp),
            modifier = Modifier.size(HERO_BTN)
                .then(if (live) Modifier.shadow(12.dp, CircleShape) else Modifier)
                .semantics { contentDescription = cd }
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                when {
                    connecting || disconnecting -> Box(
                        modifier = Modifier.semantics {
                            contentDescription = if (connecting) "در حال وصل شدن" else "در حال قطع شدن"
                        },
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(36.dp), strokeWidth = 4.dp,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                    }
                    live -> {
                        Icon(Icons.Filled.Close, contentDescription = null, modifier = Modifier.size(32.dp))
                        Spacer(Modifier.height(4.dp))
                        Text("قطع کن", style = MaterialTheme.typography.titleMedium, maxLines = 1)
                    }
                    failed -> {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(32.dp))
                        Spacer(Modifier.height(4.dp))
                        Text("تلاش مجدد", style = MaterialTheme.typography.titleMedium, maxLines = 1)
                    }
                    else -> {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(36.dp))
                        Spacer(Modifier.height(4.dp))
                        Text("وصل شو", style = MaterialTheme.typography.titleMedium, maxLines = 1)
                    }
                }
            }
        }
    }
}

@Composable
private fun ProbeBar(f: ProbeFilling, onCancel: () -> Unit) {
    val frac = if (f.total > 0) (f.done.toFloat() / f.total.toFloat()).coerceIn(0f, 1f) else 0f
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
            Text(
                (if (f.manual) "تست دستی… " else "در حال جستجو… ") + "${f.done}/${f.total}",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(4.dp))
            LinearProgressIndicator(progress = frac, modifier = Modifier.fillMaxWidth())
        }
        TextButton(onClick = onCancel, modifier = Modifier.height(PROBE_H)) { Text("لغو") }
    }
}

@Composable
private fun ServerHeroCard(server: Server?, hasServers: Boolean, onTap: () -> Unit, onTestPing: () -> Unit) {
    val name = remember(server?.id, server?.name, server?.rawUri) {
        server?.let { cleanServerName(it.name, it.rawUri, it.host) }
    }
    ElevatedCard(
        modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = CARD_MIN_H),
        shape = RoundedCornerShape(28.dp),
        onClick = onTap
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp).defaultMinSize(minHeight = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                Text(
                    name ?: "سروری نیست",
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                Text(
                    server?.let { it.address + " • " + it.protocol.uppercase() } ?: "اشتراک اضافه کن",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
            if (server != null && hasServers) {
                val spinning = server.isTesting
                AssistChip(
                    onClick = onTestPing,
                    enabled = !spinning,
                    label = { Text(if (spinning) "…" else latencyLabel(server), maxLines = 1) },
                    leadingIcon = {
                        if (spinning) {
                            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                        } else {
                            PingBars(latencyMs = server.latencyMs)
                        }
                    }
                )
            }
            ChevronStart()
        }
    }
}

/** Hand-drawn chevron (no icon deps): points to the row target. */
@Composable
private fun ChevronStart() {
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(Modifier.size(24.dp)) {
        val s = size
        drawLine(tint, Offset(s.width * 0.65f, s.height * 0.28f), Offset(s.width * 0.35f, s.height * 0.5f), strokeWidth = 5f)
        drawLine(tint, Offset(s.width * 0.35f, s.height * 0.5f), Offset(s.width * 0.65f, s.height * 0.72f), strokeWidth = 5f)
    }
}

/** Hand-drawn ping bars: 4 ascending bars colored by latency (blank when untested). */
@Composable
private fun PingBars(latencyMs: Int?) {
    val c = latencyColor(latencyMs)
    val dim = MaterialTheme.colorScheme.outline
    val lit = when {
        latencyMs == null || latencyMs <= 0 -> 0
        latencyMs < 150 -> 4
        latencyMs < 300 -> 3
        else -> 2
    }
    Canvas(Modifier.size(16.dp)) {
        val n = 4
        val bw = size.width / (n * 2 - 1)
        for (i in 0 until n) {
            val h = size.height * (i + 1) / n
            drawRect(
                color = if (i < lit) c else dim.copy(alpha = 0.35f),
                topLeft = Offset(i * 2 * bw, size.height - h),
                size = androidx.compose.ui.geometry.Size(bw, h)
            )
        }
    }
}

@Composable
private fun AutoRow(fastestName: String?, readyCount: Int) {
    // C: toggle deleted (always-manual) — readiness line stays until H.
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().height(AUTO_H).padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                Text("وضعیت سرورها", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 1)
                Text(
                    fastestName?.let { "سریع‌ترین: $it" }
                        ?: if (readyCount > 0) "$readyCount سرور آماده" else "سرور سالمی نیست",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

// ── Preview gallery (no @Preview: ui-tooling-preview is intentionally NOT a
// dependency — release size budget. Every state below is a plain HomeUiState,
// so adding @Preview annotations later is one line per state.) ─────────────

private fun fakeServer(ping: Int?, testing: Boolean = false) = Server(
    id = 7, profileId = 1, protocol = "vless", name = "سرور نمونه آلمان",
    host = "de1.example.com", port = 443, latencyMs = ping,
    latencyTestedAt = System.currentTimeMillis(), isSelected = true, isTesting = testing
)

private fun galleryBase(tunnel: VpnViewModel.VpnState) = HomeUiState(
    tunnel = tunnel, server = fakeServer(96),
    fastestName = "سرور نمونه آلمان", readyCount = 12,
    switchTargetName = "سرور نمونه فنلاند", hasServers = true,
    quotaMax = 100L * 1073741824, quotaRemain = 62L * 1073741824, quotaDays = 18
)

// ── F1/F0 sheets (Sec B explicit flows) ─────────────────────────

/** F1 sheet: count selector + progress + proven list (#1 `پیشنهاد`), tap connects. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FindSheet(
    state: ServersViewModel.FindState,
    target: Int,
    onTargetChange: (Int) -> Unit,
    onStart: () -> Unit,
    onCancel: () -> Unit,
    onPick: (Server) -> Unit,
    onTest: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 24.dp).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("پیدا کردن سرور سالم", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            // Count selector (default 10).
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(5, 10, 15, 20, 30, 50).forEach { n ->
                    FilterChip(
                        selected = target == n,
                        onClick = { onTargetChange(n) },
                        label = { Text("$n") },
                        enabled = state is ServersViewModel.FindState.Idle ||
                            state is ServersViewModel.FindState.Done ||
                            state is ServersViewModel.FindState.Cancelled ||
                            state is ServersViewModel.FindState.Failed
                    )
                }
            }
            when (state) {
                is ServersViewModel.FindState.Idle -> {
                    Button(onClick = onStart, modifier = Modifier.fillMaxWidth()) { Text("شروع جستجو") }
                }
                is ServersViewModel.FindState.Running -> {
                    val p = state.progress
                    Text(
                        if (p.phase == "tcp") "تست TCP ‏${p.done}/${p.total}…"
                        else "تأیید ${p.done}/${p.total}…",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) { Text("لغو") }
                }
                is ServersViewModel.FindState.Done -> {
                    Text(
                        if (state.proven.isEmpty()) "سرور سالمی پیدا نشد"
                        else "${state.proven.size} سرور سالم پیدا شد",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 420.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        itemsIndexed(state.proven) { idx, s ->
                            Column {
                                if (idx == 0) {
                                    Badge(containerColor = MaterialTheme.colorScheme.primary) { Text("پیشنهاد") }
                                    Spacer(Modifier.height(4.dp))
                                }
                                ServerRow(
                                    s = s, stableNumber = idx + 1, isSpinning = s.isTesting,
                                    onSelect = { onPick(s) }, onTest = { onTest(s.id) }
                                )
                            }
                        }
                    }
                    OutlinedButton(onClick = onStart, modifier = Modifier.fillMaxWidth()) { Text("جستجوی دوباره") }
                }
                is ServersViewModel.FindState.Cancelled -> {
                    Text("لغو شد — امتیازها حفظ شد", style = MaterialTheme.typography.bodyMedium)
                    Button(onClick = onStart, modifier = Modifier.fillMaxWidth()) { Text("جستجوی دوباره") }
                }
                is ServersViewModel.FindState.Failed -> {
                    Text(state.msg, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                    Button(onClick = onStart, modifier = Modifier.fillMaxWidth()) { Text("تلاش دوباره") }
                }
            }
        }
    }
}

/** F0 sheet: proven section + K=3 explore section, tap connects. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FetchSheet(
    state: ProfilesViewModel.FetchState,
    onRetry: () -> Unit,
    onPick: (Server) -> Unit,
    onTest: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 24.dp).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("دریافت سرورها", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            when (state) {
                is ProfilesViewModel.FetchState.Idle,
                is ProfilesViewModel.FetchState.Running -> {
                    val label = if (state is ProfilesViewModel.FetchState.Running) state.label else "sync"
                    Text(if (label == "explore") "آماده‌سازی تازه‌ها…" else "همگام‌سازی اشتراک‌ها…", style = MaterialTheme.typography.bodyMedium)
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                is ProfilesViewModel.FetchState.Failed -> {
                    Text(state.msg, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                    Button(onClick = onRetry, modifier = Modifier.fillMaxWidth()) { Text("تلاش دوباره") }
                }
                is ProfilesViewModel.FetchState.Done -> {
                    val sheet = state.sheet
                    Text(
                        "همگام شد: ${sheet.kept} حفظ، ${sheet.added} جدید، ${sheet.removed} حذف",
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 480.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        item(key = "proven-h") {
                            Text("سالم‌ها (${sheet.proven.size})", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        }
                        if (sheet.proven.isEmpty()) {
                            item(key = "proven-empty") {
                                Text("سرور اثبات‌شده‌ای نیست — «پیدا کردن سرور سالم» را بزن", style = MaterialTheme.typography.bodySmall)
                            }
                        } else {
                            items(sheet.proven, key = { "p-${it.id}" }) { s ->
                                ServerRow(
                                    s = s, stableNumber = 0, isSpinning = s.isTesting,
                                    onSelect = { onPick(s) }, onTest = { onTest(s.id) }
                                )
                            }
                        }
                        item(key = "explore-h") {
                            Text(
                                "تازه‌ها — با تست تو امتیاز می‌گیرند",
                                style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold
                            )
                        }
                        if (sheet.explore.isEmpty()) {
                            item(key = "explore-empty") {
                                Text("تازه‌ای نیست", style = MaterialTheme.typography.bodySmall)
                            }
                        } else {
                            items(sheet.explore, key = { "e-${it.id}" }) { s ->
                                ServerRow(
                                    s = s, stableNumber = 0, isSpinning = s.isTesting,
                                    onSelect = { onPick(s) }, onTest = { onTest(s.id) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun HomePreviewGallery() {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        HomeContent(st = galleryBase(VpnViewModel.VpnState.Disconnected))
        HomeContent(st = galleryBase(VpnViewModel.VpnState.Connecting))
        HomeContent(st = galleryBase(VpnViewModel.VpnState.Connected))
        HomeContent(st = galleryBase(VpnViewModel.VpnState.Disconnecting))
        HomeContent(st = galleryBase(VpnViewModel.VpnState.Switching))
        HomeContent(
            st = galleryBase(VpnViewModel.VpnState.Failed("handshake failure: tls"))
                .copy(failedFa = "اتصال ناموفق بود")
        )
        HomeContent(
            st = galleryBase(VpnViewModel.VpnState.Disconnected)
                .copy(filling = ProbeFilling(done = 17, total = 50, manual = false))
        )
        HomeContent(st = HomeUiState())
    }
}
