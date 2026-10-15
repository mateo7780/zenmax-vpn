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
import com.zenmax.vpn.data.dedupeKey
import com.zenmax.vpn.data.latencyRank
import com.zenmax.vpn.log.LogCollector
import com.zenmax.vpn.service.SingBoxManager
import com.zenmax.vpn.service.ZenVpnService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

class ServersViewModel(app: Application) : AndroidViewModel(app) {
    private val db = (app as ZenMaxApplication).database
    private val serverDao = db.serverDao()
    private val ctx = app

    /** Attached from Compose (ServersScreen) — same instance the UI observes. */
    @Volatile
    var vpnVm: VpnViewModel? = null
        private set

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
     * Select a server (explicit tap only — sheets, manager rows, F3 tap).
     * When the VPN is CONNECTED this ALSO switches the live tunnel to the
     * new server without disconnecting, by sending ACTION_SWITCH_SERVER
     * with the surrounding pool (engine reloads in place, TUN kept).
     * When disconnected, only the DB selection changes (next connect uses
     * it). No settings touched, no cooldowns, no silent behavior.
     */
    fun selectServer(server: Server) {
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
                _switchMessage.value = "Server switched: ${server.name.ifEmpty { server.host }}"
            } catch (e: Exception) {
                LogCollector.e("ServersViewModel", "Hot-swap failed: ${e.message}")
                _switchMessage.value = "Server switch failed — try again"
            }
        }
    }

    /** Called from screens' LaunchedEffect to share the UI's VpnViewModel instance. */
    fun attachVpnViewModel(vm: VpnViewModel) {
        vpnVm = vm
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
     * by net-aware rate (F), alive-FRESH only (a 2-hour-old ping is a rumor).
     * Shared by connect + switch so both paths carry the same pool.
     */
    suspend fun buildPool(excludeId: Long, cap: Int = POOL_CAP): List<SingBoxManager.VpnServer> = try {
        val now = System.currentTimeMillis()
        val repo = Repository(db, ctx)
        val cands = servers.value
            .filter { it.id != excludeId && !it.isFakeInfo() && it.isAliveFresh(now) }
        val rates = cands.associateWith { repo.rateFor(it) }
        cands
            .sortedWith(compareByDescending<Server> { rates[it] ?: 0.0 }.thenBy { latencyRank(it) })
            .take((cap - 1).coerceAtLeast(0))
            .map { toVpnServer(it) }
    } catch (_: Exception) {
        emptyList()
    }

    /** F: net-aware rate for one row (per-net when qualified, else global). */
    suspend fun netRate(s: Server): Double = try {
        Repository(db, ctx).rateFor(s)
    } catch (_: Exception) {
        successRate(s)
    }

    /**
     * Shared single-verify core (1A): verify + 32KB proof on one core
     * (~2-4s), DB isTesting spinner (sole source), scores kept, verdict
     * reported to the crowd loop. Returns (ok, bytes). Never throws.
     */
    private suspend fun runSingleVerify(serverId: Long): Pair<Boolean, Long> {
        try { serverDao.setTesting(listOf(serverId)) } catch (_: Exception) {}
        try {
            val (ok, bytes) = Repository(db, ctx).verifyAndProof(serverId)
            // F0 loop-closed: every verdict flows to the crowd reporter
            // (existing ReportSync — no new reporting code).
            try {
                val card = try { serverDao.getById(serverId) } catch (_: Exception) { null }
                if (card != null && !card.isFakeInfo() && card.rawUri.isNotBlank()) {
                    com.zenmax.vpn.cloud.ReportSync.pushLive(ctx, card.profileId, serverId, card.latencyMs ?: 0)
                    com.zenmax.vpn.cloud.ReportSync.flushLive(ctx)
                }
            } catch (_: Exception) {}
            return ok to bytes
        } catch (_: Exception) {
            return false to 0L
        } finally {
            try { serverDao.clearTesting(listOf(serverId)) } catch (_: Exception) {}
        }
    }

    // ── 1A row taps (zero dialogs) ─────────────────────────────

    /**
     * Row-tap outcome. Connect asks the composing screen to start the
     * engine (it owns the VPN-permission flow); SuggestNext offers a
     * one-tap switch to the next-best alive node (null = none known).
     */
    sealed interface TapOutcome {
        data class Connect(val server: Server, val atMs: Long) : TapOutcome
        data class SuggestNext(val why: String, val next: Server?, val atMs: Long) : TapOutcome
    }

    private val _tapOutcome = MutableStateFlow<TapOutcome?>(null)
    val tapOutcome: StateFlow<TapOutcome?> = _tapOutcome
    fun clearTapOutcome() { _tapOutcome.value = null }

    /**
     * 1A row tap (zero dialogs, single owner for all rows):
     * - alive-fresh: select (+switch if live); Connect ask when down.
     * - untested (null) / timeout (-2): inline single-test on the row
     *   (DB spinner), Connect on pass, SuggestNext on fail.
     * - known-dead (-1): SuggestNext directly, never retests.
     */
    fun tapServer(s: Server) {
        viewModelScope.launch(Dispatchers.IO) {
            val row = try { serverDao.getById(s.id) } catch (_: Exception) { null }
            if (row == null) {
                LogCollector.w("ServersViewModel", "tap skipped — unknown id=${s.id}")
                _switchMessage.value = "سرور یافت نشد"
                return@launch
            }
            if (row.isFakeInfo()) {
                LogCollector.i("ServersViewModel", "tap on info node ${row.name} — select only")
                selectServer(row)
                return@launch
            }
            val now = System.currentTimeMillis()
            if (row.isAliveFresh(now)) {
                selectServer(row)
                val st = try { vpnVm?.state?.value } catch (_: Exception) { null }
                if (st !is VpnViewModel.VpnState.Connected && st !is VpnViewModel.VpnState.Switching) {
                    _tapOutcome.value = TapOutcome.Connect(row, now)
                }
                return@launch
            }
            if (row.latencyMs == -1) {
                // Known-dead: suggest-next directly, never retest the corpse.
                LogCollector.i("ServersViewModel", "tap on dead ${row.name} — suggesting next, no retest")
                suggestNext(row, "این سرور جواب نمی‌دهد.")
                return@launch
            }
            // Untested / timeout: inline single test, spinner on the row.
            val (ok, bytes) = runSingleVerify(row.id)
            val after = try { serverDao.getById(row.id) } catch (_: Exception) { null } ?: row
            if (ok && bytes > 0) {
                selectServer(after)
                _tapOutcome.value = TapOutcome.Connect(after, System.currentTimeMillis())
            } else {
                suggestNext(after, if (!ok) "سرور جواب نداد." else "وصل شد ولی ترافیک رد نشد.")
            }
        }
    }

    /** Best alive-fresh node excluding [failed], offered as one-tap next. */
    private suspend fun suggestNext(failed: Server, why: String) {
        val now = System.currentTimeMillis()
        val next = try {
            servers.value.filter { it.id != failed.id && !it.isFakeInfo() && it.isAliveFresh(now) }
                .sortedWith(compareByDescending<Server> { successRate(it) }.thenBy { latencyRank(it) })
                .firstOrNull()
        } catch (_: Exception) { null }
        LogCollector.i("ServersViewModel", "tap suggest: ${failed.name} ($why) -> ${next?.name ?: "none"}")
        _tapOutcome.value = TapOutcome.SuggestNext(why, next, now)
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

    /** Core-side pool tag of [s] — for matching the core's live pick. */
    fun stableTagOf(s: Server): String = try {
        SingBoxManager.stableTag(toVpnServer(s))
    } catch (_: Exception) {
        ""
    }

    /**
     * The core re-picked inside the pool by itself (urltest re-pick).
     * Sync the DB selection SILENTLY: no intent, no reload — the app must
     * never re-switch what the core already switched.
     */
    fun noteCorePick(server: Server) {
        viewModelScope.launch {
            try {
                db.withTransaction {
                    serverDao.clearSelection()
                    serverDao.selectById(server.id)
                }
                _switchMessage.value = "سوئیچ خودکار هسته: ${server.name.ifEmpty { server.host }}"
                LogCollector.i("ServersViewModel", "noteCorePick: DB synced to core pick ${server.name}")
            } catch (e: Exception) {
                LogCollector.w("ServersViewModel", "noteCorePick failed: ${e.message}")
            }
        }
    }

    // ── F3 DEATH suggestion (passive observation → explicit tap) ────

    /** F3 suggestion: dead tunnel + best-by-score replacement candidate. */
    data class DeathSuggest(val deadId: Long, val deadName: String, val bestId: Long, val bestName: String)

    private val _deathSuggest = MutableStateFlow<DeathSuggest?>(null)
    val deathSuggest: StateFlow<DeathSuggest?> = _deathSuggest
    fun clearDeathSuggest() { _deathSuggest.value = null }

    /** Publish an F3 suggestion (Navigation watchdog owns the verdict). */
    fun suggestDeathSwitch(deadId: Long, deadName: String, best: Server) {
        _deathSuggest.value = DeathSuggest(deadId, deadName, best.id, best.name.ifEmpty { best.host })
        LogCollector.w("ServersViewModel", "suggest: $deadName dead — switch to ${best.name}? (tap to verify+reload)")
    }

    /**
     * F3 tap `[تعویض]`: verify the candidate ON DEMAND on the isolated
     * lane (~3s); pass → reload-in-place via the connected switch path;
     * fail → honest message, tunnel untouched.
     */
    fun confirmDeathSwitch() {
        val sug = _deathSuggest.value ?: return
        _deathSuggest.value = null
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val ok = try { verifyAndScore(sug.bestId) } catch (_: Exception) { false }
                if (!ok) {
                    _switchMessage.value = "تست ناموفق بود — تعویض نشد"
                    LogCollector.w("ServersViewModel", "suggest tap: ${sug.bestName} failed on-demand verify — staying")
                    return@launch
                }
                val row = try { serverDao.getById(sug.bestId) } catch (_: Exception) { null }
                if (row == null) {
                    _switchMessage.value = "سرور یافت نشد"
                    return@launch
                }
                LogCollector.w("ServersViewModel", "suggest tap: verified ${row.name} — reloading in place")
                selectServer(row)
            } catch (e: Exception) {
                LogCollector.e("ServersViewModel", "suggest tap failed: ${e.message}")
                _switchMessage.value = "تعویض ناموفق بود"
            }
        }
    }

    companion object {
        /** Must match HomeScreen.POOL_CAP — same config-size guard. */
        private const val POOL_CAP = 50
    }
}
