package com.zenmax.vpn.viewmodel

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.zenmax.vpn.log.LogCollector
import com.zenmax.vpn.service.ZenVpnService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Single source of truth for VPN connection state.
 * Survives HomeScreen recompositions and bottom-nav navigation.
 * Fixes:
 *  - rapid click race (debounce + isBusy guard)
 *  - tab navigation losing state (remember -> ViewModel survives)
 *  - system VPN key toggle drift (broadcast listener at app scope)
 */
class VpnViewModel(app: Application) : AndroidViewModel(app) {

    sealed class VpnState {
        data object Disconnected : VpnState()
        data object Connecting : VpnState()
        data object Connected : VpnState()
        data object Disconnecting : VpnState()
        data object Switching : VpnState()
        data class Failed(val msg: String) : VpnState()
    }

    private val _state = MutableStateFlow<VpnState>(VpnState.Disconnected)
    val state: StateFlow<VpnState> = _state.asStateFlow()

    // Another app's VPN is up (ours isn't) — Home shows a hint.
    private val _otherVpnActive = MutableStateFlow(false)
    val otherVpnActive: StateFlow<Boolean> = _otherVpnActive.asStateFlow()

    /** Set when the service watchdog suspects a dead tunnel (frozen totals).
     * Consumed by Navigation (confirm via quickVerify, then chain). Timestamp. */
    private val _watchdogSuspect = MutableStateFlow<Long?>(null)
    val watchdogSuspect: StateFlow<Long?> = _watchdogSuspect.asStateFlow()
    fun clearWatchdogSuspect() { _watchdogSuspect.value = null }

    val isConnected: Boolean get() = _state.value is VpnState.Connected
    // Switching is NOT busy for the user: the tunnel is live and Disconnect
    // must stay tappable (single isBusy def shared with all screens).
    val isBusy: Boolean get() = _state.value is VpnState.Connecting || _state.value is VpnState.Disconnecting

    @Volatile private var lastActionMs = 0L
    @Volatile private var lastActionDir = ""
    /** A3: same-direction anti-double-tap window. Disconnect + connect-cancel
     * are ALWAYS exempt (they never call canAct — the service ignores
     * redundant stops, so double taps are harm-free). */
    private const val SAME_DIR_DEBOUNCE_MS = 300L
    /** User taps disconnect here — auto-start stays quiet shortly after. */
    @Volatile var lastUserDisconnectMs = 0L
    /** User taps connect here — an explicit tap overrides the post-disconnect
     * quiet window (the tap is newer than the disconnect, so it is a fresh
     * request, not a resurrection). */
    @Volatile var lastUserConnectTapMs = 0L

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val status = intent.getStringExtra(ZenVpnService.EXTRA_STATUS) ?: return
            val msg = intent.getStringExtra(ZenVpnService.EXTRA_MESSAGE) ?: ""
            val prev = _state.value
            // Watchdog signal — not a state, just a suspect flag for Navigation.
            if (status == "watchdog_suspect") {
                _watchdogSuspect.value = System.currentTimeMillis()
                LogCollector.w("VpnViewModel", "watchdog suspects dead tunnel")
                return
            }
            // Brain mid-tunnel deny — service already stopped itself; surface
            // the Persian reason as a Failed state so Home shows it.
            if (status == "brain_blocked") {
                val reason = if (msg == "blocked") "⛔ دسترسی این دستگاه توسط مدیر قطع شده است"
                else "اتصال توسط مدیر متوقف شد ($msg)"
                _state.value = VpnState.Failed(reason)
                LogCollector.w("VpnViewModel", "brain blocked mid-tunnel: $msg")
                return
            }
            _state.value = when (status) {
                "connected" -> VpnState.Connected
                "connecting" -> VpnState.Connecting
                "disconnected" -> VpnState.Disconnected
                "disconnecting" -> VpnState.Disconnecting
                "switching" -> VpnState.Switching
                "failed" -> VpnState.Failed(msg)
                else -> return
            }
            LogCollector.i("VpnViewModel", "broadcast $status ($msg) $prev -> ${_state.value}")
            if (_state.value is VpnState.Connected) _otherVpnActive.value = false
        }
    }

    init {
        val filter = IntentFilter(ZenVpnService.BROADCAST_STATUS)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                app.registerReceiver(receiver, filter)
            }
            LogCollector.i("VpnViewModel", "registered for ${ZenVpnService.BROADCAST_STATUS}")
        } catch (e: Exception) {
            LogCollector.e("VpnViewModel", "registerReceiver failed: ${e.message}")
        }
        // Launch reconciliation: our state is in-memory and dies with the
        // activity — but the tunnel service may have outlived it. Adopt the
        // system truth instead of lying Disconnected while traffic flows.
        viewModelScope.launch {
            try {
                val appCtx = getApplication<Application>()
                val svcRunning = ZenVpnService.isRunning(appCtx)
                val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
                // allNetworks, not activeNetwork: the default route isn't
                // always the VPN network, so activeNetwork alone misses it.
                val vpnUp = try {
                    cm.allNetworks.any { n ->
                        cm.getNetworkCapabilities(n)
                            ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true
                    }
                } catch (_: Exception) {
                    cm.getNetworkCapabilities(cm.activeNetwork)
                        ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true
                }
                LogCollector.i("VpnViewModel", "reconcile: svcRunning=$svcRunning vpnUp=$vpnUp")
                when {
                    svcRunning && vpnUp -> {
                        _state.value = VpnState.Connected
                        _otherVpnActive.value = false
                        LogCollector.i("VpnViewModel", "reconcile: our tunnel alive — adopting Connected")
                    }
                    !svcRunning && vpnUp -> {
                        _otherVpnActive.value = true
                        LogCollector.i("VpnViewModel", "reconcile: foreign VPN active — hinting")
                    }
                    else -> _otherVpnActive.value = false
                }
            } catch (e: Exception) {
                LogCollector.w("VpnViewModel", "reconcile failed: ${e.message}")
            }
        }
    }

    /**
     * A3: 300ms same-direction anti-double-tap. Opposite directions (connect
     * vs disconnect intent paths) never block each other; disconnect and
     * connect-cancel never call here at all (always exempt). Busy
     * (Connecting/Disconnecting) still blocks connects — that is engine
     * state, not a cooldown.
     */
    fun canAct(dir: String = "connect"): Boolean {
        if (isBusy) {
            LogCollector.w("VpnViewModel", "blocked: busy $_state")
            return false
        }
        val now = System.currentTimeMillis()
        if (dir == lastActionDir && now - lastActionMs < SAME_DIR_DEBOUNCE_MS) {
            LogCollector.w("VpnViewModel", "blocked: same-direction double-tap ${now - lastActionMs}ms")
            return false
        }
        lastActionDir = dir
        lastActionMs = now
        return true
    }

    fun setConnecting() {
        _state.value = VpnState.Connecting
    }

    fun setFailed(msg: String) {
        _state.value = VpnState.Failed(msg)
    }

    fun setDisconnecting() {
        _state.value = VpnState.Disconnecting
    }

    /** Back to idle (connect cancelled before the service ever started). */
    fun setDisconnected() {
        _state.value = VpnState.Disconnected
    }

    override fun onCleared() {
        try { getApplication<Application>().unregisterReceiver(receiver) } catch (_: Exception) {}
        super.onCleared()
    }
}
