package cc.noharry.bothy.ui.interactions

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.agent.appserver.protocol.InteractionFieldKind
import cc.noharry.agent.appserver.protocol.InteractionFieldSpec
import cc.noharry.agent.appserver.protocol.InteractionRequest
import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import cc.noharry.bothy.ui.platform.rememberCopyToClipboard
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** Mutable form state for an [InteractionRequest] preserving user entries across failed submits. */
internal class ElicitationFormState(fields: List<InteractionFieldSpec>) {
    val textValues = mutableStateMapOf<String, String>()
    val boolValues = mutableStateMapOf<String, Boolean>()
    val enumValues = mutableStateMapOf<String, String?>()
    val errors = mutableStateMapOf<String, String?>()

    init {
        for (field in fields) {
            when (field.kind) {
                InteractionFieldKind.BOOLEAN -> boolValues[field.name] = field.defaultValue?.booleanOrNull == true
                InteractionFieldKind.ENUM -> {
                    val def = field.defaultValue?.contentOrNull
                    enumValues[field.name] = if (def != null && def in field.options) def else field.options.firstOrNull()
                }
                InteractionFieldKind.STRING,
                InteractionFieldKind.INTEGER,
                InteractionFieldKind.NUMBER,
                -> textValues[field.name] = field.defaultValue?.contentOrNull.orEmpty()
            }
        }
    }

    fun validateAll(fields: List<InteractionFieldSpec>, strings: AppStrings): Boolean {
        errors.clear()
        var valid = true
        for (field in fields) {
            val error = validateField(field, strings)
            if (error != null) {
                errors[field.name] = error
                valid = false
            }
        }
        return valid
    }

    fun buildPayload(fields: List<InteractionFieldSpec>): Map<String, JsonElement> = buildMap {
        for (field in fields) {
            encodeField(field)?.let { put(field.name, it) }
        }
    }

    private fun validateField(field: InteractionFieldSpec, strings: AppStrings): String? = when (field.kind) {
        InteractionFieldKind.BOOLEAN -> null
        InteractionFieldKind.ENUM -> {
            val selected = enumValues[field.name]
            if (field.required && selected.isNullOrEmpty()) strings.fieldRequiredError else null
        }
        InteractionFieldKind.STRING,
        InteractionFieldKind.INTEGER,
        InteractionFieldKind.NUMBER,
        -> validateElicitationText(field, textValues[field.name].orEmpty(), strings)
    }

    private fun encodeField(field: InteractionFieldSpec): JsonElement? = when (field.kind) {
        InteractionFieldKind.BOOLEAN -> JsonPrimitive(boolValues[field.name] ?: false)
        InteractionFieldKind.ENUM -> enumValues[field.name]?.let { JsonPrimitive(it) }
        InteractionFieldKind.INTEGER -> textValues[field.name].orEmpty().trim().toLongOrNull()?.let { JsonPrimitive(it) }
        InteractionFieldKind.NUMBER -> textValues[field.name].orEmpty().trim().toDoubleOrNull()
            ?.takeIf { it.isFinite() }?.let { JsonPrimitive(it) }
        InteractionFieldKind.STRING -> {
            val raw = textValues[field.name].orEmpty()
            if (raw.isNotEmpty() || field.required) JsonPrimitive(raw) else null
        }
    }
}

/** Validates one string, integer, or finite floating-point elicitation field against schema bounds. */
fun validateElicitationText(
    field: InteractionFieldSpec,
    raw: String,
    strings: AppStrings,
): String? {
    val trimmed = raw.trim()
    if (field.required && trimmed.isEmpty()) return strings.fieldRequiredError
    if (trimmed.isEmpty()) return null
    return when (field.kind) {
        InteractionFieldKind.INTEGER -> validateInteger(field, trimmed, strings)
        InteractionFieldKind.NUMBER -> validateNumber(field, trimmed, strings)
        InteractionFieldKind.STRING -> validateStringBounds(field, raw)
        InteractionFieldKind.BOOLEAN, InteractionFieldKind.ENUM -> null
    }
}

private fun validateInteger(field: InteractionFieldSpec, trimmed: String, strings: AppStrings): String? {
    val parsed = trimmed.toLongOrNull() ?: return strings.fieldInvalidIntError
    if (field.minimum != null && parsed.toDouble() < field.minimum!!) return ">= ${field.minimum}"
    if (field.maximum != null && parsed.toDouble() > field.maximum!!) return "<= ${field.maximum}"
    return null
}

private fun validateNumber(field: InteractionFieldSpec, trimmed: String, strings: AppStrings): String? {
    val parsed = trimmed.toDoubleOrNull()
    if (parsed == null || !parsed.isFinite()) return strings.fieldInvalidNumberError
    if (field.minimum != null && parsed < field.minimum!!) return ">= ${field.minimum}"
    if (field.maximum != null && parsed > field.maximum!!) return "<= ${field.maximum}"
    return null
}

private fun validateStringBounds(field: InteractionFieldSpec, raw: String): String? {
    val minLen = field.minLength
    if (minLen != null && raw.length < minLen) return ">= $minLen chars"
    val maxLen = field.maxLength
    if (maxLen != null && raw.length > maxLen) return "<= $maxLen chars"
    return null
}

internal fun InteractionFieldSpec.displayLabel(): String = title.trim().ifEmpty { name }

@Composable
internal fun ElicitationUrlBody(request: InteractionRequest) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val copyToClipboard = rememberCopyToClipboard()
    val url = request.url.orEmpty()
    var copied by remember(url) { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxWidth()) {
        Text(text = strings.interactionUrlNotice, style = MaterialTheme.typography.bodySmall, color = colors.muted)
        Spacer(modifier = Modifier.height(8.dp))
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            color = colors.codeBg,
            border = BorderStroke(1.dp, colors.border),
        ) {
            Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                SelectionContainer(modifier = Modifier.weight(1f)) {
                    Text(
                        text = url,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
                        color = colors.text,
                    )
                }
                IconButton(
                    onClick = {
                        copyToClipboard(url)
                        copied = true
                    },
                    enabled = url.isNotEmpty(),
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = if (copied) strings.copied else strings.copy,
                        tint = if (copied) colors.accent else colors.muted,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
        if (copied) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(text = strings.copied, style = MaterialTheme.typography.labelSmall, color = colors.accent)
        }
    }
}

@Composable
internal fun ElicitationFieldRow(
    field: InteractionFieldSpec,
    formState: ElicitationFormState,
    enabled: Boolean,
) {
    Column(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        when (field.kind) {
            InteractionFieldKind.BOOLEAN -> BooleanFieldRow(field, formState, enabled)
            InteractionFieldKind.ENUM -> EnumFieldRow(field, formState, enabled)
            InteractionFieldKind.STRING,
            InteractionFieldKind.INTEGER,
            InteractionFieldKind.NUMBER,
            -> TextFieldRow(field, formState, enabled)
        }
    }
}

@Composable
private fun BooleanFieldRow(
    field: InteractionFieldSpec,
    formState: ElicitationFormState,
    enabled: Boolean,
) {
    val colors = LocalBothyColors.current
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = field.displayLabel(), style = MaterialTheme.typography.bodyMedium, color = colors.text)
            if (field.description.isNotEmpty()) {
                Text(text = field.description, style = MaterialTheme.typography.bodySmall, color = colors.muted)
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Switch(
            checked = formState.boolValues[field.name] ?: false,
            onCheckedChange = { formState.boolValues[field.name] = it },
            enabled = enabled,
        )
    }
}

@Composable
private fun EnumFieldRow(
    field: InteractionFieldSpec,
    formState: ElicitationFormState,
    enabled: Boolean,
) {
    var expanded by remember(field.name) { mutableStateOf(false) }
    val selected = formState.enumValues[field.name]
    val display = selected?.let { field.optionLabels[it] ?: it }.orEmpty()
    val error = formState.errors[field.name]
    val labelText = if (field.required) "${field.displayLabel()} *" else field.displayLabel()

    Box(modifier = Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = display,
            onValueChange = {},
            readOnly = true,
            enabled = enabled,
            isError = error != null,
            label = { Text(labelText) },
            supportingText = fieldSupportingText(error, field.description),
            trailingIcon = {
                Icon(
                    imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = null,
                )
            },
            modifier = Modifier.fillMaxWidth(),
        )
        Box(
            modifier = Modifier
                .matchParentSize()
                .clickable(enabled = enabled) { expanded = !expanded },
        )
        DropdownMenu(expanded = expanded && enabled, onDismissRequest = { expanded = false }) {
            field.options.forEach { option ->
                DropdownMenuItem(
                    text = { Text(field.optionLabels[option] ?: option) },
                    onClick = {
                        formState.enumValues[field.name] = option
                        formState.errors.remove(field.name)
                        expanded = false
                    },
                )
            }
        }
    }
}

@Suppress("DEPRECATION")
@Composable
private fun TextFieldRow(
    field: InteractionFieldSpec,
    formState: ElicitationFormState,
    enabled: Boolean,
) {
    val value = formState.textValues[field.name].orEmpty()
    val error = formState.errors[field.name]
    val labelText = if (field.required) "${field.displayLabel()} *" else field.displayLabel()
    val keyboardType = when (field.kind) {
        InteractionFieldKind.INTEGER -> KeyboardType.Number
        InteractionFieldKind.NUMBER -> KeyboardType.Decimal
        else -> KeyboardType.Text
    }
    OutlinedTextField(
        value = value,
        onValueChange = {
            formState.textValues[field.name] = it
            formState.errors.remove(field.name)
        },
        enabled = enabled,
        isError = error != null,
        singleLine = true,
        label = { Text(labelText) },
        supportingText = fieldSupportingText(error, field.description),
        visualTransformation = if (field.sensitive) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        modifier = Modifier.fillMaxWidth(),
    )
}

private fun fieldSupportingText(error: String?, description: String): (@Composable () -> Unit)? = when {
    error != null -> { { Text(error) } }
    description.isNotEmpty() -> { { Text(description) } }
    else -> null
}
