import 'dart:async';

import '../transport/bothy_transport.dart';
import 'interaction_models.dart';
import 'json_rpc.dart';
import 'models.dart';
import 'rpc_peer.dart';
import 'settings_models.dart';

/// Handler called when the server sends a reverse RPC `approval/request`.
/// Returning `null` declines to decide locally (replies REJECTED `-32001`, NEVER approves).
typedef ApprovalRequestHandler = Future<ApprovalDecision?> Function(
  ApprovalRequest request,
);

/// Reverse RPC `approval/request` handler receiving an explicit [ReverseRpcResponder].
typedef ManagedApprovalRequestHandler = void Function(
  ApprovalRequest request,
  ReverseRpcResponder responder,
);

/// Result of [BothyClient.startHandshake], returning the v3 `InitializeResult` plus
/// early notifications buffered while `initialize` was in flight.
class ConnectHandshake {
  const ConnectHandshake({
    required this.initializeResult,
    required this.earlyNotifications,
  });

  final InitializeResult initializeResult;
  final List<JsonRpcNotification> earlyNotifications;
}

/// High-level typed RPC client for KMP 1.0 `agent-app-protocol` v3 (`PROTOCOL_VERSION = 3`).
class BothyClient {
  BothyClient({
    required BothyTransport transport,
    this.clientInfo = const ClientInfo(
      name: 'bothy-mobile',
      version: kBothyMobileVersion,
      title: 'Bothy Mobile',
    ),
    this.ceiling = const ConnectionCeiling(),
    this.capabilities = const <String>{'approvals', 'questions'},
    void Function(JsonRpcNotification notification)? onNotification,
    void Function()? onClosed,
    PeerErrorCallback? onError,
    Duration defaultTimeout = const Duration(seconds: 20),
  }) : _externalOnNotification = onNotification {
    _peer = RpcPeer(
      transport: transport,
      onNotification: _handleNotification,
      onClosed: onClosed,
      onError: onError,
      defaultTimeout: defaultTimeout,
    );
    _peer.registerManagedHandler('approval/request', _handleManagedApprovalRequest);
  }

  final ClientInfo clientInfo;
  final ConnectionCeiling ceiling;
  final Set<String> capabilities;
  final void Function(JsonRpcNotification notification)? _externalOnNotification;
  late final RpcPeer _peer;

  final List<JsonRpcNotification> _earlyBuffer = <JsonRpcNotification>[];
  bool _handshakeCompleted = false;

  ApprovalRequestHandler? onApprovalRequest;
  ManagedApprovalRequestHandler? onManagedApprovalRequest;

  bool get isClosed => _peer.isClosed;

  Future<ConnectHandshake> startHandshake() async {
    final raw = await _peer.request('initialize', <String, Object?>{
      'clientName': clientInfo.name,
      'clientVersion': clientInfo.version,
      'ceiling': ceiling.toJson(),
      'capabilities': capabilities.toList(),
    });
    final initResult = InitializeResult.fromJson(asJsonMap(raw));
    final buffered = List<JsonRpcNotification>.from(_earlyBuffer);
    _earlyBuffer.clear();
    _handshakeCompleted = true;
    return ConnectHandshake(
      initializeResult: initResult,
      earlyNotifications: buffered,
    );
  }

  Future<void> finishHandshake({bool inFront = true}) async {
    await _peer.notify('initialized', const <String, Object?>{});
    await setAppInFront(inFront);
  }

  void _handleNotification(JsonRpcNotification notification) {
    if (!_handshakeCompleted) {
      _earlyBuffer.add(notification);
      return;
    }
    _externalOnNotification?.call(notification);
  }

  void _handleManagedApprovalRequest(
    JsonRpcRequest request,
    ReverseRpcResponder responder,
  ) {
    final ask = ApprovalRequest.fromJson(asJsonMap(request.params));
    final managedHandler = onManagedApprovalRequest;
    if (managedHandler != null) {
      managedHandler(ask, responder);
      return;
    }
    unawaited(_handleSimpleApprovalRequest(ask, responder));
  }

  Future<void> _handleSimpleApprovalRequest(
    ApprovalRequest ask,
    ReverseRpcResponder responder,
  ) async {
    final handler = onApprovalRequest;
    if (handler == null) {
      await responder
          .respondError(JsonRpcErrorCodes.methodNotFound, 'No approval handler registered.')
          .catchError((Object _) {});
      return;
    }
    try {
      final decision = await handler(ask);
      if (decision == null) {
        await responder
            .respondError(JsonRpcErrorCodes.rejected, 'Approval not decided locally.')
            .catchError((Object _) {});
        return;
      }
      await responder.respondResult(<String, Object?>{
        'sessionId': ask.sessionId,
        'approvalId': ask.approvalId,
        'decision': decision.wire,
      });
    } on JsonRpcException catch (error) {
      await responder
          .respondError(error.code, error.message, data: error.data)
          .catchError((Object _) {});
    } catch (error) {
      await responder
          .respondError(JsonRpcErrorCodes.internalError, error.toString())
          .catchError((Object _) {});
    }
  }

  Future<void> close() => _peer.close();

  Future<Map<String, Object?>> _callMap(
    String method, [
    Map<String, Object?> params = const <String, Object?>{},
    Duration? timeout,
  ]) async =>
      asJsonMap(await _peer.request(method, params, timeout));

  // --- Canonical Protocol v3 Sessions ---

  Future<SessionPageDto> listSessions({int limit = 50, String? cursor}) async =>
      SessionPageDto.fromJson(
        await _callMap('session/list', <String, Object?>{
          'limit': limit,
          'cursor': ?cursor,
        }),
      );

  Future<SessionSummary> createSession({String? title, String? scene}) async =>
      SessionSummary.fromJson(
        await _callMap('session/create', <String, Object?>{
          'title': ?title,
          'scene': ?scene,
        }),
      );

  Future<SessionSummary> openSession(String sessionId) async =>
      SessionSummary.fromJson(
        await _callMap('session/open', <String, Object?>{'sessionId': sessionId}),
      );

  Future<SessionReadResult> readSession(
    String sessionId, {
    int? beforeSeq,
    int? afterSeq,
    int limit = 100,
  }) async =>
      SessionReadResult.fromJson(
        await _callMap('session/read', <String, Object?>{
          'sessionId': sessionId,
          'beforeSeq': ?beforeSeq,
          'afterSeq': ?afterSeq,
          'limit': limit,
        }),
      );

  Future<int> subscribeSession(
    String sessionId, {
    int? afterSeq,
    bool focus = true,
  }) async {
    final map = await _callMap('session/subscribe', <String, Object?>{
      'sessionId': sessionId,
      'afterSeq': ?afterSeq,
      'focus': focus,
    });
    return asInt(map['cursorSeq']) ?? 0;
  }

  Future<void> unsubscribeSession(String sessionId) =>
      _callMap('session/unsubscribe', <String, Object?>{'sessionId': sessionId});

  Future<bool> deleteSession(String sessionId) async {
    final map = await _callMap(
      'session/delete',
      <String, Object?>{'sessionId': sessionId},
    );
    return map['deleted'] == true;
  }

  // --- Canonical Protocol v3 Turns, Approvals & Questions ---

  Future<String> startTurn(
    String sessionId,
    String inputText, {
    String? reasoningEffort,
    ApprovalMode? approvalMode,
  }) async {
    final map = await _callMap('turn/start', <String, Object?>{
      'sessionId': sessionId,
      'inputText': inputText,
      'reasoningEffort': ?reasoningEffort,
      if (approvalMode != null) 'approvalMode': approvalMode.wire,
    });
    return map['turnId']?.toString() ?? '';
  }

  Future<void> steerTurn(String sessionId, String text) =>
      _callMap('turn/steer', <String, Object?>{
        'sessionId': sessionId,
        'text': text,
      });

  Future<bool> interruptTurn(String sessionId, {String? reason}) async {
    final map = await _callMap('turn/interrupt', <String, Object?>{
      'sessionId': sessionId,
      'reason': ?reason,
    });
    return map['interrupted'] == true;
  }

  Future<bool> respondApproval({
    required String sessionId,
    required String approvalId,
    required ApprovalDecision decision,
    String? reason,
  }) async {
    final map = await _callMap('approval/respond', <String, Object?>{
      'sessionId': sessionId,
      'approvalId': approvalId,
      'decision': decision.wire,
      'reason': ?reason,
    });
    return map['accepted'] == true;
  }

  Future<bool> answerQuestion({
    required String sessionId,
    required String questionId,
    required String answerText,
  }) async {
    final map = await _callMap('question/answer', <String, Object?>{
      'sessionId': sessionId,
      'questionId': questionId,
      'answerText': answerText,
    });
    return map['accepted'] == true;
  }

  Future<void> respondInteraction({
    required String interactionId,
    required InteractionResponse response,
  }) =>
      _callMap('interaction/respond', <String, Object?>{
        'interactionId': interactionId,
        'response': response.toJson(),
      });

  // --- Canonical Protocol v3 Config ---

  Future<ConfigSnapshotDto> getConfig() async =>
      ConfigSnapshotDto.fromJson(await _callMap('config/get'));

  Future<ConfigSnapshotDto> setConfigOption(String key, Object? value) async =>
      ConfigSnapshotDto.fromJson(
        await _callMap('config/setOption', <String, Object?>{
          'key': key,
          'value': value,
        }),
      );

  Future<ConfigSnapshotDto> setConfigModel({
    String? providerId,
    required String model,
    bool setActive = true,
  }) async =>
      ConfigSnapshotDto.fromJson(
        await _callMap('config/setModel', <String, Object?>{
          'providerId': ?providerId,
          'model': model,
          'setActive': setActive,
        }),
      );

  Future<ConfigSnapshotDto> connectProvider({
    String? providerId,
    required String baseUrl,
    String? wire,
    String? model,
    String? apiKey,
    Map<String, String> headers = const <String, String>{},
    bool setActive = true,
  }) async =>
      ConfigSnapshotDto.fromJson(
        await _callMap('config/connect', <String, Object?>{
          'providerId': ?providerId,
          'baseUrl': baseUrl,
          'wire': ?wire,
          'model': ?model,
          'apiKey': ?apiKey,
          'headers': headers,
          'setActive': setActive,
        }),
      );

  Future<List<String>> fetchConfigModels({
    String? providerId,
    String? baseUrl,
  }) async {
    final map = await _callMap(
      'config/fetchModels',
      <String, Object?>{
        'providerId': ?providerId,
        'baseUrl': ?baseUrl,
      },
      const Duration(seconds: 30),
    );
    return asJsonList(map['models']).map((Object? e) => '$e').toList();
  }

  Future<ConfigSnapshotDto> reloadConfig({bool force = false}) async =>
      ConfigSnapshotDto.fromJson(
        await _callMap('config/reload', <String, Object?>{'force': force}),
      );

  // --- Mobile & First-Party Plugin Extension Routes ---

  Future<void> setAppInFront(bool on) =>
      _callMap('app/inFront', <String, Object?>{'on': on});

  Future<void> notifyLanguageChanged() => _callMap('app/languageChanged');

  Future<List<ServiceView>> listServices() async {
    final map = await _callMap('services/list');
    return asJsonList(map['services'])
        .map((Object? e) => ServiceView.fromJson(asJsonMap(e)))
        .toList();
  }

  Future<void> setAndroidUse({required bool on}) =>
      _callMap('tools/setAndroidUse', <String, Object?>{'on': on});

  Future<void> setDeviceToolEnabled(String id, {required bool enabled}) =>
      _callMap('deviceTools/setEnabled', <String, Object?>{
        'id': id,
        'enabled': enabled,
      });

  Future<MemoryView> readMemory() async =>
      MemoryView.fromJson(await _callMap('memory/read'));

  Future<void> setMemoryEnabled({required bool on}) =>
      _callMap('memory/setEnabled', <String, Object?>{'on': on});

  Future<MemoryWriteResult> writeMemory({
    required MemoryCategory category,
    required String content,
    String? id,
  }) async =>
      MemoryWriteResult.fromJson(
        await _callMap('memory/write', <String, Object?>{
          'category': category.wire,
          'content': content,
          'id': ?id,
        }),
      );

  Future<void> deleteMemory(String id) =>
      _callMap('memory/delete', <String, Object?>{'id': id});

  Future<bool> clearMemory() async =>
      (await _callMap('memory/clear'))['done'] == true;

  Future<UsageData> readUsage() async =>
      UsageData.fromJson(await _callMap('usage/read'));

  Future<PageReadResult> readPage(String reference) async =>
      PageReadResult.fromJson(
        await _callMap('pages/read', <String, Object?>{'reference': reference}),
      );

  Future<PictureReadResult> readPicture(String reference) async =>
      PictureReadResult.fromJson(
        await _callMap(
          'pictures/read',
          <String, Object?>{'reference': reference},
        ),
      );

  Future<List<PluginView>> listPlugins() async {
    final map = await _callMap('plugins/list');
    return asJsonList(map['plugins'])
        .map((Object? e) => PluginView.fromJson(asJsonMap(e)))
        .toList();
  }

  Future<bool> clearData({List<String> also = const <String>[]}) async =>
      (await _callMap('data/clear', <String, Object?>{'also': also}))['cleared'] ==
      true;
}
