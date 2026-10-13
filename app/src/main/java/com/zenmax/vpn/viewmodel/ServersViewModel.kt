package com.zenmax.vpn.viewmodel

import android.app.Application
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import com.zenmax.vpn.ZenMaxApplication
import com.zenmax.vpn.data.Repository
import com.zenmax.vpn.data.Server
import com.zenmax.vpn.data.isAliveFresh
import com.zenmax.vpn.data.isFakeInfo
import com.zenmax.vpn.data.latencyRank
import com.zenmax.vpn.log.LogCollector
import com.zenmax.vpn.service.SingBoxManager
import com.zenmax.vpn.service.ZenVpnService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class ServersViewModel(app: Application) : AndroidViewModel(app) {
    private val db = (app as ZenMaxApplication).database
    private val serverDao = db.serverDao()
    private val ctx = app

    /** Attached from Compose (ServersScreen) — same instance the UI observes. */
    @Volatile
    var vpnVm: VpnViewModel? = null
        private set

    /** Attached alongside [vpnVm] — probe teardown join before engine start. */
    @Volatile
    var profilesVm: ProfilesViewModel? = null
        private set

    /** Ready-verified replacement node (see StandbyManager). */
    val standby: StandbyManager by lazy { StandbyManager(ctx, this) }

    init {
        // Keep all nodes including fakes — fake selected is allowed but its Use button is disabled.
        // No auto-correction here; isolation is via pool exclusion, not DB deletion.
    }

    // فقط سرورهای پروفایل‌های فعال — غیرفعال‌ها از لیست حذف می‌شوند
    val servers: StateFlow<List<Server>> = serverDao.observeAllEnabled()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** UI feedback for the hot-swap result (Persian snackbar). */
    private val _switchMessage = MutableStateFlow<String?>(null)
    val switchMessage: StateFlow<String?> = _switchMessage
    fun clearSwitchMessage() { _switchMessage.value = null }

    fun deleteServer(server: Server) {
        viewModelScope.launch { serverDao.delete(server) }
    }

    /**
     * Select a server. When the VPN is CONNECTED this ALSO hot-swaps the live
     * tunnel to the new server without disconnecting (Karing-style) by sending
     * ACTION_SWITCH_SERVER with the surrounding pool. When disconnected, only
     * the DB selection changes (takes effect on next connect).
     *
     * @param isAuto auto's own switch — keeps Auto ON.
     * @param isUserTap explicit user tap (defaults to !isAuto). An explicit
     * tap pins the pick for 60s (A3): auto may not preempt it for BETTER
     * while pinned, but verified DEATH still rescues.
     */
    fun selectServer(server: Server, isAuto: Boolean = false, isUserTap: Boolean = !isAuto) {
        // A3: explicit user taps pin the pick (now+60s). Auto switches never
        // touch the pin. Drops/skips never arm anything.
        if (isUserTap) {
            pinnedUntil = System.currentTimeMillis() + PIN_MS
            LogCollector.i("ServersViewModel", "user tap pins pick for 60s")
        }
        val autoOffNotice: String? = if (!isAuto) {
            // Only manual taps disable Auto — auto's own switches keep Auto ON.
            // Announced (not silent): user must know why Auto went off.
            val wasAuto = try { com.zenmax.vpn.ui.AppSettings.isAutoConnectEnabled(ctx) } catch (_: Exception) { false }
            try { com.zenmax.vpn.ui.AppSettings.setAutoConnectEnabled(ctx, false) } catch (_: Exception) {}
            LogCollector.i("ServersViewModel", "Manual select -> Auto OFF")
            if (wasAuto) "اتو خاموش شد — انتخاب دستی" else null
        } else {
            LogCollector.i("ServersViewModel", "Auto select -> keep Auto ON")
            null
        }
        if (autoOffNotice != null) _switchMessage.value = autoOffNotice
        // All servers selectable including fake/info — user explicitly requested
        viewModelScope.launch {
            // Validate first: clearing before checking would drop the current
            // selection even when the requested id doesn't exist.
            val existing = try { serverDao.getById(server.id) } catch (_: Exception) { null }
            if (existing == null) {
                LogCollector.w("ServersViewModel", "select skipped — unknown id=${server.id}")
                _switchMessage.value = "سرور یافت نشد"
                return@launch
            }
            // RC-05: atomic select to prevent race between concurrent selects
            db.withTransaction {
                serverDao.clearSelection()
                serverDao.selectById(server.id)
            }
            // Clean reconnect if tunnel is live — carries the proven pool so the
            // engine reloads in place (TUN kept) instead of tearing down.
            val vm = vpnVm ?: return@launch
            if (vm.state.value !is VpnViewModel.VpnState.Connected && vm.state.value !is VpnViewModel.VpnState.Switching) return@launch
            try {
                val target = toVpnServer(server)
                val pool = buildPool(server.id)
                val intent = ZenVpnService.switchServerIntent(ctx, target, pool)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ContextCompat.startForegroundService(ctx, intent)
                } else {
                    ctx.startService(intent)
                }
                LogCollector.i("ServersViewModel", "Switch requested: ${server.name.ifEmpty { server.host }} (${server.host}:${server.port}) state=${vm.state.value::class.simpleName}")
                val switched = "Server switched: ${server.name.ifEmpty { server.host }}"
                _switchMessage.value = if (autoOffNotice != null) "$autoOffNotice — $switched" else switched
            } catch (e: Exception) {
                LogCollector.e("ServersViewModel", "Hot-swap failed: ${e.message}")
                _switchMessage.value = "Server switch failed — try again"
            }
        }
    }

    /** Called from ServersScreen LaunchedEffect to share the UI's VpnViewModel instance. */
    fun attachVpnViewModel(vm: VpnViewModel) {
        vpnVm = vm
    }

    /** Called next to [attachVpnViewModel] to share ProfilesViewModel. */
    fun attachProfilesVm(vm: ProfilesViewModel) {
        profilesVm = vm
    }

    /**
     * Start the VPN tunnel to [server] (auto-connect path — same intent/extras
     * as the Home connect button). Permission + busy-state are checked here;
     * debounce (canAct) lives with the caller.
     *
     * Brain gate: /api/brain is asked first (fail-open). Explicit deny shows
     * a Persian message and refuses; the verdict snapshot is cached for the
     * quota indicator.
     */
    /**
     * Start the VPN tunnel to [server] (auto-connect path — same intent/extras
     * as the Home connect button). Permission + busy-state are checked here;
     * debounce (canAct) lives with the caller.
     *
     * Item 2.7: suspending, returns true ONLY when the start intent was
     * actually sent — the caller consumes the auto-target after success
     * instead of before the permission/busy checks.
     *
     * Brain gate: /api/brain is asked first (fail-open). Explicit deny shows
     * a Persian message and refuses; the verdict snapshot is cached for the
     * quota indicator.
     */
    suspend fun connectToServer(server: Server): Boolean =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val vm = vpnVm ?: return@withContext false
            // NOTE: no canAct() here — the only caller (Navigation auto-start)
            // already consumed the debounce slot; a second consuming check would
            // always see a fresh slot and deadlock auto-connect. isBusy is a
            // non-consuming peek: double-tap during Connecting is still blocked.
            if (vm.isBusy) {
                LogCollector.w("ServersViewModel", "connect refused — busy")
                return@withContext false
            }
            // Permission is checked HERE (not by callers): every present and
            // future start path is covered, never silently skipped.
            if (android.net.VpnService.prepare(ctx) != null) {
                LogCollector.i("ServersViewModel", "connect refused — no VPN permission yet")
                _switchMessage.value = "برای اتصال، مجوز VPN را تأیید کنید"
                return@withContext false
            }
            val verdict = try { com.zenmax.vpn.cloud.BrainCheck.check(ctx) }
            catch (_: Exception) { null }
            if (verdict != null) {
                try { com.zenmax.vpn.cloud.BrainCache.save(ctx, verdict) } catch (_: Exception) {}
                if (!verdict.allow) {
                    LogCollector.w("ServersViewModel", "connect refused by brain: ${verdict.reason}")
                    _switchMessage.value = if (verdict.reason == "blocked")
                        "⛔ دسترسی این دستگاه توسط مدیر قطع شده است"
                    else "اتصال مجاز نیست (${verdict.reason})"
                    return@withContext false
                }
            }
            vm.setConnecting()
            try {
                // Item 3: join the probe teardown before the start intent —
                // a lingering probe core holds the CommandServer socket.
                try { profilesVm?.cancelProbeAndJoin() } catch (_: Exception) {}
                // Auto path carries the same proven pool as the Home button:
                // live config gets a urltest group -> core-side hot select.
                val auto = com.zenmax.vpn.ui.AppSettings.isAutoConnectEnabled(ctx)
                val pool = if (auto) buildPool(server.id) else emptyList()
                val intent = ZenVpnService.connectIntent(ctx, toVpnServer(server), pool)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ContextCompat.startForegroundService(ctx, intent)
                } else {
                    ctx.startService(intent)
                }
                LogCollector.i("ServersViewModel", "Auto-connect requested: ${server.name.ifEmpty { server.host }} (${server.host}:${server.port}) pool=${pool.size}")
                true
            } catch (e: Exception) {
                LogCollector.e("ServersViewModel", "Auto-connect failed: ${e.message}")
                vm.setFailed(e.message ?: "connect failed")
                false
            }
        }

    /** Quick verify for the connect ladder (~2s, 1 sample). Never throws. */
    suspend fun quickVerify(serverId: Long): Boolean {
        return try {
            Repository(db, ctx).verifyServerQuick(serverId)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Confirm-dead check (watchdog): full verify+proof that HONESTLY marks
     * the card — clean fail sets latency 0, success refreshes the stamp,
     * timeout touches nothing. Caller re-reads the card to tell dead from
     * ambiguous. Never throws.
     */
    suspend fun verifyAndScore(serverId: Long): Boolean = try {
        Repository(db, ctx).verifyAndProof(serverId).first
    } catch (_: Exception) {
        false
    }

    /** Persistent success rate for pool ranking (0.5 neutral for untested). Never throws. */
    fun successRate(s: Server): Double = try {
        Repository(db, ctx).successRate(s)
    } catch (_: Exception) {
        0.5
    }

    /**
     * Proven pool for the live config (core-side urltest group): Top servers
     * by persistent rate, alive-FRESH only (a 2-hour-old ping is a rumor).
     * Shared by connect + switch so both paths carry the same pool.
     */
    fun buildPool(excludeId: Long, cap: Int = POOL_CAP): List<SingBoxManager.VpnServer> = try {
        val now = System.currentTimeMillis()
        servers.value.asSequence()
            .filter { it.id != excludeId && !it.isFakeInfo() && it.isAliveFresh(now) }
            .sortedWith(compareByDescending<Server> { successRate(it) }.thenBy { latencyRank(it) })
            .take((cap - 1).coerceAtLeast(0))
            .map { toVpnServer(it) }
            .toList()
    } catch (_: Exception) {
        emptyList()
    }

    /**
     * Single manual test (one button): verify + 32KB proof on one core
     * (~2-4s). Result shows inline on the row (latency/failed via DB flow);
     * the score feeds the success rate, so manual tests help auto too.
     * No dialog, no deep run. A2: the DB isTesting flag is the SOLE
     * spinning source — no in-memory mirror.
     */
    fun testSingleServer(serverId: Long) {
        if (com.zenmax.vpn.viewmodel.ProbeScope.groupProbing) {
            _switchMessage.value = "تست گروهی در حال اجراست — چند لحظه بعد تست تکی بگیر"
            return
        }
        viewModelScope.launch {
            try { serverDao.setTesting(listOf(serverId)) } catch (_: Exception) {}
            try {
                val (ok, bytes) = Repository(db, ctx).verifyAndProof(serverId)
                if (!ok) {
                    // Card tells dead from unknown: 0 = clean fail (dead),
                    // -2 = timeout (unknown), -1/kept ping = ambiguous.
                    // Only a clean fail is ever called "failed".
                    val card = try { servers.value.firstOrNull { it.id == serverId } } catch (_: Exception) { null }
                    _switchMessage.value = if (card != null && card.latencyMs == -1) {
                        "سرور جواب نداد — failed"
                    } else {
                        "timeout شد — معلوم نیست، دوباره تست بگیر"
                    }
                } else if (bytes <= 0) {
                    _switchMessage.value = "وصل شد ولی ترافیک رد نشد"
                }
            } catch (e: Exception) {
                LogCollector.e("ServersViewModel", "single test failed: ${e.message}")
                _switchMessage.value = "تست ناموفق بود"
            } finally {
                try { serverDao.clearTesting(listOf(serverId)) } catch (_: Exception) {}
            }
        }
    }

    /** Server -> engine descriptor (shared with Home connect path). */
    fun toVpnServer(s: Server): SingBoxManager.VpnServer {
        val proto = when (s.normalizedProtocol.lowercase()) {
            "vless" -> SingBoxManager.Protocol.VLESS
            "vmess" -> SingBoxManager.Protocol.VMESS
            "trojan" -> SingBoxManager.Protocol.TROJAN
            "ss", "shadowsocks" -> SingBoxManager.Protocol.SHADOWSOCKS
            "hysteria2" -> SingBoxManager.Protocol.HYSTERIA2
            "tuic" -> SingBoxManager.Protocol.TUIC
            "wireguard", "wg" -> SingBoxManager.Protocol.WIREGUARD
            else -> SingBoxManager.Protocol.VMESS
        }
        val security = s.security?.lowercase().orEmpty()
        val isTls = security == "tls" || security == "reality" ||
            s.publicKey?.isNotEmpty() == true ||
            proto == SingBoxManager.Protocol.TROJAN ||
            proto == SingBoxManager.Protocol.HYSTERIA2 ||
            proto == SingBoxManager.Protocol.TUIC
        return SingBoxManager.VpnServer(
            name = s.name,
            address = s.host,
            port = s.port,
            protocol = proto,
            uuid = s.uuid ?: "",
            password = s.password ?: "",
            method = s.method ?: "",
            network = s.network ?: "tcp",
            headerType = s.headerType ?: "",
            hostHeader = s.hostHeader ?: "",
            path = s.path ?: "",
            tls = isTls,
            sni = s.sni ?: s.hostHeader ?: "",
            insecure = s.insecure || s.allowInsecure,
            alpn = s.alpnOverride ?: s.alpn ?: "",
            fingerprint = s.fingerprint ?: "",
            publicKey = s.publicKey ?: "",
            shortId = s.shortId ?: "",
            flow = s.flow ?: "",
            alterId = s.alterId,
            security = s.method?.takeIf { proto == SingBoxManager.Protocol.VMESS && it.isNotEmpty() } ?: "auto",
            obfs = s.obfs ?: "",
            obfsPassword = s.obfsPassword ?: "",
            congestionControl = s.congestionControl ?: "",
            udpRelayMode = s.udpRelayMode ?: "",
            rawUri = s.rawUri,
            displayName = com.zenmax.vpn.data.cleanServerName(s.name, s.rawUri, s.host)
        )
    }

    /** A3: user-tap pin deadline (now+60s). While now < pinnedUntil
     * auto may NOT preempt for BETTER, but verified DEATH bypasses it.
     * Stamped only on explicit user taps; auto switches never touch it. */
    @Volatile var pinnedUntil: Long = 0L
        private set
    /** A3: 30s RESCUE cooldown, armed ONLY by a fired rescue action
     * (suspect->switch/probe). Drops/skips never arm it. Owned here so it
     * survives rotation; checked/armed by Navigation's watchdog. */
    @Volatile var lastRescueMs: Long = 0L

    /** Core-side pool tag of [s] — for matching the core's live pick. */
    fun stableTagOf(s: Server): String = try {
        SingBoxManager.stableTag(toVpnServer(s))
    } catch (_: Exception) {
        ""
    }

    /**
     * The core hot-switched inside the pool by itself (urltest re-pick).
     * Sync the DB selection SILENTLY: no intent, no reload, no Auto change —
     * the app must never re-switch what the core already switched.
     */
    fun noteCorePick(server: Server) {
        viewModelScope.launch {
            try {
                db.withTransaction {
                    serverDao.clearSelection()
                    serverDao.selectById(server.id)
                }
                standby.invalidate()
                _switchMessage.value = "سوئیچ خودکار هسته: ${server.name.ifEmpty { server.host }}"
                LogCollector.i("ServersViewModel", "noteCorePick: DB synced to core pick ${server.name}")
            } catch (e: Exception) {
                LogCollector.w("ServersViewModel", "noteCorePick failed: ${e.message}")
            }
        }
    }

    /** Verified standby for [activeId] (see StandbyManager). Never throws. */
    suspend fun ensureStandby(activeId: Long): Server? = try {
        standby.ensureStandby(activeId, servers.value)
    } catch (_: Exception) {
        null
    }

    companion object {
        /** Must match HomeScreen.POOL_CAP — same config-size guard. */
        private const val POOL_CAP = 50
        /** A3: user-tap pin length — auto may not preempt for BETTER while pinned. */
        const val PIN_MS = 60_000L
        /** A3: rescue rate-limit — at most one fired rescue action per window. */
        const val RESCUE_COOLDOWN_MS = 30_000L
    }
}
