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

/// Factory creating a [BothyTransport] for the current connection attempt.
typedef BothyTransportFactory = Future<BothyTransport> Function();

/// Test seam factory constructing a [BothyClient] over an opened [BothyTransport].
typedef BothyClientFactory = BothyClient Function({
  required BothyTransport transport,
  required Duration defaultTimeout,
  required void Function(JsonRpcNotification notification) onNotification,
  required void Function() onClosed,
  required PeerErrorCallback onError,
});

/// Outcome of an action executed with action-scoped error ownership via
/// [BothyStore.runScopedAction].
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
  bool reverseReplyFailed = false;
  bool terminalSettlementInProgress = false;
}

class _InFlightOlderPage {
  _InFlightOlderPage({
    required this.token,
    required this.generation,
    required this.selectionEpoch,
    required this.snapshotEpoch,
    required this.beforeItemId,
  });

  final int token;
  final int generation;
  final int selectionEpoch;
  final int snapshotEpoch;
  final int beforeItemId;
  final List<JsonRpcNotification> missed = <JsonRpcNotification>[];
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
    this._approvalResponseTimeout = const Duration(seconds: 8),
    this._streamConfirmTimeout = const Duration(seconds: 5),
    @visibleForTesting this._clientFactory,
  }) : _deviceBridge = deviceBridge ?? MethodChannelDeviceBridge();

  static const String clearDataFailedError = 'Failed to clear local data.';
  static const String clearMemoryFailedError = 'Failed to clear memories.';
  static const String streamConfirmTimeoutError =
      'Streaming state update was not confirmed by server; refresh or reconnect before retrying.';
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
  final Duration _approvalResponseTimeout;
  final Duration _streamConfirmTimeout;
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
  int _approvalRevision = 0;
  int _pagingToken = 0;
  Future<void> _lifecycleQueue = Future<void>.value();

  bool _streamToggleInFlight = false;
  bool? _pendingStreamTarget;
  bool? _desiredStreamTarget;
  Completer<bool>? _streamConfirmCompleter;
  Timer? _streamConfirmTimer;

  final Map<String, int> _threadTranscriptRevision = <String, int>{};
  final Map<String, int> _threadSnapshotEpoch = <String, int>{};
  final Map<String, _InFlightOlderPage> _inFlightOlderPages =
      <String, _InFlightOlderPage>{};
  final Map<String, _PendingReverseApproval> _approvalHandles =
      <String, _PendingReverseApproval>{};
  final Map<String, Timer> _approvalRecoveryTimers = <String, Timer>{};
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
  int get approvalRevision => _approvalRevision;
  bool get isStreamToggleInFlight => _streamToggleInFlight;
  bool get effectiveStream => _pendingStreamTarget ?? _state.stream;

  @visibleForTesting
  int get pendingApprovalHandleCount => _approvalHandles.length;

  void clearActionError() {
    if (_lastActionError == null) return;
    _lastActionError = null;
    _notifyNow();
  }

  /// Atomically reads and clears [lastActionError] so route-scoped error displays
  /// never show the same error twice or leak it across routes.
  String? consumeLastActionError({bool notify = false}) {
    final error = _lastActionError;
    if (error == null) return null;
    _lastActionError = null;
    if (notify) _notifyNow();
    return error;
  }

  /// Executes [action] with action-scoped error ownership so any failure
  /// produced by [action] (even after async awaits and route pops) is captured
  /// in [ScopedActionResult.error] and never written to the global
  /// [lastActionError] slot observed by `ChatScreen`.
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
      _resetStreamToggleState();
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
    _resetStreamToggleState();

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

      client = _createClient(
        transport: transport,
        generation: generation,
      );
      client.onManagedApprovalRequest =
          (ApprovalRequest request, ReverseRpcResponder responder) =>
              _onReverseApproval(generation, request, responder);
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
      final preInitEvidence = _state.connectionGeneration == generation
          ? Map<String, ApprovalEvidence>.from(_state.approvalEvidence)
          : const <String, ApprovalEvidence>{};
      var next = BothyState.fromInitialize(
        handshake.initializeResult,
        connectionGeneration: generation,
        initialReverseApprovals: preInitReverse,
        initialApprovalEvidence: preInitEvidence,
      );
      for (final early in handshake.earlyNotifications) {
        if (_notificationAffectsApprovals(early)) {
          _bumpApprovalRevision();
        }
        next = next.applyNotification(early);
      }
      _state = next;
      _reconcileApprovalHandlesWithState();
      _bumpSnapshotEpoch(_state.activeThreadId);
      _bumpTranscriptRevision(_state.activeThreadId);
      _bumpApprovalRevision();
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
    final approvalRevBefore = _approvalRevision;
    final knownPendingIdsAtStart = _knownPendingApprovalIdsForThread(threadId);
    return _guardAction(() async {
      final snapshot = await _requireClient().selectThread(threadId);
      if (_disposed || generation != _connectGeneration) return;
      if (epoch != _selectionEpoch) return;
      final currentTargetRev = _threadTranscriptRevision[snapshot.threadId] ?? 0;
      if (currentTargetRev != targetRevBefore) return;
      final previousThreadId = _state.activeThreadId;
      final isFresh = _approvalRevision == approvalRevBefore;
      final allowAbsence = isFresh && !snapshot.hasOlder;
      _state = _state.withThreadSelected(
        snapshot,
        allowAbsenceInference: allowAbsence,
        isFresh: isFresh,
        knownPendingIdsAtStart: knownPendingIdsAtStart,
      );
      _reconcileApprovalHandlesWithState();
      if (previousThreadId.isNotEmpty && previousThreadId != snapshot.threadId) {
        _invalidateOlderPageForThread(previousThreadId);
      }
      _bumpSnapshotEpoch(snapshot.threadId);
      _bumpTranscriptRevision(snapshot.threadId);
      _bumpApprovalRevision();
      _notifyNow();
    });
  }

  /// Reloads the active thread transcript safely (e.g., to fetch missing approval context)
  /// without allowing a stale or paged snapshot to terminalize live approvals.
  Future<bool> refreshActiveThread() {
    final threadId = _state.activeThreadId;
    if (threadId.isEmpty) return Future<bool>.value(false);
    final generation = _connectGeneration;
    final epoch = _selectionEpoch;
    final revBefore = _threadTranscriptRevision[threadId] ?? 0;
    final approvalRevBefore = _approvalRevision;
    final knownPendingIdsAtStart = _knownPendingApprovalIdsForThread(threadId);
    return _guardAction(() async {
      final snapshot = await _requireClient().readThread(threadId);
      if (_disposed ||
          generation != _connectGeneration ||
          epoch != _selectionEpoch ||
          _state.activeThreadId != threadId) {
        return;
      }
      final transcriptChanged =
          (_threadTranscriptRevision[threadId] ?? 0) != revBefore;
      final approvalChanged = _approvalRevision != approvalRevBefore;
      if (transcriptChanged || approvalChanged) {
        _state = _state.reconcileSnapshotApprovals(
          snapshot,
          updateTranscript: false,
          allowAbsenceInference: false,
          isFresh: false,
          knownPendingIdsAtStart: knownPendingIdsAtStart,
        );
        _reconcileApprovalHandlesWithState();
        _notifyNow();
        return;
      }
      _state = _state.withThreadSelected(
        snapshot,
        allowAbsenceInference: !snapshot.hasOlder,
        isFresh: true,
        knownPendingIdsAtStart: knownPendingIdsAtStart,
        preserveLoadedOlderPrefix: true,
      );
      _reconcileApprovalHandlesWithState();
      _bumpSnapshotEpoch(snapshot.threadId);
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

  /// Single-flight `thread/readOlder` guarded by `(generation, selectionEpoch,
  /// snapshotEpoch, beforeItemId)` with concurrent notification buffering and
  /// cross-boundary move replay.
  Future<bool> loadOlder({int limit = 200}) async {
    final client = _client;
    final generation = _connectGeneration;
    final threadId = _state.activeThreadId;
    final selectionEpoch = _selectionEpoch;
    final snapshotEpoch = _threadSnapshotEpoch[threadId] ?? 0;
    if (client == null ||
        !_state.connected ||
        threadId.isEmpty ||
        !_state.canLoadOlder ||
        _inFlightOlderPages.containsKey(threadId)) {
      return false;
    }
    final beforeItemId = _state.items.first.id;
    final entry = _InFlightOlderPage(
      token: ++_pagingToken,
      generation: generation,
      selectionEpoch: selectionEpoch,
      snapshotEpoch: snapshotEpoch,
      beforeItemId: beforeItemId,
    );
    _inFlightOlderPages[threadId] = entry;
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
      if (_disposed ||
          generation != _connectGeneration ||
          selectionEpoch != _selectionEpoch ||
          snapshotEpoch != (_threadSnapshotEpoch[threadId] ?? 0) ||
          !identical(_inFlightOlderPages[threadId], entry) ||
          page.threadId != threadId ||
          _state.activeThreadId != threadId) {
        return false;
      }
      final boundaryIntact = _state.items.any(
            (ConversationItem item) => item.id == beforeItemId,
          ) ||
          entry.missed.any(
            (JsonRpcNotification n) =>
                n.method == 'item/removed' &&
                asInt(asJsonMap(n.params)['itemId']) == beforeItemId,
          );
      if (!boundaryIntact) return false;
      final missed = List<JsonRpcNotification>.from(entry.missed);
      final prevTerminalCount = _state.terminalApprovalIds.length;
      final prevReverseCount = _state.reverseApprovals.length;
      _state = _state.withOlderPage(page, missed);
      if (_state.terminalApprovalIds.length != prevTerminalCount ||
          _state.reverseApprovals.length != prevReverseCount ||
          page.items.any((ConversationItem item) => item is ApprovalItem)) {
        _bumpApprovalRevision();
      }
      _reconcileApprovalHandlesWithState();
      _threadSnapshotEpoch[threadId] = (_threadSnapshotEpoch[threadId] ?? 0) + 1;
      _bumpTranscriptRevision(threadId);
      return page.items.isNotEmpty;
    } catch (error) {
      if (!_disposed &&
          generation == _connectGeneration &&
          identical(_inFlightOlderPages[threadId], entry)) {
        _lastActionError = _describeError(error);
      }
      return false;
    } finally {
      if (generation == _connectGeneration &&
          identical(_inFlightOlderPages[threadId], entry)) {
        _inFlightOlderPages.remove(threadId);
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

  // --- Internal Event Handling ---

  void _onServerNotification(int generation, JsonRpcNotification notification) {
    if (_disposed || generation != _connectGeneration) return;

    final itemThread = threadIdOfNotification(notification);
    if (itemThread != null) {
      final paging = _inFlightOlderPages[itemThread];
      if (paging != null &&
          paging.generation == generation &&
          paging.selectionEpoch == _selectionEpoch &&
          paging.snapshotEpoch == (_threadSnapshotEpoch[itemThread] ?? 0)) {
        paging.missed.add(notification);
      }
    }

    final previousThreadId = _state.activeThreadId;
    final affectsApproval = _notificationAffectsApprovals(notification);
    _state = _state.applyNotification(notification);
    if (affectsApproval || _state.activeThreadId != previousThreadId) {
      _bumpApprovalRevision();
    }
    _reconcileApprovalHandlesWithState();

    if (notification.method == 'state/changed') {
      _onStateChangedForStream(notification);
    }

    if (notification.method == 'thread/selected') {
      _selectionEpoch++;
      if (previousThreadId.isNotEmpty &&
          previousThreadId != _state.activeThreadId) {
        _invalidateOlderPageForThread(previousThreadId);
      }
      _bumpSnapshotEpoch(_state.activeThreadId);
      _bumpTranscriptRevision(_state.activeThreadId);
    } else if (notification.method == 'thread/list/changed' &&
        _state.activeThreadId != previousThreadId) {
      _selectionEpoch++;
      if (previousThreadId.isNotEmpty) {
        _invalidateOlderPageForThread(previousThreadId);
      }
      _bumpSnapshotEpoch(_state.activeThreadId);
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

  void _onClientClosed(int generation) {
    if (_disposed || generation != _connectGeneration) return;
    _client = null;
    _connectingClient = null;
    _cancelPendingApprovalsWithoutApproving();
    _inFlightOlderPages.clear();
    _pageCache.clear();
    _pictureCache.clear();
    _resetStreamToggleState();
    if (_state.connectionPhase != ConnectionPhase.error) {
      // Preserve terminal/suspended approvalEvidence and historicalItemIds for
      // the retained visible transcript until the next connection generation
      // replaces state; suppress live actionability via `!connected`.
      _state = _state.copyWith(
        connectionPhase: ConnectionPhase.disconnected,
        loadingOlderThreads: const <String>{},
        streamStateUncertain: false,
        clearUncertainStreamTarget: true,
        reverseApprovals: const <String, ApprovalRequest>{},
        retainedPendingApprovals: const <String, PendingApproval>{},
        dismissedApprovalIds: const <String>{},
        respondingApprovalIds: const <String>{},
        pendingInteractions: const <InteractionRequest>[],
      );
      _notifyNow();
    } else if (_state.loadingOlderThreads.isNotEmpty) {
      _state = _state.copyWith(loadingOlderThreads: const <String>{});
      _notifyNow();
    }
  }

  void _invalidateOlderPageForThread(String threadId) {
    if (threadId.isEmpty) return;
    _inFlightOlderPages.remove(threadId);
    if (_state.loadingOlderThreads.contains(threadId)) {
      final nextLoading = Set<String>.from(_state.loadingOlderThreads)
        ..remove(threadId);
      _state = _state.copyWith(loadingOlderThreads: nextLoading);
    }
  }

  void _bumpSnapshotEpoch(String threadId) {
    if (threadId.isEmpty) return;
    _threadSnapshotEpoch[threadId] = (_threadSnapshotEpoch[threadId] ?? 0) + 1;
    _invalidateOlderPageForThread(threadId);
  }

  void _clearGenerationCaches() {
    _dataEpoch++;
    _services = const <ServiceView>[];
    _mcpStatus = const McpStatusView();
    _usageData = null;
    _pageCache.clear();
    _pictureCache.clear();
    _inFlightOlderPages.clear();
    _threadTranscriptRevision.clear();
    _threadSnapshotEpoch.clear();
  }

  void _bumpTranscriptRevision(String threadId) {
    _transcriptRevision++;
    if (threadId.isNotEmpty) {
      _threadTranscriptRevision[threadId] =
          (_threadTranscriptRevision[threadId] ?? 0) + 1;
    }
  }

  void _bumpApprovalRevision() {
    _approvalRevision++;
  }

  Set<String> _knownPendingApprovalIdsForThread(String threadId) {
    final ids = <String>{};
    for (final approval in _state.pendingApprovals) {
      if (approval.threadId.isEmpty || approval.threadId == threadId) {
        ids.add(approval.pendingId);
      }
    }
    for (final entry in _state.reverseApprovals.entries) {
      if (entry.value.threadId.isEmpty || entry.value.threadId == threadId) {
        ids.add(entry.key);
      }
    }
    return ids;
  }

  bool _notificationAffectsApprovals(JsonRpcNotification notification) {
    final params = asJsonMap(notification.params);
    switch (notification.method) {
      case 'approval/resolved':
      case 'thread/selected':
      case 'thread/deleted':
        return true;
      case 'item/started':
      case 'item/updated':
        final rawItem = params['item'];
        if (rawItem is! Map<Object?, Object?>) return false;
        final itemMap = asJsonMap(rawItem);
        final itemType = itemMap['type']?.toString();
        if (itemType == 'approval') return true;
        if (itemType == 'toolCall') {
          final parsed = ToolCallItem.fromJson(itemMap);
          final threadId = params['threadId']?.toString() ?? '';
          return isToolCallTerminal(parsed) &&
              _state.approvalEvidence.values.any(
                (ApprovalEvidence ev) =>
                    !ev.terminal &&
                    (ev.threadId.isEmpty || ev.threadId == threadId) &&
                    evidenceTracksToolItem(
                      ev,
                      toolItemId: parsed.id,
                      toolCallId: parsed.toolCallId,
                    ),
              );
        }
        return false;
      case 'item/moved':
        final movedId = asInt(params['itemId']);
        final threadId = params['threadId']?.toString() ?? '';
        if (movedId == null) return false;
        return _state.approvalEvidence.values.any(
          (ApprovalEvidence ev) =>
              !ev.terminal &&
              (ev.threadId.isEmpty || ev.threadId == threadId) &&
              (ev.liveAnchorItemId == movedId ||
                  ev.reverseItemId == movedId ||
                  ev.anchorItemId == movedId ||
                  evidenceTracksToolItem(ev, toolItemId: movedId)),
        );
      case 'item/removed':
        final removedId = asInt(params['itemId']);
        final threadId = params['threadId']?.toString() ?? '';
        if (removedId == null) return false;
        final rows = threadId == _state.activeThreadId
            ? _state.items
            : _state.followedThreads[threadId];
        if (rows != null &&
            rows.any(
              (ConversationItem item) =>
                  item.id == removedId && item is ApprovalItem,
            )) {
          return true;
        }
        return _state.approvalEvidence.values.any(
              (ApprovalEvidence ev) =>
                  !ev.terminal &&
                  (ev.liveAnchorItemId == removedId ||
                      ev.reverseItemId == removedId ||
                      ev.anchorItemId == removedId ||
                      evidenceTracksToolItem(ev, toolItemId: removedId)) &&
                  (ev.threadId.isEmpty || ev.threadId == threadId),
            ) ||
            _state.reverseApprovals.values.any(
              (ApprovalRequest req) =>
                  !_state.isApprovalTerminal(req.pendingId) &&
                  req.itemId != 0 &&
                  req.itemId == removedId &&
                  (req.threadId.isEmpty || req.threadId == threadId),
            ) ||
            _state.retainedPendingApprovals.values.any(
              (PendingApproval retained) =>
                  !_state.isApprovalTerminal(retained.pendingId) &&
                  retained.itemId == removedId &&
                  (retained.threadId.isEmpty || retained.threadId == threadId),
            );
      default:
        return false;
    }
  }

  Future<void> _tearDownClient() async {
    _cancelPendingApprovalsWithoutApproving();
    _resetStreamToggleState();
    _inFlightOlderPages.clear();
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
    if (error is DeviceBridgeException) {
      return error.message.trim().isNotEmpty ? error.message : error.toString();
    }
    if (error is PlatformException) {
      final msg = error.message?.trim() ?? '';
      return msg.isNotEmpty ? msg : error.code;
    }
    if (error is MissingPluginException) {
      final msg = error.message?.trim() ?? '';
      return msg.isNotEmpty ? msg : error.toString();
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
