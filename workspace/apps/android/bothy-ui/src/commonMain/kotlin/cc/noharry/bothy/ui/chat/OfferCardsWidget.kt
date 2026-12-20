package cc.noharry.bothy.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Coffee
import androidx.compose.material.icons.outlined.Event
import androidx.compose.material.icons.outlined.Flight
import androidx.compose.material.icons.outlined.Hotel
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Restaurant
import androidx.compose.material.icons.outlined.Thermostat
import androidx.compose.material.icons.outlined.Train
import androidx.compose.material.icons.outlined.WaterDrop
import androidx.compose.material.icons.outlined.WbSunny
import androidx.compose.material.icons.rounded.AcUnit
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cc.noharry.agent.appserver.protocol.view.CardItem
import cc.noharry.agent.appserver.protocol.view.CardLayout
import cc.noharry.agent.appserver.protocol.view.CardProgress
import cc.noharry.agent.appserver.protocol.view.ChoiceOffer
import cc.noharry.agent.appserver.protocol.view.Control
import cc.noharry.agent.appserver.protocol.view.Offer
import cc.noharry.agent.appserver.protocol.view.SliderOffer
import cc.noharry.agent.appserver.protocol.view.SwitchOffer
import cc.noharry.agent.appserver.protocol.view.WidgetCard
import cc.noharry.bothy.client.protocol.OfferReplyFormatter
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.ui.design.BothyCard
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/**
 * Native Compose renderer for `CardsPlugin` offers: info cards ([WidgetCard]),
 * interactive control panels (`slider`, `switch`, `choice`), and tappable options.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OfferCardsWidget(
    store: BothyStore,
    offer: Offer,
    onSendText: suspend (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    val scope = rememberCoroutineScope()

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        offer.cards.forEach { card ->
            WidgetCardView(store = store, card = card)
        }
        if (offer.controls.isNotEmpty()) {
            key("${offer.sessionId}:${offer.turnId}:${offer.createdAtMillis}") {
                ControlPanelCard(
                    controls = offer.controls,
                    onConfirm = { text -> scope.launch { onSendText(text) } },
                )
            }
        }
        if (offer.options.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                offer.options.forEachIndexed { index, option ->
                    AssistChip(
                        onClick = {
                            val reply = OfferReplyFormatter.pickOption(index + 1, chinese = strings.isZh)
                            scope.launch { onSendText(reply) }
                        },
                        label = { Text("${index + 1}. ${option.label}") },
                    )
                }
            }
        }
    }
}

@Composable
private fun WidgetCardView(
    store: BothyStore,
    card: WidgetCard,
) {
    BothyCard(modifier = Modifier.fillMaxWidth()) {
        val imageRef = card.image
        if (!imageRef.isNullOrEmpty()) {
            SavedPictureCard(store = store, reference = imageRef, height = 160.dp)
            Spacer(modifier = Modifier.height(12.dp))
        }
        WidgetCardHeader(card = card)
        if (card.fields.isNotEmpty()) {
            Spacer(modifier = Modifier.height(12.dp))
            WidgetCardFields(fields = card.fields)
        }
        if (card.progress.isNotEmpty()) {
            Spacer(modifier = Modifier.height(12.dp))
            WidgetCardProgressList(progressList = card.progress)
        }
        if (card.items.isNotEmpty()) {
            Spacer(modifier = Modifier.height(12.dp))
            WidgetCardItemsSection(layout = card.layout, items = card.items)
        }
    }
}

@Composable
private fun WidgetCardHeader(card: WidgetCard) {
    val colors = LocalBothyColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
    ) {
        val iconName = card.icon
        if (!iconName.isNullOrEmpty()) {
            Icon(
                imageVector = cardIconFor(iconName),
                contentDescription = null,
                tint = colors.accent,
                modifier = Modifier.size(22.dp),
            )
            Spacer(modifier = Modifier.width(10.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(text = card.title, style = MaterialTheme.typography.titleMedium)
            val subtitle = card.subtitle
            if (!subtitle.isNullOrEmpty()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        val value = card.value
        if (!value.isNullOrEmpty()) {
            Text(
                text = value,
                style = MaterialTheme.typography.titleLarge,
                color = colors.accent,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WidgetCardFields(fields: List<Pair<String, String>>) {
    val colors = LocalBothyColors.current
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        fields.forEach { (label, value) ->
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = colors.panel,
            ) {
                Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                    Text(text = label, style = MaterialTheme.typography.labelSmall)
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = value,
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                    )
                }
            }
        }
    }
}

@Composable
private fun WidgetCardProgressList(progressList: List<CardProgress>) {
    val colors = LocalBothyColors.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        progressList.forEach { item ->
            val fraction = if (item.max > 0.0) {
                (item.value / item.max).toFloat().coerceIn(0f, 1f)
            } else {
                0f
            }
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = item.label,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = item.text ?: "${(fraction * 100f).roundToInt()}%",
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(6.dp)),
                color = colors.accent,
                trackColor = colors.panel,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WidgetCardItemsSection(
    layout: CardLayout,
    items: List<CardItem>,
) {
    if (layout == CardLayout.GRID || layout == CardLayout.STRIP) {
        val tileWidth = if (layout == CardLayout.STRIP) 96.dp else 148.dp
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items.forEach { item ->
                GridItemTile(item = item, width = tileWidth)
            }
        }
        return
    }
    ListItemsColumn(items = items)
}

@Composable
private fun GridItemTile(
    item: CardItem,
    width: androidx.compose.ui.unit.Dp,
) {
    val colors = LocalBothyColors.current
    Surface(
        modifier = Modifier.width(width),
        shape = RoundedCornerShape(12.dp),
        color = colors.panel,
        border = BorderStroke(1.dp, colors.borderSubtle),
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!item.value.isNullOrEmpty()) {
                Text(
                    text = item.value!!,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            if (!item.detail.isNullOrEmpty()) {
                Text(
                    text = item.detail!!,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun ListItemsColumn(items: List<CardItem>) {
    val colors = LocalBothyColors.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        var lastGroup: String? = null
        items.forEach { item ->
            val group = item.group
            if (!group.isNullOrEmpty() && group != lastGroup) {
                lastGroup = group
                Text(
                    text = group,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.accent,
                    modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
                )
            }
            CardListItemRow(item = item)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CardListItemRow(item: CardItem) {
    val colors = LocalBothyColors.current
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (!item.icon.isNullOrEmpty()) {
                Icon(
                    imageVector = cardIconFor(item.icon!!),
                    contentDescription = null,
                    tint = colors.muted,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(text = item.title, style = MaterialTheme.typography.bodyMedium)
                if (!item.detail.isNullOrEmpty()) {
                    Text(text = item.detail!!, style = MaterialTheme.typography.bodySmall)
                }
            }
            if (!item.value.isNullOrEmpty()) {
                Text(
                    text = item.value!!,
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.accent,
                )
            }
        }
        if (item.fields.isNotEmpty()) {
            FlowRow(
                modifier = Modifier.padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                item.fields.forEach { (k, v) ->
                    Text(text = "$k: $v", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun ControlPanelCard(
    controls: List<Control>,
    onConfirm: (String) -> Unit,
) {
    val strings = LocalAppStrings.current
    var lastControls by remember { mutableStateOf(controls) }
    var snapshot by remember { mutableStateOf(reconcileControlPanelState(ControlPanelSnapshot(), controls)) }
    if (lastControls != controls || snapshot.controlKeys.size != controls.size) {
        snapshot = reconcileControlPanelState(snapshot, controls)
        lastControls = controls
    }

    BothyCard(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(14.dp),
    ) {
        controls.forEachIndexed { index, control ->
            val controlKey = snapshot.controlKeys[index]
            key(controlKey) {
                OfferControlRow(
                    control = control,
                    value = snapshot.valuesByKey[controlKey] ?: defaultControlValue(control),
                    onValueChange = { next -> snapshot = snapshot.withEditedValue(controlKey, next) },
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            Button(
                onClick = {
                    val reply = OfferReplyFormatter.formatControlPanel(
                        controls = controls,
                        values = snapshot.orderedValues(controls),
                        chinese = strings.isZh,
                    )
                    if (reply.isNotEmpty()) onConfirm(reply)
                },
            ) {
                Text(strings.confirmControls)
            }
        }
    }
}

@Composable
private fun OfferControlRow(
    control: Control,
    value: Any,
    onValueChange: (Any) -> Unit,
) {
    when (control) {
        is SliderOffer -> SliderControlRow(control, value as? Double ?: control.value, onValueChange)
        is SwitchOffer -> SwitchControlRow(control, value as? Boolean ?: control.value, onValueChange)
        is ChoiceOffer -> ChoiceControlRow(control, value, onValueChange)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SliderControlRow(
    control: SliderOffer,
    rawValue: Double,
    onValueChange: (Any) -> Unit,
) {
    val current = snapSliderValue(control, rawValue)
    val steps = remember(control.min, control.max, control.step) { composeSliderSteps(control) }
    val clamped = current.toFloat().coerceIn(control.min.toFloat(), control.max.toFloat())
    val sliderState = remember(control.min, control.max, steps) {
        SliderState(value = clamped, steps = steps, trackRange = control.min.toFloat()..control.max.toFloat())
    }
    if (sliderState.value != clamped) sliderState.value = clamped

    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = control.label,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "${control.format(current)}${control.unit}",
                style = MaterialTheme.typography.labelLarge,
            )
        }
        Slider(
            state = sliderState,
            onValueChange = { next ->
                val snapped = snapSliderValue(control, next.toDouble())
                sliderState.value = snapped.toFloat()
                onValueChange(snapped)
            },
        )
    }
}

@Composable
private fun SwitchControlRow(
    control: SwitchOffer,
    checked: Boolean,
    onValueChange: (Any) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = control.label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        Switch(checked = checked, onCheckedChange = { onValueChange(it) })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChoiceControlRow(
    control: ChoiceOffer,
    rawValue: Any,
    onValueChange: (Any) -> Unit,
) {
    val selected = (rawValue as? List<*>)
        ?.mapNotNull { it as? Int }
        ?.filter { it in control.options.indices }
        ?: control.value
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text(text = control.label, style = MaterialTheme.typography.labelLarge)
        Spacer(modifier = Modifier.height(8.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            control.options.forEachIndexed { optIdx, option ->
                val isSelected = optIdx in selected
                FilterChip(
                    selected = isSelected,
                    onClick = {
                        val next = if (control.multiple) {
                            if (isSelected) selected.filterNot { it == optIdx } else (selected + optIdx).sorted()
                        } else {
                            listOf(optIdx)
                        }
                        onValueChange(next)
                    },
                    label = { Text(option.label) },
                )
            }
        }
    }
}

private fun cardIconFor(name: String): ImageVector = when (name) {
    "sunny" -> Icons.Outlined.WbSunny
    "cloudy", "partlyCloudy" -> Icons.Outlined.Cloud
    "rain" -> Icons.Outlined.WaterDrop
    "snow" -> Icons.Rounded.AcUnit
    "temperature" -> Icons.Outlined.Thermostat
    "music" -> Icons.Outlined.MusicNote
    "food" -> Icons.Outlined.Restaurant
    "hotel" -> Icons.Outlined.Hotel
    "flight" -> Icons.Outlined.Flight
    "train" -> Icons.Outlined.Train
    "coffee" -> Icons.Outlined.Coffee
    "locationOn" -> Icons.Outlined.LocationOn
    "calendarToday", "event" -> Icons.Outlined.Event
    "notifications" -> Icons.Outlined.Notifications
    "charging" -> Icons.Rounded.Bolt
    "warning" -> Icons.Rounded.WarningAmber
    "info" -> Icons.Outlined.Info
    else -> Icons.Outlined.AutoAwesome
}
