import 'conversation_models.dart';
import 'json_rpc.dart';
import 'provider_models.dart';

export 'conversation_models.dart';
export 'offer_models.dart';
export 'section_models.dart';
export 'trajectory_models.dart';

/// Single source of truth for Bothy Mobile version matching `pubspec.yaml` (`0.1.0+1`).
const String kBothyMobileVersion = '1.0.0';

/// Canonical KMP 1.0 JSON-RPC wire protocol version (`PROTOCOL_VERSION = 3`).
const int kProtocolVersion = 3;

/// Standard feature strings advertised by `InitializeResult.features` and `server/features`.
abstract final class ServerFeatures {
  static const String models = 'models';
  static const String mobile = 'mobile';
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

/// Protocol v3 approval posture (`DENY_ALL` | `ASK` | `APPROVE_ALL`).
enum ApprovalMode {
  denyAll('DENY_ALL'),
  ask('ASK'),
  approveAll('APPROVE_ALL');

  const ApprovalMode(this.wire);
  final String wire;

  static ApprovalMode fromWire(String? value) {
    final upper = value?.toUpperCase();
    for (final mode in values) {
      if (mode.wire == upper) return mode;
    }
    return ApprovalMode.ask;
  }

  ConfirmationMode toConfirmationMode() => switch (this) {
        ApprovalMode.denyAll => ConfirmationMode.denyAll,
        ApprovalMode.ask => ConfirmationMode.askEveryTime,
        ApprovalMode.approveAll => ConfirmationMode.allowAllSession,
      };

  static ApprovalMode fromConfirmationMode(ConfirmationMode mode) =>
      switch (mode) {
        ConfirmationMode.denyAll => ApprovalMode.denyAll,
        ConfirmationMode.allowAllSession => ApprovalMode.approveAll,
        ConfirmationMode.askEveryTime ||
        ConfirmationMode.allowConfirmedDomains =>
          ApprovalMode.ask,
      };
}

/// Protocol v3 sandbox mode (`STRICT` | `AUTO` | `OFF`).
enum SandboxMode {
  strict('STRICT'),
  auto('AUTO'),
  off('OFF');

  const SandboxMode(this.wire);
  final String wire;

  static SandboxMode fromWire(String? value) {
    final upper = value?.toUpperCase();
    for (final mode in values) {
      if (mode.wire == upper) return mode;
    }
    return SandboxMode.auto;
  }
}

/// Immutable L2 connection permission ceiling bound at `initialize`.
class ConnectionCeiling {
  const ConnectionCeiling({
    this.interactive = true,
    this.maxApprovalMode = ApprovalMode.approveAll,
    this.allowShell = false,
    this.allowFileEdit = true,
    this.minSandboxMode = SandboxMode.auto,
    this.pinnedEndpoint,
  });

  final bool interactive;
  final ApprovalMode maxApprovalMode;
  final bool allowShell;
  final bool allowFileEdit;
  final SandboxMode minSandboxMode;
  final String? pinnedEndpoint;

  Map<String, Object?> toJson() => <String, Object?>{
        'interactive': interactive,
        'maxApprovalMode': maxApprovalMode.wire,
        'allowShell': allowShell,
        'allowFileEdit': allowFileEdit,
        'minSandboxMode': minSandboxMode.wire,
        if (pinnedEndpoint != null) 'pinnedEndpoint': pinnedEndpoint,
      };
}

class ClientInfo {
  const ClientInfo({
    required this.name,
    this.version = kBothyMobileVersion,
    this.title = 'Bothy Mobile',
  });

  final String name;
  final String version;
  final String title;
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
}

/// Canonical Protocol v3 `initialize` response (`InitializeResult`).
class InitializeResult {
  const InitializeResult({
    this.protocolVersion = kProtocolVersion,
    required this.serverName,
    this.serverVersion = '',
    this.features = const <String>{},
    this.configRevision = 0,
    this.canonicalEndpoint,
    this.profileId = '',
    this.workspaceRoot,
    this.approvalMode = ApprovalMode.ask,
    this.sandboxMode = SandboxMode.auto,
    this.shellEnabled = false,
    this.fileEditEnabled = true,
  });

  final int protocolVersion;
  final String serverName;
  final String serverVersion;
  final Set<String> features;
  final int configRevision;
  final String? canonicalEndpoint;
  final String profileId;
  final String? workspaceRoot;
  final ApprovalMode approvalMode;
  final SandboxMode sandboxMode;
  final bool shellEnabled;
  final bool fileEditEnabled;

  ServerInfo get serverInfo => ServerInfo(
        name: serverName,
        version: serverVersion,
        features: features,
      );

  factory InitializeResult.fromJson(Map<String, Object?> json) =>
      InitializeResult(
        protocolVersion: asInt(json['protocolVersion']) ?? kProtocolVersion,
        serverName: json['serverName']?.toString() ?? '',
        serverVersion: json['serverVersion']?.toString() ?? '',
        features: asJsonList(json['features']).map((Object? e) => '$e').toSet(),
        configRevision: asInt(json['configRevision']) ?? 0,
        canonicalEndpoint: json['canonicalEndpoint']?.toString(),
        profileId: json['profileId']?.toString() ?? '',
        workspaceRoot: json['workspaceRoot']?.toString(),
        approvalMode: ApprovalMode.fromWire(json['approvalMode']?.toString()),
        sandboxMode: SandboxMode.fromWire(json['sandboxMode']?.toString()),
        shellEnabled: json['shellEnabled'] == true,
        fileEditEnabled: json['fileEditEnabled'] != false,
      );
}

/// Canonical Protocol v3 `config/get` / `config/changed` snapshot (`ConfigSnapshotDto`).
class ConfigSnapshotDto {
  const ConfigSnapshotDto({
    this.revision = 0,
    this.providerId = '',
    this.model = '',
    this.baseUrl = '',
    this.wire = '',
    this.canonicalEndpoint,
    this.approvalMode = ApprovalMode.ask,
    this.sandboxMode = SandboxMode.auto,
    this.shellEnabled = false,
    this.fileEditEnabled = true,
    this.hasApiKey = false,
    this.headerKeys = const <String>[],
    this.cliPinned = false,
    this.reasoningEffort,
  });

  final int revision;
  final String providerId;
  final String model;
  final String baseUrl;
  final String wire;
  final String? canonicalEndpoint;
  final ApprovalMode approvalMode;
  final SandboxMode sandboxMode;
  final bool shellEnabled;
  final bool fileEditEnabled;
  final bool hasApiKey;
  final List<String> headerKeys;
  final bool cliPinned;
  final String? reasoningEffort;

  factory ConfigSnapshotDto.fromJson(Map<String, Object?> json) =>
      ConfigSnapshotDto(
        revision: asInt(json['revision']) ?? 0,
        providerId: json['providerId']?.toString() ?? '',
        model: json['model']?.toString() ?? '',
        baseUrl: json['baseUrl']?.toString() ?? '',
        wire: json['wire']?.toString() ?? '',
        canonicalEndpoint: json['canonicalEndpoint']?.toString(),
        approvalMode: ApprovalMode.fromWire(json['approvalMode']?.toString()),
        sandboxMode: SandboxMode.fromWire(json['sandboxMode']?.toString()),
        shellEnabled: json['shellEnabled'] == true,
        fileEditEnabled: json['fileEditEnabled'] != false,
        hasApiKey: json['hasApiKey'] == true,
        headerKeys:
            asJsonList(json['headerKeys']).map((Object? e) => '$e').toList(),
        cliPinned: json['cliPinned'] == true,
        reasoningEffort: json['reasoningEffort']?.toString(),
      );

  ProviderEditState toProviderEditState() {
    final normalizedWire = wire.toLowerCase();
    final isAnthropic = normalizedWire.contains('anthropic') ||
        normalizedWire == 'messages' ||
        providerId.toLowerCase() == 'anthropic';
    final provider =
        isAnthropic ? ModelProvider.anthropic : ModelProvider.openai;
    final endpoint = isAnthropic
        ? ProviderEndpoint.messages
        : (normalizedWire.contains('responses')
            ? ProviderEndpoint.responses
            : ProviderEndpoint.chatCompletions);
    return ProviderEditState(
      model: model,
      variant: reasoningEffort ?? '',
      baseUrl: baseUrl,
      profileId: providerId,
      profileLabel: providerId.isNotEmpty ? providerId : provider.label,
      provider: provider,
      endpoint: endpoint,
      hasApiKey: hasApiKey,
      service: providerId,
    );
  }
}

/// Paginated `session/list` response (`SessionPageDto`).
class SessionPageDto {
  const SessionPageDto({
    this.items = const <SessionSummary>[],
    this.nextCursor,
    this.partial = false,
  });

  final List<SessionSummary> items;
  final String? nextCursor;
  final bool partial;

  factory SessionPageDto.fromJson(Map<String, Object?> json) => SessionPageDto(
        items: asJsonList(json['items'])
            .map((Object? e) => SessionSummary.fromJson(asJsonMap(e)))
            .toList(),
        nextCursor: json['nextCursor']?.toString(),
        partial: json['partial'] == true,
      );
}

/// Authoritative `session/read` response (`SessionReadResult`).
class SessionReadResult {
  const SessionReadResult({
    required this.summary,
    this.cursorSeq = 0,
    this.activeTurnId,
    this.items = const <ConversationItem>[],
    this.hasMore = false,
  });

  final SessionSummary summary;
  final int cursorSeq;
  final String? activeTurnId;
  final List<ConversationItem> items;
  final bool hasMore;

  ThreadSnapshot toThreadSnapshot() => ThreadSnapshot(
        threadId: summary.sessionId,
        items: items,
        hasOlder: hasMore,
      );

  factory SessionReadResult.fromJson(Map<String, Object?> json) =>
      SessionReadResult(
        summary: SessionSummary.fromJson(asJsonMap(json['summary'])),
        cursorSeq: asInt(json['cursorSeq']) ?? 0,
        activeTurnId: json['activeTurnId']?.toString(),
        items: asJsonList(json['items'])
            .map((Object? e) => ConversationItem.fromJson(asJsonMap(e)))
            .toList(),
        hasMore: json['hasMore'] == true,
      );
}
