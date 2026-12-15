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
  Map<String, Object> _valuesByKey = <String, Object>{};
  List<String> _controlKeys = const <String>[];
  final Set<String> _editedControlKeys = <String>{};
  final Map<String, List<String>> _choiceOptionLabelsByKey =
      <String, List<String>>{};

  @override
  void initState() {
    super.initState();
    _reconcileControls(widget.controls);
  }

  @override
  void didUpdateWidget(covariant _ControlPanelCard oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (!identical(oldWidget.controls, widget.controls)) {
      _reconcileControls(widget.controls);
    }
  }

  void _reconcileControls(List<OfferControl> controls) {
    final keys = _buildStableKeys(controls);
    final activeKeySet = keys.toSet();
    _editedControlKeys.removeWhere((String k) => !activeKeySet.contains(k));
    _choiceOptionLabelsByKey
        .removeWhere((String k, List<String> _) => !activeKeySet.contains(k));

    final nextValues = <String, Object>{};
    for (var i = 0; i < controls.length; i++) {
      final key = keys[i];
      final control = controls[i];
      final isEdited = _editedControlKeys.contains(key);
      nextValues[key] = _reconcileControlValue(
        key: key,
        control: control,
        existing: _valuesByKey[key],
        isEdited: isEdited,
      );
      if (control is ChoiceControl) {
        _choiceOptionLabelsByKey[key] =
            control.options.map((ChoiceOption o) => o.label).toList();
      } else {
        _choiceOptionLabelsByKey.remove(key);
      }
    }
    _controlKeys = keys;
    _valuesByKey = nextValues;
  }

  static List<String> _buildStableKeys(List<OfferControl> controls) {
    final counts = <String, int>{};
    return controls.map((OfferControl c) {
      final base = '${c.controlKind}:${c.label}';
      final occ = counts[base] ?? 0;
      counts[base] = occ + 1;
      return '$base#$occ';
    }).toList();
  }

  Object _reconcileControlValue({
    required String key,
    required OfferControl control,
    required Object? existing,
    required bool isEdited,
  }) {
    if (!isEdited) {
      return _defaultControlValue(control);
    }
    switch (control) {
      case SliderControl():
        if (existing is double && existing.isFinite) {
          return control.snapValue(existing);
        }
        _editedControlKeys.remove(key);
        return control.snapValue(control.value);
      case SwitchControl():
        if (existing is bool) return existing;
        _editedControlKeys.remove(key);
        return control.value;
      case ChoiceControl():
        final mapped = _remapEditedChoice(
          control: control,
          existing: existing,
          previousLabels: _choiceOptionLabelsByKey[key],
        );
        if (mapped != null) return mapped;
        _editedControlKeys.remove(key);
        return _sanitizedDefaultChoice(control);
    }
  }

  static Object _defaultControlValue(OfferControl control) {
    return switch (control) {
      SliderControl() => control.snapValue(control.value),
      SwitchControl() => control.value,
      ChoiceControl() => _sanitizedDefaultChoice(control),
    };
  }

  static List<int> _sanitizedDefaultChoice(ChoiceControl control) {
    final fallback = control.value
        .where((int idx) => idx >= 0 && idx < control.options.length)
        .toSet()
        .toList()
      ..sort();
    if (!control.multiple && fallback.length > 1) {
      return <int>[fallback.first];
    }
    return fallback;
  }

  static List<int>? _remapEditedChoice({
    required ChoiceControl control,
    required Object? existing,
    required List<String>? previousLabels,
  }) {
    if (existing is! List<int> || previousLabels == null) return null;
    final newLabels = control.options.map((ChoiceOption o) => o.label).toList();
    if (existing.isEmpty) {
      if (control.multiple && _sameStringList(previousLabels, newLabels)) {
        return const <int>[];
      }
      return null;
    }
    final oldCounts = <String, int>{};
    for (final label in previousLabels) {
      oldCounts[label] = (oldCounts[label] ?? 0) + 1;
    }
    final newCounts = <String, int>{};
    final newIndexByLabel = <String, int>{};
    for (var i = 0; i < newLabels.length; i++) {
      final label = newLabels[i];
      newCounts[label] = (newCounts[label] ?? 0) + 1;
      newIndexByLabel[label] = i;
    }
    final mapped = <int>{};
    for (final oldIdx in existing) {
      if (oldIdx < 0 || oldIdx >= previousLabels.length) return null;
      final label = previousLabels[oldIdx];
      if (oldCounts[label] != 1 || newCounts[label] != 1) {
        // Option was removed or has duplicate labels in old or new list -> ambiguous.
        return null;
      }
      mapped.add(newIndexByLabel[label]!);
    }
    final sorted = mapped.toList()..sort();
    if (sorted.isEmpty) return null;
    if (!control.multiple) return <int>[sorted.first];
    return sorted;
  }

  static bool _sameStringList(List<String> a, List<String> b) {
    if (a.length != b.length) return false;
    for (var i = 0; i < a.length; i++) {
      if (a[i] != b[i]) return false;
    }
    return true;
  }

  @override
  Widget build(BuildContext context) {
    final strings = AppStrings.of(context);
    if (_controlKeys.length != widget.controls.length) {
      _reconcileControls(widget.controls);
    }
    return Card(
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            for (var i = 0; i < widget.controls.length; i++)
              _buildControl(context, _controlKeys[i], widget.controls[i]),
            const SizedBox(height: 8),
            Align(
              alignment: Alignment.centerRight,
              child: FilledButton(
                onPressed: () {
                  final orderedValues = <Object>[
                    for (var i = 0; i < widget.controls.length; i++)
                      _valuesByKey[_controlKeys[i]] ??
                          _defaultControlValue(widget.controls[i]),
                  ];
                  final text = OfferReplyFormatter.formatControlPanel(
                    controls: widget.controls,
                    values: orderedValues,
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

  Widget _buildControl(
    BuildContext context,
    String controlKey,
    OfferControl control,
  ) {
    switch (control) {
      case SliderControl():
        final raw = _valuesByKey[controlKey];
        final current = control.snapValue(
          raw is double && raw.isFinite ? raw : control.value,
        );
        final rawDivisions =
            control.step > 0 ? (control.max - control.min) / control.step : 0.0;
        final roundedDivisions = rawDivisions.round();
        final divisions = rawDivisions.isFinite &&
                roundedDivisions > 0 &&
                roundedDivisions <= 200 &&
                (rawDivisions - roundedDivisions).abs() < 1e-6
            ? roundedDivisions
            : null;
        return Column(
          key: ValueKey<String>(controlKey),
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
              divisions: divisions,
              onChanged: (double v) => setState(() {
                _editedControlKeys.add(controlKey);
                _valuesByKey[controlKey] = control.snapValue(v);
              }),
            ),
          ],
        );
      case SwitchControl():
        final raw = _valuesByKey[controlKey];
        final current = raw is bool ? raw : control.value;
        return SwitchListTile(
          key: ValueKey<String>(controlKey),
          contentPadding: EdgeInsets.zero,
          title: Text(control.label),
          value: current,
          onChanged: (bool v) => setState(() {
            _editedControlKeys.add(controlKey);
            _valuesByKey[controlKey] = v;
          }),
        );
      case ChoiceControl():
        final raw = _valuesByKey[controlKey];
        final selected = raw is List<int>
            ? raw
                .where((int idx) => idx >= 0 && idx < control.options.length)
                .toList()
            : control.value;
        return Padding(
          key: ValueKey<String>(controlKey),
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
                          _editedControlKeys.add(controlKey);
                          if (control.multiple) {
                            final next = List<int>.from(selected);
                            if (on && !next.contains(optIdx)) {
                              next.add(optIdx);
                            } else if (!on) {
                              next.remove(optIdx);
                            }
                            _valuesByKey[controlKey] = next;
                          } else {
                            _valuesByKey[controlKey] = <int>[optIdx];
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
