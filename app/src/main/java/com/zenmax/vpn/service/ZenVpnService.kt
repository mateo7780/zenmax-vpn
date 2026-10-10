package com.zenmax.vpn.service
import com.zenmax.vpn.BuildConfig
import com.zenmax.vpn.ZenMaxApplication

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.zenmax.vpn.log.LogCollector
import com.zenmax.vpn.ui.AppSettings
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
 *  3. Delegates packet forwarding to [SingBoxManager] and libbox
 *  4. Teardown on [ACTION_DISCONNECT] or [onRevoke]
 */
class ZenVpnService : VpnService() {

    companion object {
        private const val TAG = "ZenVpnService"

        const val ACTION_CONNECT = "com.zenmax.vpn.CONNECT"
        const val ACTION_DISCONNECT = "com.zenmax.vpn.DISCONNECT"

        private const val EXTRA_SERVER_ID = "extra_server_id"
        private const val NO_SERVER_ID = -1L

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

        /** Intents are observable by system diagnostics: pass only a database ID, never proxy credentials. */
        fun connectIntent(context: android.content.Context, serverId: Long): Intent =
            Intent(context, ZenVpnService::class.java).apply {
            action = ACTION_CONNECT
            putExtra(EXTRA_SERVER_ID, serverId)
        }

        fun disconnectIntent(context: android.content.Context): Intent =
            Intent(context, ZenVpnService::class.java).apply { action = ACTION_DISCONNECT }
    }

    private var singBoxManager: SingBoxManager? = null
    private var vpnJob: Job? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val repository get() = (application as ZenMaxApplication).repository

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
                val serverId = intent.getLongExtra(EXTRA_SERVER_ID, NO_SERVER_ID)
                    .takeIf { it != NO_SERVER_ID }
                LogCollector.i(TAG, "CONNECT: serverId=${serverId ?: "missing"}")
                startVpn(serverId)
            }
            ACTION_DISCONNECT -> {
                LogCollector.i(TAG, "DISCONNECT requested")
                stopVpn()
            }
            else -> {
                LogCollector.w(TAG, "Unknown action=$action — stopping service")
                stopSelf()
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
        stopVpnSync()
        VpnConnectionState.publish(VpnConnectionPhase.DISCONNECTED, "Disconnected")
        serviceScope.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // TUN + sing-box
    // ------------------------------------------------------------------

    private fun startVpn(serverId: Long?) {
        if (vpnJob?.isActive == true) {
            LogCollector.w(TAG, "VPN already running — ignoring")
            return
        }
        if (serverId == null) {
            broadcastStatus("failed", "No server was selected")
            stopSelf()
            return
        }

        LogCollector.i(TAG, "Starting VPN for server ID $serverId...")
        startForegroundWithNotification("Connecting...")
        broadcastStatus("connecting", "Connecting")

        vpnJob = serviceScope.launch(Dispatchers.IO) {
            try {
                // Resolve credentials only inside the app process; service Intents
                // carry only the database ID.
                val targetServer = repository.getServer(serverId)?.toVpnServer()
                    ?: error("The selected server no longer exists")

                val enableFragment = AppSettings.isAggressiveFragmentEnabled(this@ZenVpnService)
                if (enableFragment) LogCollector.i(TAG, "Aggressive fragment ENABLED — adding tls.fragment")
                launch(Dispatchers.Main) {
                    updateNotification("Connecting to ${targetServer.name}...")
                }
                LogCollector.i(TAG, "Generating sing-box config for ${targetServer.name} (fragment=$enableFragment)...")
                val config = singBoxManager!!.generateConfig(targetServer, enableFragment)

                LogCollector.i(TAG, "Starting sing-box (libbox)...")
                singBoxManager!!.start(config, this@ZenVpnService)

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
            stopEngine()
            broadcastStatus("disconnected", "Disconnected")
            stopForegroundCompat()
            stopSelf()
            LogCollector.i(TAG, "VPN fully stopped")
        }
    }

    /**
     * Synchronous teardown for onDestroy() — must NOT relaunch coroutines on a
     * scope that is about to be cancelled (the old code raced here: onDestroy →
     * stopVpn() launch(Dispatchers.IO) → scope.cancel() killed the cleanup
     * mid-flight, leaving libbox running with a dead service reference).
     */
    private fun stopVpnSync() {
        Log.i(TAG, "stopVpnSync")
        vpnJob?.cancel()
        vpnJob = null
        try {
            singBoxManager?.runnerStopBlocking()
        } catch (e: Exception) {
            Log.e(TAG, "stopVpnSync error", e)
            LogCollector.e(TAG, "stopVpnSync error: ${e.message}")
        }
    }

    private suspend fun stopEngine() {
        try { singBoxManager?.stop() } catch (e: Exception) { Log.e(TAG, "stop sing-box", e) }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun broadcastStatus(status: String, message: String) {
        val phase = when (status) {
            "connecting" -> VpnConnectionPhase.CONNECTING
            "connected" -> VpnConnectionPhase.CONNECTED
            "failed" -> VpnConnectionPhase.FAILED
            else -> VpnConnectionPhase.DISCONNECTED
        }
        VpnConnectionState.publish(phase, message)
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
