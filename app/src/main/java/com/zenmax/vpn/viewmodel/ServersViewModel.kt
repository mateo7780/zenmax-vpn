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
import com.zenmax.vpn.data.isFakeInfo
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
     */
    fun selectServer(server: Server, isAuto: Boolean = false) {
        lastManualSelectMs = System.currentTimeMillis()
        if (!isAuto) {
            // Only manual taps disable Auto — auto's own switches keep Auto ON
            try { com.zenmax.vpn.ui.AppSettings.setAutoConnectEnabled(ctx, false) } catch (_: Exception) {}
            LogCollector.i("ServersViewModel", "Manual select -> Auto OFF")
        } else {
            LogCollector.i("ServersViewModel", "Auto select -> keep Auto ON")
        }
        // All servers selectable including fake/info — user explicitly requested
        viewModelScope.launch {
            // RC-05: atomic select to prevent race between concurrent selects
            db.withTransaction {
                serverDao.clearSelection()
                serverDao.selectById(server.id)
            }
            // Clean reconnect if tunnel is live — single outbound, no pool
            val vm = vpnVm ?: return@launch
            if (vm.state.value !is VpnViewModel.VpnState.Connected && vm.state.value !is VpnViewModel.VpnState.Switching) return@launch
            lastSwitchMs = System.currentTimeMillis()
            try {
                val target = toVpnServer(server)
                val intent = ZenVpnService.switchServerIntent(ctx, target, emptyList())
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

    /** Called from ServersScreen LaunchedEffect to share the UI's VpnViewModel instance. */
    fun attachVpnViewModel(vm: VpnViewModel) {
        vpnVm = vm
    }

    /**
     * Start the VPN tunnel to [server] (auto-connect path — same intent/extras
     * as the Home connect button). Caller must check permission + canAct().
     */
    fun connectToServer(server: Server) {
        val vm = vpnVm ?: return
        vm.setConnecting()
        try {
            val intent = ZenVpnService.connectIntent(ctx, toVpnServer(server), emptyList())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(ctx, intent)
            } else {
                ctx.startService(intent)
            }
            LogCollector.i("ServersViewModel", "Auto-connect requested: ${server.name.ifEmpty { server.host }} (${server.host}:${server.port})")
        } catch (e: Exception) {
            LogCollector.e("ServersViewModel", "Auto-connect failed: ${e.message}")
            vm.setFailed(e.message ?: "connect failed")
        }
    }

    /** Single-server UI testing set (spinner on that card). */
    private val _singleTestingIds = MutableStateFlow<Set<Long>>(emptySet())
    val singleTestingIds: StateFlow<Set<Long>> = _singleTestingIds

    /** Packet inspector result — 🔍 per-server deep trace. */
    private val _inspection = MutableStateFlow<com.zenmax.vpn.service.ProbeCoreRunner.PacketInspection?>(null)
    val inspection: StateFlow<com.zenmax.vpn.service.ProbeCoreRunner.PacketInspection?> = _inspection
    private val _inspectingIds = MutableStateFlow<Set<Long>>(emptySet())
    val inspectingIds: StateFlow<Set<Long>> = _inspectingIds
    fun clearInspection() { _inspection.value = null }

    fun inspectPacket(serverId: Long) {
        if (_inspectingIds.value.contains(serverId)) return
        viewModelScope.launch {
            _inspectingIds.value = _inspectingIds.value + serverId
            try {
                val s = serverDao.getById(serverId) ?: return@launch
                val target = com.zenmax.vpn.service.ProbeCoreRunner.ProbeTarget(
                    serverId = s.id, name = s.name, host = s.host, port = s.port,
                    protocol = s.normalizedProtocol, uuid = s.uuid ?: "", password = s.password ?: "",
                    method = s.method ?: "", network = s.network ?: "tcp", headerType = s.headerType ?: "",
                    hostHeader = s.hostHeader ?: "", path = s.path ?: "", tls = (s.security == "tls" || s.security == "reality" || s.sni?.isNotEmpty() == true),
                    sni = s.sni ?: "", insecure = s.insecure, alpn = s.alpn ?: "", fingerprint = s.fingerprint ?: "",
                    publicKey = s.publicKey ?: "", shortId = s.shortId ?: "", flow = s.flow ?: "", alterId = s.alterId,
                )
                val res = com.zenmax.vpn.service.ProbeCoreRunner(ctx).inspectPacket(target)
                _inspection.value = res
            } catch (e: Exception) {
                LogCollector.e("ServersViewModel", "inspect failed: ${e.message}")
            } finally {
                _inspectingIds.value = _inspectingIds.value - serverId
            }
        }
    }

    /** Deep inspector — 🧪 real SOCKS fetch, 3 URLs rotating (gstatic+example+cloudflare). */
    private val _deepInspection = MutableStateFlow<com.zenmax.vpn.service.ProbeCoreRunner.DeepInspection?>(null)
    val deepInspection: StateFlow<com.zenmax.vpn.service.ProbeCoreRunner.DeepInspection?> = _deepInspection
    private val _deepInspectingIds = MutableStateFlow<Set<Long>>(emptySet())
    val deepInspectingIds: StateFlow<Set<Long>> = _deepInspectingIds
    fun clearDeepInspection() { _deepInspection.value = null }
    fun deepInspectPacket(serverId: Long) {
        if (_deepInspectingIds.value.contains(serverId)) return
        viewModelScope.launch {
            _deepInspectingIds.value = _deepInspectingIds.value + serverId
            try {
                val s = serverDao.getById(serverId) ?: return@launch
                val target = com.zenmax.vpn.service.ProbeCoreRunner.ProbeTarget(
                    serverId = s.id, name = s.name, host = s.host, port = s.port,
                    protocol = s.normalizedProtocol, uuid = s.uuid ?: "", password = s.password ?: "",
                    method = s.method ?: "", network = s.network ?: "tcp", headerType = s.headerType ?: "",
                    hostHeader = s.hostHeader ?: "", path = s.path ?: "", tls = (s.security == "tls" || s.security == "reality" || s.sni?.isNotEmpty() == true),
                    sni = s.sni ?: "", insecure = s.insecure, alpn = s.alpn ?: "", fingerprint = s.fingerprint ?: "",
                    publicKey = s.publicKey ?: "", shortId = s.shortId ?: "", flow = s.flow ?: "", alterId = s.alterId,
                )
                val res = com.zenmax.vpn.service.ProbeCoreRunner(ctx).deepInspect(target, durationSec = 10)
                _deepInspection.value = res
            } catch (e: Exception) {
                LogCollector.e("ServersViewModel", "deepInspect failed: ${e.message}")
            } finally {
                _deepInspectingIds.value = _deepInspectingIds.value - serverId
            }
        }
    }

    /**
     * Single manual test (one button): fast single handshake first; if alive,
     * auto-continues with a quick 3-sample SOCKS check and opens the verdict
     * dialog. Dead servers finish after step 1 (~2s), alive take ~6s total.
     */
    fun testSingleServer(serverId: Long) {
        if (_singleTestingIds.value.contains(serverId)) return
        if (com.zenmax.vpn.viewmodel.ProbeScope.groupProbing) {
            _switchMessage.value = "تست گروهی در حال اجراست — چند لحظه بعد تست تکی بگیر"
            return
        }
        viewModelScope.launch {
            _singleTestingIds.value = _singleTestingIds.value + serverId
            try {
                val delayMs = Repository(db, ctx).testSingleServerReal(serverId)
                if (delayMs > 0) {
                    try {
                        val dao = db.serverDao()
                        val s = dao.getById(serverId) ?: return@launch
                        val target = com.zenmax.vpn.service.ProbeCoreRunner.ProbeTarget(
                            serverId = s.id, name = s.name, host = s.host, port = s.port,
                            protocol = s.normalizedProtocol, uuid = s.uuid ?: "", password = s.password ?: "",
                            method = s.method ?: "", network = s.network ?: "tcp", headerType = s.headerType ?: "",
                            hostHeader = s.hostHeader ?: "", path = s.path ?: "", tls = (s.security == "tls" || s.security == "reality" || s.sni?.isNotEmpty() == true),
                            sni = s.sni ?: "", insecure = s.insecure, alpn = s.alpn ?: "", fingerprint = s.fingerprint ?: "",
                            publicKey = s.publicKey ?: "", shortId = s.shortId ?: "", flow = s.flow ?: "", alterId = s.alterId,
                        )
                        val res = com.zenmax.vpn.service.ProbeCoreRunner(ctx).deepInspect(target, durationSec = 3)
                        _deepInspection.value = res
                    } catch (e: Exception) {
                        LogCollector.e("ServersViewModel", "single quick deep failed: ${e.message}")
                    }
                }
            } finally {
                _singleTestingIds.value = _singleTestingIds.value - serverId
            }
        }
    }

    private fun toVpnServer(s: Server): SingBoxManager.VpnServer {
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
            rawUri = s.rawUri
        )
    }

    @Volatile var lastManualSelectMs: Long = 0L
        private set
    @Volatile var lastSwitchMs: Long = 0L
        private set

    companion object {
        /** Must match HomeScreen.POOL_CAP — same config-size guard. */
        private const val POOL_CAP = 300
        /** After a manual tap, Auto must not override for this long. */
        const val MANUAL_COOLDOWN_MS = 15_000L
    }
}
