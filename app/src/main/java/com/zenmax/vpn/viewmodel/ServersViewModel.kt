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
     * (single-outbound reload in place, TUN kept — no pool, so the core
     * never switches by itself). When disconnected, only the DB selection
     * changes (next connect uses it). No settings, no cooldowns, no probes.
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
     * Manual-only mode: the app NEVER hands the core a pool to auto-switch
     * through. This stays as the single connect/switch call site but is
     * always empty, so the generated config carries exactly ONE outbound
     * (the user's pick) and the core has nowhere to switch by itself.
     */
    @Suppress("UNUSED_PARAMETER")
    suspend fun buildPool(excludeId: Long, cap: Int = POOL_CAP): List<SingBoxManager.VpnServer> = emptyList()

    /** F: net-aware rate for one row (per-net when qualified, else global). */
    suspend fun netRate(s: Server): Double = try {
        Repository(db, ctx).rateFor(s)
    } catch (_: Exception) {
        successRate(s)
    }

    // ── row taps: pure selection (no probe, no auto-connect) ───

    /**
     * Row tap = SELECT the row, nothing else. There is no automatic
     * selection process anywhere in the app and no ping on tap/connect:
     *  - tunnel live  → [selectServer] switches it in place to this row;
     *  - tunnel down  → only the DB selection changes; the user starts the
     *    tunnel from Home (the primary button honours this selection).
     * Broken / dead / untested rows are all selectable — the user decides,
     * the app never tests behind their back.
     */
    fun tapServer(s: Server) {
        viewModelScope.launch(Dispatchers.IO) {
            val row = try { serverDao.getById(s.id) } catch (_: Exception) { null }
            if (row == null) {
                LogCollector.w("ServersViewModel", "tap skipped — unknown id=${s.id}")
                _switchMessage.value = "سرور یافت نشد"
                return@launch
            }
            LogCollector.i("ServersViewModel", "tap ${row.name} — select only (no probe, no auto-connect)")
            selectServer(row)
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

    /** Core-side pool tag of [s] — for matching the core's live pick. */
    fun stableTagOf(s: Server): String = try {
        SingBoxManager.stableTag(toVpnServer(s))
    } catch (_: Exception) {
        ""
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
