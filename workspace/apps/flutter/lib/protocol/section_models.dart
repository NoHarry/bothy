import 'conversation_models.dart';
import 'json_rpc.dart';
import 'offer_models.dart';
import 'settings_models.dart';
import 'trajectory_models.dart';

/// Wire enum (camelCase): `idle` | `starting` | `working` | `thinking` | `runningTool` | `waitingForApproval` | `blocked` | `failed` | `stopped`.
enum RunActivity {
  idle('idle'),
  starting('starting'),
  working('working'),
  thinking('thinking'),
  runningTool('runningTool'),
  waitingForApproval('waitingForApproval'),
  blocked('blocked'),
  failed('failed'),
  stopped('stopped');

  const RunActivity(this.wire);
  final String wire;

  static RunActivity fromWire(String? value) {
    for (final activity in values) {
      if (activity.wire == value) return activity;
    }
    return RunActivity.idle;
  }
}

/// Wire enum (camelCase): `completed` | `partial` | `blocked` | `replayFailed` | `failed` | `stopped`.
enum RunOutcome {
  completed('completed'),
  partial('partial'),
  blocked('blocked'),
  replayFailed('replayFailed'),
  failed('failed'),
  stopped('stopped');

  const RunOutcome(this.wire);
  final String wire;

  static RunOutcome fromWire(String? value) {
    for (final outcome in values) {
      if (outcome.wire == value) return outcome;
    }
    return RunOutcome.completed;
  }
}

class RunResult {
  const RunResult({required this.outcome, required this.durationMs});

  final RunOutcome outcome;
  final int durationMs;

  factory RunResult.fromJson(Map<String, Object?> json) => RunResult(
        outcome: RunOutcome.fromWire(json['outcome']?.toString()),
        durationMs: asInt(json['durationMs']) ?? 0,
      );
}

class CurrentRequest {
  const CurrentRequest({required this.requestId, required this.text});

  final String requestId;
  final String text;

  factory CurrentRequest.fromJson(Map<String, Object?> json) => CurrentRequest(
        requestId: json['requestId']?.toString() ?? '',
        text: json['text']?.toString() ?? '',
      );
}

class ContextUsage {
  const ContextUsage({
    this.inputTokens,
    this.windowTokens,
    this.awaitingAfterCompaction = false,
  });

  final int? inputTokens;
  final int? windowTokens;
  final bool awaitingAfterCompaction;

  double? get fraction {
    final used = inputTokens;
    final window = windowTokens;
    if (used == null || window == null || window <= 0) return null;
    return (used / window).clamp(0.0, 1.0);
  }

  String? get percentText {
    final f = fraction;
    if (f == null) return null;
    return '${(f * 100).toStringAsFixed(1)}%';
  }

  factory ContextUsage.fromJson(Map<String, Object?> json) => ContextUsage(
        inputTokens: asInt(json['inputTokens']),
        windowTokens: asInt(json['windowTokens']),
        awaitingAfterCompaction: json['awaitingAfterCompaction'] == true,
      );
}

class TokenUsageState {
  const TokenUsageState({
    this.requestCount = 0,
    this.inputTokens = 0,
    this.outputTokens = 0,
    this.reasoningTokens = 0,
    this.totalTokens = 0,
    this.cachedInputTokens = 0,
    this.cacheWriteTokens = 0,
    this.cacheHitTokens = 0,
    this.cacheMissTokens = 0,
  });

  final int requestCount;
  final int inputTokens;
  final int outputTokens;
  final int reasoningTokens;
  final int totalTokens;
  final int cachedInputTokens;
  final int cacheWriteTokens;
  final int cacheHitTokens;
  final int cacheMissTokens;

  bool get hasUsage => requestCount > 0 && totalTokens > 0;

  factory TokenUsageState.fromJson(Map<String, Object?> json) => TokenUsageState(
        requestCount: asInt(json['requestCount']) ?? 0,
        inputTokens: asInt(json['inputTokens']) ?? 0,
        outputTokens: asInt(json['outputTokens']) ?? 0,
        reasoningTokens: asInt(json['reasoningTokens']) ?? 0,
        totalTokens: asInt(json['totalTokens']) ?? 0,
        cachedInputTokens: asInt(json['cachedInputTokens']) ?? 0,
        cacheWriteTokens: asInt(json['cacheWriteTokens']) ?? 0,
        cacheHitTokens: asInt(json['cacheHitTokens']) ?? 0,
        cacheMissTokens: asInt(json['cacheMissTokens']) ?? 0,
      );
}

/// Polymorphic server state section (`type` discriminator). Unknown future sections are preserved safely.
sealed class StateSection {
  const StateSection();

  static StateSection fromJson(Map<String, Object?> json) {
    final type = json['type']?.toString() ?? '';
    return switch (type) {
      'run' => RunSection.fromJson(json),
      'model' => ModelSection.fromJson(json),
      'context' => ContextSection.fromJson(json),
      'mcp' => McpSection.fromJson(json),
      'preferences' => PreferencesSection.fromJson(json),
      'memory' => MemorySection.fromJson(json),
      'usage' => UsageSection.fromJson(json),
      'offers' => OffersSection.fromJson(json),
      'trajectory' => TrajectorySection.fromJson(json),
      'extension' => ExtensionSection.fromJson(json),
      _ => UnknownStateSection(type: type, raw: json),
    };
  }
}

final class RunSection extends StateSection {
  const RunSection({
    this.activity = RunActivity.idle,
    this.tool = '',
    this.runtimeStatus = '',
    this.isRunning = false,
    this.currentRequest,
    this.runStartedAtEpochMillis,
    this.lastRun,
    this.activeSessionCount = 0,
    this.maxActiveSessions = 8,
    this.runningThreads = const <String, String>{},
  });

  final RunActivity activity;
  final String tool;
  final String runtimeStatus;
  final bool isRunning;
  final CurrentRequest? currentRequest;
  final int? runStartedAtEpochMillis;
  final RunResult? lastRun;
  final int activeSessionCount;
  final int maxActiveSessions;
  final Map<String, String> runningThreads;

  factory RunSection.fromJson(Map<String, Object?> json) {
    final rawReq = json['currentRequest'];
    final rawLast = json['lastRun'];
    final rawRunning = asJsonMap(json['runningThreads']);
    return RunSection(
      activity: RunActivity.fromWire(json['activity']?.toString()),
      tool: json['tool']?.toString() ?? '',
      runtimeStatus: json['runtimeStatus']?.toString() ?? '',
      isRunning: json['isRunning'] == true,
      currentRequest: rawReq is Map<Object?, Object?>
          ? CurrentRequest.fromJson(asJsonMap(rawReq))
          : null,
      runStartedAtEpochMillis: asInt(json['runStartedAtEpochMillis']),
      lastRun: rawLast is Map<Object?, Object?>
          ? RunResult.fromJson(asJsonMap(rawLast))
          : null,
      activeSessionCount: asInt(json['activeSessionCount']) ?? 0,
      maxActiveSessions: asInt(json['maxActiveSessions']) ?? 8,
      runningThreads:
          rawRunning.map((String k, Object? v) => MapEntry(k, '$v')),
    );
  }
}

final class ModelSection extends StateSection {
  const ModelSection({
    this.providerLabel = '',
    this.stream = false,
    this.simulated = false,
    this.configSource = '',
    this.confirmationMode = ConfirmationMode.askEveryTime,
    this.configEditor = const ProviderEditState(),
  });

  final String providerLabel;
  final bool stream;
  final bool simulated;
  final String configSource;
  final ConfirmationMode confirmationMode;
  final ProviderEditState configEditor;

  factory ModelSection.fromJson(Map<String, Object?> json) => ModelSection(
        providerLabel: json['providerLabel']?.toString() ?? '',
        stream: json['stream'] == true,
        simulated: json['simulated'] == true,
        configSource: json['configSource']?.toString() ?? '',
        confirmationMode:
            ConfirmationMode.fromWire(json['confirmationMode']?.toString()),
        configEditor:
            ProviderEditState.fromJson(asJsonMap(json['configEditor'])),
      );
}

final class ContextSection extends StateSection {
  const ContextSection({
    this.tokenUsage = const TokenUsageState(),
    this.contextUsage = const ContextUsage(),
  });

  final TokenUsageState tokenUsage;
  final ContextUsage contextUsage;

  factory ContextSection.fromJson(Map<String, Object?> json) => ContextSection(
        tokenUsage: TokenUsageState.fromJson(asJsonMap(json['tokenUsage'])),
        contextUsage: ContextUsage.fromJson(asJsonMap(json['contextUsage'])),
      );
}

final class McpSection extends StateSection {
  const McpSection({this.mcpProviders = const <McpProviderState>[]});

  final List<McpProviderState> mcpProviders;

  factory McpSection.fromJson(Map<String, Object?> json) => McpSection(
        mcpProviders: asJsonList(json['mcpProviders'])
            .map((Object? e) => McpProviderState.fromJson(asJsonMap(e)))
            .toList(),
      );
}

final class PreferencesSection extends StateSection {
  const PreferencesSection({this.preferences = const Preferences()});

  final Preferences preferences;

  factory PreferencesSection.fromJson(Map<String, Object?> json) =>
      PreferencesSection(
        preferences: Preferences.fromJson(asJsonMap(json['preferences'])),
      );
}

final class MemorySection extends StateSection {
  const MemorySection({this.memory = const MemoryView()});

  final MemoryView memory;

  factory MemorySection.fromJson(Map<String, Object?> json) => MemorySection(
        memory: MemoryView.fromJson(asJsonMap(json['memory'])),
      );
}

final class UsageSection extends StateSection {
  const UsageSection({this.revision = 0});

  final int revision;

  factory UsageSection.fromJson(Map<String, Object?> json) =>
      UsageSection(revision: asInt(json['revision']) ?? 0);
}

final class OffersSection extends StateSection {
  const OffersSection({
    this.offers = const <String, Offer>{},
    this.pictures = const <String, GeneratedPicture>{},
  });

  final Map<String, Offer> offers;
  final Map<String, GeneratedPicture> pictures;

  factory OffersSection.fromJson(Map<String, Object?> json) {
    final rawOffers = asJsonMap(json['offers']);
    final rawPictures = asJsonMap(json['pictures']);
    return OffersSection(
      offers: rawOffers.map(
        (String k, Object? v) => MapEntry(k, Offer.fromJson(asJsonMap(v))),
      ),
      pictures: rawPictures.map(
        (String k, Object? v) =>
            MapEntry(k, GeneratedPicture.fromJson(asJsonMap(v))),
      ),
    );
  }
}

final class TrajectorySection extends StateSection {
  const TrajectorySection({this.trajectory = const TrajectorySnapshot()});

  final TrajectorySnapshot trajectory;

  factory TrajectorySection.fromJson(Map<String, Object?> json) =>
      TrajectorySection(
        trajectory: TrajectorySnapshot.fromJson(asJsonMap(json['trajectory'])),
      );
}

final class ExtensionSection extends StateSection {
  const ExtensionSection({
    required this.name,
    this.data = const <String, Object?>{},
  });

  final String name;
  final Map<String, Object?> data;

  factory ExtensionSection.fromJson(Map<String, Object?> json) =>
      ExtensionSection(
        name: json['name']?.toString() ?? '',
        data: asJsonMap(json['data']),
      );
}

final class UnknownStateSection extends StateSection {
  const UnknownStateSection({required this.type, required this.raw});

  final String type;
  final Map<String, Object?> raw;
}
