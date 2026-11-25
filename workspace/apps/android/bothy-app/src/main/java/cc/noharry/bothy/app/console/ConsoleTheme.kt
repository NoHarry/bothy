package cc.noharry.bothy.app.console
import android.app.Activity
import android.graphics.drawable.ColorDrawable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import cc.noharry.agent.appserver.protocol.A2aProfileDraft
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.McpServerDraft
import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ProviderCreateParams
import cc.noharry.agent.appserver.protocol.ProviderEditState
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.SessionLimitPreview
import cc.noharry.agent.appserver.protocol.SessionPolicy
import cc.noharry.agent.appserver.protocol.UserQuestion
import cc.noharry.agent.appserver.protocol.foldedByDefault

/**
 * Bothy's console look, after a mountain shelter at dusk:
 * - Warm oat and stone neutrals in light, deep forest surfaces in dark, pine and sage green as the brand accent
 * - Ember is reserved for running / live signals only: the fire is lit while the agent works
 */
@Immutable
internal data class ConsoleThemeColors(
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
)

internal val LightConsoleColors = ConsoleThemeColors(
    bg = Color(0xFFF3EFE7),
    panel = Color(0xFFFBF8F3),
    elevated = Color(0xFFFFFFFF),
    border = Color(0xFFE4DDD0),
    borderSubtle = Color(0xFFEDE7DC),
    text = Color(0xFF1E231F),
    muted = Color(0xFF646860),
    tertiary = Color(0xFF9B958A),
    accent = Color(0xFF2F6B4F),
    accentSoft = Color(0xFFE2EDE5),
    ink = Color(0xFF1E231F),
    inkSoft = Color(0xFF2D332F),
    activity = Color(0xFFC9612A),
    activitySoft = Color(0xFFF9E9DC),
    danger = Color(0xFFC8372D),
    success = Color(0xFF2E9C63),
    warning = Color(0xFFB7791F),
    userBubble = Color(0xFFD3E6DA),
    codeBg = Color(0xFFF1ECE3),
    isDark = false,
)

internal val DarkConsoleColors = ConsoleThemeColors(
    bg = Color(0xFF1C1A16),
    panel = Color(0xFF2C2823),
    elevated = Color(0xFF38332C),
    border = Color(0xFF4A453E),
    borderSubtle = Color(0x33F4F1EA),
    text = Color(0xFFF4F1EA),
    muted = Color(0xFFA8A194),
    tertiary = Color(0xFFC4BBAE),
    accent = Color(0xFF8FCBAB),
    accentSoft = Color(0xFF243E32),
    ink = Color(0xFFF4F1EA),
    inkSoft = Color(0xFF4E6256),
    activity = Color(0xFFE08A4A),
    activitySoft = Color(0xFF3A2A22),
    danger = Color(0xFFE7B0A4),
    success = Color(0xFF3CB371),
    warning = Color(0xFFE6B655),
    userBubble = Color(0xFF2A4638),
    codeBg = Color(0xFF161410),
    isDark = true,
)

internal val LocalConsoleColors = staticCompositionLocalOf { LightConsoleColors }

/** Theme-aware colors inside composables. */
internal val ConsoleColors: ConsoleThemeColors
    @Composable
    @ReadOnlyComposable
    get() = LocalConsoleColors.current

/** Shared type scale; prefer these over ad-hoc fontSize literals in new UI. */
internal object ConsoleType {
    val hero: TextStyle = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
    val panelTitle: TextStyle = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    val body: TextStyle = TextStyle(
        fontSize = 14.sp,
        fontWeight = FontWeight.Normal,
        lineHeight = 20.sp,
    )
    val meta: TextStyle = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium)
    val bodySmall: TextStyle = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Normal)

    /** Uppercase transform is applied by the call site. */
    val label: TextStyle = TextStyle(
        fontSize = 11.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.8.sp,
    )
    val code: TextStyle = TextStyle(
        fontSize = 13.sp,
        fontFamily = FontFamily.Monospace,
        lineHeight = 18.sp,
    )
}

internal object Dimens {
    val spaceXxs: Dp = 2.dp
    val spaceXs: Dp = 4.dp
    val spaceXsMd: Dp = 6.dp
    val spaceSm: Dp = 8.dp
    val spaceMd: Dp = 12.dp
    val spaceLg: Dp = 16.dp
    val spaceXl: Dp = 24.dp
    val radiusSm: Dp = 6.dp
    val radiusMd: Dp = 10.dp
    val radiusLg: Dp = 14.dp
    val radiusFull: Dp = 999.dp
    val panelPadding: Dp = 12.dp
    val toggleHeight: Dp = 44.dp
    /** Wide enough for reliable finger/adb center taps on large tablet displays. */
    val toggleMinWidth: Dp = 88.dp
}

internal typealias ProviderFetchAction =
    (String, ModelProvider, ProviderEndpoint, String, String, String, (Result<List<String>>) -> Unit) -> Unit

internal fun consoleColors(mode: ConsoleAppearance.Mode, systemDark: Boolean): ConsoleThemeColors = when (mode) {
    ConsoleAppearance.Mode.LIGHT -> LightConsoleColors
    ConsoleAppearance.Mode.DARK -> DarkConsoleColors
    ConsoleAppearance.Mode.SYSTEM -> if (systemDark) DarkConsoleColors else LightConsoleColors
}

@Composable
internal fun ConsoleTheme(content: @Composable () -> Unit) {
    val colors = consoleColors(ConsoleAppearance.current, isSystemInDarkTheme())
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val argb = colors.bg.toArgb()
            window.statusBarColor = argb
            window.setBackgroundDrawable(ColorDrawable(argb))
            WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = !colors.isDark
        }
    }
    CompositionLocalProvider(LocalConsoleColors provides colors) {
        MaterialTheme(colorScheme = materialColors(colors), typography = ConsoleTypography, content = content)
    }
}

/** Material's own components (switches, sheets, dialogs) in [colors]: the console's, or the phone's own. */
internal fun materialColors(colors: ConsoleThemeColors): ColorScheme = if (colors.isDark) {
    darkColorScheme(
        primary = colors.accent,
        secondary = colors.activity,
        surface = colors.panel,
        background = colors.bg,
        onPrimary = colors.bg,
        onSurface = colors.text,
        onBackground = colors.text,
        error = colors.danger,
        outline = colors.border,
    )
} else {
    lightColorScheme(
        primary = colors.accent,
        secondary = colors.activity,
        surface = colors.panel,
        background = colors.bg,
        onPrimary = Color.White,
        onSurface = colors.text,
        onBackground = colors.text,
        error = colors.danger,
        outline = colors.border,
    )
}

/** MaterialTheme default text styles mapped onto the shared type scale. */
private val ConsoleTypography = Typography(
    titleLarge = ConsoleType.hero,
    titleMedium = ConsoleType.panelTitle,
    bodyLarge = ConsoleType.body,
    bodyMedium = ConsoleType.meta,
    bodySmall = ConsoleType.label,
    labelMedium = ConsoleType.meta,
    labelSmall = ConsoleType.label,
)

/** Outlined text field skin on Debug tokens; shared by composer and settings forms. */
@Composable
internal fun outlinedTextFieldColors(): TextFieldColors {
    val colors = ConsoleColors
    return OutlinedTextFieldDefaults.colors(
        focusedBorderColor = colors.accent.copy(alpha = FOCUSED_FIELD_BORDER_ALPHA),
        unfocusedBorderColor = colors.borderSubtle,
        focusedContainerColor = colors.panel.copy(alpha = FIELD_CONTAINER_ALPHA),
        unfocusedContainerColor = colors.panel.copy(alpha = FIELD_CONTAINER_ALPHA),
        cursorColor = colors.accent,
        focusedTextColor = colors.text,
        unfocusedTextColor = colors.text,
        focusedPlaceholderColor = colors.muted,
        unfocusedPlaceholderColor = colors.muted,
    )
}

/** Switch skin on Debug tokens: accent track when checked, quiet border/muted when off. */
@Composable
internal fun switchColors(): SwitchColors {
    val colors = ConsoleColors
    return SwitchDefaults.colors(
        checkedThumbColor = colors.bg,
        checkedTrackColor = colors.accent,
        checkedBorderColor = Color.Transparent,
        uncheckedThumbColor = colors.muted,
        uncheckedTrackColor = colors.elevated,
        uncheckedBorderColor = colors.border,
    )
}

/** AlertDialog skin on Debug tokens: elevated container, token-driven title/text colors. */
@Composable
internal fun BothyAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: @Composable (() -> Unit)? = null,
    title: @Composable (() -> Unit)? = null,
    text: @Composable (() -> Unit)? = null,
) {
    val colors = ConsoleColors
    AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = confirmButton,
        modifier = modifier,
        dismissButton = dismissButton,
        title = title,
        text = text,
        containerColor = colors.elevated,
        titleContentColor = colors.text,
        textContentColor = colors.muted,
    )
}

private const val FIELD_CONTAINER_ALPHA = 0.42f
private const val FOCUSED_FIELD_BORDER_ALPHA = 0.65f

internal data class ConsoleActions(
    val submit: (String) -> Unit,
    val steer: (String) -> Unit,
    val approveConfirmation: (String) -> Unit,
    val denyConfirmation: (String) -> Unit,
    val selectConfirmationMode: (ConfirmationMode) -> Unit,
    val stop: () -> Unit,
    val newSession: () -> Unit,
    val selectSession: (String) -> Unit,
    val deleteSession: (String) -> Unit,
    /** Wipe sessions, workspace memory, and local runtime evidence (not provider config). */
    val clearRuntimeData: () -> Unit,
    /** 设置 → 记忆's 清除记忆和对话记录: [clearRuntimeData] and the user memories, then whether all of it went. */
    val clearMemoriesAndRuntimeData: (done: (Boolean) -> Unit) -> Unit = { done -> done(false) },
    val selectProvider: (ModelProvider) -> Unit,
    val selectProfile: (String) -> Unit,
    val setManualProfileEnabled: (Boolean) -> Unit,
    val selectModel: (String) -> Unit,
    val selectVariant: (String) -> Unit,
    val toggleStream: () -> Unit,
    val selectBackend: (Boolean) -> Unit,
    val reloadConfig: () -> Unit,
    /** Saves the current profile's connection (provider, key, model, base URL, endpoint), then gives why it was refused or null. */
    val saveConfig: (ModelProvider, String, String, String, ProviderEndpoint, (Finding?) -> Unit) -> Unit,
    /** Saves a new profile as filled in, then gives its id. */
    val saveNewProfile: (ProviderCreateParams, (String) -> Unit) -> Unit,
    val deleteProfile: (String) -> Unit,
    val fetchModels: ProviderFetchAction,
    val saveProviderModels: (ProviderEditState, List<String>) -> Unit,
    /** Opens a folded item, or folds an open one, for this person ([isFolded] tells which it is now). */
    val toggleItem: (ConversationItem) -> Unit,
    val isFolded: (ConversationItem) -> Boolean = { it.foldedByDefault },
    val setMcpProviderEnabled: (String, Boolean) -> Unit,
    /** Adds or edits a configured MCP server (设置 → 连接 → MCP), then gives a validation error or null. */
    val saveMcpServer: (McpServerDraft, (String?) -> Unit) -> Unit = { _, done -> done(null) },
    val deleteMcpServer: (String) -> Unit = {},
    val setA2aProfileEnabled: (String, Boolean) -> Unit,
    /** Persists a user A2A profile (label, moduleId, endpoint, allowLoopback), then gives a validation error or null. */
    val saveA2aProfile: (A2aProfileDraft, (String?) -> Unit) -> Unit,
    val deleteA2aProfile: (String) -> Unit,
    val pickSafWorkspace: () -> Unit,
    val clearSafWorkspace: () -> Unit,
    val openOverlay: () -> Unit,
    /** Opens a fullscreen WebView preview for an in-memory HTML page (title + source). */
    val openHtmlViewer: (String, String) -> Unit,
    /** Grouped so the read-only Trajectory view does not keep widening this constructor. */
    val trajectory: TrajectoryActions = TrajectoryActions(),
    val answerQuestion: (UserQuestion, String) -> Unit = { _, _ -> },
    /** 计划: pauses or resumes a plan. */
    val setPlanEnabled: (String, Boolean) -> Unit = { _, _ -> },
    val deletePlan: (String) -> Unit = {},
    /** 设置 → 语音唤醒: saved, then applied at once. */
    val setWakeWord: (Boolean) -> Unit = {},
    /** 设置 → 通用 → 会话. */
    val setSessionPolicy: (SessionPolicy) -> Unit = {},
    /** The conversations a limit deletes if confirmed now, as the server lists them; answered on the main thread. */
    val previewSessionLimit: (SessionPolicy, (SessionLimitPreview) -> Unit) -> Unit = { _, _ -> },
    /** Saves a confirmed limit and deletes what its preview listed, and nothing else; the preview's token goes with it. */
    val confirmSessionLimit: (SessionPolicy, SessionLimitPreview) -> Unit = { _, _ -> },
    /** Prepend an older page to the named thread; completion is false when the person may retry. */
    val loadOlder: (String, Long, (Boolean) -> Unit) -> Unit = { _, _, done -> done(false) },
)

internal data class TrajectoryActions(
    val refresh: () -> Unit = {},
    val loadOlderRuns: () -> Unit = {},
    val loadRun: (String) -> Unit = {},
)
