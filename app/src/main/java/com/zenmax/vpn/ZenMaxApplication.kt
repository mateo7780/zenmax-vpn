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
    }

    val database by lazy {
        Room.databaseBuilder(this, AppDatabase::class.java, "zenmax.db")
            .fallbackToDestructiveMigration()
            .build()
    }
    val featureFlags by lazy { FeatureFlags }
}
