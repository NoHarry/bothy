import 'json_rpc.dart';

/// How a question card may be answered: into the running run, as a late new turn, or read-only.
enum QuestionAnswerMode { active, late, none }

/// A question a run asked the user, reconstructed from trajectory records.
class UserQuestion {
  const UserQuestion({
    required this.id,
    required this.runId,
    required this.sessionId,
    required this.title,
    required this.options,
    required this.state,
  });

  final String id;
  final String runId;
  final String sessionId;
  final String title;
  final List<String> options;
  final String state;

  Map<String, Object?> toJson() => <String, Object?>{
        'id': id,
        'runId': runId,
        'sessionId': sessionId,
        'title': title,
        'options': options,
        'state': state,
      };
}

/// Pair of [UserQuestion] and its current answerability mode.
class QuestionCardEntry {
  const QuestionCardEntry({
    required this.question,
    required this.mode,
  });

  final UserQuestion question;
  final QuestionAnswerMode mode;
}

/// Question fact carried under `record.rich.question`.
class TrajectoryQuestion {
  const TrajectoryQuestion({
    required this.questionId,
    required this.kind,
    required this.text,
    required this.options,
    required this.state,
  });

  final String questionId;
  final String kind;
  final String text;
  final List<String> options;
  final String state;

  factory TrajectoryQuestion.fromJson(Map<String, Object?> json) {
    return TrajectoryQuestion(
      questionId: json['questionId']?.toString() ?? '',
      kind: json['kind']?.toString() ?? '',
      text: json['text']?.toString() ?? '',
      options: asJsonList(json['options']).map((Object? e) => '$e').toList(),
      state: json['state']?.toString() ?? '',
    );
  }
}

/// Minimal trajectory record fields needed for question cards and run inspection.
class TrajectoryRecord {
  const TrajectoryRecord({
    required this.id,
    required this.sessionId,
    required this.runId,
    this.sequence,
    this.question,
  });

  final String id;
  final String sessionId;
  final String runId;
  final int? sequence;
  final TrajectoryQuestion? question;

  factory TrajectoryRecord.fromJson(Map<String, Object?> json) {
    final rich = json['rich'];
    TrajectoryQuestion? question;
    if (rich is Map<Object?, Object?>) {
      final richMap = asJsonMap(rich);
      final rawQuestion = richMap['question'];
      if (rawQuestion is Map<Object?, Object?>) {
        question = TrajectoryQuestion.fromJson(asJsonMap(rawQuestion));
      }
    }
    return TrajectoryRecord(
      id: json['id']?.toString() ?? '',
      sessionId: json['sessionId']?.toString() ?? '',
      runId: json['runId']?.toString() ?? '',
      sequence: asInt(json['sequence']),
      question: question,
    );
  }
}

/// One run group in a thread's trajectory snapshot.
class TrajectoryRunGroup {
  const TrajectoryRunGroup({
    required this.sessionId,
    required this.runId,
    this.requestId,
    this.startedAtEpochMillis,
    this.completedAtEpochMillis,
    this.isActive = false,
    this.records = const <TrajectoryRecord>[],
  });

  final String sessionId;
  final String runId;
  final String? requestId;
  final int? startedAtEpochMillis;
  final int? completedAtEpochMillis;
  final bool isActive;
  final List<TrajectoryRecord> records;

  factory TrajectoryRunGroup.fromJson(Map<String, Object?> json) {
    return TrajectoryRunGroup(
      sessionId: json['sessionId']?.toString() ?? '',
      runId: json['runId']?.toString() ?? '',
      requestId: json['requestId']?.toString(),
      startedAtEpochMillis: asInt(json['startedAtEpochMillis']),
      completedAtEpochMillis: asInt(json['completedAtEpochMillis']),
      isActive: json['isActive'] == true,
      records: asJsonList(json['records'])
          .map((Object? e) => TrajectoryRecord.fromJson(asJsonMap(e)))
          .toList(),
    );
  }
}

/// Current thread trajectory snapshot (`TrajectorySection.trajectory`).
class TrajectorySnapshot {
  const TrajectorySnapshot({
    this.sessionId = '',
    this.runGroups = const <TrajectoryRunGroup>[],
    this.revision = 0,
  });

  final String sessionId;
  final List<TrajectoryRunGroup> runGroups;
  final int revision;

  factory TrajectorySnapshot.fromJson(Map<String, Object?> json) {
    return TrajectorySnapshot(
      sessionId: json['sessionId']?.toString() ?? '',
      runGroups: asJsonList(json['runGroups'])
          .map((Object? e) => TrajectoryRunGroup.fromJson(asJsonMap(e)))
          .toList(),
      revision: asInt(json['revision']) ?? 0,
    );
  }

  /// Extracts all `QUESTION` facts across run groups, matching Kotlin `userQuestions()`.
  List<UserQuestion> userQuestions() {
    final result = <UserQuestion>[];
    for (final group in runGroups) {
      if (sessionId.isNotEmpty &&
          group.sessionId.isNotEmpty &&
          group.sessionId != sessionId) {
        continue;
      }
      final byId = <String, UserQuestion>{};
      final sorted = List<TrajectoryRecord>.from(group.records)
        ..sort((TrajectoryRecord a, TrajectoryRecord b) {
          final sa = a.sequence ?? -1;
          final sb = b.sequence ?? -1;
          return sa.compareTo(sb);
        });
      for (final record in sorted) {
        final fact = record.question;
        if (fact == null || fact.kind != 'QUESTION') continue;
        final previous = byId[fact.questionId];
        byId[fact.questionId] = UserQuestion(
          id: fact.questionId,
          runId: group.runId,
          sessionId: group.sessionId,
          title: fact.text.isNotEmpty ? fact.text : (previous?.title ?? ''),
          options: fact.options.isNotEmpty
              ? fact.options
              : (previous?.options ?? const <String>[]),
          state: fact.state,
        );
      }
      result.addAll(byId.values);
    }
    return result;
  }

  /// Projects visible question cards matching Kotlin `TrajectorySnapshot.questionCards(activeRunId)`.
  List<QuestionCardEntry> questionCards(String? activeRunId) {
    final all = userQuestions();
    final active = all.where((UserQuestion q) => q.runId == activeRunId).toList();
    if (active.isNotEmpty) {
      return active
          .map(
            (UserQuestion q) => QuestionCardEntry(
              question: q,
              mode: q.state == 'PENDING'
                  ? QuestionAnswerMode.active
                  : QuestionAnswerMode.none,
            ),
          )
          .toList();
    }
    if (activeRunId != null) return const <QuestionCardEntry>[];
    String? latestRun;
    for (final group in runGroups) {
      if (group.isActive) {
        latestRun = group.runId;
        break;
      }
    }
    if (latestRun == null && runGroups.isNotEmpty) {
      var bestGroup = runGroups.first;
      var bestStart = bestGroup.startedAtEpochMillis ?? -1;
      for (final group in runGroups.skip(1)) {
        final start = group.startedAtEpochMillis ?? -1;
        if (start > bestStart) {
          bestStart = start;
          bestGroup = group;
        }
      }
      latestRun = bestGroup.runId;
    }
    if (latestRun == null) return const <QuestionCardEntry>[];
    return all
        .where((UserQuestion q) => q.runId == latestRun)
        .map(
          (UserQuestion q) => QuestionCardEntry(
            question: q,
            mode: (q.state == 'PENDING' || q.state == 'EXPIRED')
                ? QuestionAnswerMode.late
                : QuestionAnswerMode.none,
          ),
        )
        .toList();
  }
}
