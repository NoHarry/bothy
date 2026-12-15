import 'json_rpc.dart';
import 'provider_models.dart';

/// Wire enum (UPPERCASE): `IDENTITY` | `PLACES` | `HOME` | `MEDIA` | `TRAVEL` | `PEOPLE` | `OTHER`.
enum MemoryCategory {
  identity('IDENTITY'),
  places('PLACES'),
  home('HOME'),
  media('MEDIA'),
  travel('TRAVEL'),
  people('PEOPLE'),
  other('OTHER');

  const MemoryCategory(this.wire);
  final String wire;

  static MemoryCategory fromWire(String? value) {
    final upper = value?.toUpperCase();
    for (final cat in values) {
      if (cat.wire == upper) return cat;
    }
    return MemoryCategory.other;
  }
}

enum MemorySource {
  said('SAID'),
  typed('TYPED');

  const MemorySource(this.wire);
  final String wire;

  static MemorySource fromWire(String? value) =>
      value?.toUpperCase() == 'TYPED' ? MemorySource.typed : MemorySource.said;
}

class UserMemory {
  const UserMemory({
    required this.id,
    required this.category,
    required this.content,
    required this.source,
    this.said,
    this.createdAtMillis = 0,
    this.updatedAtMillis = 0,
  });

  final String id;
  final MemoryCategory category;
  final String content;
  final MemorySource source;
  final String? said;
  final int createdAtMillis;
  final int updatedAtMillis;

  factory UserMemory.fromJson(Map<String, Object?> json) => UserMemory(
        id: json['id']?.toString() ?? '',
        category: MemoryCategory.fromWire(json['category']?.toString()),
        content: json['content']?.toString() ?? '',
        source: MemorySource.fromWire(json['source']?.toString()),
        said: json['said']?.toString(),
        createdAtMillis: asInt(json['createdAtMillis']) ?? 0,
        updatedAtMillis: asInt(json['updatedAtMillis']) ?? 0,
      );
}

class MemoryView {
  const MemoryView({this.memories = const <UserMemory>[], this.enabled = true});

  final List<UserMemory> memories;
  final bool enabled;

  factory MemoryView.fromJson(Map<String, Object?> json) => MemoryView(
        memories: asJsonList(json['memories'])
            .map((Object? e) => UserMemory.fromJson(asJsonMap(e)))
            .toList(),
        enabled: json['enabled'] != false,
      );
}

class MemoryWriteResult {
  const MemoryWriteResult({required this.saved, this.created = false, this.refusal});

  final bool saved;
  final bool created;
  final Finding? refusal;

  factory MemoryWriteResult.fromJson(Map<String, Object?> json) {
    final rawRefusal = json['refusal'];
    return MemoryWriteResult(
      saved: json['saved'] == true,
      created: json['created'] == true,
      refusal: rawRefusal is Map<Object?, Object?>
          ? Finding.fromJson(asJsonMap(rawRefusal))
          : null,
    );
  }
}

class ModelUsage {
  const ModelUsage({
    this.requests = 0,
    this.inputTokens = 0,
    this.cacheReadTokens = 0,
    this.cacheWriteTokens = 0,
    this.outputTokens = 0,
  });

  final int requests;
  final int inputTokens;
  final int cacheReadTokens;
  final int cacheWriteTokens;
  final int outputTokens;

  int get totalTokens => inputTokens + outputTokens;

  int? get cacheHitPercent {
    if (inputTokens <= 0 || (cacheReadTokens <= 0 && cacheWriteTokens <= 0)) {
      return null;
    }
    return ((cacheReadTokens / inputTokens) * 100).clamp(0, 100).round();
  }

  ModelUsage operator +(ModelUsage other) => ModelUsage(
        requests: requests + other.requests,
        inputTokens: inputTokens + other.inputTokens,
        cacheReadTokens: cacheReadTokens + other.cacheReadTokens,
        cacheWriteTokens: cacheWriteTokens + other.cacheWriteTokens,
        outputTokens: outputTokens + other.outputTokens,
      );

  factory ModelUsage.fromJson(Map<String, Object?> json) => ModelUsage(
        requests: asInt(json['requests']) ?? 0,
        inputTokens: asInt(json['inputTokens']) ?? 0,
        cacheReadTokens: asInt(json['cacheReadTokens']) ?? 0,
        cacheWriteTokens: asInt(json['cacheWriteTokens']) ?? 0,
        outputTokens: asInt(json['outputTokens']) ?? 0,
      );
}

class ModelPrice {
  const ModelPrice({
    required this.input,
    required this.output,
    this.cacheRead,
    this.cacheWrite,
    this.currency = 'USD',
  });

  final double input;
  final double output;
  final double? cacheRead;
  final double? cacheWrite;
  final String currency;

  double costFor(ModelUsage usage) {
    final fresh = (usage.inputTokens - usage.cacheReadTokens - usage.cacheWriteTokens)
        .clamp(0, usage.inputTokens);
    final raw = fresh * input +
        usage.cacheReadTokens * (cacheRead ?? input) +
        usage.cacheWriteTokens * (cacheWrite ?? input) +
        usage.outputTokens * output;
    return raw / 1000000.0;
  }

  factory ModelPrice.fromJson(Map<String, Object?> json) => ModelPrice(
        input: asDouble(json['input']) ?? 0,
        output: asDouble(json['output']) ?? 0,
        cacheRead: asDouble(json['cacheRead']),
        cacheWrite: asDouble(json['cacheWrite']),
        currency: json['currency']?.toString() ?? 'USD',
      );
}

class PriceBook {
  const PriceBook({this.prices = const <String, ModelPrice>{}, this.usdToCny = 7.2});

  final Map<String, ModelPrice> prices;
  final double usdToCny;

  double? costUsd(String model, ModelUsage usage) {
    final price = prices[model];
    if (price == null) return null;
    final amount = price.costFor(usage);
    final upper = price.currency.toUpperCase();
    if (upper == 'USD') return amount;
    if (upper == 'CNY' && usdToCny > 0) return amount / usdToCny;
    return null;
  }

  factory PriceBook.fromJson(Map<String, Object?> json) {
    final rawPrices = asJsonMap(json['prices']);
    return PriceBook(
      prices: rawPrices.map(
        (String k, Object? v) => MapEntry(k, ModelPrice.fromJson(asJsonMap(v))),
      ),
      usdToCny: asDouble(json['usdToCny']) ?? 7.2,
    );
  }
}

class UsageData {
  const UsageData({
    this.days = const <String, Map<String, ModelUsage>>{},
    this.prices = const PriceBook(),
  });

  final Map<String, Map<String, ModelUsage>> days;
  final PriceBook prices;

  factory UsageData.fromJson(Map<String, Object?> json) {
    final rawDays = asJsonMap(json['days']);
    final parsedDays = <String, Map<String, ModelUsage>>{};
    for (final entry in rawDays.entries) {
      final modelsMap = asJsonMap(entry.value);
      parsedDays[entry.key] = modelsMap.map(
        (String model, Object? u) =>
            MapEntry(model, ModelUsage.fromJson(asJsonMap(u))),
      );
    }
    return UsageData(
      days: parsedDays,
      prices: PriceBook.fromJson(asJsonMap(json['prices'])),
    );
  }
}

class PluginView {
  const PluginView({
    required this.id,
    required this.enabled,
    required this.running,
    this.required = false,
    this.needs = const <String>[],
    this.source = 'built-in',
  });

  final String id;
  final bool enabled;
  final bool running;
  final bool required;
  final List<String> needs;
  final String source;

  factory PluginView.fromJson(Map<String, Object?> json) => PluginView(
        id: json['id']?.toString() ?? '',
        enabled: json['enabled'] == true,
        running: json['running'] == true,
        required: json['required'] == true,
        needs: asJsonList(json['needs']).map((Object? e) => '$e').toList(),
        source: json['source']?.toString() ?? 'built-in',
      );
}

class PageReadResult {
  const PageReadResult({this.html});

  final String? html;

  factory PageReadResult.fromJson(Map<String, Object?> json) =>
      PageReadResult(html: json['html']?.toString());
}

class PictureReadResult {
  const PictureReadResult({this.base64, this.mediaType});

  final String? base64;
  final String? mediaType;

  factory PictureReadResult.fromJson(Map<String, Object?> json) =>
      PictureReadResult(
        base64: json['base64']?.toString(),
        mediaType: json['mediaType']?.toString(),
      );
}
