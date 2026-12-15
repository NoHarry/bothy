import 'json_rpc.dart';
import 'provider_models.dart';

/// Wire enum (UPPERCASE): `HTTP`.
enum McpServerKind {
  http('HTTP');

  const McpServerKind(this.wire);
  final String wire;

  static McpServerKind fromWire(String? value) => McpServerKind.http;
}

class McpServer {
  const McpServer({
    required this.id,
    required this.label,
    required this.kind,
    required this.enabled,
    this.url = '',
  });

  final String id;
  final String label;
  final McpServerKind kind;
  final bool enabled;
  final String url;

  factory McpServer.fromJson(Map<String, Object?> json) => McpServer(
        id: json['id']?.toString() ?? '',
        label: json['label']?.toString() ?? '',
        kind: McpServerKind.fromWire(json['kind']?.toString()),
        enabled: json['enabled'] == true,
        url: json['url']?.toString() ?? '',
      );
}

class McpProviderState {
  const McpProviderState({
    required this.id,
    required this.label,
    required this.enabled,
    this.server,
  });

  final String id;
  final String label;
  final bool enabled;
  final McpServer? server;

  bool get isConfiguredServer => server != null;

  factory McpProviderState.fromJson(Map<String, Object?> json) {
    final rawServer = json['server'];
    return McpProviderState(
      id: json['id']?.toString() ?? '',
      label: json['label']?.toString() ?? '',
      enabled: json['enabled'] == true,
      server: rawServer is Map<Object?, Object?>
          ? McpServer.fromJson(asJsonMap(rawServer))
          : null,
    );
  }
}

class McpServerDraft {
  const McpServerDraft({
    this.id,
    required this.label,
    this.kind = McpServerKind.http,
    this.url = '',
    this.token = '',
    this.headers = '',
    this.clearSecrets = false,
    this.query = const <String, String>{},
    this.preferredId,
  });

  final String? id;
  final String label;
  final McpServerKind kind;
  final String url;
  final String token;
  final String headers;
  final bool clearSecrets;
  final Map<String, String> query;
  final String? preferredId;

  Map<String, Object?> toJson() => <String, Object?>{
        if (id != null) 'id': id,
        'label': label,
        'kind': kind.wire,
        'url': url,
        'token': token,
        'headers': headers,
        'clearSecrets': clearSecrets,
        'query': query,
        if (preferredId != null) 'preferredId': preferredId,
      };
}

class McpSecretsView {
  const McpSecretsView({this.token = false, this.headers = 0, this.query = false});

  final bool token;
  final int headers;
  final bool query;

  bool get hasAny => token || headers > 0 || query;

  factory McpSecretsView.fromJson(Map<String, Object?> json) => McpSecretsView(
        token: json['token'] == true,
        headers: asInt(json['headers']) ?? 0,
        query: json['query'] == true,
      );
}

class McpStatusView {
  const McpStatusView({
    this.titles = const <String, String>{},
    this.secrets = const <String, McpSecretsView>{},
    this.mediaProviderId = '',
    this.mediaAccess = false,
  });

  final Map<String, String> titles;
  final Map<String, McpSecretsView> secrets;
  final String mediaProviderId;
  final bool mediaAccess;

  factory McpStatusView.fromJson(Map<String, Object?> json) {
    final titlesMap = asJsonMap(json['titles']);
    final secretsMap = asJsonMap(json['secrets']);
    return McpStatusView(
      titles: titlesMap.map((String k, Object? v) => MapEntry(k, '$v')),
      secrets: secretsMap.map(
        (String k, Object? v) =>
            MapEntry(k, McpSecretsView.fromJson(asJsonMap(v))),
      ),
      mediaProviderId: json['mediaProviderId']?.toString() ?? '',
      mediaAccess: json['mediaAccess'] == true,
    );
  }
}

class McpToolPreview {
  const McpToolPreview({
    required this.name,
    this.title = '',
    this.description = '',
  });

  final String name;
  final String title;
  final String description;

  factory McpToolPreview.fromJson(Map<String, Object?> json) => McpToolPreview(
        name: json['name']?.toString() ?? '',
        title: json['title']?.toString() ?? '',
        description: json['description']?.toString() ?? '',
      );
}

class McpToolsView {
  const McpToolsView({this.tools, this.unavailable});

  final List<McpToolPreview>? tools;
  final Finding? unavailable;

  factory McpToolsView.fromJson(Map<String, Object?> json) {
    final rawTools = json['tools'];
    final rawUnavailable = json['unavailable'];
    return McpToolsView(
      tools: rawTools is List<Object?>
          ? rawTools
              .map((Object? e) => McpToolPreview.fromJson(asJsonMap(e)))
              .toList()
          : null,
      unavailable: rawUnavailable is Map<Object?, Object?>
          ? Finding.fromJson(asJsonMap(rawUnavailable))
          : null,
    );
  }
}

/// Wire enum (UPPERCASE): `OFF` | `CONNECTED` | `WAITING` | `FAILED`.
enum AndroidUseState {
  off('OFF'),
  connected('CONNECTED'),
  waiting('WAITING'),
  failed('FAILED');

  const AndroidUseState(this.wire);
  final String wire;

  static AndroidUseState fromWire(String? value) {
    final upper = value?.toUpperCase();
    for (final state in values) {
      if (state.wire == upper) return state;
    }
    return AndroidUseState.off;
  }
}

class AndroidUseView {
  const AndroidUseView({this.enabled = false, this.state = AndroidUseState.off});

  final bool enabled;
  final AndroidUseState state;

  factory AndroidUseView.fromJson(Map<String, Object?> json) => AndroidUseView(
        enabled: json['enabled'] == true,
        state: AndroidUseState.fromWire(json['state']?.toString()),
      );
}

class BasicToolView {
  const BasicToolView({
    required this.name,
    this.description = '',
    this.enabled = false,
    this.required = false,
  });

  final String name;
  final String description;
  final bool enabled;
  final bool required;

  factory BasicToolView.fromJson(Map<String, Object?> json) => BasicToolView(
        name: json['name']?.toString() ?? '',
        description: json['description']?.toString() ?? '',
        enabled: json['enabled'] == true,
        required: json['required'] == true,
      );
}

class RuntimeSkillView {
  const RuntimeSkillView({
    required this.id,
    required this.label,
    this.description = '',
    this.enabled = false,
    this.custom = false,
  });

  final String id;
  final String label;
  final String description;
  final bool enabled;
  final bool custom;

  factory RuntimeSkillView.fromJson(Map<String, Object?> json) =>
      RuntimeSkillView(
        id: json['id']?.toString() ?? '',
        label: json['label']?.toString() ?? '',
        description: json['description']?.toString() ?? '',
        enabled: json['enabled'] == true,
        custom: json['custom'] == true,
      );
}

class SessionPolicy {
  const SessionPolicy({this.everyWake = false, this.idleMinutes = 5});

  final bool everyWake;
  final int idleMinutes;

  factory SessionPolicy.fromJson(Map<String, Object?> json) => SessionPolicy(
        everyWake: json['everyWake'] == true,
        idleMinutes: asInt(json['idleMinutes']) ?? 5,
      );
}

class Preferences {
  const Preferences({
    this.sessionPolicy = const SessionPolicy(),
    this.basicTools = const <BasicToolView>[],
    this.androidUse = const AndroidUseView(),
    this.runtimeSkills = const <RuntimeSkillView>[],
    this.webLookup = false,
  });

  final SessionPolicy sessionPolicy;
  final List<BasicToolView> basicTools;
  final AndroidUseView androidUse;
  final List<RuntimeSkillView> runtimeSkills;
  final bool webLookup;

  factory Preferences.fromJson(Map<String, Object?> json) => Preferences(
        sessionPolicy: SessionPolicy.fromJson(asJsonMap(json['sessionPolicy'])),
        basicTools: asJsonList(json['basicTools'])
            .map((Object? e) => BasicToolView.fromJson(asJsonMap(e)))
            .toList(),
        androidUse: AndroidUseView.fromJson(asJsonMap(json['androidUse'])),
        runtimeSkills: asJsonList(json['runtimeSkills'])
            .map((Object? e) => RuntimeSkillView.fromJson(asJsonMap(e)))
            .toList(),
        webLookup: json['webLookup'] == true,
      );
}
