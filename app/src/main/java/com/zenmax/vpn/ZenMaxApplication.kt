package com.zenmax.vpn

import android.app.Application
import androidx.room.Room
import com.zenmax.vpn.data.AppDatabase
import com.zenmax.vpn.supabase.FeatureFlags

class ZenMaxApplication : Application() {
    val database by lazy {
        Room.databaseBuilder(this, AppDatabase::class.java, "zenmax.db")
            .fallbackToDestructiveMigration()
            .build()
    }
    val featureFlags by lazy { FeatureFlags }
}
