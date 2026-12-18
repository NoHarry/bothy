import 'dart:async';
import 'dart:collection';
import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

import '../protocol/bothy_client.dart';
import '../protocol/interaction_models.dart';
import '../protocol/json_rpc.dart';
import '../protocol/models.dart';
import '../protocol/rpc_peer.dart';
import '../protocol/settings_models.dart';
import '../transport/bothy_transport.dart';
import '../transport/device_bridge.dart';
import '../transport/platform_channel_transport.dart';
import '../transport/tcp_line_transport.dart';
import 'app_preferences.dart';
import 'bothy_reducer.dart';
import 'bothy_state.dart';

part 'bothy_store_interactions.dart';
part 'bothy_store_settings.dart';

typedef BothyTransportFactory = Future<BothyTransport> Function();

typedef BothyClientFactory = BothyClient Function({
  required BothyTransport transport,
  required Duration defaultTimeout,
  required void Function(JsonRpcNotification notification) onNotification,
  required void Function() onClosed,
  required PeerErrorCallback onError,
});

/// Outcome of an action executed with action-scoped error ownership via [BothyStore.runScopedAction].
class ScopedActionResult<T> {
  const ScopedActionResult({required this.value, this.error});

  final T value;
  final String? error;
}

class _ScopedActionErrorSink {
  String? lastError;
}

class _PendingReverseApproval {
  _PendingReverseApproval({
    required this.generation,
    required this.request,
    required this.responder,
  });

  final int generation;
  final ApprovalRequest request;
  final ReverseRpcResponder responder;
}

/// Reactive application store for KMP 1.0 Protocol v3 with client-local `focusedSessionId`,
/// serialized connection lifecycle, independent session subscription, and frame-coalesced deltas.
class BothyStore extends ChangeNotifier {
  BothyStore({
    this._transportFactory,
    DeviceBridge? deviceBridge,
    this._preferences,
    this._requestTimeout = const Duration(seconds: 20),
    @visibleForTesting this._clientFactory,
  }) : _deviceBridge = deviceBridge ?? MethodChannelDeviceBridge();

  static const String clearDataFailedError = 'Failed to clear local data.';
  static const String clearMemoryFailedError = 'Failed to clear memories.';
  static const String openAccessibilitySettingsFailedError =
      'Unable to open Accessibility settings.';
  static const String openNotificationListenerSettingsFailedError =
      'Unable to open Notification Access settings.';
  static const String requestPermissionFailedError =
      'Unable to request system permission.';

  static final Object _scopedErrorSinkKey = Object();

  final BothyTransportFactory? _transportFactory;
  final DeviceBridge _deviceBridge;
  final AppPreferencesStore? _preferences;
  final Duration _requestTimeout;
  final BothyClientFactory? _clientFactory;

  BothyClient? _client;
  BothyClient? _connectingClient;
  BothyState _state = const BothyState();
  DeviceStatus _deviceStatus = const DeviceStatus();
  List<ServiceView> _services = const <ServiceView>[];
  McpStatusView _mcpStatus = const McpStatusView();
  UsageData? _usageData;
  String? _lastActionError;
  bool _disposed = false;
  bool _inFront = true;
  Timer? _deltaCoalesceTimer;

  int _connectGeneration = 0;
  int _selectionEpoch = 0;
  int _dataEpoch = 0;
  int _transcriptRevision = 0;
  Future<void> _lifecycleQueue = Future<void>.value();

  final Map<String, _PendingReverseApproval> _approvalHandles =
      <String, _PendingReverseApproval>{};
  final LinkedHashMap<String, String> _pageCache = LinkedHashMap<String, String>();
  final LinkedHashMap<String, Uint8List> _pictureCache =
      LinkedHashMap<String, Uint8List>();

  static const int _maxCacheEntries = 16;

  BothyState get state => _state;
  DeviceStatus get deviceStatus => _deviceStatus;
  List<ServiceView> get services => _services;
  McpStatusView get mcpStatus => _mcpStatus;
  UsageData? get usageData => _usageData;
  String? get lastActionError => _lastActionError;
  int get connectionGeneration => _connectGeneration;
  int get selectionEpoch => _selectionEpoch;
  int get dataEpoch => _dataEpoch;
  int get transcriptRevision => _transcriptRevision;

  void clearActionError() {
    if (_lastActionError == null) return;
    _lastActionError = null;
    _notifyNow();
  }

  String? consumeLastActionError({bool notify = false}) {
    final error = _lastActionError;
    if (error == null) return null;
    _lastActionError = null;
    if (notify) _notifyNow();
    return error;
  }

  Future<ScopedActionResult<T>> runScopedAction<T>(
    Future<T> Function() action,
  ) async {
    final sink = _ScopedActionErrorSink();
    final value = await runZoned<Future<T>>(
      action,
      zoneValues: <Object?, Object?>{_scopedErrorSinkKey: sink},
    );
    return ScopedActionResult<T>(value: value, error: sink.lastError);
  }

  Future<void> connect() {
    final generation = ++_connectGeneration;
    final inFlight = _connectingClient;
    if (inFlight != null) unawaited(inFlight.close());
    return _enqueueLifecycle(() async {
      if (_disposed || generation != _connectGeneration) return;
      await _connectOnce(generation);
    });
  }

  Future<void> disconnect() {
    final generation = ++_connectGeneration;
    final inFlight = _connectingClient;
    if (inFlight != null) unawaited(inFlight.close());
    return _enqueueLifecycle(() async {
      await _tearDownClient();
      if (_disposed || generation != _connectGeneration) return;
      _clearGenerationCaches();
      _selectionEpoch++;
      _state = BothyState(
        connectionPhase: ConnectionPhase.disconnected,
        connectionGeneration: generation,
      );
      _notifyNow();
    });
  }

  Future<void> _enqueueLifecycle(Future<void> Function() op) {
    final previous = _lifecycleQueue;
    final completer = Completer<void>();
    _lifecycleQueue = completer.future;
    return () async {
      try {
        await previous.catchError((Object _) {});
        await op();
      } finally {
        if (!completer.isCompleted) completer.complete();
      }
    }();
  }

  Future<void> _connectOnce(int generation) async {
    await _tearDownClient();
    if (_disposed || generation != _connectGeneration) return;
    _clearGenerationCaches();
    _selectionEpoch++;
    _state = BothyState(
      connectionPhase: ConnectionPhase.connecting,
      connectionGeneration: generation,
    );
    _notifyNow();
    unawaited(refreshDeviceStatus());

    BothyTransport? transport;
    BothyClient? client;
    try {
      transport = await _openTransport();
      if (_disposed || generation != _connectGeneration) {
        await transport.close();
        return;
      }
      client = _createClient(transport: transport, generation: generation);
      client.onManagedApprovalRequest =
          (ApprovalRequest req, ReverseRpcResponder responder) =>
              _onReverseApproval(generation, req, responder);
      _connectingClient = client;
      _client = client;

      final handshake = await client.startHandshake();
      if (_disposed || generation != _connectGeneration) {
        await _closeSpecificClient(client);
        return;
      }
      await client.finishHandshake(inFront: _inFront);
      if (_disposed || generation != _connectGeneration) {
        await _closeSpecificClient(client);
        return;
      }

      final config = await client.getConfig();
      final page = await client.listSessions();
      final sessions = List<SessionSummary>.from(page.items);
      SessionReadResult? focusedRead;
      if (sessions.isNotEmpty) {
        final sid = sessions.first.sessionId;
        focusedRead = await client.readSession(sid);
        await client.subscribeSession(sid, afterSeq: focusedRead.cursorSeq);
      }

      var next = BothyState.fromInitialize(
        handshake.initializeResult,
        connectionGeneration: generation,
        config: config,
        sessions: sessions,
        focusedRead: focusedRead,
      );
      for (final early in handshake.earlyNotifications) {
        next = next.applyNotification(early);
      }
      _state = next;
      _transcriptRevision++;
      if (identical(_connectingClient, client)) _connectingClient = null;
      _notifyNow();

      unawaited(refreshServices());
      if (_state.features.contains(ServerFeatures.memory)) {
        unawaited(refreshMemory());
      }
    } catch (error) {
      await _closeFailedAttempt(client, transport);
      if (_disposed || generation != _connectGeneration) return;
      _state = _state.copyWith(
        connectionPhase: ConnectionPhase.error,
        connectionGeneration: generation,
        connectionError: _describeError(error),
      );
      _notifyNow();
    }
  }

  Future<void> _closeFailedAttempt(
    BothyClient? client,
    BothyTransport? transport,
  ) async {
    if (client != null) {
      await _closeSpecificClient(client);
    } else if (transport != null) {
      await transport.close();
    }
  }

  Future<void> _closeSpecificClient(BothyClient client) async {
    if (identical(_connectingClient, client)) _connectingClient = null;
    if (identical(_client, client)) _client = null;
    await client.close();
  }

  BothyClient _createClient({
    required BothyTransport transport,
    required int generation,
  }) {
    final factory = _clientFactory;
    void onNotification(JsonRpcNotification n) =>
        _onServerNotification(generation, n);
    void onClosed() => _onClientClosed(generation);
    void onError(Object error, StackTrace _) {
      if (_disposed || generation != _connectGeneration) return;
      _lastActionError = _describeError(error);
      _notifyNow();
    }

    if (factory != null) {
      return factory(
        transport: transport,
        defaultTimeout: _requestTimeout,
        onNotification: onNotification,
        onClosed: onClosed,
        onError: onError,
      );
    }
    return BothyClient(
      transport: transport,
      defaultTimeout: _requestTimeout,
      onNotification: onNotification,
      onClosed: onClosed,
      onError: onError,
    );
  }

  Future<BothyTransport> _openTransport() async {
    final custom = _transportFactory;
    if (custom != null) return custom();
    final prefs = _preferences;
    if (kDebugMode && prefs != null && prefs.transportKind == TransportKind.tcp) {
      return TcpLineTransport.connect(host: prefs.tcpHost, port: prefs.tcpPort);
    }
    return PlatformChannelTransport.open();
  }

  Future<void> setAppInFront(bool on) async {
    _inFront = on;
    if (on) unawaited(refreshDeviceStatus());
    final client = _client;
    if (client == null || !_state.connected) return;
    try {
      await client.setAppInFront(on);
    } catch (_) {
      // Ignore transient lifecycle errors while reconnecting.
    }
  }

  Future<bool> notifyLanguageChanged() async {
    final client = _client;
    if (client == null || !_state.connected) return false;
    return _guardAction(() async {
      await client.notifyLanguageChanged();
    });
  }

  // --- Sessions, Turns & Transcript ---

  Future<bool> startNewThread() => _guardAction(() async {
        final client = _requireClient();
        final created = await client.createSession(scene: 'mobile');
        await _focusSession(client, created.sessionId);
        await refreshSessions();
      });

  Future<bool> selectThread(String sessionId) => _guardAction(() async {
        await _focusSession(_requireClient(), sessionId);
      });

  Future<bool> refreshActiveThread() async {
    final sid = _state.focusedSessionId;
    if (sid.isEmpty) return false;
    return _guardAction(() async {
      final read = await _requireClient().readSession(sid);
      if (_disposed || _state.focusedSessionId != sid) return;
      _state = _state.copyWith(
        items: read.items,
        sessionCursorSeqs: <String, int>{
          ..._state.sessionCursorSeqs,
          sid: read.cursorSeq,
        },
        threadHasOlder: <String, bool>{
          ..._state.threadHasOlder,
          sid: read.hasMore,
        },
      );
      _transcriptRevision++;
      _notifyNow();
    });
  }

  Future<void> refreshSessions() async {
    final client = _client;
    final generation = _connectGeneration;
    if (client == null || !_state.connected) return;
    try {
      final page = await client.listSessions();
      if (_disposed || generation != _connectGeneration) return;
      _state = _state.copyWith(sessions: page.items, sessionsLoading: false);
      _notifyNow();
    } catch (_) {
      // Keep last known session list on transient error.
    }
  }

  Future<bool> deleteThread(String sessionId) => _guardAction(() async {
        final client = _requireClient();
        await client.deleteSession(sessionId);
        await refreshSessions();
        if (_state.focusedSessionId == sessionId) {
          final nextId =
              _state.sessions.isNotEmpty ? _state.sessions.first.sessionId : '';
          if (nextId.isNotEmpty) {
            await _focusSession(client, nextId);
          } else {
            _selectionEpoch++;
            _state = _state.copyWith(
              focusedSessionId: '',
              items: const <ConversationItem>[],
              isRunning: false,
              activity: RunActivity.idle,
            );
            _notifyNow();
          }
        }
      });

  Future<bool> sendMessage(String text) async {
    final trimmed = text.trim();
    if (trimmed.isEmpty) return false;
    return _guardAction(() async {
      final client = _requireClient();
      var sid = _state.focusedSessionId;
      if (sid.isEmpty) {
        final created = await client.createSession(scene: 'mobile');
        sid = created.sessionId;
        await _focusSession(client, sid);
        unawaited(refreshSessions());
      }
      await client.startTurn(
        sid,
        trimmed,
        reasoningEffort: _state.config.reasoningEffort,
      );
    });
  }

  Future<bool> steerMessage(String text) async {
    final trimmed = text.trim();
    final sid = _state.focusedSessionId;
    if (trimmed.isEmpty || sid.isEmpty) return false;
    return _guardAction(() => _requireClient().steerTurn(sid, trimmed));
  }

  Future<bool> interruptTurn() async {
    final sid = _state.focusedSessionId;
    if (sid.isEmpty) return false;
    return _guardAction(() async {
      await _requireClient().interruptTurn(sid);
    });
  }

  Future<bool> loadOlder({int limit = 100}) async {
    final sid = _state.focusedSessionId;
    final client = _client;
    if (client == null || !_state.connected || sid.isEmpty || !_state.canLoadOlder) {
      return false;
    }
    _state = _state.copyWith(
      loadingOlderThreads: <String>{..._state.loadingOlderThreads, sid},
    );
    _notifyNow();
    try {
      final read = await client.readSession(sid, limit: limit);
      if (_disposed || _state.focusedSessionId != sid) return false;
      _state = _state.copyWith(
        items: read.items,
        threadHasOlder: <String, bool>{
          ..._state.threadHasOlder,
          sid: read.hasMore,
        },
      );
      _transcriptRevision++;
      return read.items.isNotEmpty;
    } catch (error) {
      if (!_disposed) _recordActionError(_describeError(error), notify: false);
      return false;
    } finally {
      if (!_disposed) {
        final nextLoading = Set<String>.from(_state.loadingOlderThreads)
          ..remove(sid);
        _state = _state.copyWith(loadingOlderThreads: nextLoading);
        _notifyNow();
      }
    }
  }

  void toggleItemFold(ConversationItem item) {
    final next = Map<int, bool>.from(_state.folded);
    next[item.id] = !_state.isFolded(item);
    _state = _state.copyWith(folded: next);
    _notifyNow();
  }

  Future<void> _focusSession(BothyClient client, String sessionId) async {
    final previous = _state.focusedSessionId;
    if (previous.isNotEmpty && previous != sessionId) {
      try {
        await client.unsubscribeSession(previous);
      } catch (_) {
        // Ignore unsubscribe error if previous session was already removed.
      }
    }
    final read = await client.readSession(sessionId);
    await client.subscribeSession(sessionId, afterSeq: read.cursorSeq);
    if (_disposed) return;
    _selectionEpoch++;
    _transcriptRevision++;
    final running = read.activeTurnId != null ||
        _state.runningThreads.containsKey(sessionId);
    _state = _state.copyWith(
      focusedSessionId: sessionId,
      items: read.items,
      sessionCursorSeqs: <String, int>{
        ..._state.sessionCursorSeqs,
        sessionId: read.cursorSeq,
      },
      threadHasOlder: <String, bool>{
        ..._state.threadHasOlder,
        sessionId: read.hasMore,
      },
      folded: const <int, bool>{},
      isRunning: running,
      activity: running ? RunActivity.thinking : RunActivity.idle,
    );
    _notifyNow();
  }

  void _onServerNotification(int generation, JsonRpcNotification notification) {
    if (_disposed || generation != _connectGeneration) return;
    if (notification.method == 'session/list/changed') {
      unawaited(refreshSessions());
      return;
    }
    if (notification.method == 'session/resyncRequired') {
      unawaited(refreshActiveThread());
      return;
    }
    _state = _state.applyNotification(notification);
    if (sessionIdOfNotification(notification) == _state.focusedSessionId) {
      _transcriptRevision++;
    }
    if (notification.method == 'item/delta') {
      _scheduleCoalescedNotify();
    } else {
      _notifyNow();
    }
  }

  void _onClientClosed(int generation) {
    if (_disposed || generation != _connectGeneration) return;
    _client = null;
    _connectingClient = null;
    _cancelPendingApprovalsWithoutApproving();
    _pageCache.clear();
    _pictureCache.clear();
    if (_state.connectionPhase != ConnectionPhase.error) {
      _state = _state.copyWith(
        connectionPhase: ConnectionPhase.disconnected,
        loadingOlderThreads: const <String>{},
        reverseApprovals: const <String, ApprovalRequest>{},
        dismissedApprovalIds: const <String>{},
        respondingApprovalIds: const <String>{},
        pendingInteractions: const <InteractionRequest>[],
      );
      _notifyNow();
    }
  }

  void _clearGenerationCaches() {
    _dataEpoch++;
    _services = const <ServiceView>[];
    _mcpStatus = const McpStatusView();
    _usageData = null;
    _pageCache.clear();
    _pictureCache.clear();
  }

  Future<void> _tearDownClient() async {
    _cancelPendingApprovalsWithoutApproving();
    final old = _client;
    final oldConnecting = _connectingClient;
    _client = null;
    _connectingClient = null;
    if (old != null) await old.close();
    if (oldConnecting != null && !identical(oldConnecting, old)) {
      await oldConnecting.close();
    }
  }

  BothyClient _requireClient() {
    final client = _client;
    if (client == null || !_state.connected) {
      throw const JsonRpcException(
        JsonRpcErrorCodes.connectionClosed,
        'Not connected to Bothy server.',
        origin: JsonRpcErrorOrigin.transport,
      );
    }
    return client;
  }

  void _recordActionError(String message, {bool notify = true}) {
    final sink = Zone.current[_scopedErrorSinkKey];
    if (sink is _ScopedActionErrorSink) {
      sink.lastError = message;
      return;
    }
    _lastActionError = message;
    if (notify) _notifyNow();
  }

  Future<bool> _guardAction(Future<void> Function() action) async {
    try {
      await action();
      return true;
    } catch (error) {
      if (_disposed) return false;
      _recordActionError(_describeError(error));
      return false;
    }
  }

  String _describeError(Object error) {
    if (error is JsonRpcException) return error.message;
    if (error is DeviceBridgeException) {
      return error.message.trim().isNotEmpty ? error.message : error.toString();
    }
    if (error is PlatformException) {
      final msg = error.message?.trim() ?? '';
      return msg.isNotEmpty ? msg : error.code;
    }
    return error.toString();
  }

  void _scheduleCoalescedNotify() {
    if (_disposed || _deltaCoalesceTimer != null) return;
    _deltaCoalesceTimer = Timer(const Duration(milliseconds: 16), _notifyNow);
  }

  void _notifyNow() {
    _deltaCoalesceTimer?.cancel();
    _deltaCoalesceTimer = null;
    if (!_disposed) notifyListeners();
  }

  void _putLru<V>(LinkedHashMap<String, V> cache, String key, V value) {
    cache.remove(key);
    cache[key] = value;
    while (cache.length > _maxCacheEntries) {
      cache.remove(cache.keys.first);
    }
  }

  @override
  void dispose() {
    _disposed = true;
    _connectGeneration++;
    _deltaCoalesceTimer?.cancel();
    unawaited(_tearDownClient());
    super.dispose();
  }
}
