import 'dart:convert';

import 'json_rpc.dart';

const String kUserTurnLabel = 'You';
const String kUserSteeringLabel = 'User steering';
const String kShowHtmlTool = 'show_html';
final RegExp kDrawnPagePattern =
    RegExp(r'^drawn-pages/[A-Za-z0-9_-]+/[A-Za-z0-9_-]+\.html$');

/// Wire enum (UPPERCASE): `ASSISTANT` | `THINKING` | `RUNTIME` | `STATUS` | `ERROR` | `NOTICE`.
enum TranscriptRole {
  assistant('ASSISTANT'),
  thinking('THINKING'),
  runtime('RUNTIME'),
  status('STATUS'),
  error('ERROR'),
  notice('NOTICE');

  const TranscriptRole(this.wire);
  final String wire;

  static TranscriptRole fromWire(String? value) {
    final upper = value?.toUpperCase();
    for (final role in values) {
      if (role.wire == upper) return role;
    }
    return TranscriptRole.assistant;
  }
}

/// Wire enum (UPPERCASE): `RUNNING` | `DONE` | `FAILED` | `UNKNOWN`.
enum ToolCallStatus {
  running('RUNNING'),
  done('DONE'),
  failed('FAILED'),
  unknown('UNKNOWN');

  const ToolCallStatus(this.wire);
  final String wire;

  static ToolCallStatus fromWire(String? value) {
    final upper = value?.toUpperCase();
    for (final status in values) {
      if (status.wire == upper) return status;
    }
    return ToolCallStatus.unknown;
  }
}

/// Wire enum (UPPERCASE): `ASK_EVERY_TIME` | `ALLOW_CONFIRMED_DOMAINS` | `ALLOW_ALL_SESSION` | `DENY_ALL`.
enum ConfirmationMode {
  askEveryTime('ASK_EVERY_TIME'),
  allowConfirmedDomains('ALLOW_CONFIRMED_DOMAINS'),
  allowAllSession('ALLOW_ALL_SESSION'),
  denyAll('DENY_ALL');

  const ConfirmationMode(this.wire);
  final String wire;

  static ConfirmationMode fromWire(String? value) {
    final upper = value?.toUpperCase();
    for (final mode in values) {
      if (mode.wire == upper) return mode;
    }
    return ConfirmationMode.askEveryTime;
  }
}

/// Wire enum (UPPERCASE): `PENDING` | `APPROVED` | `DENIED` | ...
enum ConfirmationStatus {
  pending('PENDING'),
  approved('APPROVED'),
  denied('DENIED'),
  autoApproved('AUTO_APPROVED'),
  autoDenied('AUTO_DENIED'),
  consumed('CONSUMED'),
  expired('EXPIRED'),
  failed('FAILED');

  const ConfirmationStatus(this.wire);
  final String wire;

  static ConfirmationStatus fromWire(String? value) {
    final upper = value?.toUpperCase();
    for (final status in values) {
      if (status.wire == upper) return status;
    }
    return ConfirmationStatus.pending;
  }
}

/// Wire enum (lowercase): `approve` | `deny`.
enum ApprovalDecision {
  approve('approve'),
  deny('deny');

  const ApprovalDecision(this.wire);
  final String wire;
}

class SessionSummary {
  const SessionSummary({
    required this.sessionId,
    required this.title,
    required this.updatedAtEpochMillis,
    this.turnCount = 0,
    this.compactedSummary = '',
    this.lifecycleStatus = 'IDLE',
    this.completionOutcome = 'UNKNOWN',
    this.logHealth = 'UNKNOWN',
  });

  final String sessionId;
  final String title;
  final int updatedAtEpochMillis;
  final int turnCount;
  final String compactedSummary;
  final String lifecycleStatus;
  final String completionOutcome;
  final String logHealth;

  factory SessionSummary.fromJson(Map<String, Object?> json) => SessionSummary(
        sessionId: json['sessionId']?.toString() ?? '',
        title: json['title']?.toString() ?? '',
        updatedAtEpochMillis: asInt(json['updatedAtEpochMillis']) ?? 0,
        turnCount: asInt(json['turnCount']) ?? 0,
        compactedSummary: json['compactedSummary']?.toString() ?? '',
        lifecycleStatus: json['lifecycleStatus']?.toString() ?? 'IDLE',
        completionOutcome: json['completionOutcome']?.toString() ?? 'UNKNOWN',
        logHealth: json['logHealth']?.toString() ?? 'UNKNOWN',
      );
}

/// Drawn HTML page metadata extracted from a completed `show_html` tool call.
class ShownPage {
  const ShownPage({required this.reference, required this.title});

  final String reference;
  final String title;
}

/// One server-ordered row in a thread transcript. Item IDs are opaque (never sort numerically).
sealed class ConversationItem {
  const ConversationItem({required this.id, this.turnId, this.at});

  final int id;
  final String? turnId;
  final int? at;

  bool get foldedByDefault => switch (this) {
        MessageItem(:final role) => role == TranscriptRole.thinking ||
            role == TranscriptRole.status ||
            role == TranscriptRole.runtime,
        ToolCallItem() || RuntimePhaseItem() => true,
        UserMessageItem() || ApprovalItem() || UnknownConversationItem() => false,
      };

  static ConversationItem fromJson(Map<String, Object?> json) {
    final type = json['type']?.toString() ?? '';
    return switch (type) {
      'userMessage' => UserMessageItem.fromJson(json),
      'message' => MessageItem.fromJson(json),
      'toolCall' => ToolCallItem.fromJson(json),
      'approval' => ApprovalItem.fromJson(json),
      'runtimePhase' => RuntimePhaseItem.fromJson(json),
      _ => UnknownConversationItem(
          id: asInt(json['id']) ?? 0,
          type: type,
          raw: json,
          turnId: json['turnId']?.toString(),
          at: asInt(json['at']),
        ),
    };
  }
}

final class UserMessageItem extends ConversationItem {
  const UserMessageItem({
    required super.id,
    required this.label,
    required this.preview,
    required this.fullText,
    super.turnId,
    super.at,
  });

  final String label;
  final String preview;
  final String fullText;

  bool get isSteering => label == kUserSteeringLabel;
  bool get isTurnStart => !isSteering;

  factory UserMessageItem.fromJson(Map<String, Object?> json) =>
      UserMessageItem(
        id: asInt(json['id']) ?? 0,
        label: json['label']?.toString() ?? kUserTurnLabel,
        preview: json['preview']?.toString() ?? '',
        fullText: json['fullText']?.toString() ?? '',
        turnId: json['turnId']?.toString(),
        at: asInt(json['at']),
      );
}

final class MessageItem extends ConversationItem {
  const MessageItem({
    required super.id,
    required this.role,
    required this.content,
    this.isFinal = false,
    super.turnId,
    super.at,
  });

  final TranscriptRole role;
  final String content;
  final bool isFinal;

  MessageItem appendDelta(String delta) => MessageItem(
        id: id,
        role: role,
        content: content + delta,
        isFinal: isFinal,
        turnId: turnId,
        at: at,
      );

  factory MessageItem.fromJson(Map<String, Object?> json) => MessageItem(
        id: asInt(json['id']) ?? 0,
        role: TranscriptRole.fromWire(json['role']?.toString()),
        content: json['content']?.toString() ?? '',
        isFinal: json['final'] == true,
        turnId: json['turnId']?.toString(),
        at: asInt(json['at']),
      );
}

final class ToolCallItem extends ConversationItem {
  const ToolCallItem({
    required super.id,
    required this.toolName,
    required this.status,
    required this.startedAt,
    this.toolCallId = '',
    this.rawStatus = '',
    this.argumentsJson,
    this.resultJson,
    this.finishedAt,
    super.turnId,
    super.at,
  });

  final String toolCallId;
  final String toolName;
  final String rawStatus;
  final String? argumentsJson;
  final String? resultJson;
  final ToolCallStatus status;
  final int startedAt;
  final int? finishedAt;

  bool get isShowHtml =>
      toolName == kShowHtmlTool || toolName.endsWith('__$kShowHtmlTool');

  /// Extracts a safe `drawn-pages/...` reference from a completed `show_html` call.
  ShownPage? shownPage() {
    if (status != ToolCallStatus.done || !isShowHtml) return null;
    final raw = resultJson;
    if (raw == null || raw.isEmpty) return null;
    final payload = _tryParseObject(raw) ?? _tryParseResultLine(raw);
    if (payload == null) return null;
    final reference = payload['page']?.toString();
    if (reference == null || !kDrawnPagePattern.hasMatch(reference)) return null;
    return ShownPage(
      reference: reference,
      title: payload['title']?.toString() ?? '',
    );
  }

  static Map<String, Object?>? _tryParseObject(String raw) {
    try {
      final decoded = jsonDecode(raw);
      return decoded is Map<Object?, Object?> ? asJsonMap(decoded) : null;
    } on FormatException {
      return null;
    }
  }

  static Map<String, Object?>? _tryParseResultLine(String raw) {
    for (final line in raw.split('\n')) {
      final trimmed = line.trim();
      if (trimmed.startsWith('result=')) {
        return _tryParseObject(trimmed.substring('result='.length).trim());
      }
    }
    return null;
  }

  factory ToolCallItem.fromJson(Map<String, Object?> json) {
    final rawStatus = json['status']?.toString() ?? '';
    return ToolCallItem(
      id: asInt(json['id']) ?? 0,
      toolCallId: json['toolCallId']?.toString() ?? '',
      toolName: json['toolName']?.toString() ?? '',
      rawStatus: rawStatus,
      argumentsJson: json['argumentsJson']?.toString(),
      resultJson: json['resultJson']?.toString(),
      status: ToolCallStatus.fromWire(rawStatus),
      startedAt: asInt(json['startedAt']) ?? 0,
      finishedAt: asInt(json['finishedAt']),
      turnId: json['turnId']?.toString(),
      at: asInt(json['at']),
    );
  }
}

final class ApprovalItem extends ConversationItem {
  const ApprovalItem({
    required super.id,
    required this.pendingId,
    required this.mode,
    required this.createdAt,
    this.domain = '',
    this.status = ConfirmationStatus.pending,
    this.resolvedAt,
    this.alwaysAsk = false,
    super.turnId,
    super.at,
  });

  final String pendingId;
  final String domain;
  final ConfirmationMode mode;
  final ConfirmationStatus status;
  final int createdAt;
  final int? resolvedAt;
  final bool alwaysAsk;

  factory ApprovalItem.fromJson(Map<String, Object?> json) => ApprovalItem(
        id: asInt(json['id']) ?? 0,
        pendingId: json['pendingId']?.toString() ?? '',
        domain: json['domain']?.toString() ?? '',
        mode: ConfirmationMode.fromWire(json['mode']?.toString()),
        status: ConfirmationStatus.fromWire(json['status']?.toString()),
        createdAt: asInt(json['createdAt']) ?? 0,
        resolvedAt: asInt(json['resolvedAt']),
        alwaysAsk: json['alwaysAsk'] == true,
        turnId: json['turnId']?.toString(),
        at: asInt(json['at']),
      );
}

final class RuntimePhaseItem extends ConversationItem {
  const RuntimePhaseItem({
    required super.id,
    required this.title,
    required this.body,
    this.markdown = false,
    super.turnId,
    super.at,
  });

  final String title;
  final String body;
  final bool markdown;

  factory RuntimePhaseItem.fromJson(Map<String, Object?> json) =>
      RuntimePhaseItem(
        id: asInt(json['id']) ?? 0,
        title: json['title']?.toString() ?? '',
        body: json['body']?.toString() ?? '',
        markdown: json['markdown'] == true,
        turnId: json['turnId']?.toString(),
        at: asInt(json['at']),
      );
}

final class UnknownConversationItem extends ConversationItem {
  const UnknownConversationItem({
    required super.id,
    required this.type,
    required this.raw,
    super.turnId,
    super.at,
  });

  final String type;
  final Map<String, Object?> raw;
}

class ThreadSnapshot {
  const ThreadSnapshot({
    this.threadId = '',
    this.items = const <ConversationItem>[],
    this.hasOlder = false,
  });

  final String threadId;
  final List<ConversationItem> items;
  final bool hasOlder;

  factory ThreadSnapshot.fromJson(Map<String, Object?> json) => ThreadSnapshot(
        threadId: json['threadId']?.toString() ?? '',
        items: asJsonList(json['items'])
            .map((Object? e) => ConversationItem.fromJson(asJsonMap(e)))
            .toList(),
        hasOlder: json['hasOlder'] == true,
      );
}
