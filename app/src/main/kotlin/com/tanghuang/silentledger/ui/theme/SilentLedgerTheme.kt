package com.tanghuang.silentledger.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.tanghuang.silentledger.weather.VisualThemeMode
import com.tanghuang.silentledger.weather.WeatherCondition

/**
 * Hybrid A + C Adaptive Palette:
 * - Daytime: Style A (Atmospheric Glass) — full-bleed luminous weather sky + frosted translucent cards
 * - Nighttime: Style C (Nocturne Studio) — deep OLED obsidian base + upper ambient weather glow + precision hairline cards
 */
@Immutable
data class SilentPalette(
    val isNightNocturne: Boolean,
    val skyStops: List<Color>,
    val screenBase: Color,
    val cardFill: Color,
    val cardSecondaryFill: Color,
    val cardBorder: Color,
    val navPillFill: Color,
    val navActivePill: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val accent: Color,
    val accentSecondary: Color,
    val positive: Color,
    val warning: Color,
    val barIdle: Color,
    val divider: Color,
)

val LocalSilentPalette = staticCompositionLocalOf<SilentPalette> {
    buildSilentPalette(WeatherCondition.RAIN, isNightNocturne = false)
}

fun resolveIsNightNocturne(
    mode: VisualThemeMode,
    isSystemDark: Boolean,
    isDaylight: Boolean,
): Boolean = when (mode) {
    VisualThemeMode.FOLLOW_SYSTEM_DARK -> isSystemDark
    VisualThemeMode.AUTO_DAY_NIGHT -> !isDaylight
    VisualThemeMode.FORCE_DAY_GLASS -> false
    VisualThemeMode.FORCE_NIGHT_NOCTURNE -> true
}

fun buildSilentPalette(
    condition: WeatherCondition,
    isNightNocturne: Boolean,
): SilentPalette {
    if (isNightNocturne) {
        // Style C · Nocturne Studio (OLED obsidian + ambient weather glow)
        val nightSky = when (condition) {
            WeatherCondition.SUNNY -> listOf(Color(0xFF284361), Color(0xFF18273B), Color(0xFF0C0F16))
            WeatherCondition.RAIN -> listOf(Color(0xFF1A3450), Color(0xFF122134), Color(0xFF0C0F16))
            WeatherCondition.CLOUDY -> listOf(Color(0xFF283340), Color(0xFF18202B), Color(0xFF0C0F16))
            WeatherCondition.SNOW -> listOf(Color(0xFF22364C), Color(0xFF142131), Color(0xFF0C0F16))
            WeatherCondition.CLEAR_NIGHT -> listOf(Color(0xFF16254A), Color(0xFF101930), Color(0xFF0C0F16))
        }
        return SilentPalette(
            isNightNocturne = true,
            skyStops = nightSky,
            screenBase = Color(0xFF0C0F16),
            cardFill = Color(0x0DFFFFFF),
            cardSecondaryFill = Color(0x08FFFFFF),
            cardBorder = Color(0x18FFFFFF),
            navPillFill = Color(0xE6141923),
            navActivePill = Color(0x26FFFFFF),
            textPrimary = Color(0xFFF8FAFC),
            textSecondary = Color(0xFFCBD5E1),
            textMuted = Color(0xFF7D8FA6),
            accent = Color(0xFF34D399),
            accentSecondary = Color(0xFF38BDF8),
            positive = Color(0xFF34D399),
            warning = Color(0xFFFBBF24),
            barIdle = Color(0x3894A3B8),
            divider = Color(0x14FFFFFF),
        )
    }

    // Style A · Atmospheric Glass (Daytime full-bleed sky + translucent frosted surfaces)
    val (daySky, accentColor) = when (condition) {
        WeatherCondition.SUNNY -> listOf(Color(0xFF2B6CA3), Color(0xFF4F92C4), Color(0xFF336A96)) to Color(0xFFFDE68A)
        WeatherCondition.RAIN -> listOf(Color(0xFF243447), Color(0xFF364E68), Color(0xFF1E2C3B)) to Color(0xFF7DD3FC)
        WeatherCondition.CLOUDY -> listOf(Color(0xFF495B6E), Color(0xFF6A7D90), Color(0xFF3C4C5D)) to Color(0xFFE2E8F0)
        WeatherCondition.SNOW -> listOf(Color(0xFF3B5068), Color(0xFF617B96), Color(0xFF304257)) to Color(0xFFE0F2FE)
        WeatherCondition.CLEAR_NIGHT -> listOf(Color(0xFF172546), Color(0xFF24355E), Color(0xFF141E36)) to Color(0xFFA5B4FC)
    }
    return SilentPalette(
        isNightNocturne = false,
        skyStops = daySky,
        screenBase = daySky.last(),
        cardFill = Color(0x29FFFFFF),
        cardSecondaryFill = Color(0x3009131F),
        cardBorder = Color(0x3DFFFFFF),
        navPillFill = Color(0x990C1624),
        navActivePill = Color(0x3DFFFFFF),
        textPrimary = Color(0xFFFFFFFF),
        textSecondary = Color(0xE0FFFFFF),
        textMuted = Color(0xB3FFFFFF),
        accent = accentColor,
        accentSecondary = Color(0xFF7DD3FC),
        positive = Color(0xFF6EE7B7),
        warning = Color(0xFFFDE047),
        barIdle = Color(0x4DFFFFFF),
        divider = Color(0x24FFFFFF),
    )
}

@Composable
fun SilentLedgerTheme(
    condition: WeatherCondition,
    isNightNocturne: Boolean,
    content: @Composable () -> Unit,
) {
    val palette = remember(condition, isNightNocturne) {
        buildSilentPalette(condition = condition, isNightNocturne = isNightNocturne)
    }
    val colorScheme = remember(palette) {
        darkColorScheme(
            primary = palette.accent,
            onPrimary = Color(0xFF0A121C),
            secondary = palette.accentSecondary,
            background = palette.screenBase,
            surface = if (palette.isNightNocturne) Color(0xFF141924) else Color(0xFF1F3246),
            onBackground = palette.textPrimary,
            onSurface = palette.textPrimary,
            onSurfaceVariant = palette.textMuted,
            outline = palette.cardBorder,
        )
    }

    CompositionLocalProvider(LocalSilentPalette provides palette) {
        MaterialTheme(
            colorScheme = colorScheme,
            content = content,
        )
    }
}

@Composable
fun AdaptiveSurfaceCard(
    modifier: Modifier = Modifier,
    secondary: Boolean = false,
    cornerRadius: Dp = 22.dp,
    contentPadding: Dp = 16.dp,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val palette = LocalSilentPalette.current
    val fill = if (secondary) palette.cardSecondaryFill else palette.cardFill
    val shape = RoundedCornerShape(cornerRadius)
    val border = BorderStroke(0.8.dp, palette.cardBorder)

    if (onClick != null) {
        Surface(
            onClick = onClick,
            modifier = modifier.fillMaxWidth(),
            shape = shape,
            color = fill,
            border = border,
        ) {
            Column(
                modifier = Modifier.padding(contentPadding),
                content = content,
            )
        }
    } else {
        Surface(
            modifier = modifier.fillMaxWidth(),
            shape = shape,
            color = fill,
            border = border,
        ) {
            Column(
                modifier = Modifier.padding(contentPadding),
                content = content,
            )
        }
    }
}
