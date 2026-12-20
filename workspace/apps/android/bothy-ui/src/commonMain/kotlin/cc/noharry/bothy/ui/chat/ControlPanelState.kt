package cc.noharry.bothy.ui.chat

import cc.noharry.agent.appserver.protocol.view.ChoiceOffer
import cc.noharry.agent.appserver.protocol.view.Control
import cc.noharry.agent.appserver.protocol.view.SliderOffer
import cc.noharry.agent.appserver.protocol.view.SwitchOffer
import kotlin.math.abs
import kotlin.math.roundToInt

/** Reconciled interactive state for one `Offer.controls` panel across recompositions. */
internal data class ControlPanelSnapshot(
    val controlKeys: List<String> = emptyList(),
    val valuesByKey: Map<String, Any> = emptyMap(),
    val editedKeys: Set<String> = emptySet(),
    val choiceLabelsByKey: Map<String, List<String>> = emptyMap(),
) {
    fun orderedValues(controls: List<Control>): List<Any> = controls.mapIndexed { index, control ->
        val key = controlKeys.getOrNull(index)
        (key?.let { valuesByKey[it] }) ?: defaultControlValue(control)
    }

    fun withEditedValue(key: String, value: Any): ControlPanelSnapshot = copy(
        valuesByKey = valuesByKey + (key to value),
        editedKeys = editedKeys + key,
    )
}

internal fun reconcileControlPanelState(
    previous: ControlPanelSnapshot,
    controls: List<Control>,
): ControlPanelSnapshot {
    val keys = buildStableControlKeys(controls)
    val activeKeySet = keys.toSet()
    val nextEdited = previous.editedKeys.filterTo(mutableSetOf()) { it in activeKeySet }
    val nextValues = linkedMapOf<String, Any>()
    val nextChoiceLabels = linkedMapOf<String, List<String>>()

    controls.forEachIndexed { index, control ->
        val key = keys[index]
        val isEdited = key in nextEdited
        val resolved = reconcileSingleControl(
            control = control,
            existing = previous.valuesByKey[key],
            previousLabels = previous.choiceLabelsByKey[key],
            isEdited = isEdited,
        )
        if (resolved.resetEdited) nextEdited.remove(key)
        nextValues[key] = resolved.value
        if (control is ChoiceOffer) {
            nextChoiceLabels[key] = control.options.map { it.label }
        }
    }
    return ControlPanelSnapshot(
        controlKeys = keys,
        valuesByKey = nextValues,
        editedKeys = nextEdited,
        choiceLabelsByKey = nextChoiceLabels,
    )
}

internal fun buildStableControlKeys(controls: List<Control>): List<String> {
    val counts = mutableMapOf<String, Int>()
    return controls.map { control ->
        val kind = when (control) {
            is SliderOffer -> "slider"
            is SwitchOffer -> "switch"
            is ChoiceOffer -> "choice"
        }
        val base = "$kind:${control.label}"
        val occ = counts[base] ?: 0
        counts[base] = occ + 1
        "$base#$occ"
    }
}

internal fun defaultControlValue(control: Control): Any = when (control) {
    is SliderOffer -> snapSliderValue(control, control.value)
    is SwitchOffer -> control.value
    is ChoiceOffer -> sanitizedDefaultChoice(control)
}

internal fun snapSliderValue(control: SliderOffer, raw: Double): Double {
    val clamped = if (raw.isFinite()) raw.coerceIn(control.min, control.max) else control.min
    return control.snap(clamped) ?: clamped
}

/**
 * Converts a [SliderOffer]'s step grid into Compose Material3 `Slider(steps = ...)` count
 * (number of intermediate snap points between `min` and `max`), or `0` for continuous mode.
 */
internal fun composeSliderSteps(control: SliderOffer): Int {
    if (control.step <= 0.0 || control.max <= control.min) return 0
    val rawDivisions = (control.max - control.min) / control.step
    if (!rawDivisions.isFinite()) return 0
    val rounded = rawDivisions.roundToInt()
    val valid = rounded in 2..200 && abs(rawDivisions - rounded) < 1e-6
    return if (valid) rounded - 1 else 0
}

private data class ReconciledControlValue(
    val value: Any,
    val resetEdited: Boolean = false,
)

private fun reconcileSingleControl(
    control: Control,
    existing: Any?,
    previousLabels: List<String>?,
    isEdited: Boolean,
): ReconciledControlValue {
    if (!isEdited) return ReconciledControlValue(defaultControlValue(control))
    return when (control) {
        is SliderOffer -> {
            if (existing is Double && existing.isFinite()) {
                ReconciledControlValue(snapSliderValue(control, existing))
            } else {
                ReconciledControlValue(snapSliderValue(control, control.value), resetEdited = true)
            }
        }
        is SwitchOffer -> {
            if (existing is Boolean) ReconciledControlValue(existing)
            else ReconciledControlValue(control.value, resetEdited = true)
        }
        is ChoiceOffer -> {
            val mapped = remapEditedChoice(control, existing, previousLabels)
            if (mapped != null) ReconciledControlValue(mapped)
            else ReconciledControlValue(sanitizedDefaultChoice(control), resetEdited = true)
        }
    }
}

private fun sanitizedDefaultChoice(control: ChoiceOffer): List<Int> {
    val valid = control.value.filter { it in control.options.indices }.distinct().sorted()
    return if (!control.multiple && valid.size > 1) listOf(valid.first()) else valid
}

private fun remapEditedChoice(
    control: ChoiceOffer,
    existing: Any?,
    previousLabels: List<String>?,
): List<Int>? {
    val indices = (existing as? List<*>)?.mapNotNull { it as? Int } ?: return null
    if (previousLabels == null) return null
    val newLabels = control.options.map { it.label }
    if (indices.isEmpty()) {
        return if (control.multiple && previousLabels == newLabels) emptyList() else null
    }
    val oldCounts = previousLabels.groupingBy { it }.eachCount()
    val newCounts = newLabels.groupingBy { it }.eachCount()
    val newIndexByLabel = newLabels.withIndex().associate { (idx, label) -> label to idx }
    val mapped = mutableSetOf<Int>()
    for (oldIdx in indices) {
        val label = previousLabels.getOrNull(oldIdx) ?: return null
        if (oldCounts[label] != 1 || newCounts[label] != 1) return null
        mapped += newIndexByLabel[label] ?: return null
    }
    val sorted = mapped.sorted()
    if (sorted.isEmpty()) return null
    return if (control.multiple) sorted else listOf(sorted.first())
}
