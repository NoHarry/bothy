import 'json_rpc.dart';

/// A checked tool call bound to an offered option or control.
class BoundCall {
  const BoundCall({
    required this.providerId,
    required this.toolName,
    required this.qualifiedName,
    required this.argumentsJson,
  });

  final String providerId;
  final String toolName;
  final String qualifiedName;
  final String argumentsJson;

  factory BoundCall.fromJson(Map<String, Object?> json) {
    return BoundCall(
      providerId: json['providerId']?.toString() ?? '',
      toolName: json['toolName']?.toString() ?? '',
      qualifiedName: json['qualifiedName']?.toString() ?? '',
      argumentsJson: json['argumentsJson']?.toString() ?? '{}',
    );
  }
}

/// One tappable option offered by `offer_options`.
class OfferOption {
  const OfferOption({
    required this.label,
    this.call,
    this.icon,
  });

  final String label;
  final BoundCall? call;
  final String? icon;

  factory OfferOption.fromJson(Map<String, Object?> json) {
    final rawCall = json['call'];
    return OfferOption(
      label: json['label']?.toString() ?? '',
      call: rawCall is Map<Object?, Object?>
          ? BoundCall.fromJson(asJsonMap(rawCall))
          : null,
      icon: json['icon']?.toString(),
    );
  }
}

/// Sealed control offered in an interactive reply panel (`slider`, `switch`, `choice`).
sealed class OfferControl {
  const OfferControl({required this.label});

  final String label;

  /// Stable type discriminator used alongside label when reconciling control updates.
  String get controlKind;

  static OfferControl? tryFromJson(Map<String, Object?> json) {
    final type = json['type']?.toString();
    return switch (type) {
      'slider' => SliderControl.fromJson(json),
      'switch' => SwitchControl.fromJson(json),
      'choice' => ChoiceControl.fromJson(json),
      _ => null,
    };
  }
}

final class SliderControl extends OfferControl {
  const SliderControl({
    required super.label,
    required this.min,
    required this.max,
    required this.step,
    required this.value,
    required this.unit,
    required this.integer,
  });

  final double min;
  final double max;
  final double step;
  final double value;
  final String unit;
  final bool integer;

  @override
  String get controlKind => 'slider';

  /// Snaps [raw] onto the protocol `min + k * step` grid clamped to `[min, max]`.
  double snapValue(double raw) {
    if (!raw.isFinite) return min;
    final clamped = raw.clamp(min, max).toDouble();
    if (step <= 0 || !step.isFinite) {
      return integer ? clamped.roundToDouble().clamp(min, max).toDouble() : clamped;
    }
    final steps = ((clamped - min) / step).round();
    final snapped = (min + steps * step).clamp(min, max).toDouble();
    if (integer) return snapped.roundToDouble().clamp(min, max).toDouble();
    return double.parse(snapped.toStringAsFixed(6));
  }

  String formatValue(double number) {
    final snapped = snapValue(number);
    if (integer || (snapped - snapped.roundToDouble()).abs() < 1e-6) {
      return snapped.round().toString();
    }
    return snapped
        .toStringAsFixed(4)
        .replaceFirst(RegExp(r'0+$'), '')
        .replaceFirst(RegExp(r'\.$'), '');
  }

  factory SliderControl.fromJson(Map<String, Object?> json) {
    final min = asDouble(json['min']) ?? 0;
    final max = asDouble(json['max']) ?? 100;
    final step = asDouble(json['step']) ?? 1;
    final val = asDouble(json['value']) ?? min;
    return SliderControl(
      label: json['label']?.toString() ?? '',
      min: min,
      max: max > min ? max : min + 1,
      step: step > 0 ? step : 1,
      value: val.clamp(min, max > min ? max : min + 1).toDouble(),
      unit: json['unit']?.toString() ?? '',
      integer: json['integer'] == true,
    );
  }
}

final class SwitchControl extends OfferControl {
  const SwitchControl({
    required super.label,
    required this.value,
  });

  final bool value;

  @override
  String get controlKind => 'switch';

  factory SwitchControl.fromJson(Map<String, Object?> json) {
    return SwitchControl(
      label: json['label']?.toString() ?? '',
      value: json['value'] == true,
    );
  }
}

class ChoiceOption {
  const ChoiceOption({required this.label});

  final String label;

  factory ChoiceOption.fromJson(Map<String, Object?> json) {
    return ChoiceOption(label: json['label']?.toString() ?? '');
  }
}

final class ChoiceControl extends OfferControl {
  const ChoiceControl({
    required super.label,
    required this.options,
    required this.value,
    required this.multiple,
  });

  final List<ChoiceOption> options;
  final List<int> value;
  final bool multiple;

  @override
  String get controlKind => 'choice';

  factory ChoiceControl.fromJson(Map<String, Object?> json) {
    return ChoiceControl(
      label: json['label']?.toString() ?? '',
      options: asJsonList(json['options'])
          .map((Object? e) => ChoiceOption.fromJson(asJsonMap(e)))
          .toList(),
      value: asJsonList(json['value'])
          .map(asInt)
          .whereType<int>()
          .toList(),
      multiple: json['multiple'] == true,
    );
  }
}

/// Wire representation of Kotlin `Pair<String, String>` (`{"first": ..., "second": ...}`).
class CardField {
  const CardField({required this.first, required this.second});

  final String first;
  final String second;

  factory CardField.fromJson(Map<String, Object?> json) {
    return CardField(
      first: json['first']?.toString() ?? '',
      second: json['second']?.toString() ?? '',
    );
  }
}

enum CardLayout {
  list('LIST'),
  grid('GRID'),
  compare('COMPARE'),
  strip('STRIP'),
  trip('TRIP');

  const CardLayout(this.wire);
  final String wire;

  static CardLayout fromWire(String? value) {
    final upper = value?.toUpperCase();
    for (final layout in values) {
      if (layout.wire == upper) return layout;
    }
    return CardLayout.list;
  }
}

enum CardItemKind {
  place('PLACE'),
  transport('TRANSPORT'),
  stay('STAY'),
  weather('WEATHER');

  const CardItemKind(this.wire);
  final String wire;

  static CardItemKind fromWire(String? value) {
    final upper = value?.toUpperCase();
    for (final kind in values) {
      if (kind.wire == upper) return kind;
    }
    return CardItemKind.place;
  }
}

class CardProgress {
  const CardProgress({
    required this.label,
    required this.value,
    required this.max,
    this.text,
  });

  final String label;
  final double value;
  final double max;
  final String? text;

  double get fraction => max <= 0 ? 0 : (value / max).clamp(0, 1).toDouble();

  factory CardProgress.fromJson(Map<String, Object?> json) {
    return CardProgress(
      label: json['label']?.toString() ?? '',
      value: asDouble(json['value']) ?? 0,
      max: asDouble(json['max']) ?? 100,
      text: json['text']?.toString(),
    );
  }
}

class CardItem {
  const CardItem({
    required this.title,
    this.icon,
    this.detail,
    this.value,
    this.image,
    this.fields = const <CardField>[],
    this.group,
    this.kind = CardItemKind.place,
  });

  final String? icon;
  final String title;
  final String? detail;
  final String? value;
  final String? image;
  final List<CardField> fields;
  final String? group;
  final CardItemKind kind;

  factory CardItem.fromJson(Map<String, Object?> json) {
    return CardItem(
      icon: json['icon']?.toString(),
      title: json['title']?.toString() ?? '',
      detail: json['detail']?.toString(),
      value: json['value']?.toString(),
      image: json['image']?.toString(),
      fields: asJsonList(json['fields'])
          .map((Object? e) => CardField.fromJson(asJsonMap(e)))
          .toList(),
      group: json['group']?.toString(),
      kind: CardItemKind.fromWire(json['kind']?.toString()),
    );
  }
}

/// Information card produced by `show_card` (`CardsPlugin`).
class WidgetCard {
  const WidgetCard({
    required this.title,
    this.icon,
    this.value,
    this.subtitle,
    this.fields = const <CardField>[],
    this.items = const <CardItem>[],
    this.image,
    this.layout = CardLayout.list,
    this.progress = const <CardProgress>[],
  });

  final String title;
  final String? icon;
  final String? value;
  final String? subtitle;
  final List<CardField> fields;
  final List<CardItem> items;
  final String? image;
  final CardLayout layout;
  final List<CardProgress> progress;

  factory WidgetCard.fromJson(Map<String, Object?> json) {
    return WidgetCard(
      title: json['title']?.toString() ?? '',
      icon: json['icon']?.toString(),
      value: json['value']?.toString(),
      subtitle: json['subtitle']?.toString(),
      fields: asJsonList(json['fields'])
          .map((Object? e) => CardField.fromJson(asJsonMap(e)))
          .toList(),
      items: asJsonList(json['items'])
          .map((Object? e) => CardItem.fromJson(asJsonMap(e)))
          .toList(),
      image: json['image']?.toString(),
      layout: CardLayout.fromWire(json['layout']?.toString()),
      progress: asJsonList(json['progress'])
          .map((Object? e) => CardProgress.fromJson(asJsonMap(e)))
          .toList(),
    );
  }
}

/// Offer payload for a thread (`OffersSection.offers[threadId]`).
class Offer {
  const Offer({
    required this.sessionId,
    required this.turnId,
    this.options = const <OfferOption>[],
    this.createdAtMillis = 0,
    this.controls = const <OfferControl>[],
    this.cards = const <WidgetCard>[],
  });

  final String sessionId;
  final String turnId;
  final List<OfferOption> options;
  final int createdAtMillis;
  final List<OfferControl> controls;
  final List<WidgetCard> cards;

  bool get isEmpty => options.isEmpty && controls.isEmpty && cards.isEmpty;

  factory Offer.fromJson(Map<String, Object?> json) {
    return Offer(
      sessionId: json['sessionId']?.toString() ?? '',
      turnId: json['turnId']?.toString() ?? '',
      options: asJsonList(json['options'])
          .map((Object? e) => OfferOption.fromJson(asJsonMap(e)))
          .toList(),
      createdAtMillis: asInt(json['createdAtMillis']) ?? 0,
      controls: asJsonList(json['controls'])
          .map((Object? e) => OfferControl.tryFromJson(asJsonMap(e)))
          .whereType<OfferControl>()
          .toList(),
      cards: asJsonList(json['cards'])
          .map((Object? e) => WidgetCard.fromJson(asJsonMap(e)))
          .toList(),
    );
  }
}

/// Saved or in-progress generated picture tracked in `OffersSection.pictures`.
class GeneratedPicture {
  const GeneratedPicture({
    required this.prompt,
    this.reference,
  });

  final String? reference;
  final String prompt;

  factory GeneratedPicture.fromJson(Map<String, Object?> json) {
    return GeneratedPicture(
      reference: json['reference']?.toString(),
      prompt: json['prompt']?.toString() ?? '',
    );
  }
}

/// Formats confirmation text for an offered option or control panel matching Kotlin `ReplyWords`.
abstract final class OfferReplyFormatter {
  static String pickOption(int ordinal, {required bool chinese}) =>
      chinese ? '第$ordinal个' : 'Option $ordinal';

  static String formatControlPanel({
    required List<OfferControl> controls,
    required List<Object> values,
    required bool chinese,
  }) {
    final parts = <String>[];
    final changed = <int>[];
    for (var i = 0; i < controls.length && i < values.length; i++) {
      if (!_sameValue(controls[i], values[i])) {
        changed.add(i);
      }
    }
    final indices = changed.isEmpty
        ? List<int>.generate(controls.length, (int i) => i)
        : changed;
    for (final i in indices) {
      if (i >= values.length) continue;
      final text = _replyForControl(controls[i], values[i], chinese: chinese);
      if (text.isNotEmpty) parts.add(text);
    }
    return parts.join(chinese ? '，' : ', ');
  }

  static bool _sameValue(OfferControl control, Object value) {
    return switch (control) {
      SliderControl() => value is double &&
          (control.snapValue(value) - control.snapValue(control.value)).abs() <
              1e-6,
      SwitchControl() => value == control.value,
      ChoiceControl() => value is List<int> && _sameIntSet(value, control.value),
    };
  }

  static bool _sameIntSet(List<int> a, List<int> b) {
    final sortedA = List<int>.from(a)..sort();
    final sortedB = List<int>.from(b)..sort();
    if (sortedA.length != sortedB.length) return false;
    for (var i = 0; i < sortedA.length; i++) {
      if (sortedA[i] != sortedB[i]) return false;
    }
    return true;
  }

  static String _replyForControl(
    OfferControl control,
    Object value, {
    required bool chinese,
  }) {
    switch (control) {
      case SliderControl():
        final numVal = control.snapValue(value is double ? value : control.value);
        final formatted = '${control.formatValue(numVal)}${control.unit}';
        return chinese ? '${control.label}设为$formatted' : '${control.label} to $formatted';
      case SwitchControl():
        final on = value == true;
        final stateText = chinese ? (on ? '打开' : '关闭') : (on ? 'on' : 'off');
        return chinese ? '${control.label}$stateText' : '${control.label} $stateText';
      case ChoiceControl():
        final selected = value is List<int> ? (List<int>.from(value)..sort()) : const <int>[];
        if (selected.isEmpty) return '';
        final labels = selected
            .where((int idx) => idx >= 0 && idx < control.options.length)
            .map((int idx) => control.options[idx].label)
            .toList();
        if (labels.isEmpty) return '';
        if (control.multiple) {
          final joined = labels.join(chinese ? '、' : ', ');
          return chinese ? '${control.label}选$joined' : '${control.label}: $joined';
        }
        return chinese
            ? '${control.label}设为${labels.first}'
            : '${control.label} to ${labels.first}';
    }
  }
}
