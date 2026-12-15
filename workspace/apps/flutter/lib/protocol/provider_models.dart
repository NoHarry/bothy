import 'json_rpc.dart';

/// Structured finding returned by server save/check/write results.
class Finding {
  const Finding({
    required this.code,
    this.args = const <String>[],
    this.more = const <Finding>[],
    this.count,
  });

  final String code;
  final List<String> args;
  final List<Finding> more;
  final int? count;

  String describe() {
    if (code == 'TEXT' && args.isNotEmpty) return args.join(' ');
    final parts = <String>[
      if (code.isNotEmpty && code != 'PARTS' && code != 'LIST' && code != 'LINES')
        code,
      ...args,
      ...more.map((Finding f) => f.describe()).where((String s) => s.isNotEmpty),
    ];
    return parts.join(' · ');
  }

  factory Finding.fromJson(Map<String, Object?> json) => Finding(
        code: json['code']?.toString() ?? '',
        args: asJsonList(json['args']).map((Object? e) => '$e').toList(),
        more: asJsonList(json['more'])
            .map((Object? e) => Finding.fromJson(asJsonMap(e)))
            .toList(),
        count: asInt(json['count']),
      );
}

class SaveResult {
  const SaveResult({this.error});

  final Finding? error;
  bool get ok => error == null;

  factory SaveResult.fromJson(Map<String, Object?> json) {
    final rawError = json['error'];
    return SaveResult(
      error: rawError is Map<Object?, Object?>
          ? Finding.fromJson(asJsonMap(rawError))
          : null,
    );
  }
}

/// Wire enum (UPPERCASE): `OPENAI` | `ANTHROPIC`.
enum ModelProvider {
  openai('OPENAI', 'OpenAI'),
  anthropic('ANTHROPIC', 'Anthropic');

  const ModelProvider(this.wire, this.label);
  final String wire;
  final String label;

  static ModelProvider fromWire(String? value) {
    final upper = value?.toUpperCase();
    for (final provider in values) {
      if (provider.wire == upper) return provider;
    }
    return ModelProvider.openai;
  }
}

/// Wire enum (UPPERCASE): `CHAT_COMPLETIONS` | `RESPONSES` | `MESSAGES`.
enum ProviderEndpoint {
  chatCompletions('CHAT_COMPLETIONS', 'Chat Completions', ModelProvider.openai),
  responses('RESPONSES', 'Responses', ModelProvider.openai),
  messages('MESSAGES', 'Messages', ModelProvider.anthropic);

  const ProviderEndpoint(this.wire, this.label, this.provider);
  final String wire;
  final String label;
  final ModelProvider provider;

  static List<ProviderEndpoint> optionsFor(ModelProvider provider) =>
      values.where((ProviderEndpoint e) => e.provider == provider).toList();

  static ProviderEndpoint defaultFor(ModelProvider provider) =>
      optionsFor(provider).first;

  static ProviderEndpoint fromWire(String? value, [ModelProvider? fallback]) {
    final upper = value?.toUpperCase();
    for (final endpoint in values) {
      if (endpoint.wire == upper) return endpoint;
    }
    return defaultFor(fallback ?? ModelProvider.openai);
  }
}

class ProviderProfileOption {
  const ProviderProfileOption({
    required this.id,
    required this.label,
    required this.provider,
    required this.endpoint,
    required this.model,
    required this.selected,
    required this.canDelete,
    this.models = const <String>[],
    this.ready = false,
  });

  final String id;
  final String label;
  final ModelProvider provider;
  final ProviderEndpoint endpoint;
  final String model;
  final bool selected;
  final bool canDelete;
  final List<String> models;
  final bool ready;

  factory ProviderProfileOption.fromJson(Map<String, Object?> json) {
    final provider = ModelProvider.fromWire(json['provider']?.toString());
    return ProviderProfileOption(
      id: json['id']?.toString() ?? '',
      label: json['label']?.toString() ?? '',
      provider: provider,
      endpoint: ProviderEndpoint.fromWire(json['endpoint']?.toString(), provider),
      model: json['model']?.toString() ?? '',
      selected: json['selected'] == true,
      canDelete: json['canDelete'] == true,
      models: asJsonList(json['models']).map((Object? e) => '$e').toList(),
      ready: json['ready'] == true,
    );
  }

  Map<String, Object?> toJson() => <String, Object?>{
        'id': id,
        'label': label,
        'provider': provider.wire,
        'endpoint': endpoint.wire,
        'model': model,
        'selected': selected,
        'canDelete': canDelete,
        'models': models,
        'ready': ready,
      };
}

class ProviderEditState {
  const ProviderEditState({
    this.model = '',
    this.variant = '',
    this.baseUrl = '',
    this.profileId = '',
    this.profileLabel = '',
    this.provider = ModelProvider.openai,
    this.endpoint = ProviderEndpoint.chatCompletions,
    this.manualProfileEnabled = false,
    this.profileOptions = const <ProviderProfileOption>[],
    this.modelOptions = const <String>[],
    this.variantOptions = const <String>[],
    this.defaultVariant,
    this.hasApiKey = false,
    this.service = '',
  });

  final String model;
  final String variant;
  final String baseUrl;
  final String profileId;
  final String profileLabel;
  final ModelProvider provider;
  final ProviderEndpoint endpoint;
  final bool manualProfileEnabled;
  final List<ProviderProfileOption> profileOptions;
  final List<String> modelOptions;
  final List<String> variantOptions;
  final String? defaultVariant;
  final bool hasApiKey;
  final String service;

  factory ProviderEditState.fromJson(Map<String, Object?> json) {
    final provider = ModelProvider.fromWire(json['provider']?.toString());
    return ProviderEditState(
      model: json['model']?.toString() ?? '',
      variant: json['variant']?.toString() ?? '',
      baseUrl: json['baseUrl']?.toString() ?? '',
      profileId: json['profileId']?.toString() ?? '',
      profileLabel: json['profileLabel']?.toString() ?? '',
      provider: provider,
      endpoint: ProviderEndpoint.fromWire(json['endpoint']?.toString(), provider),
      manualProfileEnabled: json['manualProfileEnabled'] == true,
      profileOptions: asJsonList(json['profileOptions'])
          .map((Object? e) => ProviderProfileOption.fromJson(asJsonMap(e)))
          .toList(),
      modelOptions:
          asJsonList(json['modelOptions']).map((Object? e) => '$e').toList(),
      variantOptions:
          asJsonList(json['variantOptions']).map((Object? e) => '$e').toList(),
      defaultVariant: json['defaultVariant']?.toString(),
      hasApiKey: json['hasApiKey'] == true,
      service: json['service']?.toString() ?? '',
    );
  }

  Map<String, Object?> toJson() => <String, Object?>{
        'model': model,
        'variant': variant,
        'baseUrl': baseUrl,
        'profileId': profileId,
        'profileLabel': profileLabel,
        'provider': provider.wire,
        'endpoint': endpoint.wire,
        'manualProfileEnabled': manualProfileEnabled,
        'profileOptions':
            profileOptions.map((ProviderProfileOption p) => p.toJson()).toList(),
        'modelOptions': modelOptions,
        'variantOptions': variantOptions,
        if (defaultVariant != null) 'defaultVariant': defaultVariant,
        'hasApiKey': hasApiKey,
        'service': service,
      };
}

class ServiceEndpointView {
  const ServiceEndpointView({
    required this.endpoint,
    required this.baseUrl,
    this.region = '',
  });

  final ProviderEndpoint endpoint;
  final String baseUrl;
  final String region;

  factory ServiceEndpointView.fromJson(Map<String, Object?> json) =>
      ServiceEndpointView(
        endpoint: ProviderEndpoint.fromWire(json['endpoint']?.toString()),
        baseUrl: json['baseUrl']?.toString() ?? '',
        region: json['region']?.toString() ?? '',
      );
}

class ServiceView {
  const ServiceView({
    required this.id,
    required this.label,
    this.endpoints = const <ServiceEndpointView>[],
    this.keyHint = '',
    this.models = const <String>[],
    this.balance = false,
    this.relayCheck = false,
    this.defaultModel = '',
    this.listsModels = true,
    this.keyPages = const <String, String>{},
  });

  final String id;
  final String label;
  final List<ServiceEndpointView> endpoints;
  final String keyHint;
  final List<String> models;
  final bool balance;
  final bool relayCheck;
  final String defaultModel;
  final bool listsModels;
  final Map<String, String> keyPages;

  factory ServiceView.fromJson(Map<String, Object?> json) {
    final pages = asJsonMap(json['keyPages']);
    return ServiceView(
      id: json['id']?.toString() ?? '',
      label: json['label']?.toString() ?? '',
      endpoints: asJsonList(json['endpoints'])
          .map((Object? e) => ServiceEndpointView.fromJson(asJsonMap(e)))
          .toList(),
      keyHint: json['keyHint']?.toString() ?? '',
      models: asJsonList(json['models']).map((Object? e) => '$e').toList(),
      balance: json['balance'] == true,
      relayCheck: json['relayCheck'] == true,
      defaultModel: json['defaultModel']?.toString() ?? '',
      listsModels: json['listsModels'] != false,
      keyPages: pages.map((String k, Object? v) => MapEntry(k, '$v')),
    );
  }
}

class ModelFacts {
  const ModelFacts({
    this.contextWindow,
    this.maxOutputTokens,
    this.imageInput,
    this.toolCalls,
    this.reasoning,
    this.reasoningEfforts = const <String>[],
    this.requestOutputTokens,
  });

  final int? contextWindow;
  final int? maxOutputTokens;
  final bool? imageInput;
  final bool? toolCalls;
  final bool? reasoning;
  final List<String> reasoningEfforts;
  final int? requestOutputTokens;

  factory ModelFacts.fromJson(Map<String, Object?> json) => ModelFacts(
        contextWindow: asInt(json['contextWindow']),
        maxOutputTokens: asInt(json['maxOutputTokens']),
        imageInput: json['imageInput'] is bool ? json['imageInput'] as bool : null,
        toolCalls: json['toolCalls'] is bool ? json['toolCalls'] as bool : null,
        reasoning: json['reasoning'] is bool ? json['reasoning'] as bool : null,
        reasoningEfforts: asJsonList(json['reasoningEfforts'])
            .map((Object? e) => '$e')
            .toList(),
        requestOutputTokens: asInt(json['requestOutputTokens']),
      );

  Map<String, Object?> toJson() => <String, Object?>{
        if (contextWindow != null) 'contextWindow': contextWindow,
        if (maxOutputTokens != null) 'maxOutputTokens': maxOutputTokens,
        if (imageInput != null) 'imageInput': imageInput,
        if (toolCalls != null) 'toolCalls': toolCalls,
        if (reasoning != null) 'reasoning': reasoning,
        'reasoningEfforts': reasoningEfforts,
        if (requestOutputTokens != null)
          'requestOutputTokens': requestOutputTokens,
      };
}

class ModelSettingsView {
  const ModelSettingsView({
    required this.model,
    this.windowOverride,
    this.defaultWindow = 0,
    this.imageInput = true,
    this.facts = const ModelFacts(),
    this.outputOverride,
  });

  final String model;
  final int? windowOverride;
  final int defaultWindow;
  final bool imageInput;
  final ModelFacts facts;
  final int? outputOverride;

  ModelSettingsView copyWith({
    int? windowOverride,
    bool clearWindowOverride = false,
    bool? imageInput,
    int? outputOverride,
    bool clearOutputOverride = false,
  }) =>
      ModelSettingsView(
        model: model,
        windowOverride:
            clearWindowOverride ? null : (windowOverride ?? this.windowOverride),
        defaultWindow: defaultWindow,
        imageInput: imageInput ?? this.imageInput,
        facts: facts,
        outputOverride:
            clearOutputOverride ? null : (outputOverride ?? this.outputOverride),
      );

  factory ModelSettingsView.fromJson(Map<String, Object?> json) =>
      ModelSettingsView(
        model: json['model']?.toString() ?? '',
        windowOverride: asInt(json['windowOverride']),
        defaultWindow: asInt(json['defaultWindow']) ?? 0,
        imageInput: json['imageInput'] != false,
        facts: ModelFacts.fromJson(asJsonMap(json['facts'])),
        outputOverride: asInt(json['outputOverride']),
      );

  Map<String, Object?> toJson() => <String, Object?>{
        'model': model,
        if (windowOverride != null) 'windowOverride': windowOverride,
        'defaultWindow': defaultWindow,
        'imageInput': imageInput,
        'facts': facts.toJson(),
        if (outputOverride != null) 'outputOverride': outputOverride,
      };
}
