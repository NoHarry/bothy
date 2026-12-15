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
  });

  DeviceStatus status;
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
    return true;
  }

  @override
  Future<bool> openNotificationListenerSettings() async {
    actions.add('openNotificationListenerSettings');
    return true;
  }

  @override
  Future<bool> requestCalendarPermissions() async {
    actions.add('requestCalendarPermissions');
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
    return true;
  }

  @override
  Future<bool> requestNotificationPermission() async {
    actions.add('requestNotificationPermission');
    return true;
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
