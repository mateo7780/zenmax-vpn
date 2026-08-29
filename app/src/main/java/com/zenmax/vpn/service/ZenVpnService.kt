package com.zenmax.vpn.service
import com.zenmax.vpn.BuildConfig

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.content.ContextCompat
import com.zenmax.vpn.log.LogCollector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * ZenVpnService — foreground VpnService that owns the TUN interface.
 *
 * Flow:
 *  1. UI calls [startVpn] via Intent action [ACTION_CONNECT]
 *  2. Service establishes TUN via [VpnService.Builder]
 *  3. Delegates packet forwarding to [SingBoxManager] (libbox stub)
 *  4. Teardown on [ACTION_DISCONNECT] or [onRevoke]
 */
class ZenVpnService : VpnService() {

    companion object {
        private const val TAG = "ZenVpnService"

        const val ACTION_CONNECT = "com.zenmax.vpn.CONNECT"
        const val ACTION_DISCONNECT = "com.zenmax.vpn.DISCONNECT"

        const val EXTRA_SERVER_NAME = "extra_server_name"
        const val EXTRA_SERVER_ADDRESS = "extra_server_address"
        const val EXTRA_SERVER_PORT = "extra_server_port"
        const val EXTRA_SERVER_PROTOCOL = "extra_server_protocol"
        const val EXTRA_SERVER_UUID = "extra_server_uuid"

        const val BROADCAST_STATUS = "com.zenmax.vpn.STATUS"
        const val EXTRA_STATUS = "extra_status"
        const val EXTRA_MESSAGE = "extra_message"

        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "zen_vpn_channel"

        /** Safe wrapper — returns Intent to launch if permission needed, null if already granted */
        fun prepareVpn(context: android.content.Context): Intent? = try {
            VpnService.prepare(context)
        } catch (e: Exception) {
            Log.e(TAG, "VpnService.prepare failed", e)
            LogCollector.e(TAG, "VpnService.prepare failed: ${e.message}")
            null
        }

        fun connectIntent(
            context: android.content.Context,
            server: SingBoxManager.VpnServer
        ): Intent = Intent(context, ZenVpnService::class.java).apply {
            action = ACTION_CONNECT
            putExtra(EXTRA_SERVER_NAME, server.name)
            putExtra(EXTRA_SERVER_ADDRESS, server.address)
            putExtra(EXTRA_SERVER_PORT, server.port)
            putExtra(EXTRA_SERVER_PROTOCOL, server.protocol.name)
            putExtra(EXTRA_SERVER_UUID, server.uuid)
        }

        fun disconnectIntent(context: android.content.Context): Intent =
            Intent(context, ZenVpnService::class.java).apply { action = ACTION_DISCONNECT }
    }

    private var tunFd: ParcelFileDescriptor? = null
    private var singBoxManager: SingBoxManager? = null
    private var vpnJob: Job? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "onCreate")
        LogCollector.i(TAG, "Service created — Build: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        singBoxManager = SingBoxManager(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        Log.i(TAG, "onStartCommand action=$action")
        LogCollector.i(TAG, "onStartCommand action=$action")
        when (action) {
            ACTION_CONNECT -> {
                val server = intentToServer(intent)
                LogCollector.i(TAG, "CONNECT: server=${server?.name ?: "null"} address=${server?.address ?: "null"}")
                startVpn(server)
            }
            ACTION_DISCONNECT -> {
                LogCollector.i(TAG, "DISCONNECT requested")
                stopVpn()
            }
            else -> {
                LogCollector.w(TAG, "Unknown action=$action — stopping service")
                if (tunFd == null) stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        Log.i(TAG, "onRevoke — VPN permission revoked")
        LogCollector.w(TAG, "VPN permission REVOKED by system")
        stopVpn()
        super.onRevoke()
    }

    override fun onDestroy() {
        Log.i(TAG, "onDestroy")
        LogCollector.i(TAG, "Service destroyed")
        stopVpn()
        serviceScope.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // TUN + sing-box
    // ------------------------------------------------------------------

    private fun startVpn(server: SingBoxManager.VpnServer?) {
        if (vpnJob?.isActive == true) {
            LogCollector.w(TAG, "VPN already running — ignoring")
            return
        }

        LogCollector.i(TAG, "Starting VPN for ${server?.name ?: "unknown"}...")
        startForegroundWithNotification("Connecting to ${server?.name ?: "server"}...")
        broadcastStatus("connecting", server?.name ?: "Connecting")

        vpnJob = serviceScope.launch(Dispatchers.IO) {
            try {
                // 1. Establish TUN
                LogCollector.i(TAG, "Establishing TUN interface...")
                val fd = establishTun()
                if (fd == null) {
                    LogCollector.e(TAG, "TUN establishment FAILED — VPN permission may be denied")
                    broadcastStatus("failed", "VPN permission denied or TUN setup failed")
                    stopForegroundCompat()
                    return@launch
                }
                tunFd = fd
                LogCollector.i(TAG, "TUN established: fd=${fd.fd}")

                // 2. Build config and start sing-box
                val targetServer = server ?: SingBoxManager.VpnServer(
                    name = "Demo",
                    address = "127.0.0.1",
                    port = 1080,
                    protocol = SingBoxManager.Protocol.VMESS
                )

                val fdInt = fd.fd
                LogCollector.i(TAG, "Generating sing-box config for ${targetServer.name}...")
                val config = singBoxManager!!.generateConfig(targetServer, tunFd = fdInt)

                LogCollector.i(TAG, "Starting sing-box (stub)...")
                singBoxManager!!.start(config)

                launch(Dispatchers.Main) {
                    updateNotification("Connected — ${targetServer.name}")
                }
                broadcastStatus("connected", targetServer.name)
                LogCollector.i(TAG, "VPN CONNECTED: ${targetServer.name}")
            } catch (e: Exception) {
                Log.e(TAG, "VPN start failed", e)
                LogCollector.e(TAG, "VPN start FAILED: ${e.message}", e)
                broadcastStatus("failed", e.message ?: "Unknown error")
                stopVpn()
            }
        }
    }

    private fun stopVpn() {
        Log.i(TAG, "stopVpn")
        LogCollector.i(TAG, "Stopping VPN...")
        vpnJob?.cancel()
        vpnJob = null

        serviceScope.launch(Dispatchers.IO) {
            try { singBoxManager?.stop(); LogCollector.i(TAG, "sing-box stopped") } catch (e: Exception) { Log.e(TAG, "stop sing-box", e) }
            try { tunFd?.close(); LogCollector.i(TAG, "TUN fd closed") } catch (e: Exception) { Log.e(TAG, "close TUN", e) }
            tunFd = null
            broadcastStatus("disconnected", "Disconnected")
            stopForegroundCompat()
            stopSelf()
            LogCollector.i(TAG, "VPN fully stopped")
        }
    }

    private fun establishTun(): ParcelFileDescriptor? {
        return try {
            Builder()
                .setSession("ZenMax VPN")
                .setMtu(9000)
                .addAddress("172.19.0.1", 30)
                .addAddress("fd00::1", 126)
                .addRoute("0.0.0.0", 0)
                .addRoute("::", 0)
                .addDnsServer("8.8.8.8")
                .addDnsServer("1.1.1.1")
                .setBlocking(false)
                .establish()
                ?.also { Log.i(TAG, "TUN established fd=${it.fd}") }
        } catch (e: Exception) {
            Log.e(TAG, "Builder.establish() failed", e)
            LogCollector.e(TAG, "TUN establish failed: ${e.message}", e)
            null
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun intentToServer(intent: Intent): SingBoxManager.VpnServer? {
        val address = intent.getStringExtra(EXTRA_SERVER_ADDRESS) ?: return null
        val port = intent.getIntExtra(EXTRA_SERVER_PORT, 443)
        val name = intent.getStringExtra(EXTRA_SERVER_NAME) ?: "$address:$port"
        val protocolStr = intent.getStringExtra(EXTRA_SERVER_PROTOCOL) ?: "VMESS"
        val uuid = intent.getStringExtra(EXTRA_SERVER_UUID) ?: ""
        val protocol = try { SingBoxManager.Protocol.valueOf(protocolStr.uppercase()) }
        catch (_: IllegalArgumentException) { SingBoxManager.Protocol.VMESS }
        return SingBoxManager.VpnServer(
            name = name, address = address, port = port,
            protocol = protocol, uuid = uuid
        )
    }

    private fun broadcastStatus(status: String, message: String) {
        sendBroadcast(Intent(BROADCAST_STATUS).apply {
            putExtra(EXTRA_STATUS, status)
            putExtra(EXTRA_MESSAGE, message)
            setPackage(packageName)
        })
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(android.app.NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = android.app.NotificationChannel(
                CHANNEL_ID, "ZenMax VPN", android.app.NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "VPN connection status"
                enableVibration(false)
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
            LogCollector.i(TAG, "Notification channel created")
        }
    }

    private fun buildNotification(text: String): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, com.zenmax.vpn.MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return androidx.core.app.NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("ZenMax VPN")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .setVisibility(androidx.core.app.NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(androidx.core.app.NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun startForegroundWithNotification(text: String) {
        val notification = buildNotification(text)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                @Suppress("DEPRECATION")
                startForeground(NOTIFICATION_ID, notification)
            }
            LogCollector.i(TAG, "startForeground OK (type=specialUse)")
        } catch (e: SecurityException) {
            Log.w(TAG, "startForeground SecurityException", e)
            LogCollector.e(TAG, "startForeground SecurityException: ${e.message}")
            try {
                @Suppress("DEPRECATION")
                startForeground(NOTIFICATION_ID, notification)
                LogCollector.i(TAG, "startForeground OK (fallback without type)")
            } catch (e2: Exception) {
                Log.e(TAG, "All startForeground attempts failed", e2)
                LogCollector.e(TAG, "All startForeground attempts FAILED: ${e2.message}")
                broadcastStatus("failed", "Cannot start VPN foreground service")
            }
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            LogCollector.e(TAG, "startForeground failed: ${e.message}")
            broadcastStatus("failed", e.message ?: "Failed to start VPN foreground service")
        }
    }

    @Suppress("DEPRECATION")
    private fun updateNotification(text: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                LogCollector.w(TAG, "POST_NOTIFICATIONS not granted — skipping notify()")
                return
            }
        }
        try {
            val nm = getSystemService(android.app.NotificationManager::class.java)
            nm.notify(NOTIFICATION_ID, buildNotification(text))
        } catch (e: SecurityException) {
            LogCollector.w(TAG, "notify SecurityException: ${e.message}")
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }
}
