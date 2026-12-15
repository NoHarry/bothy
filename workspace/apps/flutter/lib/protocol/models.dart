import 'conversation_models.dart';
import 'json_rpc.dart';
import 'section_models.dart';

export 'conversation_models.dart';
export 'offer_models.dart';
export 'section_models.dart';
export 'trajectory_models.dart';

/// Single source of truth for Bothy Mobile version matching `pubspec.yaml` (`0.1.0+1`).
const String kBothyMobileVersion = '0.1.0';

/// Standard feature strings advertised by `ServerInfo.features` and `server/features`.
abstract final class ServerFeatures {
  static const String plans = 'plans';
  static const String androidUse = 'androidUse';
  static const String deviceMedia = 'deviceMedia';
  static const String cards = 'cards';
  static const String fileWriting = 'fileWriting';
  static const String web = 'web';
  static const String scripts = 'scripts';
  static const String subagents = 'subagents';
  static const String memory = 'memory';
}

/// Device MCP tool server IDs published by `agent-device-capabilities`.
abstract final class DeviceToolServerIds {
  static const String calendar = 'device_calendar';
  static const String notifications = 'device_notification';
  static const String media = 'device_media';
}

class ClientInfo {
  const ClientInfo({
    required this.name,
    this.version = '',
    this.title = '',
  });

  final String name;
  final String version;
  final String title;

  Map<String, Object?> toJson() => <String, Object?>{
        'name': name,
        'version': version,
        'title': title,
      };
}

class ClientCapabilities {
  const ClientCapabilities({
    this.state = true,
    this.approvals = true,
    this.questions = true,
    this.interactions = true,
    this.trajectory = true,
    this.presentation = false,
  });

  final bool state;
  final bool approvals;
  final bool questions;
  final bool interactions;
  final bool trajectory;
  final bool presentation;

  Map<String, Object?> toJson() => <String, Object?>{
        'state': state,
        'approvals': approvals,
        'questions': questions,
        'interactions': interactions,
        'trajectory': trajectory,
        'presentation': presentation,
      };
}

class ServerInfo {
  const ServerInfo({
    required this.name,
    this.version = '',
    this.features = const <String>{},
  });

  final String name;
  final String version;
  final Set<String> features;

  factory ServerInfo.fromJson(Map<String, Object?> json) => ServerInfo(
        name: json['name']?.toString() ?? '',
        version: json['version']?.toString() ?? '',
        features: asJsonList(json['features']).map((Object? e) => '$e').toSet(),
      );
}

class ServerSnapshot {
  const ServerSnapshot({
    this.threads = const <SessionSummary>[],
    this.activeThreadId = '',
    this.thread = const ThreadSnapshot(),
    this.sections = const <StateSection>[],
    this.threadsLoading = false,
  });

  final List<SessionSummary> threads;
  final String activeThreadId;
  final ThreadSnapshot thread;
  final List<StateSection> sections;
  final bool threadsLoading;

  factory ServerSnapshot.fromJson(Map<String, Object?> json) => ServerSnapshot(
        threads: asJsonList(json['threads'])
            .map((Object? e) => SessionSummary.fromJson(asJsonMap(e)))
            .toList(),
        activeThreadId: json['activeThreadId']?.toString() ?? '',
        thread: ThreadSnapshot.fromJson(asJsonMap(json['thread'])),
        sections: asJsonList(json['sections'])
            .map((Object? e) => StateSection.fromJson(asJsonMap(e)))
            .toList(),
        threadsLoading: json['threadsLoading'] == true,
      );
}

class InitializeResult {
  const InitializeResult({
    required this.protocolVersion,
    required this.serverInfo,
    required this.snapshot,
  });

  final int protocolVersion;
  final ServerInfo serverInfo;
  final ServerSnapshot snapshot;

  factory InitializeResult.fromJson(Map<String, Object?> json) =>
      InitializeResult(
        protocolVersion: asInt(json['protocolVersion']) ?? 1,
        serverInfo: ServerInfo.fromJson(asJsonMap(json['serverInfo'])),
        snapshot: ServerSnapshot.fromJson(asJsonMap(json['snapshot'])),
      );
}

class ThreadListResult {
  const ThreadListResult({
    required this.threads,
    required this.activeThreadId,
    this.loading = false,
  });

  final List<SessionSummary> threads;
  final String activeThreadId;
  final bool loading;

  factory ThreadListResult.fromJson(Map<String, Object?> json) =>
      ThreadListResult(
        threads: asJsonList(json['threads'])
            .map((Object? e) => SessionSummary.fromJson(asJsonMap(e)))
            .toList(),
        activeThreadId: json['activeThreadId']?.toString() ?? '',
        loading: json['loading'] == true,
      );
}
