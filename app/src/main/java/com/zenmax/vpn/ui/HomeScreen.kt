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
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import com.zenmax.vpn.log.LogCollector
import com.zenmax.vpn.viewmodel.HomeEvent
import com.zenmax.vpn.viewmodel.HomeUiState
import com.zenmax.vpn.viewmodel.HomeViewModel
import com.zenmax.vpn.viewmodel.ProbeFilling
import com.zenmax.vpn.viewmodel.ProbeKind
import com.zenmax.vpn.viewmodel.ProfilesViewModel
import com.zenmax.vpn.viewmodel.ServersViewModel
import com.zenmax.vpn.viewmodel.VpnViewModel
import java.net.URLDecoder

// Fixed slots — every block keeps its height in every state so nothing jumps.
private val STATUS_H = 32.dp
private val HERO_H = 208.dp
private val HERO_BTN = 160.dp
private val INFO_H = 24.dp
private val PROBE_H = 48.dp

@Composable
fun HomeScreen(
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
    // (F1/F0 pipeline states are collected once, next to their effects below.)

    LaunchedEffect(serversVm, profilesVm, vpnVm) {
        serversVm.attachVpnViewModel(vpnVm)
        homeVm.attach(serversVm, profilesVm, vpnVm)
    }
    LaunchedEffect(Unit) {
        homeVm.events.collect { e ->
            when (e) {
                is HomeEvent.Toast -> Toast.makeText(ctx, e.msg, Toast.LENGTH_LONG).show()
                HomeEvent.GoProfiles -> onNavigateToProfiles()
                // Nothing fresh — run the REAL core probe (the ⚡ behavior), never a blind
                // connect. It streams verdicts, so the list fills within
                // seconds, and the progress bar is visible + cancellable.
                HomeEvent.RunRealProbe -> {
                    profilesVm.probeAllEnabledProfiles()
                }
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
    // A health verdict ("no healthy server") belongs to a TEST, never to a
    // FETCH: a fetch only downloads configs, so nothing is stale yet and
    // claiming "not found" right after a sync is a lie (it fired after
    // every download once the silent auto-hunt was removed). Remember which
    // kind of fill settled and report only for the real probe.
    var wasFilling by remember { mutableStateOf(false) }
    var fillKind by remember { mutableStateOf<ProbeKind?>(null) }
    LaunchedEffect(st.filling, st.fillingJoin, st.tunnel) {
        val active = st.filling != null || st.fillingJoin
        if (active) st.filling?.let { fillKind = it.kind }
        val settled = wasFilling && !active
        if (settled) {
            if (fillKind == ProbeKind.PROBE) {
                homeVm.onProbeSettled()
            } else {
                // A FETCH settling only ends a join flag — it is not a verdict.
                try { profilesVm.setFilling(false) } catch (_: Exception) {}
                LogCollector.i("Home", "fetch settled — no health verdict (untested by design)")
            }
            fillKind = null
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

    // 1A Connect outcomes for THIS screen's rows: connect + clear.
    // SuggestNext is owned by Navigation's snackbar; staleness guard
    // drops taps older than 10s (e.g. tab switched away).
    val tapOutcome by serversVm.tapOutcome.collectAsState()
    LaunchedEffect(tapOutcome) {
        val o = tapOutcome as? ServersViewModel.TapOutcome.Connect ?: return@LaunchedEffect
        if (System.currentTimeMillis() - o.atMs > 10_000) {
            serversVm.clearTapOutcome()
            return@LaunchedEffect
        }
        serversVm.clearTapOutcome()
        connectTarget(o.server)
    }
    // The fetch button FETCHES — nothing more. The old F0→F1 auto-slice is
    // gone on purpose: it silently started the cheap hunt after every sync
    // (up to its own 3-min deadline) and told the user nothing about it.
    // Testing is an explicit user action now: the ⚡ real-core probe.
    val fetchState by profilesVm.fetchState.collectAsState()
    LaunchedEffect(fetchState) {
        when (val f = fetchState) {
            is ProfilesViewModel.FetchState.Done -> {
                profilesVm.clearFetch()
                val d = f.done
                val fresh = d.added
                Toast.makeText(
                    ctx,
                    if (fresh > 0) "همگام شد: $fresh کانفیگ جدید — برای تست ⚡ را بزن"
                    else "همگام شد: ${d.kept} کانفیگ",
                    Toast.LENGTH_SHORT,
                ).show()
            }
            is ProfilesViewModel.FetchState.Failed -> {
                profilesVm.clearFetch()
                Toast.makeText(ctx, f.msg, Toast.LENGTH_LONG).show()
            }
            else -> {}
        }
    }

    HomeContent(
        st = st,
        onPrimaryTap = ::onPrimaryTap,
        onCancelFill = { homeVm.cancelFill() },
        onConfirmManual = { homeVm.confirmManualConnect()?.let { connectTarget(it) } },
        onDismissManual = { homeVm.dismissManualConfirm() },
        // The second pipeline button runs the SAME real-core probe as the
        // per-profile ⚡ (Home has no profile context, so it chains over the
        // enabled ones). No display reset: the probe writes every verdict.
        onFind = { profilesVm.probeAllEnabledProfiles() },
        onFetch = { profilesVm.fetchServers() },
        finding = profilesVm.probingProfileIds.collectAsState().value.isNotEmpty(),
        onRowTap = { s -> serversVm.tapServer(s) },
        showDetails = showDetails,
        onToggleDetails = { showDetails = !showDetails },
        onDismissDetails = { showDetails = false },
    )
}

/** Pure renderer: everything comes from [HomeUiState], no ViewModel reads. */
@Composable
fun HomeContent(
    st: HomeUiState,
    onPrimaryTap: () -> Unit = {},
    onCancelFill: () -> Unit = {},
    onConfirmManual: () -> Unit = {},
    onDismissManual: () -> Unit = {},
    onFind: () -> Unit = {},
    onFetch: () -> Unit = {},
    /** True while any profile probe runs — the ⚡ swaps to its spinner. */
    finding: Boolean = false,
    onRowTap: (Server) -> Unit = {},
    showDetails: Boolean = false,
    onToggleDetails: () -> Unit = {},
    onDismissDetails: () -> Unit = {},
) {
    val ctx = LocalContext.current
    val live = st.liveTunnel
    val failed = st.tunnel is VpnViewModel.VpnState.Failed

    // 1A: deadPrompt interrogation deleted — zero dialogs on taps
    // (only manualProbeConfirm + error-details remain).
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
        // دریافت سرورها | the per-profile ⚡ brought to Home (same real-core
        // probe, chained over the enabled profiles since Home has no
        // profile context).
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedButton(onClick = onFetch, modifier = Modifier.weight(1f)) {
                Text("دریافت سرورها", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            OutlinedButton(
                onClick = onFind,
                enabled = !finding,
                modifier = Modifier
                    .widthIn(min = 64.dp)
                    .semantics { contentDescription = "تست واقعی" },
            ) {
                if (finding) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                } else {
                    Text("⚡", style = MaterialTheme.typography.titleMedium)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        // Phase-2 single list: fixed row sort, keys=server.id. Taps run the
        // unified tap owner (test-connect / suggest / in-place switch).
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(st.rows, key = { it.id }, contentType = { "row" }) { s ->
                ServerRowMinimal(s = s, onTap = { onRowTap(s) })
            }
        }
        Text(
            "Build ${com.zenmax.vpn.BuildConfig.VERSION_NAME} (${com.zenmax.vpn.BuildConfig.VERSION_CODE}) • MTU ${AppSettings.getMtu(ctx)}",
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/**
 * Phase-2 minimal row: name / host:port•proto / ping badge
 * (blank/failed/timeout/ms) / selected highlight. NO numbers, win%,
 * SNI or per-row buttons. Tap = Phase-1 semantics via [onTap].
 */
@Composable
private fun ServerRowMinimal(s: Server, onTap: () -> Unit) {
    val id = s.id; val nm = s.name; val uri = s.rawUri
    val name = remember(id, nm, uri) { displayName(s) }
    val spinning = s.isTesting
    val label = if (spinning) "…" else latencyLabel(s)
    ElevatedCard(
        colors = CardDefaults.elevatedCardColors(
            containerColor = if (s.isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
        ),
        modifier = Modifier.fillMaxWidth()
            .then(if (s.isSelected) Modifier.border(BorderStroke(2.dp, MaterialTheme.colorScheme.primary), RoundedCornerShape(12.dp)) else Modifier)
            .clickable { onTap() }
    ) {
        Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    if (s.isSelected) Badge { Text("فعال") }
                    if (spinning) CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                }
                Text(s.address + "  " + s.protocol.uppercase(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(10.dp))
            Badge(containerColor = latencyColor(s)) { Text(label, color = MaterialTheme.colorScheme.onPrimary) }
        }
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
                (when (f.kind) {
                    ProbeKind.FETCH -> "در حال دریافت… "
                    ProbeKind.PROBE -> "تست واقعی… "
                }) + "${f.done}/${f.total}",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(4.dp))
            LinearProgressIndicator(progress = frac, modifier = Modifier.fillMaxWidth())
        }
        TextButton(onClick = onCancel, modifier = Modifier.height(PROBE_H)) { Text("لغو") }
    }
}


/** Shared garbled-name repair for the server row. */
fun displayName(s: Server): String {
    val n = s.name.trim()
    if (n.isEmpty()) return s.address
    val looksGarbled = n.contains("&") || n.contains("{") || n.contains("}") || n.contains("�") || n.contains("⬧") ||
        n.any { it.code < 0x20 && it != '\n' && it != '\r' && it != '\t' } ||
        n.any { it.code in 0x7F..0x9F } || (n.length > 16 && !n.contains(" ") && n.matches(Regex("^[A-Za-z0-9+/_\\-]{10,}$")))
    if (n.contains("ð") || n.contains("Ã") || n.contains("Â")) {
        try {
            val repaired = String(n.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8).trim()
            if (repaired.isNotEmpty() && !repaired.contains("�") && !repaired.contains("⬧") && repaired.all { it.code >= 0x20 && it.code !in 0x7F..0x9F }) return repaired
        } catch (_: Exception) {}
        val stripped = n.replace("ð", "").replace("Ã", "").replace("Â", "").trim()
        val cleanedStripped = stripped.filter { it.code >= 0x20 && it.code !in 0x7F..0x9F && it != '\uFFFD' && it != '\u25A7' }.replace("�", "").replace("⬧", "").trim()
        if (cleanedStripped.length >= 2) return cleanedStripped
        if (stripped.length >= 2 && !stripped.contains("�") && !stripped.contains("⬧")) return stripped
    }
    if (!looksGarbled) return n
    val raw = s.rawUri
    if (raw.contains("#")) {
        val rawTag = raw.substringAfter("#")
        if (rawTag.isNotEmpty()) {
            try {
                val escaped = rawTag.replace("+", "%2B")
                val decoded = URLDecoder.decode(escaped, "UTF-8").trim()
                if (decoded.isNotEmpty() && !decoded.contains("�") && !decoded.contains("⬧")) {
                    if (decoded.length in 4..64 && decoded.matches(Regex("^[A-Za-z0-9+/_-]+=*$"))) {
                        try {
                            val b = android.util.Base64.decode(decoded, android.util.Base64.DEFAULT)
                            val asStr = String(b, Charsets.UTF_8).trim()
                            if (asStr.isNotEmpty() && !asStr.contains("�") && !asStr.contains("⬧")) return asStr
                        } catch (_: Exception) {}
                    }
                    if (decoded.contains("Ã") || decoded.contains("Â")) {
                        try {
                            val repaired = String(decoded.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8).trim()
                            if (repaired.isNotEmpty() && !repaired.contains("�") && !repaired.contains("⬧")) return repaired
                        } catch (_: Exception) {}
                    }
                    return decoded
                }
            } catch (_: Exception) {}
        }
    }
    val cleaned = n.filter { it.code >= 0x20 && it.code !in 0x7F..0x9F && it != '\uFFFD' && it != '\u25A7' }.replace("�", "").replace("⬧", "").trim()
    if (cleaned.length >= 2) return cleaned
    return s.address
}

// ── Preview gallery (no @Preview: ui-tooling-preview is intentionally NOT a
// dependency — release size budget. Every state below is a plain HomeUiState,
// so adding @Preview annotations later is one line per state.) ─────────────

private fun fakeServer(ping: Int?, testing: Boolean = false, id: Long = 7) = Server(
    id = id, profileId = 1, protocol = "vless", name = "سرور نمونه آلمان",
    host = "de1.example.com", port = 443, latencyMs = ping,
    latencyTestedAt = System.currentTimeMillis(), isSelected = true, isTesting = testing
)

private fun galleryBase(tunnel: VpnViewModel.VpnState) = HomeUiState(
    tunnel = tunnel, server = fakeServer(96),
    rows = listOf(fakeServer(96, id = 7), fakeServer(null, id = 8), fakeServer(-2, id = 9), fakeServer(-1, id = 10)),
    quotaMax = 100L * 1073741824, quotaRemain = 62L * 1073741824, quotaDays = 18
)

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
                .copy(filling = ProbeFilling(done = 17, total = 50, kind = com.zenmax.vpn.viewmodel.ProbeKind.PROBE))
        )
        HomeContent(st = HomeUiState())
    }
}
