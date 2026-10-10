package com.zenmax.vpn.service

import android.content.Context
import com.zenmax.vpn.log.LogCollector
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.SetupOptions
import java.io.File

/**
 * Process-wide libbox setup.
 *
 * libbox is a native, process-global runtime: a probe can initialize it before
 * the VPN service does. Keeping setup here prevents the two execution paths
 * from attempting incompatible second initializations.
 */
object LibboxRuntime {
    private const val TAG = "LibboxRuntime"

    @Volatile
    private var initialized = false

    fun ensureInitialized(context: Context) {
        if (initialized) return

        synchronized(this) {
            if (initialized) return

            val appContext = context.applicationContext
            val basePath = appContext.filesDir.absolutePath
            val workingPath = appContext.getExternalFilesDir(null)?.absolutePath ?: basePath
            File(workingPath).mkdirs()

            try {
                Libbox.setup(SetupOptions().apply {
                    setBasePath(basePath)
                    setWorkingPath(workingPath)
                    setTempPath(appContext.cacheDir.absolutePath)
                    setFixAndroidStack(true)
                    // Keep native diagnostics off by default: they may contain
                    // endpoint and configuration details.
                    setDebug(false)
                })
                LogCollector.i(TAG, "libbox initialized")
            } catch (error: Exception) {
                // A process that initialized libbox before this object existed
                // is still safe to use. libbox exposes that as an "already"
                // error rather than an idempotent no-op.
                if (!error.message.orEmpty().contains("already", ignoreCase = true)) {
                    LogCollector.e(TAG, "libbox setup failed: ${error.message}", error)
                    throw error
                }
                LogCollector.i(TAG, "libbox was already initialized")
            }

            initialized = true
        }
    }
}
