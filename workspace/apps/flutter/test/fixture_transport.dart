import 'dart:async';
import 'dart:convert';

import 'package:bothy_mobile/transport/bothy_transport.dart';
import 'package:bothy_mobile/transport/device_bridge.dart';

/// Deterministic in-memory [BothyTransport] for protocol, store, and widget tests.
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

  /// Optional artificial delay or error when `send` is invoked.
  Future<void> Function(String frame)? sendHook;

  /// Optional artificial delay or error when `close` is invoked.
  Future<void> Function()? closeHook;

  @override
  Stream<String> get incoming => _incoming.stream;

  @override
  Future<void> get done => _done.future;

  @override
  bool get isClosed => _closed;

  /// Number of unsettled reverse-RPC requests waiting for a client reply.
  int get pendingReverseWaiterCount => _reverseWaiters.length;

  /// Pushes a server notification frame to the client.
  void emitNotification(String method, Map<String, Object?> params) {
    if (_closed) return;
    _incoming.add(
      jsonEncode(<String, Object?>{'method': method, 'params': params}),
    );
  }

  /// Sends a server-initiated reverse RPC request and returns the client's raw response map.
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

  /// Pushes a raw JSON frame directly to the client.
  void emitRaw(String frame) {
    if (_closed) return;
    _incoming.add(frame);
  }

  @override
  Future<void> send(String frame) async {
    if (_closed) {
      throw const TransportException('FixtureTransport is closed.');
    }
    if (sendHook != null) {
      await sendHook!(frame);
    }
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
        scheduleMicrotask(() async {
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
        });
      }
      return;
    }

    if (id != null) {
      final key = id is String ? 's:$id' : 'n:$id';
      final waiter = _reverseWaiters.remove(key);
      if (waiter != null && !waiter.isCompleted) {
        waiter.complete(decoded);
      }
    }
  }

  @override
  Future<void> close() async {
    if (_closed) return;
    if (closeHook != null) {
      await closeHook!();
    }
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
    this.openAccessibilityError,
    this.openNotificationListenerError,
    this.requestCalendarError,
    this.requestNotificationError,
  });

  DeviceStatus status;
  bool openAccessibilityResult;
  bool openNotificationListenerResult;
  bool requestCalendarResult;
  bool requestNotificationResult;
  Object? openAccessibilityError;
  Object? openNotificationListenerError;
  Object? requestCalendarError;
  Object? requestNotificationError;
  int statusCalls = 0;
  final List<String> actions = <String>[];

  @override
  Future<DeviceStatus> getDeviceStatus() async {
    statusCalls++;
    return status;
  }

  @override
  Future<bool> openAccessibilitySettings() async {
    actions.add('openAccessibilitySettings');
    if (openAccessibilityError != null) throw openAccessibilityError!;
    return openAccessibilityResult;
  }

  @override
  Future<bool> openNotificationListenerSettings() async {
    actions.add('openNotificationListenerSettings');
    if (openNotificationListenerError != null) {
      throw openNotificationListenerError!;
    }
    return openNotificationListenerResult;
  }

  @override
  Future<bool> requestCalendarPermissions() async {
    actions.add('requestCalendarPermissions');
    if (requestCalendarError != null) throw requestCalendarError!;
    if (requestCalendarResult) {
      status = DeviceStatus(
        platform: status.platform,
        androidUseSupported: status.androidUseSupported,
        deviceToolsSupported: status.deviceToolsSupported,
        accessibilityEnabled: status.accessibilityEnabled,
        accessibilityConnected: status.accessibilityConnected,
        notificationListenerEnabled: status.notificationListenerEnabled,
        calendarPermissionGranted: true,
        notificationPermissionGranted: status.notificationPermissionGranted,
        androidApiLevel: status.androidApiLevel,
      );
    }
    return requestCalendarResult;
  }

  @override
  Future<bool> requestNotificationPermission() async {
    actions.add('requestNotificationPermission');
    if (requestNotificationError != null) throw requestNotificationError!;
    return requestNotificationResult;
  }
}

/// Builds a standard `initialize` response map for tests.
Map<String, Object?> sampleInitializeResult({
  String activeThreadId = 'thread-1',
  List<Map<String, Object?>> threads = const <Map<String, Object?>>[],
  List<Map<String, Object?>> items = const <Map<String, Object?>>[],
  bool hasOlder = false,
  List<String> features = const <String>[
    'androidUse',
    'cards',
    'deviceMedia',
    'fileWriting',
    'memory',
    'web',
  ],
  List<Map<String, Object?>> sections = const <Map<String, Object?>>[],
}) {
  return <String, Object?>{
    'protocolVersion': 2,
    'serverInfo': <String, Object?>{
      'name': 'bothy-mobile',
      'version': '1.0.0',
      'features': features,
    },
    'snapshot': <String, Object?>{
      'threads': threads,
      'activeThreadId': activeThreadId,
      'thread': <String, Object?>{
        'threadId': activeThreadId,
        'items': items,
        'hasOlder': hasOlder,
      },
      'sections': sections,
      'threadsLoading': false,
    },
  };
}

/// Concise transcript `toolCall` row builder for approval and transcript tests.
Map<String, Object?> toolCallItemJson({
  required int id,
  required String toolName,
  String? toolCallId,
  String? turnId = 'turn-1',
  String? argumentsJson,
  String status = 'RUNNING',
  int startedAt = 1000,
  int? finishedAt,
}) =>
    <String, Object?>{
      'type': 'toolCall',
      'id': id,
      'toolCallId': ?toolCallId,
      'turnId': ?turnId,
      'toolName': toolName,
      'argumentsJson': ?argumentsJson,
      'status': status,
      'startedAt': startedAt,
      'finishedAt': ?finishedAt,
    };

/// Concise transcript `approval` row builder for approval lifecycle tests.
Map<String, Object?> approvalItemJson({
  required int id,
  required String pendingId,
  String? turnId = 'turn-1',
  String domain = 'files',
  String mode = 'ASK_EVERY_TIME',
  String status = 'PENDING',
  int createdAt = 1001,
}) =>
    <String, Object?>{
      'type': 'approval',
      'id': id,
      'turnId': ?turnId,
      'pendingId': pendingId,
      'domain': domain,
      'mode': mode,
      'status': status,
      'createdAt': createdAt,
    };

/// Concise reverse RPC `approval/request` params builder for tests.
Map<String, Object?> reverseApprovalParams({
  required String pendingId,
  String threadId = 't1',
  int itemId = 10,
  String domain = 'files',
  String mode = 'ASK_EVERY_TIME',
  String toolName = '',
  String? argumentsJson,
  bool alwaysAsk = false,
}) =>
    <String, Object?>{
      'threadId': threadId,
      'itemId': itemId,
      'pendingId': pendingId,
      'domain': domain,
      'mode': mode,
      if (toolName.isNotEmpty) 'toolName': toolName,
      'argumentsJson': ?argumentsJson,
      if (alwaysAsk) 'alwaysAsk': true,
    };
