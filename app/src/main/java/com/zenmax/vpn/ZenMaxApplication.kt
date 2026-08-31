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
        LogCollector.i("App", "ZenMax started — Build ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        logPreviousExit()
    }

    private fun logPreviousExit() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val am = getSystemService(android.app.ActivityManager::class.java)
                val reasons = am.getHistoricalProcessExitReasons(null, 0, 0)
                val last = reasons.firstOrNull { it.processName == packageName }
                if (last != null) {
                    val trace = last.traceInputStream?.bufferedReader()?.readText()?.take(8000) ?: "no trace"
                    LogCollector.e("App", "Previous exit: reason=${last.reason} status=${last.status} desc=${last.description} time=${last.timestamp} trace:\n$trace")
                }
            }
        } catch (e: Exception) {
            LogCollector.w("App", "getHistoricalProcessExitReasons failed: ${e.message}")
        }
        // Also dump crash logcat buffer for our pid (no root needed for own logs)
        try {
            val proc = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "--buffer=crash", "-t", "200"))
            val out = proc.inputStream.bufferedReader().readText().take(6000)
            if (out.isNotBlank()) LogCollector.e("App", "logcat crash buffer:\n$out")
        } catch (_: Exception) {}
    }

    val database by lazy {
        Room.databaseBuilder(this, AppDatabase::class.java, "zenmax.db")
            .fallbackToDestructiveMigration()
            .build()
    }
    val featureFlags by lazy { FeatureFlags }
}
