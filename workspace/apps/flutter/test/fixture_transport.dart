import 'dart:async';
import 'dart:convert';

import 'package:bothy_mobile/transport/bothy_transport.dart';
import 'package:bothy_mobile/transport/device_bridge.dart';

/// Deterministic in-memory [BothyTransport] for Protocol v3 RPC, store, and widget tests.
class FixtureTransport implements BothyTransport {
  FixtureTransport({this.onRequest});

  final FutureOr<Object?> Function(String method, Map<String, Object?> params)?
      onRequest;

  final StreamController<String> _incoming = StreamController<String>.broadcast();
  final Completer<void> _done = Completer<void>();
  final List<Map<String, Object?>> sentMessages = <Map<String, Object?>>[];
  final List<String> sentMethods = <String>[];
  final Map<String, Completer<Map<String, Object?>>> _reverseWaiters =
      <String, Completer<Map<String, Object?>>>{};
  bool _closed = false;

  Future<void> Function(String frame)? sendHook;
  Future<void> Function()? closeHook;

  @override
  Stream<String> get incoming => _incoming.stream;

  @override
  Future<void> get done => _done.future;

  @override
  bool get isClosed => _closed;

  int get pendingReverseWaiterCount => _reverseWaiters.length;

  void emitNotification(String method, Map<String, Object?> params) {
    if (_closed) return;
    _incoming.add(
      jsonEncode(<String, Object?>{'method': method, 'params': params}),
    );
  }

  Future<Map<String, Object?>> sendReverseRequest({
    required Object id,
    required String method,
    required Map<String, Object?> params,
  }) {
    final key = id is String ? 's:$id' : 'n:$id';
    final completer = Completer<Map<String, Object?>>();
    _reverseWaiters[key] = completer;
    _incoming.add(
      jsonEncode(<String, Object?>{
        'id': id,
        'method': method,
        'params': params,
      }),
    );
    return completer.future;
  }

  void emitRaw(String frame) {
    if (_closed) return;
    _incoming.add(frame);
  }

  @override
  Future<void> send(String frame) async {
    if (_closed) {
      throw const TransportException('FixtureTransport is closed.');
    }
    if (sendHook != null) await sendHook!(frame);
    final decoded = jsonDecode(frame) as Map<String, Object?>;
    sentMessages.add(decoded);

    final method = decoded['method'];
    final id = decoded['id'];
    if (method is String) {
      sentMethods.add(method);
      if (id != null && onRequest != null) {
        final rawParams = decoded['params'];
        final params = rawParams is Map<Object?, Object?>
            ? rawParams.map((Object? k, Object? v) => MapEntry('$k', v))
            : const <String, Object?>{};
        scheduleMicrotask(() => _dispatchRequest(id, method, params));
      }
      return;
    }

    if (id != null) {
      final key = id is String ? 's:$id' : 'n:$id';
      final waiter = _reverseWaiters.remove(key);
      if (waiter != null && !waiter.isCompleted) waiter.complete(decoded);
    }
  }

  Future<void> _dispatchRequest(
    Object id,
    String method,
    Map<String, Object?> params,
  ) async {
    if (_closed) return;
    try {
      final result = await onRequest!(method, params);
      if (_closed) return;
      if (result is FixtureRpcError) {
        _incoming.add(
          jsonEncode(<String, Object?>{
            'id': id,
            'error': <String, Object?>{
              'code': result.code,
              'message': result.message,
              if (result.data != null) 'data': result.data,
            },
          }),
        );
      } else {
        _incoming.add(
          jsonEncode(<String, Object?>{
            'id': id,
            'result': result ?? const <String, Object?>{},
          }),
        );
      }
    } catch (error) {
      if (_closed) return;
      _incoming.add(
        jsonEncode(<String, Object?>{
          'id': id,
          'error': <String, Object?>{
            'code': -32603,
            'message': error.toString(),
          },
        }),
      );
    }
  }

  @override
  Future<void> close() async {
    if (_closed) return;
    if (closeHook != null) await closeHook!();
    if (_closed) return;
    _closed = true;
    if (!_done.isCompleted) _done.complete();
    await _incoming.close();
  }
}

/// Sentinel returned from [FixtureTransport.onRequest] to reply with a JSON-RPC error.
class FixtureRpcError {
  const FixtureRpcError(this.code, this.message, {this.data});

  final int code;
  final String message;
  final Object? data;
}

/// Fake [DeviceBridge] recording native actions and returning configurable status.
class FakeDeviceBridge implements DeviceBridge {
  FakeDeviceBridge({
    this.status = const DeviceStatus(
      platform: 'android',
      embeddedRuntime: true,
      androidUseSupported: true,
      deviceToolsSupported: true,
      accessibilityEnabled: false,
      accessibilityConnected: false,
      notificationListenerEnabled: false,
      calendarPermissionGranted: false,
      notificationPermissionGranted: true,
      androidApiLevel: 35,
    ),
    this.openAccessibilityResult = true,
    this.openNotificationListenerResult = true,
    this.requestCalendarResult = true,
    this.requestNotificationResult = true,
  });

  DeviceStatus status;
  bool openAccessibilityResult;
  bool openNotificationListenerResult;
  bool requestCalendarResult;
  bool requestNotificationResult;

  int accessibilityOpenCount = 0;
  int notificationListenerOpenCount = 0;
  int calendarRequestCount = 0;
  int notificationRequestCount = 0;

  @override
  Future<DeviceStatus> getDeviceStatus() async => status;

  @override
  Future<bool> openAccessibilitySettings() async {
    accessibilityOpenCount++;
    return openAccessibilityResult;
  }

  @override
  Future<bool> openNotificationListenerSettings() async {
    notificationListenerOpenCount++;
    return openNotificationListenerResult;
  }

  @override
  Future<bool> requestCalendarPermissions() async {
    calendarRequestCount++;
    return requestCalendarResult;
  }

  @override
  Future<bool> requestNotificationPermission() async {
    notificationRequestCount++;
    return requestNotificationResult;
  }
}

/// Builds a canonical Protocol v3 `initialize` result payload.
Map<String, Object?> sampleInitializeResult({
  String serverName = 'bothy-mobile-server',
  String serverVersion = '1.0.0',
  int configRevision = 1,
  String approvalMode = 'ASK',
  String sandboxMode = 'READ_ONLY',
  List<String> features = const <String>['memory', 'cards', 'web'],
}) =>
    <String, Object?>{
      'protocolVersion': 3,
      'serverName': serverName,
      'serverVersion': serverVersion,
      'configRevision': configRevision,
      'approvalMode': approvalMode,
      'sandboxMode': sandboxMode,
      'shellEnabled': false,
      'fileEditEnabled': false,
      'features': features,
      'capabilities': <String, Object?>{
        'streaming': true,
        'approvals': true,
        'questions': true,
      },
    };

/// Builds a canonical Protocol v3 `config/get` snapshot payload.
Map<String, Object?> sampleConfigSnapshot({
  int revision = 1,
  String providerId = 'deepseek',
  String wire = 'chat_completions',
  String baseUrl = 'https://api.deepseek.com',
  String model = 'deepseek-chat',
  bool hasApiKey = true,
  String approvalMode = 'ASK',
  String sandboxMode = 'READ_ONLY',
  String? reasoningEffort,
}) =>
    <String, Object?>{
      'revision': revision,
      'providerId': providerId,
      'wire': wire,
      'baseUrl': baseUrl,
      'model': model,
      'hasApiKey': hasApiKey,
      'approvalMode': approvalMode,
      'sandboxMode': sandboxMode,
      'shellEnabled': false,
      'fileEditEnabled': false,
      'reasoningEffort': ?reasoningEffort,
    };

/// Builds a canonical Protocol v3 `SessionSummaryDto` map.
Map<String, Object?> sampleSessionSummary({
  required String sessionId,
  String title = 'New session',
  int updatedAtEpochMillis = 1700000000000,
  int headSeq = 1,
  String status = 'IDLE',
}) =>
    <String, Object?>{
      'sessionId': sessionId,
      'title': title,
      'createdAtEpochMillis': updatedAtEpochMillis - 1000,
      'updatedAtEpochMillis': updatedAtEpochMillis,
      'headSeq': headSeq,
      'status': status,
    };

/// Builds a canonical Protocol v3 `SessionItemDto` map.
Map<String, Object?> sampleSessionItem({
  required String itemId,
  String turnId = 'turn-1',
  required String kind,
  required String text,
  String status = 'COMPLETED',
  String? tool,
  String? argumentsJson,
  String? output,
  String? errorCode,
  Map<String, String> metadata = const <String, String>{},
}) =>
    <String, Object?>{
      'itemId': itemId,
      'turnId': turnId,
      'kind': kind,
      'status': status,
      'text': text,
      'tool': ?tool,
      'argumentsJson': ?argumentsJson,
      'output': ?output,
      'errorCode': ?errorCode,
      if (metadata.isNotEmpty) 'metadata': metadata,
    };

/// Builds a canonical Protocol v3 `session/read` result payload.
Map<String, Object?> sampleSessionRead({
  required Map<String, Object?> summary,
  List<Map<String, Object?>> items = const <Map<String, Object?>>[],
  int cursorSeq = 1,
  bool hasMore = false,
  String? activeTurnId,
}) =>
    <String, Object?>{
      'summary': summary,
      'items': items,
      'cursorSeq': cursorSeq,
      'hasMore': hasMore,
      'activeTurnId': ?activeTurnId,
    };
