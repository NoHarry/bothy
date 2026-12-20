package cc.noharry.bothy.ui.design

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.client.state.AppThemeMode

/** Horizontal screen margin matching `kPhoneMargin = 20.0` in Flutter and `PHONE_MARGIN = 20.dp`. */
val BothyPhoneMargin: Dp = 20.dp

/** Width threshold separating Compact (phone) from Expanded (tablet/desktop) layouts. */
val BothyExpandedBreakpoint: Dp = 840.dp

/** Stitch "Bothy" v2 design color tokens matching `workspace/apps/flutter/lib/design/bothy_theme.dart`. */
@Immutable
data class BothyColors(
    val bg: Color,
    val panel: Color,
    val elevated: Color,
    val border: Color,
    val borderSubtle: Color,
    val text: Color,
    val muted: Color,
    val tertiary: Color,
    val accent: Color,
    val accentSoft: Color,
    val ink: Color,
    val inkSoft: Color,
    val activity: Color,
    val activitySoft: Color,
    val danger: Color,
    val success: Color,
    val warning: Color,
    val userBubble: Color,
    val codeBg: Color,
    val isDark: Boolean,
) {
    companion object {
        val Light: BothyColors = BothyColors(
            bg = Color(0xFFFBF9F4),
            panel = Color(0xFFF5F4EE),
            elevated = Color(0xFFFFFFFF),
            border = Color(0xFFE2DFD8),
            borderSubtle = Color(0xFFE9E8E3),
            text = Color(0xFF1B1C19),
            muted = Color(0xFF56615B),
            tertiary = Color(0xFF6F7973),
            accent = Color(0xFF005238),
            accentSoft = Color(0xFFDAE5DD),
            ink = Color(0xFF1B1C19),
            inkSoft = Color(0xFF3F4943),
            activity = Color(0xFF904E00),
            activitySoft = Color(0xFFFFDCC2),
            danger = Color(0xFFBA1A1A),
            success = Color(0xFF1F6B4E),
            warning = Color(0xFF904E00),
            userBubble = Color(0xFFD6E5D8),
            codeBg = Color(0xFFEFEEE9),
            isDark = false,
        )

        val Dark: BothyColors = BothyColors(
            bg = Color(0xFF1B1A17),
            panel = Color(0xFF21201D),
            elevated = Color(0xFF2A2925),
            border = Color(0xFF3A3934),
            borderSubtle = Color(0xFF31302B),
            text = Color(0xFFEDEAE2),
            muted = Color(0xFFA3A49C),
            tertiary = Color(0xFF85867E),
            accent = Color(0xFF78D5A3),
            accentSoft = Color(0xFF1F362B),
            ink = Color(0xFFEDEAE2),
            inkSoft = Color(0xFFC9C6BE),
            activity = Color(0xFFFFB77A),
            activitySoft = Color(0xFF3A2A1C),
            danger = Color(0xFFFFB4AB),
            success = Color(0xFF78D5A3),
            warning = Color(0xFFFFB77A),
            userBubble = Color(0xFF24493A),
            codeBg = Color(0xFF161512),
            isDark = true,
        )
    }
}

val LocalBothyColors = staticCompositionLocalOf { BothyColors.Light }

val LocalAppStrings = staticCompositionLocalOf { AppStrings.EN }

/** True when rendering inside the desktop workbench shell (tighter frontier-agent typography & spacing). */
val LocalBothyCompactDesktop = staticCompositionLocalOf { false }

/** Resolves whether dark mode should be active for a given [AppThemeMode]. */
@Composable
fun resolveDarkTheme(themeMode: AppThemeMode): Boolean = when (themeMode) {
    AppThemeMode.LIGHT -> false
    AppThemeMode.DARK -> true
    AppThemeMode.SYSTEM -> isSystemInDarkTheme()
}

/**
 * Root Stitch Material 3 theme providing [LocalBothyColors] and [LocalAppStrings]
 * with exact light/dark palette and typography parity across Android, iOS, and Desktop.
 */
@Composable
fun BothyTheme(
    themeMode: AppThemeMode = AppThemeMode.SYSTEM,
    strings: AppStrings = AppStrings.EN,
    darkTheme: Boolean = resolveDarkTheme(themeMode),
    compactDesktop: Boolean = false,
    content: @Composable () -> Unit,
) {
    val colors = if (darkTheme) BothyColors.Dark else BothyColors.Light
    val colorScheme = buildBothyColorScheme(colors)
    val typography = if (compactDesktop) buildDesktopBothyTypography() else buildBothyTypography()

    CompositionLocalProvider(
        LocalBothyColors provides colors,
        LocalAppStrings provides strings,
        LocalBothyCompactDesktop provides compactDesktop,
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = typography,
            content = content,
        )
    }
}

internal fun buildBothyColorScheme(colors: BothyColors): ColorScheme =
    if (colors.isDark) buildDarkBothyScheme(colors) else buildLightBothyScheme(colors)

private fun buildDarkBothyScheme(colors: BothyColors): ColorScheme = darkColorScheme(
    primary = colors.accent,
    onPrimary = Color(0xFF062115),
    primaryContainer = colors.accentSoft,
    onPrimaryContainer = colors.text,
    secondary = colors.activity,
    onSecondary = Color(0xFF2D1600),
    secondaryContainer = colors.activitySoft,
    onSecondaryContainer = colors.text,
    tertiary = colors.success,
    onTertiary = Color(0xFF062115),
    error = colors.danger,
    onError = Color(0xFF410002),
    background = colors.bg,
    onBackground = colors.text,
    surface = colors.bg,
    onSurface = colors.text,
    surfaceVariant = colors.panel,
    onSurfaceVariant = colors.muted,
    surfaceContainerLowest = colors.elevated,
    surfaceContainerLow = colors.panel,
    surfaceContainer = colors.panel,
    surfaceContainerHigh = colors.elevated,
    surfaceContainerHighest = colors.codeBg,
    outline = colors.border,
    outlineVariant = colors.borderSubtle,
    inverseSurface = colors.ink,
    inverseOnSurface = colors.bg,
    inversePrimary = colors.accentSoft,
)

private fun buildLightBothyScheme(colors: BothyColors): ColorScheme = lightColorScheme(
    primary = colors.accent,
    onPrimary = Color.White,
    primaryContainer = colors.accentSoft,
    onPrimaryContainer = colors.text,
    secondary = colors.activity,
    onSecondary = Color.White,
    secondaryContainer = colors.activitySoft,
    onSecondaryContainer = colors.text,
    tertiary = colors.success,
    onTertiary = Color.White,
    error = colors.danger,
    onError = Color.White,
    background = colors.bg,
    onBackground = colors.text,
    surface = colors.bg,
    onSurface = colors.text,
    surfaceVariant = colors.panel,
    onSurfaceVariant = colors.muted,
    surfaceContainerLowest = colors.elevated,
    surfaceContainerLow = colors.panel,
    surfaceContainer = colors.panel,
    surfaceContainerHigh = colors.elevated,
    surfaceContainerHighest = colors.codeBg,
    outline = colors.border,
    outlineVariant = colors.borderSubtle,
    inverseSurface = colors.ink,
    inverseOnSurface = colors.bg,
    inversePrimary = colors.accentSoft,
)

internal fun buildBothyTypography(): Typography = Typography(
    headlineMedium = bothyStyle(26.sp, 34.sp, FontWeight.SemiBold),
    titleLarge = bothyStyle(20.sp, 28.sp, FontWeight.SemiBold),
    titleMedium = bothyStyle(18.sp, 24.sp, FontWeight.SemiBold),
    titleSmall = bothyStyle(14.sp, 20.sp, FontWeight.SemiBold),
    bodyLarge = bothyStyle(16.sp, 24.sp),
    bodyMedium = bothyStyle(14.sp, 20.sp),
    bodySmall = bothyStyle(12.sp, 16.sp),
    labelLarge = bothyStyle(13.sp, 18.sp, FontWeight.Medium),
    labelMedium = bothyStyle(13.sp, 18.sp, FontWeight.Medium),
    labelSmall = bothyStyle(11.sp, 14.sp, FontWeight.Medium, 0.4.sp),
)

/** Crisp editorial typography scale for desktop agent workbenches (Antigravity / Codex density). */
internal fun buildDesktopBothyTypography(): Typography = Typography(
    headlineMedium = bothyStyle(19.sp, 25.sp, FontWeight.SemiBold),
    titleLarge = bothyStyle(16.sp, 22.sp, FontWeight.SemiBold),
    titleMedium = bothyStyle(14.5.sp, 20.sp, FontWeight.SemiBold),
    titleSmall = bothyStyle(13.sp, 18.sp, FontWeight.SemiBold),
    bodyLarge = bothyStyle(13.5.sp, 21.sp),
    bodyMedium = bothyStyle(13.sp, 19.sp),
    bodySmall = bothyStyle(12.sp, 17.sp),
    labelLarge = bothyStyle(12.5.sp, 17.sp, FontWeight.Medium),
    labelMedium = bothyStyle(12.sp, 16.sp, FontWeight.Medium),
    labelSmall = bothyStyle(11.sp, 14.sp, FontWeight.Medium, 0.2.sp),
)

private fun bothyStyle(
    size: TextUnit,
    lineHeight: TextUnit,
    weight: FontWeight = FontWeight.Normal,
    letterSpacing: TextUnit = TextUnit.Unspecified,
): TextStyle = TextStyle(
    fontSize = size,
    lineHeight = lineHeight,
    fontWeight = weight,
    letterSpacing = letterSpacing,
    color = Color.Unspecified,
)
