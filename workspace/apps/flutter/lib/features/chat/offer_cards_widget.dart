import 'package:material_ui/material_ui.dart';

import '../../design/bothy_theme.dart';
import '../../l10n/app_strings.dart';
import '../../protocol/models.dart';
import '../../state/bothy_store.dart';
import 'saved_picture_card.dart';

/// Native Flutter renderer for `CardsPlugin` offers: info cards (`WidgetCard`),
/// interactive control panels (`slider`, `switch`, `choice`), and tappable options.
class OfferCardsWidget extends StatelessWidget {
  const OfferCardsWidget({
    super.key,
    required this.store,
    required this.offer,
    required this.onSendText,
  });

  final BothyStore store;
  final Offer offer;
  final Future<void> Function(String text) onSendText;

  @override
  Widget build(BuildContext context) {
    final strings = AppStrings.of(context);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        for (final card in offer.cards) ...[
          _WidgetCardView(store: store, card: card),
          const SizedBox(height: 10),
        ],
        if (offer.controls.isNotEmpty) ...[
          _ControlPanelCard(
            key: ValueKey<String>('${offer.sessionId}:${offer.turnId}:${offer.createdAtMillis}'),
            controls: offer.controls,
            onConfirm: onSendText,
          ),
          const SizedBox(height: 10),
        ],
        if (offer.options.isNotEmpty)
          Wrap(
            spacing: 8,
            runSpacing: 8,
            children: [
              for (var i = 0; i < offer.options.length; i++)
                ActionChip(
                  label: Text('${i + 1}. ${offer.options[i].label}'),
                  onPressed: () => onSendText(
                    OfferReplyFormatter.pickOption(
                      i + 1,
                      chinese: strings.isZh,
                    ),
                  ),
                ),
            ],
          ),
      ],
    );
  }
}

class _WidgetCardView extends StatelessWidget {
  const _WidgetCardView({required this.store, required this.card});

  final BothyStore store;
  final WidgetCard card;

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    final textTheme = Theme.of(context).textTheme;

    return Card(
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            if (card.image != null && card.image!.isNotEmpty) ...[
              SavedPictureCard(
                store: store,
                reference: card.image!,
                height: 160,
              ),
              const SizedBox(height: 12),
            ],
            Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                if (card.icon != null && card.icon!.isNotEmpty) ...[
                  Icon(_iconFor(card.icon!), size: 22, color: colors.accent),
                  const SizedBox(width: 10),
                ],
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(card.title, style: textTheme.titleMedium),
                      if (card.subtitle != null && card.subtitle!.isNotEmpty)
                        Padding(
                          padding: const EdgeInsets.only(top: 2),
                          child: Text(
                            card.subtitle!,
                            style: textTheme.bodySmall,
                          ),
                        ),
                    ],
                  ),
                ),
                if (card.value != null && card.value!.isNotEmpty)
                  Text(
                    card.value!,
                    style: textTheme.titleLarge?.copyWith(color: colors.accent),
                  ),
              ],
            ),
            if (card.fields.isNotEmpty) ...[
              const SizedBox(height: 12),
              Wrap(
                spacing: 12,
                runSpacing: 8,
                children: card.fields
                    .map(
                      (CardField field) => Container(
                        padding: const EdgeInsets.symmetric(
                          horizontal: 10,
                          vertical: 6,
                        ),
                        decoration: BoxDecoration(
                          color: colors.panel,
                          borderRadius: BorderRadius.circular(10),
                        ),
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            Text(field.first, style: textTheme.labelSmall),
                            const SizedBox(height: 2),
                            Text(
                              field.second,
                              style: textTheme.bodyMedium?.copyWith(
                                fontWeight: FontWeight.w600,
                              ),
                            ),
                          ],
                        ),
                      ),
                    )
                    .toList(),
              ),
            ],
            if (card.progress.isNotEmpty) ...[
              const SizedBox(height: 12),
              for (final p in card.progress)
                Padding(
                  padding: const EdgeInsets.only(bottom: 8),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Row(
                        children: [
                          Expanded(child: Text(p.label, style: textTheme.bodySmall)),
                          Text(
                            p.text ?? '${(p.fraction * 100).round()}%',
                            style: textTheme.labelSmall,
                          ),
                        ],
                      ),
                      const SizedBox(height: 4),
                      ClipRRect(
                        borderRadius: BorderRadius.circular(6),
                        child: LinearProgressIndicator(
                          value: p.fraction,
                          minHeight: 6,
                          backgroundColor: colors.panel,
                          color: colors.accent,
                        ),
                      ),
                    ],
                  ),
                ),
            ],
            if (card.items.isNotEmpty) ...[
              const SizedBox(height: 12),
              _buildItems(context, colors),
            ],
          ],
        ),
      ),
    );
  }

  Widget _buildItems(BuildContext context, BothyColors colors) {
    if (card.layout == CardLayout.grid || card.layout == CardLayout.strip) {
      return Wrap(
        spacing: 8,
        runSpacing: 8,
        children: card.items
            .map(
              (CardItem item) => Container(
                width: card.layout == CardLayout.strip ? 96 : 148,
                padding: const EdgeInsets.all(10),
                decoration: BoxDecoration(
                  color: colors.panel,
                  borderRadius: BorderRadius.circular(12),
                  border: Border.all(color: colors.borderSubtle),
                ),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      item.title,
                      style: Theme.of(context).textTheme.labelMedium,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                    ),
                    if (item.value != null && item.value!.isNotEmpty)
                      Padding(
                        padding: const EdgeInsets.only(top: 4),
                        child: Text(
                          item.value!,
                          style: Theme.of(context).textTheme.titleMedium,
                        ),
                      ),
                    if (item.detail != null && item.detail!.isNotEmpty)
                      Padding(
                        padding: const EdgeInsets.only(top: 2),
                        child: Text(
                          item.detail!,
                          style: Theme.of(context).textTheme.bodySmall,
                          maxLines: 2,
                          overflow: TextOverflow.ellipsis,
                        ),
                      ),
                  ],
                ),
              ),
            )
            .toList(),
      );
    }

    String? lastGroup;
    final rows = <Widget>[];
    for (final item in card.items) {
      if (item.group != null && item.group!.isNotEmpty && item.group != lastGroup) {
        lastGroup = item.group;
        rows.add(
          Padding(
            padding: const EdgeInsets.only(top: 6, bottom: 4),
            child: Text(
              item.group!,
              style: Theme.of(context).textTheme.labelSmall?.copyWith(
                    color: colors.accent,
                  ),
            ),
          ),
        );
      }
      rows.add(
        Padding(
          padding: const EdgeInsets.symmetric(vertical: 5),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  if (item.icon != null && item.icon!.isNotEmpty) ...[
                    Icon(_iconFor(item.icon!), size: 16, color: colors.muted),
                    const SizedBox(width: 8),
                  ],
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(item.title, style: Theme.of(context).textTheme.bodyMedium),
                        if (item.detail != null && item.detail!.isNotEmpty)
                          Text(item.detail!, style: Theme.of(context).textTheme.bodySmall),
                      ],
                    ),
                  ),
                  if (item.value != null && item.value!.isNotEmpty)
                    Text(
                      item.value!,
                      style: Theme.of(context).textTheme.labelLarge?.copyWith(
                            color: colors.accent,
                          ),
                    ),
                ],
              ),
              if (item.fields.isNotEmpty)
                Padding(
                  padding: const EdgeInsets.only(top: 4),
                  child: Wrap(
                    spacing: 8,
                    runSpacing: 4,
                    children: item.fields
                        .map(
                          (CardField f) => Text(
                            '${f.first}: ${f.second}',
                            style: Theme.of(context).textTheme.bodySmall,
                          ),
                        )
                        .toList(),
                  ),
                ),
            ],
          ),
        ),
      );
    }
    return Column(crossAxisAlignment: CrossAxisAlignment.start, children: rows);
  }
}

class _ControlPanelCard extends StatefulWidget {
  const _ControlPanelCard({
    super.key,
    required this.controls,
    required this.onConfirm,
  });

  final List<OfferControl> controls;
  final Future<void> Function(String text) onConfirm;

  @override
  State<_ControlPanelCard> createState() => _ControlPanelCardState();
}

class _ControlPanelCardState extends State<_ControlPanelCard> {
  late List<Object> _values;

  @override
  void initState() {
    super.initState();
    _values = widget.controls.map<Object>((OfferControl c) {
      return switch (c) {
        SliderControl() => c.value,
        SwitchControl() => c.value,
        ChoiceControl() => List<int>.from(c.value),
      };
    }).toList();
  }

  @override
  Widget build(BuildContext context) {
    final strings = AppStrings.of(context);
    return Card(
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            for (var i = 0; i < widget.controls.length; i++)
              _buildControl(context, i, widget.controls[i]),
            const SizedBox(height: 8),
            Align(
              alignment: Alignment.centerRight,
              child: FilledButton(
                onPressed: () {
                  final text = OfferReplyFormatter.formatControlPanel(
                    controls: widget.controls,
                    values: _values,
                    chinese: strings.isZh,
                  );
                  if (text.isNotEmpty) {
                    widget.onConfirm(text);
                  }
                },
                child: Text(strings.confirmControls),
              ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _buildControl(BuildContext context, int index, OfferControl control) {
    switch (control) {
      case SliderControl():
        final current = _values[index] as double;
        final divisions = ((control.max - control.min) / control.step).round();
        return Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Expanded(child: Text(control.label)),
                Text('${control.formatValue(current)}${control.unit}'),
              ],
            ),
            Slider(
              value: current.clamp(control.min, control.max),
              min: control.min,
              max: control.max,
              divisions: divisions > 0 && divisions <= 200 ? divisions : null,
              onChanged: (double v) => setState(() => _values[index] = v),
            ),
          ],
        );
      case SwitchControl():
        final current = _values[index] as bool;
        return SwitchListTile(
          contentPadding: EdgeInsets.zero,
          title: Text(control.label),
          value: current,
          onChanged: (bool v) => setState(() => _values[index] = v),
        );
      case ChoiceControl():
        final selected = _values[index] as List<int>;
        return Padding(
          padding: const EdgeInsets.symmetric(vertical: 6),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(control.label, style: Theme.of(context).textTheme.labelLarge),
              const SizedBox(height: 8),
              Wrap(
                spacing: 8,
                runSpacing: 8,
                children: [
                  for (var optIdx = 0; optIdx < control.options.length; optIdx++)
                    FilterChip(
                      label: Text(control.options[optIdx].label),
                      selected: selected.contains(optIdx),
                      onSelected: (bool on) {
                        setState(() {
                          if (control.multiple) {
                            final next = List<int>.from(selected);
                            if (on && !next.contains(optIdx)) {
                              next.add(optIdx);
                            } else if (!on) {
                              next.remove(optIdx);
                            }
                            _values[index] = next;
                          } else {
                            _values[index] = <int>[optIdx];
                          }
                        });
                      },
                    ),
                ],
              ),
            ],
          ),
        );
    }
  }
}

IconData _iconFor(String name) {
  return switch (name) {
    'sunny' => Icons.wb_sunny_outlined,
    'cloudy' || 'partlyCloudy' => Icons.cloud_outlined,
    'rain' => Icons.water_drop_outlined,
    'snow' => Icons.ac_unit_rounded,
    'temperature' => Icons.thermostat_outlined,
    'music' => Icons.music_note_outlined,
    'food' => Icons.restaurant_outlined,
    'hotel' => Icons.hotel_outlined,
    'flight' => Icons.flight_outlined,
    'train' => Icons.train_outlined,
    'coffee' => Icons.coffee_outlined,
    'locationOn' => Icons.location_on_outlined,
    'calendarToday' || 'event' => Icons.event_outlined,
    'notifications' => Icons.notifications_outlined,
    'charging' => Icons.bolt_rounded,
    'warning' => Icons.warning_amber_rounded,
    'info' => Icons.info_outline_rounded,
    _ => Icons.auto_awesome_outlined,
  };
}
