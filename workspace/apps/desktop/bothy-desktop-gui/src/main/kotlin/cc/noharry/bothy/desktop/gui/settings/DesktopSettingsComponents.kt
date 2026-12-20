package cc.noharry.bothy.desktop.gui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.defaultScrollbarStyle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.bothy.ui.design.BothyColors
import cc.noharry.bothy.ui.design.LocalBothyColors

/** Thin macOS-style scrollbar matching the rest of Bothy Desktop GUI. */
@Composable
internal fun desktopSettingsScrollbarStyle(colors: BothyColors = LocalBothyColors.current): ScrollbarStyle =
    defaultScrollbarStyle().copy(
        minimalHeight = 24.dp,
        thickness = 6.dp,
        shape = RoundedCornerShape(3.dp),
        hoverDurationMillis = 200,
        unhoverColor = colors.muted.copy(alpha = 0.25f),
        hoverColor = colors.muted.copy(alpha = 0.55f),
    )

/** Vertically scrollable settings pane (`maxWidth = 680.dp`) with docked right-edge [VerticalScrollbar]. */
@Composable
internal fun DesktopSettingsScrollContainer(
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    contentPadding: PaddingValues = PaddingValues(horizontal = 36.dp, vertical = 28.dp),
    verticalSpacing: Arrangement.Vertical = Arrangement.spacedBy(20.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val style = desktopSettingsScrollbarStyle()
    Box(modifier = modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(contentPadding),
            horizontalAlignment = Alignment.Start,
        ) {
            Column(
                modifier = Modifier.widthIn(max = 680.dp).fillMaxWidth(),
                verticalArrangement = verticalSpacing,
                content = content,
            )
        }
        VerticalScrollbar(
            adapter = rememberScrollbarAdapter(scrollState),
            style = style,
            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical = 8.dp, horizontal = 3.dp),
        )
    }
}

/** Crisp `22.sp` heading + 1-line `13.sp` muted subtitle with right clearance for the modal `×` button. */
@Composable
internal fun DesktopSettingsPageHeader(
    title: String,
    subtitle: String? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = LocalBothyColors.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(end = 28.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = title,
                fontSize = 22.sp,
                lineHeight = 28.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = colors.muted,
                )
            }
        }
        trailing?.invoke()
    }
}

/** Section subheading rendered above a hairline-divided group of setting rows. */
@Composable
internal fun DesktopSettingsSectionLabel(
    text: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
) {
    val colors = LocalBothyColors.current
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = text,
            fontSize = 13.5.sp,
            lineHeight = 18.sp,
            fontWeight = FontWeight.SemiBold,
            color = colors.text,
        )
        if (!subtitle.isNullOrBlank()) {
            Text(text = subtitle, fontSize = 12.sp, lineHeight = 16.sp, color = colors.muted)
        }
    }
}

/**
 * Clean hairline-divided setting row matching Antigravity & Codex desktop settings:
 * `14.sp` Medium title + `12.5.sp` muted description on left, compact control on right.
 */
@Composable
internal fun DesktopHairlineSettingRow(
    title: String,
    subtitle: String? = null,
    showTopDivider: Boolean = true,
    modifier: Modifier = Modifier,
    trailing: @Composable () -> Unit,
) {
    val colors = LocalBothyColors.current
    Column(modifier = modifier.fillMaxWidth()) {
        if (showTopDivider) {
            HorizontalDivider(thickness = 1.dp, color = colors.borderSubtle)
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 15.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(text = title, fontSize = 14.sp, lineHeight = 19.sp, fontWeight = FontWeight.Medium, color = colors.text)
                if (!subtitle.isNullOrBlank()) {
                    Text(text = subtitle, fontSize = 12.5.sp, lineHeight = 17.sp, color = colors.muted)
                }
            }
            trailing()
        }
    }
}

/** Calm desktop surface card (`12.dp` radius, subtle hairline border) for expandable editors. */
@Composable
internal fun DesktopSettingsCard(
    modifier: Modifier = Modifier,
    containerColor: Color = LocalBothyColors.current.elevated,
    borderColor: Color = LocalBothyColors.current.borderSubtle,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(contentPadding), content = content)
    }
}

/** Compact desktop button supporting primary, tonal, ghost, and danger visual styles. */
@Composable
internal fun DesktopActionButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    primary: Boolean = false,
    danger: Boolean = false,
    subtle: Boolean = false,
) {
    val colors = LocalBothyColors.current
    val (bg, fg, border) = actionButtonPalette(colors, enabled, primary, danger, subtle)
    val shape = RoundedCornerShape(8.dp)
    Surface(
        modifier = modifier.clip(shape).clickable(enabled = enabled, onClick = onClick),
        shape = shape,
        color = bg,
        border = border?.let { BorderStroke(1.dp, it) },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(14.dp))
            }
            Text(
                text = label,
                fontSize = 12.5.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.Medium,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun actionButtonPalette(
    colors: BothyColors,
    enabled: Boolean,
    primary: Boolean,
    danger: Boolean,
    subtle: Boolean,
): Triple<Color, Color, Color?> = when {
    !enabled -> Triple(colors.panel, colors.tertiary, colors.borderSubtle)
    primary -> Triple(colors.accent, if (colors.isDark) Color(0xFF062115) else Color.White, null)
    danger -> Triple(colors.danger.copy(alpha = 0.12f), colors.danger, colors.danger.copy(alpha = 0.30f))
    subtle -> Triple(Color.Transparent, colors.muted, null)
    else -> Triple(colors.panel, colors.text, colors.border)
}

/** Sleek pill-shaped segmented control (`Enter | Cmd+Enter` aesthetic from Reference 1). */
@Composable
internal fun <T> DesktopSegmentedControl(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = LocalBothyColors.current
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(999.dp),
        color = colors.panel,
        border = BorderStroke(1.dp, colors.borderSubtle),
    ) {
        Row(
            modifier = Modifier.padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            options.forEach { (value, label) ->
                DesktopSegmentedItem(
                    label = label,
                    isSelected = value == selected,
                    enabled = enabled,
                    onClick = { onSelect(value) },
                )
            }
        }
    }
}

@Composable
private fun DesktopSegmentedItem(
    label: String,
    isSelected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val shape = RoundedCornerShape(999.dp)
    val bg = if (isSelected) colors.elevated else Color.Transparent
    val fg = when {
        !enabled -> colors.tertiary
        isSelected -> colors.text
        else -> colors.muted
    }
    Surface(
        modifier = Modifier.clip(shape).clickable(enabled = enabled, onClick = onClick),
        shape = shape,
        color = bg,
        border = if (isSelected) BorderStroke(1.dp, colors.border) else null,
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
            color = fg,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
        )
    }
}

/** Compact single-line desktop input field with subtle focus border, optional masking, and inline error. */
@Composable
internal fun DesktopTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    label: String? = null,
    supportingText: String? = null,
    isError: Boolean = false,
    enabled: Boolean = true,
    monospace: Boolean = false,
    secret: Boolean = false,
    leadingIcon: ImageVector? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    onDone: (() -> Unit)? = null,
) {
    val colors = LocalBothyColors.current
    var focused by remember { mutableStateOf(false) }
    val borderColor = when {
        isError -> colors.danger
        focused -> colors.accent
        else -> colors.border
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (!label.isNullOrBlank()) {
            Text(text = label, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = colors.muted)
        }
        DesktopTextFieldBox(
            value = value,
            onValueChange = onValueChange,
            placeholder = placeholder,
            borderColor = borderColor,
            enabled = enabled,
            monospace = monospace,
            secret = secret,
            leadingIcon = leadingIcon,
            keyboardOptions = keyboardOptions,
            onDone = onDone,
            onFocusChanged = { focused = it },
        )
        if (!supportingText.isNullOrBlank()) {
            Text(
                text = supportingText,
                fontSize = 11.5.sp,
                lineHeight = 15.sp,
                color = if (isError) colors.danger else colors.tertiary,
            )
        }
    }
}

@Composable
private fun DesktopTextFieldBox(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    borderColor: Color,
    enabled: Boolean,
    monospace: Boolean,
    secret: Boolean,
    leadingIcon: ImageVector?,
    keyboardOptions: KeyboardOptions,
    onDone: (() -> Unit)?,
    onFocusChanged: (Boolean) -> Unit,
) {
    val colors = LocalBothyColors.current
    val textStyle = MaterialTheme.typography.bodySmall.copy(
        fontSize = 13.sp,
        fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
        color = if (enabled) colors.text else colors.muted,
    )
    Surface(
        modifier = Modifier.fillMaxWidth().height(34.dp),
        shape = RoundedCornerShape(8.dp),
        color = if (enabled) colors.bg else colors.panel,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            leadingIcon?.let { Icon(it, contentDescription = null, tint = colors.tertiary, modifier = Modifier.size(14.dp)) }
            DesktopSingleLineField(
                value, onValueChange, placeholder, textStyle, enabled, secret, keyboardOptions, onDone, onFocusChanged,
                Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun DesktopSingleLineField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    textStyle: TextStyle,
    enabled: Boolean,
    secret: Boolean,
    keyboardOptions: KeyboardOptions,
    onDone: (() -> Unit)?,
    onFocusChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val fieldState = rememberSyncedTextFieldState(value, onValueChange)
    val actionHandler = onDone?.let { handler -> KeyboardActionHandler { handler() } }
    val fieldMod = Modifier.fillMaxWidth().onFocusChanged { onFocusChanged(it.isFocused) }

    Box(modifier = modifier, contentAlignment = Alignment.CenterStart) {
        if (fieldState.text.isEmpty()) {
            Text(placeholder, style = textStyle.copy(color = colors.tertiary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (secret) {
            BasicSecureTextField(
                state = fieldState,
                enabled = enabled,
                textStyle = textStyle,
                cursorBrush = SolidColor(colors.accent),
                textObfuscationMode = TextObfuscationMode.Hidden,
                keyboardOptions = keyboardOptions,
                onKeyboardAction = actionHandler,
                modifier = fieldMod,
            )
        } else {
            BasicTextField(
                state = fieldState,
                enabled = enabled,
                lineLimits = TextFieldLineLimits.SingleLine,
                textStyle = textStyle,
                cursorBrush = SolidColor(colors.accent),
                keyboardOptions = keyboardOptions,
                onKeyboardAction = actionHandler,
                modifier = fieldMod,
            )
        }
    }
}

@Composable
internal fun rememberSyncedTextFieldState(
    value: String,
    onValueChange: (String) -> Unit,
): TextFieldState {
    val fieldState = rememberTextFieldState(initialText = value)
    val latestValue by rememberUpdatedState(value)
    val latestOnChange by rememberUpdatedState(onValueChange)
    LaunchedEffect(value) {
        if (fieldState.text.toString() != value) fieldState.setTextAndPlaceCursorAtEnd(value)
    }
    LaunchedEffect(fieldState) {
        snapshotFlow { fieldState.text.toString() }.collect { next ->
            if (next != latestValue) latestOnChange(next)
        }
    }
    return fieldState
}

/** Inline subtle status or error banner shown inside a settings pane. */
@Composable
internal fun DesktopFeedbackStrip(
    message: String,
    isError: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val bg = if (isError) colors.danger.copy(alpha = 0.10f) else colors.accentSoft.copy(alpha = 0.65f)
    val fg = if (isError) colors.danger else colors.accent
    val border = if (isError) colors.danger.copy(alpha = 0.30f) else colors.accent.copy(alpha = 0.25f)
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        color = bg,
        border = BorderStroke(1.dp, border),
    ) {
        Text(
            text = message,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            color = fg,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

/** Compact neutral or accent metadata tag pill (e.g., protocol, `128k`, `Vision`, `Reasoning`). */
@Composable
internal fun DesktopMetaBadge(
    text: String,
    modifier: Modifier = Modifier,
    accent: Boolean = false,
) {
    val colors = LocalBothyColors.current
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(6.dp),
        color = if (accent) colors.accentSoft.copy(alpha = 0.7f) else colors.panel,
        border = BorderStroke(1.dp, if (accent) colors.accent.copy(alpha = 0.25f) else colors.borderSubtle),
    ) {
        Text(
            text = text,
            fontSize = 11.sp,
            lineHeight = 14.sp,
            fontWeight = FontWeight.Medium,
            color = if (accent) colors.accent else colors.muted,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

/** Compact desktop-density toggle switch (`34.dp x 19.dp`) with accessible [Role.Switch] semantics. */
@Composable
internal fun DesktopToggleSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = LocalBothyColors.current
    val trackColor = when {
        !enabled -> colors.borderSubtle
        checked -> colors.accent
        else -> colors.border
    }
    val thumbColor = when {
        !enabled -> colors.panel
        checked && colors.isDark -> Color(0xFF062115)
        else -> Color.White
    }
    Box(
        modifier = modifier
            .width(34.dp)
            .height(19.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(trackColor)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(2.dp),
        contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        Box(
            modifier = Modifier
                .size(15.dp)
                .clip(CircleShape)
                .background(thumbColor),
        )
    }
}
