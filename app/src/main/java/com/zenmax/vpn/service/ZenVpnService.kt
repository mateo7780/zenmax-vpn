package com.zenmax.vpn.service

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
 *
 * Permissions required (in AndroidManifest.xml):
 *   <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
 *   <uses-permission android:name="android.permission.FOREGROUND_SERVICE_SPECIAL_USE" />
 */
class ZenVpnService : VpnService() {

    companion object {
        private const val TAG = "ZenVpnService"

        const val ACTION_CONNECT = "com.zenmax.vpn.CONNECT"
        const val ACTION_DISCONNECT = "com.zenmax.vpn.DISCONNECT"

        /** Extra: JSON string of the selected VpnServer */
        const val EXTRA_SERVER_JSON = "extra_server_json"
        const val EXTRA_SERVER_NAME = "extra_server_name"
        const val EXTRA_SERVER_ADDRESS = "extra_server_address"
        const val EXTRA_SERVER_PORT = "extra_server_port"
        const val EXTRA_SERVER_PROTOCOL = "extra_server_protocol"
        const val EXTRA_SERVER_UUID = "extra_server_uuid"

        /** Broadcast actions for UI */
        const val BROADCAST_STATUS = "com.zenmax.vpn.STATUS"
        const val EXTRA_STATUS = "extra_status" // "connecting" | "connected" | "disconnected" | "failed"
        const val EXTRA_MESSAGE = "extra_message"

        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "zen_vpn_channel"

/** Returns an Intent that, when started, requests VPN permission if needed. */
        fun prepareIntent(context: android.content.Context): Intent? = try {
            prepare(context)
        } catch (e: Exception) {
            Log.e(TAG, "VpnService.prepare failed", e)
            null
        }

        /**
         * Safe wrapper for VpnService.prepare: returns null if already granted,
         * returns Intent to launch if permission needed, never throws.
         * Caller should use ActivityResultLauncher to start the Intent and
         * only call connectIntent/startService after RESULT_OK.
         */
        fun prepareVpn(context: android.content.Context): Intent? = try {
            prepare(context)
        } catch (e: Exception) {
            Log.e(TAG, "VpnService.prepare failed", e)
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
        singBoxManager = SingBoxManager(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "onStartCommand action=${intent?.action}")
        when (intent?.action) {
            ACTION_CONNECT -> {
                val server = intentToServer(intent)
                startVpn(server)
            }
            ACTION_DISCONNECT -> stopVpn()
            else -> {
                // Service restarted by system — if we have no TUN, stop.
                if (tunFd == null) stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        Log.i(TAG, "onRevoke — VPN permission revoked")
        stopVpn()
        super.onRevoke()
    }

    override fun onDestroy() {
        Log.i(TAG, "onDestroy")
        stopVpn()
        serviceScope.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // TUN + sing-box
    // ------------------------------------------------------------------

    private fun startVpn(server: SingBoxManager.VpnServer?) {
        if (vpnJob?.isActive == true) {
            Log.w(TAG, "VPN already running, ignoring start request")
            return
        }

        // Foreground notification (required on Android 14+)
        startForegroundWithNotification("Connecting…")

        broadcastStatus("connecting", server?.name ?: "Connecting")

        vpnJob = serviceScope.launch(Dispatchers.IO) {
            try {
                // 1. Establish TUN
                val fd = establishTun()
                if (fd == null) {
                    broadcastStatus("failed", "Failed to establish TUN — VPN permission denied?")
                    stopForegroundCompat()
                    return@launch
                }
                tunFd = fd

                // 2. Build config and start sing-box
                val targetServer = server ?: SingBoxManager.VpnServer(
                    name = "Demo",
                    address = "127.0.0.1",
                    port = 1080,
                    protocol = SingBoxManager.Protocol.VMESS
                )

                // Detach FD int for sing-box; keep ParcelFileDescriptor open
                val fdInt = fd.fd
                val config = singBoxManager!!.generateConfig(targetServer, tunFd = fdInt)

                Log.i(TAG, "TUN fd=$fdInt, starting sing-box for ${targetServer.name}")
                singBoxManager!!.start(config)

                // Update notification
                launch(Dispatchers.Main) {
                    updateNotification("Connected — ${targetServer.name}")
                }
                broadcastStatus("connected", targetServer.name)

                Log.i(TAG, "VPN connected")
            } catch (e: Exception) {
                Log.e(TAG, "VPN start failed", e)
                broadcastStatus("failed", e.message ?: "Unknown error")
                stopVpn()
            }
        }
    }

    private fun stopVpn() {
        Log.i(TAG, "stopVpn")
        vpnJob?.cancel()
        vpnJob = null

        serviceScope.launch(Dispatchers.IO) {
            try { singBoxManager?.stop() } catch (e: Exception) { Log.e(TAG, "stop sing-box", e) }
            try { tunFd?.close() } catch (e: Exception) { Log.e(TAG, "close TUN", e) }
            tunFd = null
            broadcastStatus("disconnected", "Disconnected")
            stopForegroundCompat()
            stopSelf()
        }
    }

    /**
     * Establish the TUN interface via VpnService.Builder.
     * Returns null if permission not granted or builder fails.
     */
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
                // Allow bypass for LAN if desired — keep commented for MVP full-tunnel
                // .addRoute("192.168.0.0", 16) etc.
                .establish()
                ?.also { Log.i(TAG, "TUN established fd=${it.fd}") }
        } catch (e: Exception) {
            Log.e(TAG, "Builder.establish() failed", e)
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
            name = name,
            address = address,
            port = port,
            protocol = protocol,
            uuid = uuid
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
            // Avoid recreating if already exists
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = android.app.NotificationChannel(
                CHANNEL_ID, "ZenMax VPN", android.app.NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "VPN connection status"
                // No sound/vibration for LOW importance VPN status
                enableVibration(false)
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, com.zenmax.vpn.MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = androidx.core.app.NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("ZenMax VPN")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .setVisibility(androidx.core.app.NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(androidx.core.app.NotificationCompat.CATEGORY_SERVICE)
        return builder.build()
    }

    private fun startForegroundWithNotification(text: String) {
        val notification = buildNotification(text)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // Android 14+ requires explicit foregroundServiceType
                startForeground(
                    NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                @Suppress("DEPRECATION")
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: SecurityException) {
            // POST_NOTIFICATIONS not granted on Android 13+ or FGS permission issue
            Log.w(TAG, "startForeground SecurityException (POST_NOTIFICATIONS denied?)", e)
            // Fallback: try without foregroundServiceType spec, then try with reduced notification
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    )
                } else {
                    @Suppress("DEPRECATION")
                    startForeground(NOTIFICATION_ID, notification)
                }
            } catch (e2: SecurityException) {
                Log.e(TAG, "Fallback startForeground also failed", e2)
                // Last resort: try without notification type — system will still show FGS notification
                // If this also fails, VPN cannot run as FGS; broadcast failure
                try {
                    @Suppress("DEPRECATION")
                    startForeground(NOTIFICATION_ID, notification)
                } catch (e3: Exception) {
                    Log.e(TAG, "All startForeground attempts failed", e3)
                    broadcastStatus("failed", "Notification permission required to start VPN")
                }
            } catch (e2: Exception) {
                Log.e(TAG, "Fallback startForeground failed with unexpected exception", e2)
                broadcastStatus("failed", e2.message ?: "Failed to start VPN")
            }
        } catch (e: Exception) {
            // ForegroundServiceStartNotAllowedException on Android 12+ if started from background
            Log.e(TAG, "startForeground failed", e)
            broadcastStatus("failed", e.message ?: "Failed to start VPN foreground service")
        }
    }

    @Suppress("DEPRECATION")
    private fun updateNotification(text: String) {
        // Check POST_NOTIFICATIONS before calling notify() on Android 13+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                Log.w(TAG, "POST_NOTIFICATIONS not granted — skipping notify() update")
                return
            }
        }
        val notification = buildNotification(text)
        try {
            val nm = getSystemService(android.app.NotificationManager::class.java)
            nm.notify(NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            Log.w(TAG, "notify SecurityException — POST_NOTIFICATIONS denied", e)
        } catch (e: Exception) {
            Log.e(TAG, "notify failed", e)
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
