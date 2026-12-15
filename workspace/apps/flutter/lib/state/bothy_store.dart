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

class _PendingReverseApproval {
  const _PendingReverseApproval({
    required this.generation,
    required this.decision,
    required this.delivered,
  });

  final int generation;
  final Completer<ApprovalDecision?> decision;
  final Future<void> delivered;
}

/// Reactive application store owning the protocol client, server-authoritative state,
/// device capability status, serialized connection lifecycle, single-flight paging,
/// and frame-coalesced streaming updates.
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
  int _transcriptRevision = 0;
  Future<void> _lifecycleQueue = Future<void>.value();

  bool _streamToggleInFlight = false;
  bool? _desiredStreamTarget;

  final Map<String, int> _threadTranscriptRevision = <String, int>{};
  final Map<String, List<JsonRpcNotification>> _pagingBuffers =
      <String, List<JsonRpcNotification>>{};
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
  int get transcriptRevision => _transcriptRevision;
  bool get isStreamToggleInFlight => _streamToggleInFlight;

  void clearActionError() {
    if (_lastActionError == null) return;
    _lastActionError = null;
    _notifyNow();
  }

  /// Connects (or reconnects) to the Bothy app server using a serialized operation
  /// queue and monotonic generation counter so overlapping reconnects never detach
  /// the newest connection and failed handshakes always close cleanly.
  Future<void> connect() {
    final generation = ++_connectGeneration;
    final inFlight = _connectingClient;
    if (inFlight != null) {
      unawaited(inFlight.close());
    }
    return _enqueueLifecycle(() async {
      if (_disposed || generation != _connectGeneration) return;
      await _connectOnce(generation);
    });
  }

  /// Explicitly disconnects the current transport and bumps the connection generation.
  Future<void> disconnect() {
    final generation = ++_connectGeneration;
    final inFlight = _connectingClient;
    if (inFlight != null) {
      unawaited(inFlight.close());
    }
    return _enqueueLifecycle(() async {
      await _tearDownClient();
      if (_disposed || generation != _connectGeneration) return;
      _clearGenerationCaches();
      _selectionEpoch++;
      _streamToggleInFlight = false;
      _desiredStreamTarget = null;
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
    _streamToggleInFlight = false;
    _desiredStreamTarget = null;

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

      client = BothyClient(
        transport: transport,
        defaultTimeout: _requestTimeout,
        onNotification: (JsonRpcNotification n) =>
            _onServerNotification(generation, n),
        onClosed: () => _onClientClosed(generation),
        onError: (Object error, StackTrace _) {
          if (_disposed || generation != _connectGeneration) return;
          _lastActionError = _describeError(error);
          _notifyNow();
        },
      );
      client.onTrackedApprovalRequest =
          (ApprovalRequest request, Future<void> delivered) =>
              _onReverseApproval(generation, request, delivered);
      _connectingClient = client;
      _client = client;

      final handshake = await client.startHandshake();
      if (_disposed || generation != _connectGeneration) {
        await _closeSpecificClient(client);
        return;
      }

      final preInitReverse = _state.connectionGeneration == generation
          ? Map<String, ApprovalRequest>.from(_state.reverseApprovals)
          : const <String, ApprovalRequest>{};
      var next = BothyState.fromInitialize(
        handshake.initializeResult,
        connectionGeneration: generation,
        initialReverseApprovals: preInitReverse,
      );
      for (final early in handshake.earlyNotifications) {
        if (early.method == 'approval/resolved') {
          final resolved = ApprovalResolved.fromJson(asJsonMap(early.params));
          _cancelApprovalHandle(resolved.pendingId);
        }
        next = next.applyNotification(early);
      }
      _state = next;
      _bumpTranscriptRevision(_state.activeThreadId);
      _notifyNow();

      await client.finishHandshake(inFront: _inFront);
      if (_disposed || generation != _connectGeneration) {
        await _closeSpecificClient(client);
        return;
      }
      if (identical(_connectingClient, client)) {
        _connectingClient = null;
      }

      unawaited(refreshServices());
      unawaited(refreshMcpStatus());
    } on JsonRpcException catch (error) {
      await _closeFailedAttempt(client, transport);
      if (_disposed || generation != _connectGeneration) return;
      final dataMap = asJsonMap(error.data);
      final dataCode = dataMap['code']?.toString();
      final iosPending = dataCode == 'IOS_RUNTIME_PENDING' ||
          (error.code == JsonRpcErrorCodes.connectionClosed &&
              error.message.contains('IOS_RUNTIME_PENDING'));
      _state = _state.copyWith(
        connectionPhase: ConnectionPhase.error,
        connectionGeneration: generation,
        connectionError: error.message,
        isIosRuntimePending: iosPending,
      );
      _notifyNow();
    } catch (error) {
      await _closeFailedAttempt(client, transport);
      if (_disposed || generation != _connectGeneration) return;
      _state = _state.copyWith(
        connectionPhase: ConnectionPhase.error,
        connectionGeneration: generation,
        connectionError: error.toString(),
        isIosRuntimePending: false,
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
    if (on) {
      unawaited(refreshDeviceStatus());
      unawaited(refreshMcpStatus());
    }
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
      await refreshMcpStatus();
    });
  }

  // --- Threads, Turns & Transcript ---

  Future<bool> startNewThread() =>
      _guardAction(() async => _requireClient().startThread());

  Future<bool> selectThread(String threadId) {
    final generation = _connectGeneration;
    final epoch = ++_selectionEpoch;
    final targetRevBefore = _threadTranscriptRevision[threadId] ?? 0;
    return _guardAction(() async {
      final snapshot = await _requireClient().selectThread(threadId);
      if (_disposed || generation != _connectGeneration) return;
      if (epoch != _selectionEpoch) return;
      final currentTargetRev = _threadTranscriptRevision[snapshot.threadId] ?? 0;
      if (currentTargetRev != targetRevBefore) return;
      _state = _state.withThreadSelected(snapshot);
      _bumpTranscriptRevision(snapshot.threadId);
      _notifyNow();
    });
  }

  /// Reloads the active thread transcript safely (e.g., to fetch missing approval context).
  Future<bool> refreshActiveThread() {
    final threadId = _state.activeThreadId;
    if (threadId.isEmpty) return Future<bool>.value(false);
    final generation = _connectGeneration;
    final epoch = _selectionEpoch;
    final revBefore = _threadTranscriptRevision[threadId] ?? 0;
    return _guardAction(() async {
      final snapshot = await _requireClient().readThread(threadId);
      if (_disposed ||
          generation != _connectGeneration ||
          epoch != _selectionEpoch ||
          _state.activeThreadId != threadId) {
        return;
      }
      if ((_threadTranscriptRevision[threadId] ?? 0) != revBefore) return;
      _state = _state.withThreadSelected(snapshot);
      _bumpTranscriptRevision(snapshot.threadId);
      _notifyNow();
    });
  }

  Future<bool> deleteThread(String threadId) =>
      _guardAction(() async => _requireClient().deleteThread(threadId));

  Future<bool> sendMessage(String text) async {
    final trimmed = text.trim();
    if (trimmed.isEmpty) return false;
    return _guardAction(
      () => _requireClient().startTurn(
        trimmed,
        threadId: _state.activeThreadId.isEmpty ? null : _state.activeThreadId,
      ),
    );
  }

  Future<bool> steerMessage(String text) async {
    final trimmed = text.trim();
    if (trimmed.isEmpty) return false;
    return _guardAction(
      () => _requireClient().steerTurn(
        trimmed,
        threadId: _state.activeThreadId.isEmpty ? null : _state.activeThreadId,
      ),
    );
  }

  Future<bool> interruptTurn() => _guardAction(
        () => _requireClient().interruptTurn(
          threadId: _state.activeThreadId.isEmpty ? null : _state.activeThreadId,
        ),
      );

  /// Single-flight `thread/readOlder` with generation ownership, concurrent notification
  /// buffering, and cross-boundary moves.
  Future<bool> loadOlder({int limit = 200}) async {
    final client = _client;
    final generation = _connectGeneration;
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
      if (_disposed || generation != _connectGeneration) return false;
      final missed = List<JsonRpcNotification>.from(
        _pagingBuffers[threadId] ?? const <JsonRpcNotification>[],
      );
      if (page.threadId == threadId && _state.activeThreadId == threadId) {
        _state = _state.withOlderPage(page, missed);
        _bumpTranscriptRevision(threadId);
        return page.items.isNotEmpty;
      }
      return false;
    } catch (error) {
      if (!_disposed && generation == _connectGeneration) {
        _lastActionError = _describeError(error);
      }
      return false;
    } finally {
      if (generation == _connectGeneration) {
        _pagingBuffers.remove(threadId);
        if (!_disposed) {
          final nextLoading = Set<String>.from(_state.loadingOlderThreads)
            ..remove(threadId);
          _state = _state.copyWith(loadingOlderThreads: nextLoading);
          _notifyNow();
        }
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
  ///
  /// NEVER optimistically synthesizes `approved` or `denied`: waits for authoritative
  /// `approval/resolved` (or refreshed transcript) and keeps the approval recoverable
  /// if transport delivery fails or times out.
  Future<bool> decideApproval(
    String pendingId,
    ApprovalDecision decision, {
    int? expectedGeneration,
  }) async {
    if (_disposed || !_state.connected) return false;
    final generation = _connectGeneration;
    if (expectedGeneration != null && expectedGeneration != generation) {
      return false;
    }
    if (_state.respondingApprovalIds.contains(pendingId)) return false;
    if (_state.pendingApprovalById(pendingId) == null) return false;

    _state = _state.copyWith(
      respondingApprovalIds: <String>{..._state.respondingApprovalIds, pendingId},
    );
    _notifyNow();

    final handle = _approvalHandles.remove(pendingId);
    if (handle != null &&
        handle.generation == generation &&
        !handle.decision.isCompleted) {
      handle.decision.complete(decision);
      try {
        await handle.delivered;
        return !_disposed && generation == _connectGeneration;
      } catch (error) {
        if (!_disposed && generation == _connectGeneration) {
          final nextResponding = Set<String>.from(_state.respondingApprovalIds)
            ..remove(pendingId);
          _lastActionError = _describeError(error);
          _state = _state.copyWith(respondingApprovalIds: nextResponding);
          _notifyNow();
        }
        return false;
      }
    }

    try {
      await _requireClient()
          .respondApproval(pendingId: pendingId, decision: decision);
      return !_disposed && generation == _connectGeneration;
    } catch (error) {
      if (!_disposed && generation == _connectGeneration) {
        final nextResponding = Set<String>.from(_state.respondingApprovalIds)
          ..remove(pendingId);
        _lastActionError = _describeError(error);
        _state = _state.copyWith(respondingApprovalIds: nextResponding);
        _notifyNow();
      }
      return false;
    }
  }

  Future<bool> answerQuestion(UserQuestion question, String text) async {
    final trimmed = text.trim();
    if (trimmed.isEmpty) return false;
    return _guardAction(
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

  Future<bool> respondInteraction(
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
      _cancelApprovalHandle(resolved.pendingId);
    }

    final previousThreadId = _state.activeThreadId;
    _state = _state.applyNotification(notification);

    if (notification.method == 'thread/selected') {
      _selectionEpoch++;
      _bumpTranscriptRevision(_state.activeThreadId);
    } else if (notification.method == 'thread/list/changed' &&
        _state.activeThreadId != previousThreadId) {
      _selectionEpoch++;
      _bumpTranscriptRevision(_state.activeThreadId);
    } else if (itemThread != null) {
      _bumpTranscriptRevision(itemThread);
    }

    if (notification.method == 'item/delta') {
      _scheduleCoalescedNotify();
    } else {
      _notifyNow();
    }
  }

  Future<ApprovalDecision?> _onReverseApproval(
    int generation,
    ApprovalRequest request,
    Future<void> responseDelivered,
  ) {
    if (_disposed || generation != _connectGeneration) {
      return Future<ApprovalDecision?>.value(null);
    }
    final completer = Completer<ApprovalDecision?>();
    _cancelApprovalHandle(request.pendingId);
    _approvalHandles[request.pendingId] = _PendingReverseApproval(
      generation: generation,
      decision: completer,
      delivered: responseDelivered,
    );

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
    _client = null;
    _connectingClient = null;
    _cancelPendingApprovalsWithoutApproving();
    _pagingBuffers.clear();
    _streamToggleInFlight = false;
    _desiredStreamTarget = null;
    if (_state.connectionPhase != ConnectionPhase.error) {
      _state = _state.copyWith(
        connectionPhase: ConnectionPhase.disconnected,
        reverseApprovals: const <String, ApprovalRequest>{},
        respondingApprovalIds: const <String>{},
        pendingInteractions: const <InteractionRequest>[],
      );
      _notifyNow();
    }
  }

  void _cancelApprovalHandle(String pendingId) {
    final existing = _approvalHandles.remove(pendingId);
    if (existing != null && !existing.decision.isCompleted) {
      existing.decision.complete(null);
    }
  }

  void _cancelPendingApprovalsWithoutApproving() {
    final pending = _approvalHandles.values.toList();
    _approvalHandles.clear();
    for (final handle in pending) {
      if (!handle.decision.isCompleted) handle.decision.complete(null);
    }
  }

  void _clearGenerationCaches() {
    _services = const <ServiceView>[];
    _mcpStatus = const McpStatusView();
    _usageData = null;
    _pageCache.clear();
    _pictureCache.clear();
    _pagingBuffers.clear();
    _threadTranscriptRevision.clear();
  }

  void _bumpTranscriptRevision(String threadId) {
    _transcriptRevision++;
    if (threadId.isNotEmpty) {
      _threadTranscriptRevision[threadId] =
          (_threadTranscriptRevision[threadId] ?? 0) + 1;
    }
  }

  Future<void> _tearDownClient() async {
    _cancelPendingApprovalsWithoutApproving();
    _pagingBuffers.clear();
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
      );
    }
    return client;
  }

  Future<bool> _guardAction(Future<void> Function() action) async {
    try {
      await action();
      return true;
    } catch (error) {
      if (_disposed) return false;
      _lastActionError = _describeError(error);
      _notifyNow();
      return false;
    }
  }

  String _describeError(Object error) {
    if (error is JsonRpcException) {
      final data = error.data;
      if (data is Map<Object?, Object?>) {
        final map = asJsonMap(data);
        final rawFinding = map['finding'] is Map<Object?, Object?>
            ? asJsonMap(map['finding'])
            : (map.containsKey('code') && map['code'] is String ? map : null);
        if (rawFinding != null) {
          final desc = Finding.fromJson(rawFinding).describe();
          if (desc.isNotEmpty) return desc;
        }
      }
      return error.message;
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
