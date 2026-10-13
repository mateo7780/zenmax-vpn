package com.zenmax.vpn.viewmodel

import android.app.Application
import android.content.Context
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.zenmax.vpn.cloud.BrainCache
import com.zenmax.vpn.data.Server
import com.zenmax.vpn.data.cleanServerName
import com.zenmax.vpn.data.isAliveFresh
import com.zenmax.vpn.data.isFakeInfo
import com.zenmax.vpn.data.pickByScore
import com.zenmax.vpn.data.sortedByScore
import com.zenmax.vpn.log.LogCollector
import com.zenmax.vpn.service.ZenVpnService
import com.zenmax.vpn.ui.AppSettings
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch

/** Slim probe progress for the bar above the hero button. */
data class ProbeFilling(val done: Int, val total: Int, val manual: Boolean)

/**
 * Single render model for Home. The composable only renders this — all
 * derivation (effective server, fastest, basket, filling, switch target)
 * lives here, so it is unit-testable and previewable for every tunnel state.
 *
 * `server` is the ONE server source (DB selection, kept in sync with the
 * core's own hot-switch via noteCorePick) — Home and the notification can
 * never disagree through a second id.
 *
 * Phase-A KEEP LIST + ownership map (A5 — no logic changes, enforced in
 * review; one owner per decision):
 * - chunked real-core probe (bulk, <=2 cores) — ProfilesViewModel owns the
 *   run, Repository owns chunking/scoring, ProbeCoreRunner owns the core.
 * - in-tunnel urltest pool — the CORE owns in-pool picks, the app/service
 *   owns pool membership (buildPool), never the pick.
 * - verified standby — StandbyManager owns it (verify lane, stingy).
 * - FakeIP + DoH + store_fakeip — SingBoxManager/DnsBootstrap own shape.
 * - watchdog wave/freeze/idle-check — ZenVpnService owns suspicion
 *   (SUSPECT_COOLDOWN_MS, single constant), Navigation owns confirmation.
 * - crowd reports (isolated scope, fire-and-forget) — ReportSync.
 * - Brain (concurrent, cancellable, non-blocking, fail-open) — BrainCheck.
 * Owners: tunnel state -> VpnViewModel ONLY; pool membership -> app/service
 * ONLY; DB truth -> Repository/DAO ONLY; Home rendering -> HomeUiState ONLY
 * (no derivation in composables).
 */
data class HomeUiState(
    val tunnel: VpnViewModel.VpnState = VpnViewModel.VpnState.Disconnected,
    val server: Server? = null,
    val autoEnabled: Boolean = false,
    val fastestName: String? = null,
    val readyCount: Int = 0,
    val filling: ProbeFilling? = null,
    val fillingJoin: Boolean = false,
    val switchTargetName: String? = null,
    val failedRaw: String? = null,
    val failedFa: String? = null,
    val otherVpn: Boolean = false,
    val hasServers: Boolean = false,
    val quotaMax: Long = 0,
    val quotaRemain: Long = 0,
    val quotaDays: Int = 0,
    val deadPrompt: Server? = null,
    val manualProbeConfirm: Boolean = false,
) {
    val liveTunnel: Boolean get() =
        tunnel is VpnViewModel.VpnState.Connected || tunnel is VpnViewModel.VpnState.Switching
    /** The ONLY button rule: everything except Disconnecting is tappable. */
    val buttonEnabled: Boolean get() = tunnel !is VpnViewModel.VpnState.Disconnecting
    val buttonBusy: Boolean get() =
        tunnel is VpnViewModel.VpnState.Connecting || tunnel is VpnViewModel.VpnState.Disconnecting
    val serverSpinning: Boolean get() = server?.isTesting == true
}

/** One-shot UI events (toast / navigation). Permission dialogs stay in the
 * composable (ActivityResult launchers can't live in a ViewModel). */
sealed interface HomeEvent {
    data class Toast(val msg: String) : HomeEvent
    data object GoServers : HomeEvent
    data object GoProfiles : HomeEvent
}

/** Raw engine errors -> friendly Persian. Raw text stays behind «جزئیات». */
fun faTunnelError(raw: String): String {
    if (raw.any { it.code in 0x0600..0x06FF }) return raw // already Persian
    val l = raw.lowercase()
    return when {
        "dns bootstrap failed" in l -> "آدرس سرور پیدا نشد — اینترنت را بررسی کن"
        "permission" in l || "prepare" in l -> "مجوز VPN لازم است — دوباره تلاش کن"
        "checkconfig" in l || "check_config" in l -> "خطای پیکربندی — جزئیات در گزارش‌ها"
        "config" in l -> "خطای پیکربندی — جزئیات در گزارش‌ها"
        "timeout" in l || "timed out" in l -> "سرور جواب نداد — دوباره تلاش کن"
        else -> "اتصال ناموفق بود"
    }
}

class HomeViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx: Context get() = getApplication<Application>()

    private lateinit var serversVm: ServersViewModel
    private lateinit var profilesVm: ProfilesViewModel
    private lateinit var vpnVm: VpnViewModel
    private var attached = false

    private val _autoEnabled =
        MutableStateFlow(AppSettings.isAutoConnectEnabled(getApplication()))
    private val _deadPrompt = MutableStateFlow<Server?>(null)
    private val _manualConfirm = MutableStateFlow(false)

    private val _events = MutableSharedFlow<HomeEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<HomeEvent> = _events

    private val _uiState = MutableStateFlow(HomeUiState())
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    private var connectJob: Job? = null
    private var pendingServer: Server? = null
    private var prefsListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null

    fun attach(svm: ServersViewModel, pwm: ProfilesViewModel, vvm: VpnViewModel) {
        if (attached) return
        attached = true
        serversVm = svm
        profilesVm = pwm
        vpnVm = vvm
        try { BrainCache.load(ctx) } catch (_: Exception) {}
        val prefs = ctx.getSharedPreferences(AppSettings.PREFS, Context.MODE_PRIVATE)
        _autoEnabled.value = AppSettings.isAutoConnectEnabled(ctx)
        prefsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == AppSettings.KEY_AUTO_CONNECT) applyAuto(AppSettings.isAutoConnectEnabled(ctx))
        }
        prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        viewModelScope.launch {
            combine(
                svm.servers, pwm.profiles, pwm.probingProfileIds, pwm.probeIsAuto,
                pwm.isFilling, vvm.state, vvm.otherVpnActive,
                _autoEnabled, BrainCache.flow, _deadPrompt, _manualConfirm,
            ) { flows ->
                @Suppress("UNCHECKED_CAST")
                val servers = flows[0] as List<Server>
                val probingIds = flows[2] as Set<Long>
                val probeIsAuto = flows[3] as Boolean
                val fillingJoin = flows[4] as Boolean
                val tunnel = flows[5] as VpnViewModel.VpnState
                val otherVpn = flows[6] as Boolean
                val auto = flows[7] as Boolean
                val quota = flows[8] as BrainCache.Snapshot
                val deadPrompt = flows[9] as Server?
                val manualConfirm = flows[10] as Boolean
                buildState(servers, probingIds, probeIsAuto, fillingJoin, tunnel, otherVpn, auto, quota, deadPrompt, manualConfirm)
            }
                // Item 14: full-list scans (fastest/basket/switch-target) run
                // on Default, not the UI thread, and identical states never
                // emit (no recompose on no-op probe batches).
                .flowOn(kotlinx.coroutines.Dispatchers.Default)
                .distinctUntilChanged()
                .collect { _uiState.value = it }
        }
    }

    override fun onCleared() {
        try {
            val prefs = ctx.getSharedPreferences(AppSettings.PREFS, Context.MODE_PRIVATE)
            prefsListener?.let { prefs.unregisterOnSharedPreferenceChangeListener(it) }
        } catch (_: Exception) {}
        super.onCleared()
    }

    private fun buildState(
        servers: List<Server>,
        probingIds: Set<Long>,
        probeIsAuto: Boolean,
        fillingJoin: Boolean,
        tunnel: VpnViewModel.VpnState,
        otherVpn: Boolean,
        auto: Boolean,
        quota: BrainCache.Snapshot,
        deadPrompt: Server?,
        manualConfirm: Boolean,
    ): HomeUiState {
        // A2: ONE pick owns every best-server read here (selected-alive-fresh
        // ?: topScore ?: firstNonFake ?: first). DB isTesting is the sole
        // spinner bit (A2) — no in-memory mirror is OR-ed in.
        val picked = servers.pickByScore({ serversVm.successRate(it) })
        val selected = servers.firstOrNull { it.isSelected }
        val fastest = servers.sortedByScore { serversVm.successRate(it) }
            .firstOrNull { !it.isFakeInfo() && it.isAliveFresh() }
        val server = if (auto) {
            picked
        } else {
            selected ?: servers.firstOrNull()
        }
        val live = tunnel is VpnViewModel.VpnState.Connected || tunnel is VpnViewModel.VpnState.Switching
        val filling = if (!live && probingIds.isNotEmpty()) {
            val pid = probingIds.firstOrNull()
            val inProfile = if (pid != null) servers.filter { it.profileId == pid } else servers
            if (inProfile.isEmpty()) null
            else ProbeFilling(
                done = inProfile.count { it.latencyMs != null },
                total = inProfile.size,
                manual = !probeIsAuto,
            )
        } else null
        val switchTargetName = if (live && server != null) {
            serversVm.standby.pickStandby(servers, server.id)?.let { cleanServerName(it.name, it.rawUri, it.host) }
                ?: servers.filter { it.id != server.id && !it.isFakeInfo() && it.isAliveFresh() }
                    .sortedByScore { serversVm.successRate(it) }
                    .firstOrNull()
                    ?.let { cleanServerName(it.name, it.rawUri, it.host) }
        } else null
        val failedRaw = (tunnel as? VpnViewModel.VpnState.Failed)?.msg
        return HomeUiState(
            tunnel = tunnel,
            server = server,
            autoEnabled = auto,
            fastestName = fastest?.let { cleanServerName(it.name, it.rawUri, it.host) },
            readyCount = servers.count { !it.isFakeInfo() && it.isAliveFresh() },
            filling = filling,
            fillingJoin = fillingJoin,
            switchTargetName = switchTargetName,
            failedRaw = failedRaw,
            failedFa = failedRaw?.let { faTunnelError(it) },
            otherVpn = otherVpn && !live,
            hasServers = servers.isNotEmpty(),
            quotaMax = quota.max,
            quotaRemain = (quota.max - quota.used).coerceAtLeast(0),
            quotaDays = quota.daysLeft,
            deadPrompt = deadPrompt,
            manualProbeConfirm = manualConfirm,
        )
    }

    // ── Auto toggle ──────────────────────────────────────────────

    fun setAuto(on: Boolean) {
        try { AppSettings.setAutoConnectEnabled(ctx, on) } catch (_: Exception) {}
        applyAuto(on)
        LogCollector.i("Home", "Auto-connect ${if (on) "enabled" else "disabled"}")
    }

    private fun applyAuto(on: Boolean) {
        val was = _autoEnabled.value
        _autoEnabled.value = on
        // ON->OFF mid-fill: cancel and unlock (manual probes are independent).
        if (was && !on && (profilesVm.isFilling.value ||
                    (profilesVm.probeIsAuto.value && profilesVm.probingProfileIds.value.isNotEmpty()))
        ) {
            LogCollector.i("Home", "Auto OFF mid-fill — cancelling probe")
            try { profilesVm.cancelProbe() } catch (_: Exception) {}
            profilesVm.setFilling(false)
            viewModelScope.launch { _events.emit(HomeEvent.Toast("خودکار خاموش شد — جستجو لغو شد")) }
        }
    }

    // ── Primary button ───────────────────────────────────────────

    /**
     * Decide the connect target. Returns null when the tap is fully handled
     * here (dialog shown, fill started/joined, routed away). The composable
     * runs permission checks on a non-null target, then calls [connectPending].
     */
    fun planConnect(): Server? {
        vpnVm.lastUserConnectTapMs = System.currentTimeMillis()
        when (vpnVm.state.value) {
            is VpnViewModel.VpnState.Connected,
            is VpnViewModel.VpnState.Switching,
            is VpnViewModel.VpnState.Connecting,
            is VpnViewModel.VpnState.Disconnecting -> return null
            else -> {}
        }
        val auto = _autoEnabled.value
        val servers = serversVm.servers.value
        // Tapping connect during a MANUAL probe asks first — never silent kill.
        if (profilesVm.probingProfileIds.value.isNotEmpty() && !profilesVm.probeIsAuto.value) {
            _manualConfirm.value = true
            return null
        }
        if (!auto) {
            val target = pickServer(servers, auto = false) ?: run { routeNoServer(); return null }
            // Sec A: untested (null), dead (-1) and timeout (-2) all prompt —
            // manual connects need a proven node, never a rumor.
            if ((target.latencyMs ?: 0) <= 0) {
                _deadPrompt.value = target
                return null
            }
            return target
        }
        return resolveAutoTarget(servers, skipDialogs = false)
    }

    /** Dead-dialog «سریع‌ترین سالم»: drop the prompt, return the fastest. */
    fun useFastestInstead(): Server? {
        _deadPrompt.value = null
        // A2: top-score alive-fresh (null when nothing is alive — the dialog
        // path needs the null to offer a test instead).
        return serversVm.servers.value
            .sortedByScore { serversVm.successRate(it) }
            .firstOrNull { !it.isFakeInfo() && it.isAliveFresh() }
    }

    fun clearDeadPrompt() { _deadPrompt.value = null }

    /** Manual-probe dialog «وصل شو»: the start kills the probe (OOM rule). */
    fun confirmManualConnect(): Server? {
        _manualConfirm.value = false
        return resolveAutoTarget(serversVm.servers.value, skipDialogs = true)
    }

    fun dismissManualConfirm() { _manualConfirm.value = false }

    /** Dead-dialog «تست کن»: single test, user taps connect after. */
    fun testDeadPrompt() {
        _deadPrompt.value?.let { serversVm.testSingleServer(it.id) }
        _deadPrompt.value = null
    }

    fun setPending(s: Server) { pendingServer = s }

    fun onPermissionGranted() {
        pendingServer?.let { startEngine(it) }
        pendingServer = null
    }

    fun connectPending() {
        pendingServer?.let { startEngine(it) }
        pendingServer = null
    }

    private fun pickServer(servers: List<Server>, auto: Boolean): Server? {
        // A2: the ONE pick (selected-alive-fresh ?: topScore ?: firstNonFake
        // ?: first) owns this; manual keeps the old selected-or-first rule.
        return if (auto) {
            servers.pickByScore({ serversVm.successRate(it) })
        } else {
            servers.firstOrNull { it.isSelected } ?: servers.firstOrNull()
        }
    }

    private fun resolveAutoTarget(servers: List<Server>, skipDialogs: Boolean): Server? {
        val cands = servers
            .filter { !it.isFakeInfo() }
            .sortedByScore { serversVm.successRate(it) }
            .take(4)
        if (cands.isEmpty()) {
            routeNoServer()
            return null
        }
        val nowC = System.currentTimeMillis()
        // A6: NO stale-as-fresh fallback — only alive-fresh connects
        // immediately. A stale ping is a rumor; the fill + unified winner
        // (verify/proof) decides instead of a bare latencyMs>0.
        val fresh = cands.firstOrNull { it.isAliveFresh(nowC, 60_000) }
        if (fresh != null) {
            LogCollector.i("Home", "connect: fresh ${fresh.name} — immediate")
            return fresh
        }
        // Basket empty: join a running fill or start one; the first verified
        // winner auto-starts via Navigation while the tunnel is down.
        if (profilesVm.probingProfileIds.value.isNotEmpty()) {
            if (!profilesVm.isFilling.value) profilesVm.setFilling(true)
            LogCollector.i("Home", "connect: fill already running — joining")
            viewModelScope.launch { _events.emit(HomeEvent.Toast("در حال جستجو…")) }
            return null
        }
        if (profilesVm.isFilling.value) return null
        val profiles = profilesVm.profiles.value
        val pid = profiles.firstOrNull { it.isEnabled }?.id ?: profiles.firstOrNull()?.id
        if (pid == null) {
            routeNoServer()
            return null
        }
        profilesVm.setFilling(true)
        LogCollector.i("Home", "connect: basket empty — starting fill")
        viewModelScope.launch { _events.emit(HomeEvent.Toast("سرور سالمی نیست — جستجو شروع شد…")) }
        try {
            profilesVm.probeProfileServers(pid, autoSelectFastest = true, isAuto = true)
        } catch (e: Exception) {
            profilesVm.setFilling(false)
            LogCollector.e("Home", "fill start failed: ${e.message}")
        }
        return null
    }

    private fun routeNoServer() {
        val profiles = try { profilesVm.profiles.value } catch (_: Exception) { emptyList() }
        viewModelScope.launch {
            when {
                profiles.isEmpty() -> {
                    _events.emit(HomeEvent.Toast("پروفایل اضافه کنید"))
                    _events.emit(HomeEvent.GoProfiles)
                }
                profiles.none { it.isEnabled } -> {
                    _events.emit(HomeEvent.Toast("پروفایلی فعال نیست — یکی را فعال کنید"))
                    _events.emit(HomeEvent.GoProfiles)
                }
                else -> {
                    _events.emit(HomeEvent.Toast("سرور انتخاب کنید"))
                    _events.emit(HomeEvent.GoServers)
                }
            }
        }
    }

    /** Engine start (brain gate is cancellable via [connectJob]). */
    fun startEngine(server: Server) {
        if (!vpnVm.canAct("connect")) {
            viewModelScope.launch { _events.emit(HomeEvent.Toast("لطفاً صبر کنید…")) }
            return
        }
        connectJob?.cancel()
        vpnVm.setConnecting()
        val auto = _autoEnabled.value
        connectJob = viewModelScope.launch {
            val verdict = try { com.zenmax.vpn.cloud.BrainCheck.check(ctx) }
            catch (_: Exception) { null }
            if (verdict != null) {
                try { com.zenmax.vpn.cloud.BrainCache.save(ctx, verdict) } catch (_: Exception) {}
                if (!verdict.allow) {
                    LogCollector.w("Home", "connect refused by brain: ${verdict.reason}")
                    try {
                        vpnVm.setFailed(
                            if (verdict.reason == "blocked") "⛔ دسترسی این دستگاه توسط مدیر قطع شده است"
                            else "اتصال مجاز نیست"
                        )
                    } catch (_: Exception) {}
                    _events.emit(
                        HomeEvent.Toast(
                            if (verdict.reason == "blocked") "⛔ دسترسی این دستگاه توسط مدیر قطع شده است"
                            else "اتصال مجاز نیست (${verdict.reason})"
                        )
                    )
                    return@launch
                }
            }
            doStartEngine(server, auto)
        }
    }

    private suspend fun doStartEngine(s: Server, auto: Boolean) {
        // OOM invariant + item 3: never start the engine while probe cores
        // run - JOIN the teardown (socket free) before the start intent.
        // Post-connect ensureCoverage restarts the fill if still needed.
        try { profilesVm.cancelProbeAndJoin() } catch (_: Exception) {}
        LogCollector.i("Home", "start: ${s.name} (${s.host}:${s.port}) auto=$auto")
        // Item C: launch-tier substitution. A passthrough-only launch (raw
        // hostname, nothing resolved anywhere) falls through to the next pool
        // member by rate/ping order; the urltest group still owns the final
        // pick. Manual picks never substitute (the tap sticks).
        val launch = pickLaunchByTier(s, auto)
        if (launch.id != s.id) {
            LogCollector.w("Home", "launch ${s.name} passthrough-only — substituted ${launch.name}")
        }
        // Explicit user tap: keep Auto as-is but pin the pick (A3) so auto
        // preemption for BETTER stays off for 60s — verified DEATH still
        // rescues through the watchdog.
        serversVm.selectServer(launch, isAuto = auto, isUserTap = true)
        vpnVm.setConnecting()
        val pool = if (auto) serversVm.buildPool(launch.id) else emptyList()
        val intent = ZenVpnService.connectIntent(ctx, serversVm.toVpnServer(launch), pool)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(ctx, intent)
            } else {
                ctx.startService(intent)
            }
            LogCollector.i("Home", "VPN service start requested")
        } catch (e: Exception) {
            LogCollector.e("Home", "Failed to start VPN service: ${e.message}", e)
            try { vpnVm.setFailed("خطا در شروع سرویس") } catch (_: Exception) {}
            viewModelScope.launch { _events.emit(HomeEvent.Toast("شروع نشد — جزئیات در گزارش‌ها")) }
        }
    }

    private suspend fun pickLaunchByTier(s: Server, auto: Boolean): Server {
        if (!auto) return s
        return try {
            val provs = com.zenmax.vpn.data.DnsBootstrap.dialProviders(ctx)
            val first = com.zenmax.vpn.data.DnsBootstrap.resolveHostTiered(s.host, provs, ctx)
            if (first.tier != com.zenmax.vpn.data.DnsBootstrap.DnsTier.PASSTHROUGH) return s
            val now = System.currentTimeMillis()
            val alts = serversVm.servers.value
                .filter { it.id != s.id && !it.isFakeInfo() && it.isAliveFresh(now) }
                .sortedByScore { serversVm.successRate(it) }
                .take(4)
            for (a in alts) {
                val r = com.zenmax.vpn.data.DnsBootstrap.resolveHostTiered(a.host, provs, ctx)
                if (r.tier != com.zenmax.vpn.data.DnsBootstrap.DnsTier.PASSTHROUGH) return a
            }
            s
        } catch (_: Exception) {
            s
        }
    }

    /**
     * Disconnect is never locked by probes or debounce (item 5): an offline
     * user stuck in Connecting must exit in <1s. Double taps are harmless —
     * the service ignores redundant stops.
     */
    fun disconnectFlow() {
        vpnVm.lastUserDisconnectMs = System.currentTimeMillis()
        connectJob?.cancel()
        connectJob = null
        // Cancelled before the service existed: just go idle, no intent storm.
        if (vpnVm.state.value is VpnViewModel.VpnState.Connecting) {
            try { vpnVm.setDisconnected() } catch (_: Exception) {}
        }
        LogCollector.i("Home", "Disconnecting VPN")
        vpnVm.setDisconnecting()
        val intent = ZenVpnService.disconnectIntent(ctx)
        try {
            ctx.startService(intent)
        } catch (e: Exception) {
            LogCollector.e("Home", "disconnect startService failed: ${e.message}")
            try { ctx.stopService(ZenVpnService.disconnectIntent(ctx)) } catch (_: Exception) {}
        }
    }

    /** Hero tap while Connecting = cancel the pending connect. */
    fun cancelConnect() {
        connectJob?.cancel()
        connectJob = null
        pendingServer = null
        try { vpnVm.setDisconnected() } catch (_: Exception) {}
        try { ctx.stopService(ZenVpnService.disconnectIntent(ctx)) } catch (_: Exception) {}
        LogCollector.i("Home", "Connect cancelled by user")
    }

    fun cancelFill() {
        try { profilesVm.cancelProbe() } catch (_: Exception) {}
        profilesVm.setFilling(false)
    }

    /** Secondary cheap switch: standby first, else top-score excluding current. */
    fun switchServer() {
        val cur = _uiState.value.server ?: return
        viewModelScope.launch {
            val target = try {
                serversVm.ensureStandby(cur.id)
            } catch (_: Exception) { null }
                ?: serversVm.servers.value
                    .filter { it.id != cur.id && !it.isFakeInfo() && it.isAliveFresh() }
                    .sortedByScore { serversVm.successRate(it) }
                    .firstOrNull()
            if (target == null) {
                _events.emit(HomeEvent.Toast("سرور جایگزینی نیست"))
                return@launch
            }
            LogCollector.i("Home", "switch tap -> ${target.name} (standby path, reload in place)")
            serversVm.selectServer(target, isAuto = true, isUserTap = true)
        }
    }

    fun testPing() {
        _uiState.value.server?.let { serversVm.testSingleServer(it.id) }
    }

    /** Tunnel landed: release any connect-pending fill join. */
    fun onTunnelLive() {
        if (profilesVm.isFilling.value) profilesVm.setFilling(false)
    }

    /** Fill settled with zero fresh and no tunnel: tell the user once. */
    fun onFillSettled() {
        profilesVm.setFilling(false)
        val servers = serversVm.servers.value
        if (_autoEnabled.value && servers.isNotEmpty() &&
            servers.none { !it.isFakeInfo() && it.isAliveFresh() }
        ) {
            viewModelScope.launch {
                _events.emit(HomeEvent.Toast("سرور سالمی پیدا نشد — دوباره تلاش کن یا اشتراک را بررسی کن"))
            }
        }
    }
}
