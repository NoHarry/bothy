import 'dart:async';
import 'dart:collection';
import 'dart:convert';

import 'package:flutter/foundation.dart';

import '../protocol/bothy_client.dart';
import '../protocol/interaction_models.dart';
import '../protocol/json_rpc.dart';
import '../protocol/models.dart';
import '../protocol/settings_models.dart';
import '../transport/bothy_transport.dart';
import '../transport/device_bridge.dart';
import '../transport/platform_channel_transport.dart';
import '../transport/tcp_line_transport.dart';
import 'app_preferences.dart';
import 'bothy_reducer.dart';
import 'bothy_state.dart';

part 'bothy_store_settings.dart';

/// Factory creating a [BothyTransport] for the current connection attempt.
typedef BothyTransportFactory = Future<BothyTransport> Function();

/// Reactive application store owning the protocol client, server-authoritative state,
/// device capability status, single-flight paging, and frame-coalesced streaming updates.
class BothyStore extends ChangeNotifier {
  BothyStore({
    this._transportFactory,
    DeviceBridge? deviceBridge,
    this._preferences,
    this._requestTimeout = const Duration(seconds: 20),
  }) : _deviceBridge = deviceBridge ?? MethodChannelDeviceBridge();

  final BothyTransportFactory? _transportFactory;
  final DeviceBridge _deviceBridge;
  final AppPreferencesStore? _preferences;
  final Duration _requestTimeout;

  BothyClient? _client;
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

  final Map<String, List<JsonRpcNotification>> _pagingBuffers =
      <String, List<JsonRpcNotification>>{};
  final Map<String, Completer<ApprovalDecision?>> _approvalCompleters =
      <String, Completer<ApprovalDecision?>>{};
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

  void clearActionError() {
    if (_lastActionError == null) return;
    _lastActionError = null;
    _notifyNow();
  }

  /// Connects (or reconnects) to the Bothy app server and executes the full handshake.
  Future<void> connect() async {
    final generation = ++_connectGeneration;
    await _tearDownClient();
    if (_disposed || generation != _connectGeneration) return;

    _state = _state.copyWith(
      connectionPhase: ConnectionPhase.connecting,
      clearConnectionError: true,
      isIosRuntimePending: false,
    );
    _notifyNow();
    unawaited(refreshDeviceStatus());

    try {
      final transport = await _openTransport();
      if (_disposed || generation != _connectGeneration) {
        await transport.close();
        return;
      }

      final client = BothyClient(
        transport: transport,
        defaultTimeout: _requestTimeout,
        onNotification: (JsonRpcNotification n) =>
            _onServerNotification(generation, n),
        onClosed: () => _onClientClosed(generation),
        onError: (Object error, StackTrace _) {
          if (_disposed || generation != _connectGeneration) return;
          _lastActionError = error.toString();
          _notifyNow();
        },
      );
      client.onApprovalRequest =
          (ApprovalRequest request) => _onReverseApproval(generation, request);
      _client = client;

      final handshake = await client.startHandshake();
      if (_disposed || generation != _connectGeneration) return;

      var next = BothyState.fromInitialize(handshake.initializeResult);
      for (final early in handshake.earlyNotifications) {
        next = next.applyNotification(early);
      }
      _state = next;
      _notifyNow();

      await client.finishHandshake(inFront: _inFront);
      if (_disposed || generation != _connectGeneration) return;

      unawaited(refreshServices());
      unawaited(refreshMcpStatus());
    } on JsonRpcException catch (error) {
      if (_disposed || generation != _connectGeneration) return;
      final dataMap = asJsonMap(error.data);
      final dataCode = dataMap['code']?.toString();
      final iosPending = dataCode == 'IOS_RUNTIME_PENDING' ||
          (error.code == JsonRpcErrorCodes.connectionClosed &&
              error.message.contains('IOS_RUNTIME_PENDING'));
      _state = _state.copyWith(
        connectionPhase: ConnectionPhase.error,
        connectionError: error.message,
        isIosRuntimePending: iosPending,
      );
      _notifyNow();
    } catch (error) {
      if (_disposed || generation != _connectGeneration) return;
      _state = _state.copyWith(
        connectionPhase: ConnectionPhase.error,
        connectionError: error.toString(),
        isIosRuntimePending: false,
      );
      _notifyNow();
    }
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

  Future<void> notifyLanguageChanged() async {
    final client = _client;
    if (client == null || !_state.connected) return;
    await _guardAction(() async {
      await client.notifyLanguageChanged();
      await refreshMcpStatus();
    });
  }

  // --- Threads, Turns & Transcript ---

  Future<void> startNewThread() =>
      _guardAction(() async => _requireClient().startThread());

  Future<void> selectThread(String threadId) => _guardAction(() async {
        final snapshot = await _requireClient().selectThread(threadId);
        if (_disposed) return;
        _state = _state.withThreadSelected(snapshot);
        _notifyNow();
      });

  Future<void> deleteThread(String threadId) =>
      _guardAction(() async => _requireClient().deleteThread(threadId));

  Future<void> sendMessage(String text) async {
    final trimmed = text.trim();
    if (trimmed.isEmpty) return;
    await _guardAction(
      () => _requireClient().startTurn(
        trimmed,
        threadId: _state.activeThreadId.isEmpty ? null : _state.activeThreadId,
      ),
    );
  }

  Future<void> steerMessage(String text) async {
    final trimmed = text.trim();
    if (trimmed.isEmpty) return;
    await _guardAction(
      () => _requireClient().steerTurn(
        trimmed,
        threadId: _state.activeThreadId.isEmpty ? null : _state.activeThreadId,
      ),
    );
  }

  Future<void> interruptTurn() => _guardAction(
        () => _requireClient().interruptTurn(
          threadId: _state.activeThreadId.isEmpty ? null : _state.activeThreadId,
        ),
      );

  /// Single-flight `thread/readOlder` with concurrent notification buffering and cross-boundary moves.
  Future<bool> loadOlder({int limit = 200}) async {
    final client = _client;
    final threadId = _state.activeThreadId;
    if (client == null ||
        !_state.connected ||
        threadId.isEmpty ||
        !_state.canLoadOlder ||
        _pagingBuffers.containsKey(threadId)) {
      return false;
    }
    final beforeItemId = _state.items.first.id;
    _pagingBuffers[threadId] = <JsonRpcNotification>[];
    _state = _state.copyWith(
      loadingOlderThreads: <String>{..._state.loadingOlderThreads, threadId},
    );
    _notifyNow();

    try {
      final page = await client.readOlder(
        threadId: threadId,
        beforeItemId: beforeItemId,
        limit: limit,
      );
      if (_disposed) return false;
      final missed = List<JsonRpcNotification>.from(
        _pagingBuffers[threadId] ?? const <JsonRpcNotification>[],
      );
      if (page.threadId == threadId) {
        _state = _state.withOlderPage(page, missed);
      }
      return page.items.isNotEmpty;
    } catch (error) {
      if (!_disposed) _lastActionError = error.toString();
      return false;
    } finally {
      _pagingBuffers.remove(threadId);
      if (!_disposed) {
        final nextLoading = Set<String>.from(_state.loadingOlderThreads)
          ..remove(threadId);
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

  // --- Approvals, Questions & Interactions ---

  /// Hides the approval sheet while keeping the approval pending in the banner (NEVER approves!).
  void dismissApprovalModal(String pendingId) {
    if (_state.dismissedApprovalIds.contains(pendingId)) return;
    _state = _state.copyWith(
      dismissedApprovalIds: <String>{..._state.dismissedApprovalIds, pendingId},
    );
    _notifyNow();
  }

  void reopenApprovalModal(String pendingId) {
    if (!_state.dismissedApprovalIds.contains(pendingId)) return;
    final next = Set<String>.from(_state.dismissedApprovalIds)..remove(pendingId);
    _state = _state.copyWith(dismissedApprovalIds: next);
    _notifyNow();
  }

  /// Explicitly approves or denies [pendingId], routing to reverse RPC or fallback `approval/respond`.
  Future<void> decideApproval(
    String pendingId,
    ApprovalDecision decision,
  ) async {
    final completer = _approvalCompleters.remove(pendingId);
    final resolvedStatus = decision == ApprovalDecision.approve
        ? ConfirmationStatus.approved
        : ConfirmationStatus.denied;

    if (completer != null && !completer.isCompleted) {
      completer.complete(decision);
      _state = _state.withApprovalResolved(
        ApprovalResolved(pendingId: pendingId, status: resolvedStatus),
      );
      _notifyNow();
      return;
    }

    await _guardAction(() async {
      await _requireClient()
          .respondApproval(pendingId: pendingId, decision: decision);
      if (_disposed) return;
      _state = _state.withApprovalResolved(
        ApprovalResolved(pendingId: pendingId, status: resolvedStatus),
      );
      _notifyNow();
    });
  }

  Future<void> answerQuestion(UserQuestion question, String text) async {
    final trimmed = text.trim();
    if (trimmed.isEmpty) return;
    await _guardAction(
      () => _requireClient().answerQuestion(question: question, text: trimmed),
    );
  }

  void dismissInteractionModal(String interactionId) {
    if (_state.dismissedInteractionIds.contains(interactionId)) return;
    _state = _state.copyWith(
      dismissedInteractionIds: <String>{
        ..._state.dismissedInteractionIds,
        interactionId,
      },
    );
    _notifyNow();
  }

  void reopenInteractionModal(String interactionId) {
    if (!_state.dismissedInteractionIds.contains(interactionId)) return;
    final next = Set<String>.from(_state.dismissedInteractionIds)
      ..remove(interactionId);
    _state = _state.copyWith(dismissedInteractionIds: next);
    _notifyNow();
  }

  Future<void> respondInteraction(
    String interactionId,
    InteractionResponse response,
  ) =>
      _guardAction(() async {
        await _requireClient().respondInteraction(
          interactionId: interactionId,
          response: response,
        );
        if (_disposed) return;
        final nextList = _state.pendingInteractions
            .where((InteractionRequest r) => r.interactionId != interactionId)
            .toList();
        final nextDismissed = Set<String>.from(_state.dismissedInteractionIds)
          ..remove(interactionId);
        _state = _state.copyWith(
          pendingInteractions: nextList,
          dismissedInteractionIds: nextDismissed,
        );
        _notifyNow();
      });

  // --- Internal Event Handling ---

  void _onServerNotification(int generation, JsonRpcNotification notification) {
    if (_disposed || generation != _connectGeneration) return;

    final itemThread = threadIdOfNotification(notification);
    if (itemThread != null && _pagingBuffers.containsKey(itemThread)) {
      _pagingBuffers[itemThread]!.add(notification);
    }

    if (notification.method == 'approval/resolved') {
      final resolved = ApprovalResolved.fromJson(asJsonMap(notification.params));
      final completer = _approvalCompleters.remove(resolved.pendingId);
      if (completer != null && !completer.isCompleted) {
        completer.complete(null);
      }
    }

    _state = _state.applyNotification(notification);
    if (notification.method == 'item/delta') {
      _scheduleCoalescedNotify();
    } else {
      _notifyNow();
    }
  }

  Future<ApprovalDecision?> _onReverseApproval(
    int generation,
    ApprovalRequest request,
  ) {
    if (_disposed || generation != _connectGeneration) {
      return Future<ApprovalDecision?>.value(null);
    }
    final completer = Completer<ApprovalDecision?>();
    final existing = _approvalCompleters.remove(request.pendingId);
    if (existing != null && !existing.isCompleted) {
      existing.complete(null);
    }
    _approvalCompleters[request.pendingId] = completer;

    final nextReverse = Map<String, ApprovalRequest>.from(_state.reverseApprovals)
      ..[request.pendingId] = request;
    final nextDismissed = Set<String>.from(_state.dismissedApprovalIds)
      ..remove(request.pendingId);
    _state = _state.copyWith(
      reverseApprovals: nextReverse,
      dismissedApprovalIds: nextDismissed,
    );
    _notifyNow();
    return completer.future;
  }

  void _onClientClosed(int generation) {
    if (_disposed || generation != _connectGeneration) return;
    _cancelPendingApprovalsWithoutApproving();
    if (_state.connectionPhase != ConnectionPhase.error) {
      _state = _state.copyWith(connectionPhase: ConnectionPhase.disconnected);
      _notifyNow();
    }
  }

  void _cancelPendingApprovalsWithoutApproving() {
    final pending = _approvalCompleters.values.toList();
    _approvalCompleters.clear();
    for (final completer in pending) {
      if (!completer.isCompleted) completer.complete(null);
    }
  }

  Future<void> _tearDownClient() async {
    _cancelPendingApprovalsWithoutApproving();
    _pagingBuffers.clear();
    final old = _client;
    _client = null;
    if (old != null) await old.close();
  }

  BothyClient _requireClient() {
    final client = _client;
    if (client == null || !_state.connected) {
      throw const JsonRpcException(
        JsonRpcErrorCodes.connectionClosed,
        'Not connected to Bothy server.',
      );
    }
    return client;
  }

  Future<void> _guardAction(Future<void> Function() action) async {
    try {
      await action();
    } catch (error) {
      if (_disposed) return;
      _lastActionError = error.toString();
      _notifyNow();
    }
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
    _deltaCoalesceTimer?.cancel();
    unawaited(_tearDownClient());
    super.dispose();
  }
}
