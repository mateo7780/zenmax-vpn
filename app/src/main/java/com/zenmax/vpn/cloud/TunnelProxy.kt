package com.zenmax.vpn.cloud

import com.zenmax.vpn.log.LogCollector

/**
 * Hidden delivery — a SOCKS listener on OUR OWN sing-box core that the app's
 * own HTTP calls can use.
 *
 * Why it exists (live-observed, Irancell hotspot 2026-10-16): the operator
 * resets TLS handshakes whose SNI is a hostname it has block-listed, so the
 * worker (server lists, operators, reports) is unreachable DIRECTLY — while
 * the tunnel itself carries traffic fine. Payload encryption cannot help
 * here: HTTPS already hides the body; the operator only ever sees the
 * destination IP and the SNI. The fix is to not expose them at all — the
 * app's fetch goes into our tunnel, and the operator sees ONE encrypted
 * stream to our server. The list "arrives secretly" because it never
 * touches their filter in the clear.
 *
 * Safety rule that must not be broken: the operator HINT (IP→ASN echo) is
 * measured DIRECT-only — through the tunnel it would report our exit
 * server's carrier. See ConfigCloud.fetchOperatorHint.
 *
 * In-memory only, by design: a port that is not currently listening must
 * never look usable. The service calls setUp() only after the core reports
 * connected, and setDown() on every stop path (disconnect, restart, failed
 * start, hot-swap).
 */
object TunnelProxy {
    private const val TAG = "TunnelProxy"

    @Volatile private var port: Int = 0
    @Volatile private var up: Boolean = false

    /** True when a fresh SOCKS listener of our core is known to be live. */
    val isUp: Boolean get() = up && port > 0

    /**
     * Proxy for OkHttp, or null when hidden delivery is unavailable.
     * OkHttp hands the TARGET HOSTNAME (not a resolved IP) to a SOCKS proxy
     * (RouteSelector: `InetSocketAddress.createUnresolved`), and sing-box
     * passes destination domains straight to the proxy outbound — so the
     * lookup happens abroad, never on the poisoned local resolver.
     */
    fun proxy(): java.net.Proxy? =
        if (isUp) java.net.Proxy(java.net.Proxy.Type.SOCKS, java.net.InetSocketAddress("127.0.0.1", port))
        else null

    /** Called by the service AFTER the core is up. */
    fun setUp(p: Int) {
        port = p
        up = p > 0
        if (up) LogCollector.i(TAG, "hidden delivery READY — app fetches may use 127.0.0.1:$p")
        else LogCollector.w(TAG, "hidden delivery UNAVAILABLE (no listener)")
    }

    /** Called on every stop/restart path. */
    fun setDown() {
        if (up) LogCollector.i(TAG, "hidden delivery OFF (tunnel down)")
        up = false
    }

    /** Free loopback port for the core's mixed inbound (bind probe + release). */
    fun allocatePort(): Int = try {
        java.net.ServerSocket(0).use { it.localPort }
    } catch (_: Exception) { 0 }
}
