package com.zenmax.vpn.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.util.Log
import com.zenmax.vpn.BuildConfig
import com.zenmax.vpn.log.LogCollector
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.NetworkInterface as LibboxNetworkInterface
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.RoutePrefixIterator
import io.nekohasekai.libbox.StringBox
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import java.net.NetworkInterface as JavaNetworkInterface
import java.util.concurrent.atomic.AtomicBoolean

/**
 * LibboxRunner — wraps the sing-box libbox (gomobile) API.
 *
 * Replaces subprocess execution with in-process libbox integration.
 * Implements [PlatformInterface] so libbox creates the TUN interface via
 * Android VpnService.Builder.establish() and protects outbound sockets.
 *
 * Reference: SagerNet/sing-box-for-android PlatformInterfaceWrapper.kt
 */
class LibboxRunner(
    private val context: Context,
    private val vpnService: VpnService
) : PlatformInterface, CommandServerHandler {

    companion object {
        private const val TAG = "LibboxRunner"
        private const val CONFIG_FILE = "sing-box-config.json"
    }

    private var commandServer: CommandServer? = null
    private val running = AtomicBoolean(false)
    private var libboxInitialized = false

    private val interfaceListeners = mutableSetOf<InterfaceUpdateListener>()
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val connectivityManager by lazy {
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }

    // ---------------------------------------------------------------
    // Public API
    // ---------------------------------------------------------------

    fun start(configJson: String) {
        if (running.get()) {
            LogCollector.w(TAG, "Already running")
            return
        }

        val configFile = java.io.File(context.filesDir, CONFIG_FILE)
        configFile.writeText(configJson)
        LogCollector.i(TAG, "Config written: ${configFile.absolutePath} (${configJson.length} bytes)")

        try {
            ensureInitialized()

            if (commandServer == null) {
                commandServer = CommandServer(this, this)
                commandServer!!.start()
                LogCollector.i(TAG, "CommandServer started")
            }

            commandServer!!.startOrReloadService(configJson, null)
            running.set(true)
            LogCollector.i(TAG, "libbox sing-box STARTED ✓")
        } catch (e: Exception) {
            running.set(false)
            cleanup()
            LogCollector.e(TAG, "START FAILED: ${e.message}", e)
            throw e
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        LogCollector.i(TAG, "Stopping...")
        try {
            commandServer?.closeService()
        } catch (e: Exception) {
            LogCollector.e(TAG, "Error closing service: ${e.message}")
        }
        cleanup()
        LogCollector.i(TAG, "libbox sing-box STOPPED ✓")
    }

    fun isRunning(): Boolean = running.get()

    // ---------------------------------------------------------------
    // Libbox initialization
    // ---------------------------------------------------------------

    private fun ensureInitialized() {
        if (libboxInitialized) return
        val basePath = context.filesDir.absolutePath
        val tempPath = context.cacheDir.absolutePath
        try {
            val options = Libbox.SetupOptions().apply {
                setBasePath(basePath)
                setWorkingPath(basePath)
                setTempPath(tempPath)
                setFixAndroidStack(true)
            }
            Libbox.setup(options)
            libboxInitialized = true
            LogCollector.i(TAG, "libbox initialized: basePath=$basePath version=${Libbox.version()}")
        } catch (e: Exception) {
            LogCollector.e(TAG, "libbox setup FAILED: ${e.message}", e)
            throw e
        }
    }

    private fun cleanup() {
        try { commandServer?.close() } catch (_: Exception) {}
        commandServer = null
        unregisterNetworkMonitor()
        LogCollector.i(TAG, "Cleanup complete")
    }

    // ---------------------------------------------------------------
    // PlatformInterface
    // ---------------------------------------------------------------

    override fun openTun(options: TunOptions): Int {
        LogCollector.i(TAG, "openTun() — creating VPN TUN interface")

        val builder = vpnService.Builder()
            .setSession("ZenMax VPN")
            .setMtu(if (options.mTU > 0) options.mTU else 9000)

        // Addresses
        prefixIter(options.inet4Address).forEach { prefix ->
            builder.addAddress(prefix.address(), prefix.prefix())
            LogCollector.d(TAG, "  addAddress v4: ${prefix.address()}/${prefix.prefix()}")
        }
        prefixIter(options.inet6Address).forEach { prefix ->
            builder.addAddress(prefix.address(), prefix.prefix())
        }

        if (options.autoRoute) {
            var hasDefaultV4 = false
            var hasDefaultV6 = false
            prefixIter(options.inet4RouteAddress).forEach { prefix ->
                if (prefix.prefix() == 0) hasDefaultV4 = true
                builder.addRoute(prefix.address(), prefix.prefix())
            }
            prefixIter(options.inet6RouteAddress).forEach { prefix ->
                if (prefix.prefix() == 0) hasDefaultV6 = true
                builder.addRoute(prefix.address(), prefix.prefix())
            }
            if (!hasDefaultV4) builder.addRoute("0.0.0.0", 0)
            if (!hasDefaultV6) builder.addRoute("::", 0)

            // DNS
            try {
                val dns = options.dNSServerAddress
                builder.addDnsServer(dns.value)
            } catch (e: Exception) {
                LogCollector.w(TAG, "Failed to add DNS: ${e.message}")
            }

            // Exclude routes
            prefixIter(options.inet4RouteExcludeAddress).forEach { prefix ->
                builder.excludeRoute(prefix.address(), prefix.prefix())
            }
            prefixIter(options.inet6RouteExcludeAddress).forEach { prefix ->
                builder.excludeRoute(prefix.address(), prefix.prefix())
            }
        }

        // Per-app include
        stringIter(options.includePackage).forEach { pkg ->
            try { builder.addAllowedApplication(pkg) } catch (e: Exception) {
                LogCollector.w(TAG, "include pkg failed: $pkg")
            }
        }
        // Per-app exclude
        stringIter(options.excludePackage).forEach { pkg ->
            try { builder.addDisallowedApplication(pkg) } catch (e: Exception) {
                LogCollector.w(TAG, "exclude pkg failed: $pkg")
            }
        }
        // Always exclude self to avoid routing loop
        try { builder.addDisallowedApplication(context.packageName) } catch (_: Exception) {}

        val pfd = builder.establish() ?: error("VPN permission not granted or TUN setup failed")
        LogCollector.i(TAG, "TUN established: fd=${pfd.fd}")
        return pfd.fd
    }

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    override fun autoDetectInterfaceControl(fd: Int) {
        try {
            vpnService.protect(fd)
            LogCollector.d(TAG, "protected socket fd=$fd")
        } catch (e: Exception) {
            LogCollector.e(TAG, "protect() failed for fd=$fd: ${e.message}")
        }
    }

    override fun useProcFS(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int
    ): io.nekohasekai.libbox.ConnectionOwner? = null

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener?) {
        listener ?: return
        interfaceListeners.add(listener)
        registerNetworkMonitor()
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener?) {
        listener ?: return
        interfaceListeners.remove(listener)
        if (interfaceListeners.isEmpty()) unregisterNetworkMonitor()
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        val interfaces = mutableListOf<LibboxNetworkInterface>()
        try {
            val allNetworks = connectivityManager.allNetworks
            val systemInterfaces = JavaNetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()
            for (network in allNetworks) {
                val linkProps = connectivityManager.getLinkProperties(network) ?: continue
                val netCaps = connectivityManager.getNetworkCapabilities(network) ?: continue
                val ifName = linkProps.interfaceName ?: continue
                if (ifName.startsWith("tun")) continue
                val ni = systemInterfaces.find { it.name == ifName } ?: continue

                val boxIf = LibboxNetworkInterface()
                boxIf.name = ifName
                boxIf.index = ni.index
                try { boxIf.mTU = ni.mtu } catch (_: Exception) {}
                boxIf.type = when {
                    netCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                    netCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                    netCaps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                    else -> Libbox.InterfaceTypeOther
                }
                boxIf.addresses = StringArrayIterator(
                    ni.interfaceAddresses.mapNotNull { ia ->
                        ia.address?.hostAddress?.let { "${it}/${ia.networkPrefixLength}" }
                    }.iterator()
                )
                boxIf.dNSServer = StringArrayIterator(
                    linkProps.dnsServers.mapNotNull { it.hostAddress }.iterator()
                )
                boxIf.gateway = StringArrayIterator(
                    linkProps.routes.filter { it.destination.prefixLength == 0 }
                        .mapNotNull { it.gateway?.hostAddress }.iterator()
                )
                boxIf.metered = !netCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                interfaces.add(boxIf)
            }
        } catch (e: Exception) {
            LogCollector.e(TAG, "getInterfaces() failed: ${e.message}")
        }
        return object : NetworkInterfaceIterator {
            val it = interfaces.iterator()
            override fun hasNext(): Boolean = it.hasNext()
            override fun next(): LibboxNetworkInterface = it.next()
        }
    }

    override fun underNetworkExtension(): Boolean = false
    override fun includeAllNetworks(): Boolean = false
    override fun readWIFIState(): WIFIState? = null
    override fun systemCertificates(): StringIterator? = null
    override fun clearDNSCache() {}
    override fun localDNSTransport(): io.nekohasekai.libbox.LocalDNSTransport? = null
    override fun sendNotification(notification: io.nekohasekai.libbox.Notification?) {
        LogCollector.d(TAG, "sendNotification: ${notification?.title ?: "null"}")
    }

    override fun startNeighborMonitor(listener: io.nekohasekai.libbox.NeighborUpdateListener?) {}
    override fun closeNeighborMonitor(listener: io.nekohasekai.libbox.NeighborUpdateListener?) {}
    override fun registerMyInterface(name: String?) {}

    // ---------------------------------------------------------------
    // CommandServerHandler
    // ---------------------------------------------------------------

    override fun serviceStop() {
        LogCollector.i(TAG, "serviceStop() called by libbox")
        vpnService.stopSelf()
    }

    override fun serviceReload() {
        LogCollector.i(TAG, "serviceReload() called by libbox")
    }

    override fun getSystemProxyStatus(): SystemProxyStatus? = null
    override fun setSystemProxyEnabled(enabled: Boolean) {}
    override fun writeDebugMessage(message: String) {
        LogCollector.d(TAG, "[libbox] $message")
    }

    // ---------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------

    private fun prefixIter(i: RoutePrefixIterator?): Iterator<io.nekohasekai.libbox.RoutePrefix> =
        i ?: emptyList<io.nekohasekai.libbox.RoutePrefix>().iterator()

    private fun stringIter(i: StringIterator?): Iterator<String> =
        i ?: emptyList<String>().iterator()

    private fun registerNetworkMonitor() {
        if (networkCallback != null) return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val name = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                    else -> "other"
                }
                interfaceListeners.forEach { l ->
                    try { l.updateDefaultInterface(name, 0, caps.isNotMetered, false) } catch (e: Exception) {}
                }
            }
        }
        networkCallback = callback
        try {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            connectivityManager.registerNetworkCallback(request, callback)
        } catch (e: Exception) {
            LogCollector.e(TAG, "registerNetworkCallback failed: ${e.message}")
        }
    }

    private fun unregisterNetworkMonitor() {
        networkCallback?.let { cb ->
            try { connectivityManager.unregisterNetworkCallback(cb) } catch (_: Exception) {}
        }
        networkCallback = null
    }

    private class StringArrayIterator(private val delegate: Iterator<String>) : StringIterator {
        override fun len(): Int = 0
        override fun hasNext(): Boolean = delegate.hasNext()
        override fun next(): String = delegate.next()
    }
}
