package com.zenmax.vpn.engine

/**
 * ProbeResult — result of a real protocol-level probe (ProbeCoreRunner urlTest).
 *
 * Historical note: this used to be a full tunnel-probing service (cold TCP +
 * tunnel urlTest paths). Both were removed:
 *   - cold TCP: false positives (ping OK but connect fails) — removed v1.0.40
 *   - tunnel urlTest (probeAll/CoreAccess): dead after the VPN-vs-probe guard
 *     was lifted in v1.0.45 — probe core now works cleanly alongside the VPN
 *     (app traffic is excluded from TUN, probe cache is isolated).
 * Only the shared ProbeResult data class remains.
 */
data class ProbeResult(
    val serverId: Long,
    val latencyMs: Int,
    val isCoreTest: Boolean,
    val error: String? = null,
)
