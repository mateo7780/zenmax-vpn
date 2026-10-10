package com.zenmax.vpn.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The VPN service is the authority for connection state, not a screen. */
enum class VpnConnectionPhase { DISCONNECTED, CONNECTING, CONNECTED, FAILED }

data class VpnConnectionStatus(
    val phase: VpnConnectionPhase = VpnConnectionPhase.DISCONNECTED,
    val message: String = "Disconnected",
)

object VpnConnectionState {
    private val _status = MutableStateFlow(VpnConnectionStatus())
    val status: StateFlow<VpnConnectionStatus> = _status.asStateFlow()

    fun publish(phase: VpnConnectionPhase, message: String) {
        _status.value = VpnConnectionStatus(phase, message)
    }
}
