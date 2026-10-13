package com.zenmax.vpn

import android.app.Application
import androidx.room.Room
import com.zenmax.vpn.data.AppDatabase
import com.zenmax.vpn.log.LogCollector
import com.zenmax.vpn.supabase.FeatureFlags

class ZenMaxApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        LogCollector.init(this)
        LogCollector.i("App", "ZenMax started — Build ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) sha=${BuildConfig.GIT_SHA}")
        // Item 11: exit-reason + logcat forensics run off the main thread —
        // onCreate must return immediately (slow start / ANR otherwise).
        Thread({
            try {
                logPreviousExit()
            } catch (e: Exception) {
                try { LogCollector.w("App", "background exit forensics failed: ${e.message}") } catch (_: Exception) {}
            }
        }, "zenmax-startup").apply { isDaemon = true }.start()
    }

    private fun logPreviousExit() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val am = getSystemService(android.app.ActivityManager::class.java)
                val reasons = am.getHistoricalProcessExitReasons(null, 0, 0)
                val last = reasons.firstOrNull { it.processName == packageName }
                if (last != null) {
                    // reason 5 = REASON_CRASH_NATIVE, status 6 = SIGABRT
                    LogCollector.e("App", "Previous exit: reason=${last.reason} status=${last.status} desc=${last.description} time=${last.timestamp}")
                    try {
                        val bytes = last.traceInputStream?.readBytes()?.take(8000)?.toByteArray()
                        if (bytes != null && bytes.isNotEmpty()) {
                            // trace is binary tombstone, try decode as utf8 and also hex preview
                            val text = String(bytes, Charsets.UTF_8).replace(Regex("[^\u0020-\u007E\n\r]"), ".").take(8000)
                            LogCollector.e("App", "trace (sanitized):\n$text")
                        }
                    } catch (_: Exception) {}
                }
            }
        } catch (e: Exception) {
            LogCollector.w("App", "getHistoricalProcessExitReasons failed: ${e.message}")
        }
        // Capture Go panic from main buffer (not just crash) — SIGABRT panic text is in main, not crash
        try {
            val proc = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-t", "800"))
            val out = proc.inputStream.bufferedReader().readText()
            // filter relevant lines to keep log short
            val filtered = out.lines().filter { it.contains("panic", true) || it.contains("libbox", true) || it.contains("FATAL", true) || it.contains("SIGABRT", true) || it.contains("com.zenmax.vpn", true) }.takeLast(80).joinToString("\n")
            if (filtered.isNotBlank()) LogCollector.e("App", "logcat filtered (panic/libbox):\n$filtered")
            else {
                val tail = out.takeLast(4000)
                if (tail.isNotBlank()) LogCollector.e("App", "logcat tail:\n$tail")
            }
        } catch (_: Exception) {}
    }

    val database by lazy {
        AppDatabase.getInstance(this)
    }
    val featureFlags by lazy { FeatureFlags }
}
