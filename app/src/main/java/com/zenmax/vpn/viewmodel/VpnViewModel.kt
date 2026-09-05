package com.zenmax.vpn.viewmodel

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import com.zenmax.vpn.log.LogCollector
import com.zenmax.vpn.service.ZenVpnService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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

    val isConnected: Boolean get() = _state.value is VpnState.Connected
    val isBusy: Boolean get() = _state.value is VpnState.Connecting || _state.value is VpnState.Disconnecting || _state.value is VpnState.Switching

    @Volatile private var lastActionMs = 0L
    private val debounceMs = 900L
    // Connect ladder: immediate reconnects (<30s) skip verify-first.
    @Volatile private var lastDisconnectMs = 0L
    fun recentlyDisconnected(): Boolean =
        System.currentTimeMillis() - lastDisconnectMs < 30_000

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val status = intent.getStringExtra(ZenVpnService.EXTRA_STATUS) ?: return
            val msg = intent.getStringExtra(ZenVpnService.EXTRA_MESSAGE) ?: ""
            val prev = _state.value
            _state.value = when (status) {
                "connected" -> VpnState.Connected
                "connecting" -> VpnState.Connecting
                "disconnected" -> VpnState.Disconnected
                "switching" -> VpnState.Switching
                "failed" -> VpnState.Failed(msg)
                else -> return
            }
            if (_state.value is VpnState.Disconnected) lastDisconnectMs = System.currentTimeMillis()
            LogCollector.i("VpnViewModel", "broadcast $status ($msg) $prev -> ${_state.value}")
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
    }

    /** Returns true if action was allowed, false if debounced/busy */
    fun canAct(): Boolean {
        if (isBusy) {
            LogCollector.w("VpnViewModel", "blocked: busy $_state")
            return false
        }
        val now = System.currentTimeMillis()
        if (now - lastActionMs < debounceMs) {
            LogCollector.w("VpnViewModel", "blocked: debounce ${now - lastActionMs}ms")
            return false
        }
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

    override fun onCleared() {
        try { getApplication<Application>().unregisterReceiver(receiver) } catch (_: Exception) {}
        super.onCleared()
    }
}
