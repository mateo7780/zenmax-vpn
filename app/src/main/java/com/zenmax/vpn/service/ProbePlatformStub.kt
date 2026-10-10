package com.zenmax.vpn.service

import android.content.Context
import com.zenmax.vpn.log.LogCollector
import io.nekohasekai.libbox.BridgeOptions
import io.nekohasekai.libbox.BridgeSession
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NeighborUpdateListener
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.PlatformUser
import io.nekohasekai.libbox.ShellSession
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState

/**
 * Minimal PlatformInterface + CommandServerHandler for the probe core.
 *
 * The probe config has NO tun inbound, so openTun() is never called.
 * All interface monitoring / TUN / notification callbacks are stubs —
 * the core only needs them when a TUN service is actually running.
 * findConnectionOwner returns userId=-1 (never null — Go derefs unconditionally).
 */
class ProbePlatformStub(private val context: Context) : PlatformInterface, io.nekohasekai.libbox.CommandServerHandler {

    private val connectivityManager by lazy {
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
    }

    init {
        // A probe can be the first libbox user in the process, before the VPN
        // runner has installed its network callback. Give local DNS a real
        // underlying network up front instead of failing every lookup.
        ZenLocalResolver.defaultNetwork = connectivityManager.allNetworks.firstOrNull { network ->
            val capabilities = connectivityManager.getNetworkCapabilities(network)
            capabilities?.let {
                it.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    it.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            } == true
        } ?: connectivityManager.activeNetwork
    }

    // ── PlatformInterface ────────────────────────────────────────────

    override fun autoDetectInterfaceControl(fd: Int) {
        // No VpnService in probe mode — plain sockets use the default network.
    }

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = false

    override fun openTun(options: TunOptions): Int {
        // Never called — probe config has no tun inbound.
        throw UnsupportedOperationException("probe core cannot open TUN")
    }

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int
    ): ConnectionOwner {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) {
            return ConnectionOwner().apply { userId = -1 }
        }
        return try {
            val uid = connectivityManager.getConnectionOwnerUid(
                ipProtocol,
                java.net.InetSocketAddress(sourceAddress, sourcePort),
                java.net.InetSocketAddress(destinationAddress, destinationPort)
            )
            val owner = ConnectionOwner()
            owner.userId = if (uid == android.os.Process.INVALID_UID) -1 else uid
            owner
        } catch (e: Exception) {
            ConnectionOwner().apply { userId = -1 }
        }
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        // Return empty iterator — the probe core doesn't do interface-based routing.
        return object : NetworkInterfaceIterator {
            override fun hasNext(): Boolean = false
            override fun next(): io.nekohasekai.libbox.NetworkInterface =
                throw java.util.NoSuchElementException()
        }
    }

    override fun useProcFS(): Boolean = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q
    override fun underNetworkExtension(): Boolean = false
    override fun includeAllNetworks(): Boolean = false
    override fun readWIFIState(): WIFIState? = null
    override fun clearDNSCache() {}

    override fun localDNSTransport(): LocalDNSTransport {
        // The probe config has no `dns` block — never called in practice.
        return ZenLocalResolver
    }

    override fun sendNotification(notification: Notification?) {}
    override fun cancelNotification(identifier: String?, typeID: Int) {}
    override fun checkPlatformShell() {}
    override fun closeNeighborMonitor(listener: NeighborUpdateListener?) {}
    override fun startNeighborMonitor(listener: NeighborUpdateListener?) {}
    override fun createBridge(options: BridgeOptions?): BridgeSession? = null
    override fun lookupSFTPServer(): String = ""
    override fun lookupUser(username: String?): PlatformUser? = null
    override fun openShellSession(user: PlatformUser?, sessionType: String?, command: StringIterator?, term: String?, height: Int, width: Int): ShellSession? = null
    override fun readSystemSSHHostKey(): String = ""
    override fun registerMyInterface(interfaceName: String?) {}
    override fun tailscaleHostname(): String = ""
    override fun usePlatformBridge(): Boolean = false
    override fun usePlatformShell(): Boolean = false
    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener?) {}
    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener?) {}

    // ── CommandServerHandler ────────────────────────────────────────

    override fun connectSSHAgent(): Int = -1
    override fun getSystemProxyStatus(): SystemProxyStatus = SystemProxyStatus()
    override fun serviceReload() {}
    override fun serviceStop() {
        LogCollector.i("ProbePlatformStub", "serviceStop() called by probe core")
    }
    override fun setSystemProxyEnabled(enabled: Boolean) {}
    override fun triggerNativeCrash() {}
    override fun writeDebugMessage(message: String) {
        LogCollector.d("ProbePlatformStub", "debug: $message")
    }
}
