package com.nextgenfix.netmergepro.ui.theme

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import com.nextgenfix.netmergepro.model.ThemeMode

private val DarkColorScheme = darkColorScheme(
    primary = ElectricBlue,
    onPrimary = DarkOnPrimary,
    primaryContainer = ElectricBlueContainerDark,
    onPrimaryContainer = Color(0xFFBFDBFE),
    secondary = SignalCyan,
    onSecondary = DarkOnSecondary,
    secondaryContainer = SignalCyanContainerDark,
    onSecondaryContainer = Color(0xFFA5F3FC),
    background = NavyBackground,
    onBackground = DarkOnBackground,
    surface = NavySurface,
    onSurface = DarkOnSurface,
    surfaceVariant = NavySurfaceVariant,
    onSurfaceVariant = DarkOnSurfaceVariant,
    surfaceContainerLowest = NavyBackground,
    surfaceContainerLow = Color(0xFF0E1422),
    surfaceContainer = NavySurface,
    surfaceContainerHigh = NavySurfaceVariant,
    surfaceContainerHighest = NavySurfaceHighest,
    outline = NavyBorder,
    outlineVariant = NavyBorderFocused,
    error = StatusRedDark,
    onError = Color.White,
    errorContainer = StatusRedContainerDark,
    onErrorContainer = Color(0xFFFECACA)
)

private val LightColorScheme = lightColorScheme(
    primary = ElectricBlueDark,
    onPrimary = LightOnPrimary,
    primaryContainer = ElectricBlueContainerLight,
    onPrimaryContainer = Color(0xFF1E3A8A),
    secondary = SignalCyanDark,
    onSecondary = LightOnSecondary,
    secondaryContainer = SignalCyanContainerLight,
    onSecondaryContainer = Color(0xFF164E63),
    background = StudioBackground,
    onBackground = LightOnBackground,
    surface = StudioSurface,
    onSurface = LightOnSurface,
    surfaceVariant = StudioSurfaceVariant,
    onSurfaceVariant = LightOnSurfaceVariant,
    surfaceContainerLowest = StudioSurface,
    surfaceContainerLow = Color(0xFFF8FAFC),
    surfaceContainer = StudioSurface,
    surfaceContainerHigh = StudioSurfaceVariant,
    surfaceContainerHighest = StudioSurfaceHighest,
    outline = StudioBorder,
    outlineVariant = StudioBorderFocused,
    error = StatusRedLight,
    onError = Color.White,
    errorContainer = StatusRedContainerLight,
    onErrorContainer = Color(0xFF7F1D1D)
)

/**
 * Extended semantic networking palette tokens consumed via [NetMergeTheme.colors].
 */
@Immutable
data class NetMergeSemanticColors(
    val connected: Color,
    val connectedContainer: Color,
    val disconnected: Color,
    val disconnectedContainer: Color,
    val standby: Color,
    val standbyContainer: Color,
    val unavailable: Color,
    val unavailableContainer: Color,
    val downloadAccent: Color,
    val uploadAccent: Color,
    val cardBorder: Color,
    val cardBorderSelected: Color,
    val chartGrid: Color,
    val isDark: Boolean
)

private val DarkSemanticColors = NetMergeSemanticColors(
    connected = StatusGreenDark,
    connectedContainer = StatusGreenContainerDark,
    disconnected = StatusRedDark,
    disconnectedContainer = StatusRedContainerDark,
    standby = StatusAmberDark,
    standbyContainer = StatusAmberContainerDark,
    unavailable = StatusMutedDark,
    unavailableContainer = StatusMutedContainerDark,
    downloadAccent = SignalCyan,
    uploadAccent = ElectricBlue,
    cardBorder = NavyBorder,
    cardBorderSelected = SignalCyan,
    chartGrid = Color(0xFF1E293B),
    isDark = true
)

private val LightSemanticColors = NetMergeSemanticColors(
    connected = StatusGreenLight,
    connectedContainer = StatusGreenContainerLight,
    disconnected = StatusRedLight,
    disconnectedContainer = StatusRedContainerLight,
    standby = StatusAmberLight,
    standbyContainer = StatusAmberContainerLight,
    unavailable = StatusMutedLight,
    unavailableContainer = StatusMutedContainerLight,
    downloadAccent = SignalCyanDark,
    uploadAccent = ElectricBlueDark,
    cardBorder = StudioBorder,
    cardBorderSelected = ElectricBlueDark,
    chartGrid = Color(0xFFCBD5E1),
    isDark = false
)

val LocalNetMergeColors = staticCompositionLocalOf { DarkSemanticColors }

object NetMergeTheme {
    val colors: NetMergeSemanticColors
        @Composable
        @ReadOnlyComposable
        get() = LocalNetMergeColors.current
}

@Composable
fun NetMergeProTheme(
    themeMode: ThemeMode = ThemeMode.DARK,
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val useDarkTheme = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
    }

    val context = LocalContext.current
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (useDarkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        useDarkTheme -> DarkColorScheme
        else -> LightColorScheme
    }
    val semanticColors = if (useDarkTheme) DarkSemanticColors else LightSemanticColors

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val insetsController = WindowCompat.getInsetsController(window, view)
            insetsController.isAppearanceLightStatusBars = !useDarkTheme
            insetsController.isAppearanceLightNavigationBars = !useDarkTheme
        }
    }

    CompositionLocalProvider(LocalNetMergeColors provides semanticColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = NetMergeTypography,
            shapes = NetMergeShapes,
            content = content
        )
    }
}
