package com.zenmax.vpn.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

// ZenMax brand colors — dark-first like Karing
private val ZenPrimary = Color(0xFF00BFA5)
private val ZenPrimaryVariant = Color(0xFF00897B)
private val ZenSecondary = Color(0xFF64FFDA)
private val ZenBackgroundDark = Color(0xFF0F111A)
private val ZenSurfaceDark = Color(0xFF1A1D29)
private val ZenSurfaceVariantDark = Color(0xFF252836)
private val ZenError = Color(0xFFFF5252)
private val ZenOnSurfaceDark = Color(0xFFE6E8F0)

private val DarkColorScheme = darkColorScheme(
    primary = ZenPrimary,
    onPrimary = Color.White,
    primaryContainer = ZenPrimaryVariant,
    onPrimaryContainer = Color.White,
    secondary = ZenSecondary,
    onSecondary = Color(0xFF003730),
    secondaryContainer = Color(0xFF004D40),
    onSecondaryContainer = Color(0xFFA7FFEB),
    background = ZenBackgroundDark,
    onBackground = ZenOnSurfaceDark,
    surface = ZenSurfaceDark,
    onSurface = ZenOnSurfaceDark,
    surfaceVariant = ZenSurfaceVariantDark,
    onSurfaceVariant = Color(0xFFB0B3C0),
    error = ZenError,
    outline = Color(0xFF3A3D4A),
    outlineVariant = Color(0xFF2A2D3A),
    scrim = Color.Black.copy(alpha = 0.6f),
)

private val LightColorScheme = lightColorScheme(
    primary = ZenPrimaryVariant,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFB2DFDB),
    onPrimaryContainer = Color(0xFF00201C),
    secondary = Color(0xFF00796B),
    onSecondary = Color.White,
    background = Color(0xFFF8F9FA),
    onBackground = Color(0xFF1A1D29),
    surface = Color.White,
    onSurface = Color(0xFF1A1D29),
    surfaceVariant = Color(0xFFE8EAED),
    onSurfaceVariant = Color(0xFF5F6368),
    error = ZenError,
    outline = Color(0xFFDADCE0),
    outlineVariant = Color(0xFFE8EAED),
)

private val ZenTypography = androidx.compose.material3.Typography(
    headlineLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Bold,
        fontSize = 32.sp,
        lineHeight = 40.sp,
        letterSpacing = 0.sp,
    ),
    headlineSmall = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.SemiBold,
        fontSize = 24.sp,
        lineHeight = 32.sp,
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Medium,
        fontSize = 16.sp,
        lineHeight = 24.sp,
        letterSpacing = 0.15.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 24.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.1.sp,
    ),
)

@Composable
fun ZenMaxTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit,
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkColorScheme
        else -> LightColorScheme
    }
    MaterialTheme(
        colorScheme = colorScheme,
        typography = ZenTypography,
        content = content,
    )
}

/** Latency color/label — 0 = failed/timeout (dead), -1 = not tested */
@Composable
fun latencyColor(latencyMs: Int): Color = when {
    latencyMs < 0 -> MaterialTheme.colorScheme.outline // not tested
    latencyMs == 0 -> Color(0xFFFF5252) // dead/timeout → red
    latencyMs < 150 -> Color(0xFF00C853)
    latencyMs < 300 -> Color(0xFFFFAB00)
    else -> Color(0xFFFF5252)
}

fun latencyLabel(latencyMs: Int): String = when {
    latencyMs < 0 -> "—"
    latencyMs == 0 -> "timeout"
    else -> "${latencyMs}ms"
}
