import 'json_rpc.dart';
import 'models.dart';

/// Protocol v3 server reverse-RPC `approval/request` params (`ApprovalRequestParams`).
class ApprovalRequest {
  const ApprovalRequest({
    required this.sessionId,
    required this.turnId,
    required this.approvalId,
    required this.callId,
    required this.toolName,
    this.argumentsJson,
    this.domain = '',
    this.reason = '',
    this.alwaysAsk = false,
    this.expiresAtEpochMillis,
  });

  final String sessionId;
  final String turnId;
  final String approvalId;
  final String callId;
  final String toolName;
  final String? argumentsJson;
  final String domain;
  final String reason;
  final bool alwaysAsk;
  final int? expiresAtEpochMillis;

  String get threadId => sessionId;
  String get pendingId => approvalId;
  int get itemId => stableItemIntId(approvalId);
  ConfirmationMode get mode => ConfirmationMode.askEveryTime;

  factory ApprovalRequest.fromJson(Map<String, Object?> json) => ApprovalRequest(
        sessionId: json['sessionId']?.toString() ?? '',
        turnId: json['turnId']?.toString() ?? '',
        approvalId: json['approvalId']?.toString() ?? '',
        callId: json['callId']?.toString() ?? '',
        toolName: json['tool']?.toString() ?? '',
        argumentsJson: json['argumentsJson']?.toString(),
        domain: json['domain']?.toString() ?? '',
        reason: json['reason']?.toString() ?? '',
        alwaysAsk: json['alwaysAsk'] == true,
        expiresAtEpochMillis: asInt(json['expiresAtEpochMillis']),
      );
}

/// Protocol v3 server notification `approval/resolved` (`ApprovalResolvedNotification`).
class ApprovalResolved {
  const ApprovalResolved({
    required this.sessionId,
    required this.turnId,
    required this.approvalId,
    required this.status,
    this.decidedBy = '',
  });

  final String sessionId;
  final String turnId;
  final String approvalId;
  final ConfirmationStatus status;
  final String decidedBy;

  String get pendingId => approvalId;

  factory ApprovalResolved.fromJson(Map<String, Object?> json) => ApprovalResolved(
        sessionId: json['sessionId']?.toString() ?? '',
        turnId: json['turnId']?.toString() ?? '',
        approvalId: json['approvalId']?.toString() ?? '',
        status: ConfirmationStatus.fromWire(json['decision']?.toString()),
        decidedBy: json['decidedBy']?.toString() ?? '',
      );
}

/// Protocol v3 server notification `question/asked` (`QuestionAskedNotification`).
class QuestionAsked {
  const QuestionAsked({
    required this.sessionId,
    required this.turnId,
    required this.questionId,
    required this.text,
    this.choices = const <String>[],
    this.isAsync = false,
    this.expiresAtEpochMillis,
  });

  final String sessionId;
  final String turnId;
  final String questionId;
  final String text;
  final List<String> choices;
  final bool isAsync;
  final int? expiresAtEpochMillis;

  factory QuestionAsked.fromJson(Map<String, Object?> json) => QuestionAsked(
        sessionId: json['sessionId']?.toString() ?? '',
        turnId: json['turnId']?.toString() ?? '',
        questionId: json['questionId']?.toString() ?? '',
        text: json['text']?.toString() ?? '',
        choices: asJsonList(json['choices']).map((Object? e) => '$e').toList(),
        isAsync: json['async'] == true,
        expiresAtEpochMillis: asInt(json['expiresAtEpochMillis']),
      );
}

/// Presentation mode of an MCP Elicitation / interactive user request.
enum InteractionMode {
  form('form'),
  url('url');

  const InteractionMode(this.wire);
  final String wire;

  static InteractionMode fromWire(String? value) {
    for (final mode in values) {
      if (mode.wire == value) return mode;
    }
    return InteractionMode.form;
  }
}

/// Field value kind for a form interaction.
enum InteractionFieldKind {
  string('string'),
  integer('integer'),
  number('number'),
  boolean('boolean'),
  enumeration('enum');

  const InteractionFieldKind(this.wire);
  final String wire;

  static InteractionFieldKind fromWire(String? value) {
    for (final kind in values) {
      if (kind.wire == value) return kind;
    }
    return InteractionFieldKind.string;
  }
}

/// User decision matching MCP elicitation actions.
enum InteractionDecision {
  accept('accept'),
  decline('decline'),
  cancel('cancel');

  const InteractionDecision(this.wire);
  final String wire;

  static InteractionDecision fromWire(String? value) {
    for (final decision in values) {
      if (decision.wire == value) return decision;
    }
    return InteractionDecision.cancel;
  }
}

/// Schema and display metadata for one flat field in a form interaction.
class InteractionFieldSpec {
  const InteractionFieldSpec({
    required this.name,
    required this.kind,
    this.title = '',
    this.description = '',
    this.required = false,
    this.defaultValue,
    this.options = const <String>[],
    this.optionLabels = const <String, String>{},
    this.format,
    this.minLength,
    this.maxLength,
    this.minimum,
    this.maximum,
    this.sensitive = false,
  });

  final String name;
  final InteractionFieldKind kind;
  final String title;
  final String description;
  final bool required;
  final Object? defaultValue;
  final List<String> options;
  final Map<String, String> optionLabels;
  final String? format;
  final int? minLength;
  final int? maxLength;
  final double? minimum;
  final double? maximum;
  final bool sensitive;

  String get displayLabel => title.isNotEmpty ? title : name;

  factory InteractionFieldSpec.fromJson(Map<String, Object?> json) {
    final rawOptionLabels = asJsonMap(json['optionLabels']);
    return InteractionFieldSpec(
      name: json['name']?.toString() ?? '',
      kind: InteractionFieldKind.fromWire(json['kind']?.toString()),
      title: json['title']?.toString() ?? '',
      description: json['description']?.toString() ?? '',
      required: json['required'] == true,
      defaultValue: json['defaultValue'],
      options: asJsonList(json['options']).map((Object? e) => '$e').toList(),
      optionLabels: rawOptionLabels.map(
        (String k, Object? v) => MapEntry(k, v?.toString() ?? ''),
      ),
      format: json['format']?.toString(),
      minLength: asInt(json['minLength']),
      maxLength: asInt(json['maxLength']),
      minimum: asDouble(json['minimum']),
      maximum: asDouble(json['maximum']),
      sensitive: json['sensitive'] == true,
    );
  }
}

/// Structured user interaction / MCP elicitation waiting for user input.
class InteractionRequest {
  const InteractionRequest({
    required this.interactionId,
    required this.threadId,
    required this.message,
    this.turnId,
    this.mode = InteractionMode.form,
    this.title = '',
    this.fields = const <InteractionFieldSpec>[],
    this.url,
    this.source = '',
    this.createdAtEpochMillis = 0,
    this.expiresAtEpochMillis,
  });

  final String interactionId;
  final String threadId;
  final String? turnId;
  final InteractionMode mode;
  final String message;
  final String title;
  final List<InteractionFieldSpec> fields;
  final String? url;
  final String source;
  final int createdAtEpochMillis;
  final int? expiresAtEpochMillis;

  factory InteractionRequest.fromJson(Map<String, Object?> json) =>
      InteractionRequest(
        interactionId: json['interactionId']?.toString() ?? '',
        threadId: json['sessionId']?.toString() ?? json['threadId']?.toString() ?? '',
        turnId: json['turnId']?.toString(),
        mode: InteractionMode.fromWire(json['mode']?.toString()),
        message: json['message']?.toString() ?? '',
        title: json['title']?.toString() ?? '',
        fields: asJsonList(json['fields'])
            .map((Object? e) => InteractionFieldSpec.fromJson(asJsonMap(e)))
            .toList(),
        url: json['url']?.toString(),
        source: json['source']?.toString() ?? '',
        createdAtEpochMillis: asInt(json['createdAtEpochMillis']) ?? 0,
        expiresAtEpochMillis: asInt(json['expiresAtEpochMillis']),
      );
}

/// User response submitted to `interaction/respond`.
class InteractionResponse {
  const InteractionResponse({
    required this.decision,
    this.values = const <String, Object?>{},
    this.reason,
  });

  final InteractionDecision decision;
  final Map<String, Object?> values;
  final String? reason;

  Map<String, Object?> toJson() => <String, Object?>{
        'decision': decision.wire,
        'values': values,
        if (reason != null) 'reason': reason,
      };
}

/// Server notification `interaction/resolved` payload.
class InteractionResolved {
  const InteractionResolved({
    required this.interactionId,
    required this.threadId,
    required this.decision,
    this.resolvedAtEpochMillis,
    this.reason,
  });

  final String interactionId;
  final String threadId;
  final InteractionDecision decision;
  final int? resolvedAtEpochMillis;
  final String? reason;

  factory InteractionResolved.fromJson(Map<String, Object?> json) =>
      InteractionResolved(
        interactionId: json['interactionId']?.toString() ?? '',
        threadId: json['sessionId']?.toString() ?? json['threadId']?.toString() ?? '',
        decision: InteractionDecision.fromWire(json['decision']?.toString()),
        resolvedAtEpochMillis: asInt(json['resolvedAtEpochMillis']),
        reason: json['reason']?.toString(),
      );
}
