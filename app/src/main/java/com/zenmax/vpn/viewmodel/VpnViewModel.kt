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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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
 *  - stuck Connecting/Switching/Disconnecting (watchdog -> terminal state,
 *    so the button can never hang forever and cancel always works)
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

    // Watchdog: a transient state that never settles is a hang. Force a
    // terminal state so the button re-enables and the user can retry/cancel.
    private var watchdogJob: Job? = null
    private val connectingTimeoutMs = 25_000L
    private val switchingTimeoutMs = 25_000L
    private val disconnectingTimeoutMs = 15_000L

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val status = intent.getStringExtra(ZenVpnService.EXTRA_STATUS) ?: return
            val msg = intent.getStringExtra(ZenVpnService.EXTRA_MESSAGE) ?: ""
            val prev = _state.value
            val next = when (status) {
                "connected" -> VpnState.Connected
                "connecting" -> VpnState.Connecting
                "disconnected" -> VpnState.Disconnected
                "switching" -> VpnState.Switching
                "failed" -> VpnState.Failed(msg)
                else -> return
            }
            setState(next)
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
            LogCollector.w("VpnViewModel", "blocked: busy ${_state.value}")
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
        setState(VpnState.Connecting)
    }

    fun setFailed(msg: String) {
        setState(VpnState.Failed(msg))
    }

    fun setDisconnecting() {
        setState(VpnState.Disconnecting)
    }

    /**
     * Cancel path: always allowed (never debounced, never busy-blocked).
     * Forces Disconnected locally so the button frees immediately; the
     * caller must also send the disconnect intent so the service converges
     * to the same truth (its "disconnected" broadcast is then a no-op).
     */
    fun resetToDisconnected() {
        lastActionMs = System.currentTimeMillis()
        setState(VpnState.Disconnected)
    }

    private fun setState(next: VpnState) {
        _state.value = next
        watchdogJob?.cancel()
        watchdogJob = null
        val timeout = when (next) {
            is VpnState.Connecting -> connectingTimeoutMs
            is VpnState.Switching -> switchingTimeoutMs
            is VpnState.Disconnecting -> disconnectingTimeoutMs
            else -> return
        }
        val guarded = next
        watchdogJob = viewModelScope.launch {
            delay(timeout)
            // Still stuck in the same transient state — force a terminal one.
            if (_state.value::class == guarded::class) {
                LogCollector.w("VpnViewModel", "watchdog: stuck in $guarded for ${timeout}ms — forcing terminal state")
                if (guarded is VpnState.Disconnecting) {
                    _state.value = VpnState.Disconnected
                } else {
                    _state.value = VpnState.Failed("Timeout — try again")
                }
            }
        }
    }

    override fun onCleared() {
        try { getApplication<Application>().unregisterReceiver(receiver) } catch (_: Exception) {}
        super.onCleared()
    }
}
