package com.zenmax.vpn.viewmodel

import android.app.Application
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import com.zenmax.vpn.ZenMaxApplication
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
        // Fix DB mismatch: if a fake/info node was previously marked selected, clear it.
        // Otherwise UI shows fake as 'active' while tunnel is on a different real server.
        viewModelScope.launch {
            try {
                val all = serverDao.getAll()
                val fakes = all.filter { it.isFakeInfo() }
                if (fakes.any { it.isSelected }) {
                    // Unselect fakes; select first real if exists
                    fakes.filter { it.isSelected }.forEach { serverDao.clearSelection() }
                    val firstReal = all.firstOrNull { !it.isFakeInfo() }
                    if (firstReal != null) serverDao.selectById(firstReal.id)
                    LogCollector.i("ServersViewModel", "Fixed ${fakes.count { it.isSelected }} fake selected mismatch")
                }
            } catch (_: Exception) {}
        }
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
    fun selectServer(server: Server) {
        lastManualSelectMs = System.currentTimeMillis()
        if (server.isFakeInfo()) {
            _switchMessage.value = "سرور اطلاعاتی قابل اتصال نیست"
            return
        }
        viewModelScope.launch {
            // RC-05: atomic select to prevent race between concurrent selects
            db.withTransaction {
                serverDao.clearSelection()
                serverDao.selectById(server.id)
            }
            // Hot-swap if tunnel is live (requires Compose-attached VpnViewModel)
            val vm = vpnVm ?: return@launch
            if (vm.state.value !is VpnViewModel.VpnState.Connected) return@launch
            try {
                val poolServers = servers.value.filterNot { it.isFakeInfo() }
                    .sortedWith(
                        compareBy(
                            { if (it.latencyMs <= 0) 1 else 0 },
                            { if (it.latencyMs <= 0) Int.MAX_VALUE else it.latencyMs }
                        )
                    )
                    .take(POOL_CAP)
                    .map { toVpnServer(it) }
                val target = toVpnServer(server)
                val targetInPool = poolServers.any {
                    it.address == target.address && it.port == target.port && it.protocol == target.protocol
                }
                val pool = if (targetInPool) poolServers
                else (listOf(target) + poolServers).take(POOL_CAP + 1)
                val intent = ZenVpnService.switchServerIntent(ctx, target, pool)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ContextCompat.startForegroundService(ctx, intent)
                } else {
                    ctx.startService(intent)
                }
                LogCollector.i("ServersViewModel", "Hot-swap requested: ${server.name}")
                _switchMessage.value = "سرور عوض شد: ${server.name}"
            } catch (e: Exception) {
                LogCollector.e("ServersViewModel", "Hot-swap failed: ${e.message}")
                _switchMessage.value = "تغییر سرور ناموفق بود — دوباره تلاش کنید"
            }
        }
    }

    /** Called from ServersScreen LaunchedEffect to share the UI's VpnViewModel instance. */
    fun attachVpnViewModel(vm: VpnViewModel) {
        vpnVm = vm
    }

    fun testLatency(server: Server) {
        viewModelScope.launch {
            val fake = (50..600).random()
            serverDao.updateLatency(server.id, fake, System.currentTimeMillis())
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

    companion object {
        /** Must match HomeScreen.POOL_CAP — same config-size guard. */
        private const val POOL_CAP = 300
        /** After a manual tap, Auto must not override for this long. */
        const val MANUAL_COOLDOWN_MS = 15_000L
    }
}
