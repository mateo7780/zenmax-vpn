package com.zenmax.vpn

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.zenmax.vpn.ui.AppSettings
import com.zenmax.vpn.ui.NavigationRoot
import com.zenmax.vpn.ui.ZenMaxTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as ZenMaxApplication
        setContent {
            val ctx = LocalContext.current
            // Atomic themeMode — hold listener strongly via DisposableEffect (SharedPreferences keeps weak ref)
            var themeMode by remember { mutableStateOf(AppSettings.getThemeMode(ctx)) }
            DisposableEffect(ctx) {
                val prefs = ctx.getSharedPreferences(AppSettings.PREFS, android.content.Context.MODE_PRIVATE)
                // sync on attach
                themeMode = AppSettings.getThemeMode(ctx)
                val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                    if (key == AppSettings.KEY_THEME_MODE) {
                        themeMode = AppSettings.getThemeMode(ctx)
                    }
                }
                prefs.registerOnSharedPreferenceChangeListener(listener)
                onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
            }
            val darkTheme = when (themeMode) {
                1 -> false
                2 -> true
                else -> isSystemInDarkTheme()
            }
            ZenMaxTheme(darkTheme = darkTheme) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    NavigationRoot(app)
                }
            }
        }
    }
}
