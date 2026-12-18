import 'dart:convert';

import 'json_rpc.dart';

const String kUserTurnLabel = 'You';
const String kUserSteeringLabel = 'User steering';
const String kShowHtmlTool = 'show_html';
final RegExp kDrawnPagePattern =
    RegExp(r'^drawn-pages/[A-Za-z0-9_-]+/[A-Za-z0-9_-]+\.html$');

/// Stable positive 31-bit integer ID derived from a Protocol v3 string `itemId`.
int stableItemIntId(String rawId) {
  final parsed = int.tryParse(rawId);
  if (parsed != null && parsed > 0) return parsed;
  var hash = 2166136261;
  for (final codeUnit in rawId.codeUnits) {
    hash ^= codeUnit;
    hash = (hash * 16777619) & 0x7fffffff;
  }
  return hash == 0 ? 1 : hash;
}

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
    return switch (upper) {
      'RUNNING' || 'IN_PROGRESS' || 'PENDING' => ToolCallStatus.running,
      'DONE' || 'COMPLETED' => ToolCallStatus.done,
      'FAILED' || 'DECLINED' || 'CANCELLED' => ToolCallStatus.failed,
      _ => ToolCallStatus.unknown,
    };
  }
}

/// UI confirmation mode mapped cleanly to Protocol v3 `ApprovalMode`.
enum ConfirmationMode {
  askEveryTime('ASK_EVERY_TIME'),
  allowConfirmedDomains('ALLOW_CONFIRMED_DOMAINS'),
  allowAllSession('ALLOW_ALL_SESSION'),
  denyAll('DENY_ALL');

  const ConfirmationMode(this.wire);
  final String wire;

  static ConfirmationMode fromWire(String? value) {
    final upper = value?.toUpperCase();
    return switch (upper) {
      'DENY_ALL' => ConfirmationMode.denyAll,
      'APPROVE_ALL' || 'ALLOW_ALL_SESSION' => ConfirmationMode.allowAllSession,
      'ALLOW_CONFIRMED_DOMAINS' => ConfirmationMode.allowConfirmedDomains,
      _ => ConfirmationMode.askEveryTime,
    };
  }
}

/// Confirmation item status (`PENDING` | `APPROVED` | `DENIED` | ...).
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
    return switch (upper) {
      'APPROVED' || 'APPROVE_ONCE' || 'APPROVE_SESSION' || 'COMPLETED' =>
        ConfirmationStatus.approved,
      'DENIED' || 'DENY' || 'DECLINED' => ConfirmationStatus.denied,
      'AUTO_APPROVED' => ConfirmationStatus.autoApproved,
      'AUTO_DENIED' => ConfirmationStatus.autoDenied,
      'CONSUMED' => ConfirmationStatus.consumed,
      'EXPIRED' => ConfirmationStatus.expired,
      'FAILED' || 'CANCELLED' => ConfirmationStatus.failed,
      _ => ConfirmationStatus.pending,
    };
  }
}

/// Protocol v3 wire enum: `APPROVE_ONCE` | `APPROVE_SESSION` | `DENY`.
enum ApprovalDecision {
  approveOnce('APPROVE_ONCE'),
  approveSession('APPROVE_SESSION'),
  deny('DENY');

  const ApprovalDecision(this.wire);
  final String wire;

  static const ApprovalDecision approve = ApprovalDecision.approveOnce;

  bool get isApprove =>
      this == ApprovalDecision.approveOnce ||
      this == ApprovalDecision.approveSession;
}

/// Canonical Protocol v3 `SessionSummaryDto`.
class SessionSummary {
  const SessionSummary({
    required this.sessionId,
    required this.title,
    required this.updatedAtEpochMillis,
    this.createdAtEpochMillis = 0,
    this.headSeq = 0,
    this.pinned = false,
    this.status = 'IDLE',
    this.parentSessionId,
    this.alias,
    this.workspaceId,
    this.pendingChildReports = 0,
  });

  final String sessionId;
  final String title;
  final int updatedAtEpochMillis;
  final int createdAtEpochMillis;
  final int headSeq;
  final bool pinned;
  final String status;
  final String? parentSessionId;
  final String? alias;
  final String? workspaceId;
  final int pendingChildReports;

  String get lifecycleStatus => status;
  bool get isRunning => status.toUpperCase() == 'RUNNING';

  factory SessionSummary.fromJson(Map<String, Object?> json) => SessionSummary(
        sessionId: json['sessionId']?.toString() ?? '',
        title: json['title']?.toString() ?? '',
        updatedAtEpochMillis: asInt(json['updatedAtEpochMillis']) ?? 0,
        createdAtEpochMillis: asInt(json['createdAtEpochMillis']) ?? 0,
        headSeq: asInt(json['headSeq']) ?? 0,
        pinned: json['pinned'] == true,
        status: json['status']?.toString() ?? 'IDLE',
        parentSessionId: json['parentSessionId']?.toString(),
        alias: json['alias']?.toString(),
        workspaceId: json['workspaceId']?.toString(),
        pendingChildReports: asInt(json['pendingChildReports']) ?? 0,
      );
}

/// Drawn HTML page metadata extracted from a completed `show_html` tool call.
class ShownPage {
  const ShownPage({required this.reference, required this.title});

  final String reference;
  final String title;
}

/// One server-ordered row in a session transcript decoded from Protocol v3 `SessionItemDto`.
sealed class ConversationItem {
  const ConversationItem({
    required this.id,
    this.rawItemId = '',
    this.turnId,
    this.at,
  });

  final int id;
  final String rawItemId;
  final String? turnId;
  final int? at;

  bool get foldedByDefault => switch (this) {
        MessageItem(:final role) => role == TranscriptRole.thinking ||
            role == TranscriptRole.status ||
            role == TranscriptRole.runtime,
        ToolCallItem() || RuntimePhaseItem() => true,
        UserMessageItem() || ApprovalItem() || UnknownConversationItem() =>
          false,
      };

  static ConversationItem fromJson(Map<String, Object?> json) {
    final rawId = json['itemId']?.toString() ?? '';
    final id = rawId.isNotEmpty
        ? stableItemIntId(rawId)
        : (asInt(json['id']) ?? 0);
    final kind = (json['kind']?.toString() ?? '').toUpperCase();
    final turnId = json['turnId']?.toString();
    final meta = asJsonMap(json['metadata']);
    return switch (kind) {
      'USER_MESSAGE' || 'USER_STEER' =>
        _userMessageFromJson(id, rawId, kind, json, meta, turnId),
      'TURN_FAILED' || 'AGENT_MESSAGE' || 'REASONING' || 'NOTICE' =>
        _messageFromJson(id, rawId, kind, json, meta, turnId),
      'TOOL_CALL' => _toolCallFromJson(id, rawId, json, meta, turnId),
      'APPROVAL' => _approvalFromJson(id, rawId, json, meta, turnId),
      'QUESTION' => RuntimePhaseItem(
          id: id,
          rawItemId: rawId,
          title: 'Question',
          body: json['text']?.toString() ?? '',
          turnId: turnId,
        ),
      _ => UnknownConversationItem(
          id: id,
          rawItemId: rawId,
          type: kind,
          raw: json,
          turnId: turnId,
        ),
    };
  }

  static UserMessageItem _userMessageFromJson(
    int id,
    String rawId,
    String kind,
    Map<String, Object?> json,
    Map<String, Object?> meta,
    String? turnId,
  ) {
    final text = json['text']?.toString() ?? '';
    final isSteering =
        kind == 'USER_STEER' || meta['origin']?.toString() == 'STEERING';
    return UserMessageItem(
      id: id,
      rawItemId: rawId,
      label: isSteering ? kUserSteeringLabel : kUserTurnLabel,
      preview: text,
      fullText: text,
      turnId: turnId,
    );
  }

  static MessageItem _messageFromJson(
    int id,
    String rawId,
    String kind,
    Map<String, Object?> json,
    Map<String, Object?> meta,
    String? turnId,
  ) {
    final completed = (json['status']?.toString().toUpperCase() ?? '') == 'COMPLETED';
    final (role, content, isFinal) = switch (kind) {
      'TURN_FAILED' => (
          TranscriptRole.error,
          meta['errorMessage']?.toString() ?? json['text']?.toString() ?? '',
          true,
        ),
      'AGENT_MESSAGE' => (
          TranscriptRole.assistant,
          json['text']?.toString() ?? '',
          completed,
        ),
      'REASONING' => (
          TranscriptRole.thinking,
          json['text']?.toString() ?? '',
          completed,
        ),
      _ => (TranscriptRole.notice, json['text']?.toString() ?? '', true),
    };
    return MessageItem(
      id: id,
      rawItemId: rawId,
      role: role,
      content: content,
      isFinal: isFinal,
      turnId: turnId,
    );
  }

  static ToolCallItem _toolCallFromJson(
    int id,
    String rawId,
    Map<String, Object?> json,
    Map<String, Object?> meta,
    String? turnId,
  ) =>
      ToolCallItem(
        id: id,
        rawItemId: rawId,
        toolCallId: meta['callId']?.toString() ?? rawId,
        toolName: json['tool']?.toString() ?? '',
        rawStatus: json['status']?.toString() ?? '',
        argumentsJson: json['argumentsJson']?.toString(),
        resultJson: json['output']?.toString(),
        status: ToolCallStatus.fromWire(json['status']?.toString()),
        startedAt: 0,
        turnId: turnId,
      );

  static ApprovalItem _approvalFromJson(
    int id,
    String rawId,
    Map<String, Object?> json,
    Map<String, Object?> meta,
    String? turnId,
  ) =>
      ApprovalItem(
        id: id,
        rawItemId: rawId,
        pendingId: meta['approvalId']?.toString() ?? rawId,
        domain: meta['domain']?.toString() ?? '',
        mode: ConfirmationMode.askEveryTime,
        status: ConfirmationStatus.fromWire(
          meta['state']?.toString() ?? json['status']?.toString(),
        ),
        createdAt: 0,
        alwaysAsk: meta['alwaysAsk']?.toString() == 'true',
        turnId: turnId,
      );
}

final class UserMessageItem extends ConversationItem {
  const UserMessageItem({
    required super.id,
    super.rawItemId,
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
}

final class MessageItem extends ConversationItem {
  const MessageItem({
    required super.id,
    super.rawItemId,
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
        rawItemId: rawItemId,
        role: role,
        content: content + delta,
        isFinal: isFinal,
        turnId: turnId,
        at: at,
      );
}

final class ToolCallItem extends ConversationItem {
  const ToolCallItem({
    required super.id,
    super.rawItemId,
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
}

final class ApprovalItem extends ConversationItem {
  const ApprovalItem({
    required super.id,
    super.rawItemId,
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
}

final class RuntimePhaseItem extends ConversationItem {
  const RuntimePhaseItem({
    required super.id,
    super.rawItemId,
    required this.title,
    required this.body,
    this.markdown = false,
    super.turnId,
    super.at,
  });

  final String title;
  final String body;
  final bool markdown;
}

final class UnknownConversationItem extends ConversationItem {
  const UnknownConversationItem({
    required super.id,
    super.rawItemId,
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
}
