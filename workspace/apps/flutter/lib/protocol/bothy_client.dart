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

/// Reverse RPC `approval/request` handler that also receives [responseDelivered]
/// to observe transport delivery success or failure.
typedef TrackedApprovalRequestHandler = Future<ApprovalDecision?> Function(
  ApprovalRequest request,
  Future<void> responseDelivered,
);

/// Reverse RPC `approval/request` handler receiving an explicit [ReverseRpcResponder].
typedef ManagedApprovalRequestHandler = void Function(
  ApprovalRequest request,
  ReverseRpcResponder responder,
);

/// Result of [BothyClient.startHandshake], returning the initial snapshot plus
/// early notifications buffered while `initialize` was in flight.
class ConnectHandshake {
  const ConnectHandshake({
    required this.initializeResult,
    required this.earlyNotifications,
  });

  final InitializeResult initializeResult;
  final List<JsonRpcNotification> earlyNotifications;
}

/// High-level typed RPC client for `agent-app-protocol` v2.
class BothyClient {
  BothyClient({
    required BothyTransport transport,
    this.clientInfo = const ClientInfo(
      name: 'bothy-mobile',
      version: kBothyMobileVersion,
      title: 'Bothy Mobile',
    ),
    this.capabilities = const ClientCapabilities(
      state: true,
      approvals: true,
      questions: true,
      interactions: true,
      trajectory: true,
      presentation: false,
    ),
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
  final ClientCapabilities capabilities;
  final void Function(JsonRpcNotification notification)? _externalOnNotification;
  late final RpcPeer _peer;

  final List<JsonRpcNotification> _earlyBuffer = <JsonRpcNotification>[];
  bool _handshakeCompleted = false;

  /// Handler answering reverse RPC `approval/request` prompts.
  ApprovalRequestHandler? onApprovalRequest;

  /// Handler answering reverse RPC `approval/request` prompts with delivery feedback.
  TrackedApprovalRequestHandler? onTrackedApprovalRequest;

  /// Handler answering reverse RPC `approval/request` prompts via [ReverseRpcResponder].
  ManagedApprovalRequestHandler? onManagedApprovalRequest;

  bool get isClosed => _peer.isClosed;

  Future<ConnectHandshake> startHandshake() async {
    final raw = await _peer.request('initialize', <String, Object?>{
      'clientInfo': clientInfo.toJson(),
      'capabilities': capabilities.toJson(),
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
    final managedHandler = onManagedApprovalRequest;
    if (managedHandler != null) {
      final ask = ApprovalRequest.fromJson(asJsonMap(request.params));
      managedHandler(ask, responder);
      return;
    }
    unawaited(_handleLegacyApprovalRequest(request, responder));
  }

  Future<void> _handleLegacyApprovalRequest(
    JsonRpcRequest request,
    ReverseRpcResponder responder,
  ) async {
    final trackedHandler = onTrackedApprovalRequest;
    final simpleHandler = onApprovalRequest;
    if (trackedHandler == null && simpleHandler == null) {
      await responder
          .respondError(
            JsonRpcErrorCodes.methodNotFound,
            'No approval handler registered.',
          )
          .catchError((Object _) {});
      return;
    }
    final delivery = Completer<void>();
    unawaited(delivery.future.then<void>((_) {}, onError: (Object _) {}));
    try {
      final ask = ApprovalRequest.fromJson(asJsonMap(request.params));
      final decision = trackedHandler != null
          ? await trackedHandler(ask, delivery.future)
          : await simpleHandler!(ask);
      if (decision == null) {
        await responder
            .respondError(
              JsonRpcErrorCodes.rejected,
              'Approval not decided locally.',
            )
            .catchError((Object _) {});
        if (!delivery.isCompleted) {
          delivery.completeError(
            const JsonRpcException(
              JsonRpcErrorCodes.rejected,
              'Approval not decided locally.',
            ),
          );
        }
        return;
      }
      await responder.respondResult(<String, Object?>{'decision': decision.wire});
      if (!delivery.isCompleted) delivery.complete();
    } on JsonRpcException catch (error) {
      await responder
          .respondError(error.code, error.message, data: error.data)
          .catchError((Object _) {});
      if (!delivery.isCompleted) delivery.completeError(error);
    } catch (error) {
      await responder
          .respondError(JsonRpcErrorCodes.internalError, error.toString())
          .catchError((Object _) {});
      if (!delivery.isCompleted) delivery.completeError(error);
    }
  }

  Future<void> close() => _peer.close();

  Future<Map<String, Object?>> _callMap(
    String method, [
    Map<String, Object?> params = const <String, Object?>{},
    Duration? timeout,
  ]) async =>
      asJsonMap(await _peer.request(method, params, timeout));

  Future<void> setAppInFront(bool on) =>
      _callMap('app/inFront', <String, Object?>{'on': on});

  Future<void> notifyLanguageChanged() => _callMap('app/languageChanged');

  // --- Threads & Turns ---

  Future<ThreadListResult> listThreads() async =>
      ThreadListResult.fromJson(await _callMap('thread/list'));

  Future<String> startThread() async =>
      (await _callMap('thread/start'))['threadId']?.toString() ?? '';

  Future<ThreadSnapshot> selectThread(String threadId) async =>
      ThreadSnapshot.fromJson(
        await _callMap('thread/select', <String, Object?>{'threadId': threadId}),
      );

  Future<void> deleteThread(String threadId) =>
      _callMap('thread/delete', <String, Object?>{'threadId': threadId});

  Future<ThreadSnapshot> readThread(String threadId) async =>
      ThreadSnapshot.fromJson(
        await _callMap('thread/read', <String, Object?>{'threadId': threadId}),
      );

  Future<ThreadSnapshot> readOlder({
    required String threadId,
    required int beforeItemId,
    int limit = 200,
  }) async =>
      ThreadSnapshot.fromJson(
        await _callMap('thread/readOlder', <String, Object?>{
          'threadId': threadId,
          'beforeItemId': beforeItemId,
          'limit': limit,
        }),
      );

  Future<ThreadSnapshot> subscribeThread(String threadId) async =>
      ThreadSnapshot.fromJson(
        await _callMap('thread/subscribe', <String, Object?>{'threadId': threadId}),
      );

  Future<void> unsubscribeThread(String threadId) =>
      _callMap('thread/unsubscribe', <String, Object?>{'threadId': threadId});

  Future<void> startTurn(
    String text, {
    String? threadId,
    bool focus = true,
  }) =>
      _callMap('turn/start', <String, Object?>{
        'text': text,
        'threadId': ?threadId,
        'focus': focus,
      });

  Future<void> steerTurn(String text, {String? threadId}) =>
      _callMap('turn/steer', <String, Object?>{
        'text': text,
        'threadId': ?threadId,
      });

  Future<void> interruptTurn({String? threadId}) =>
      _callMap('turn/interrupt', <String, Object?>{'threadId': ?threadId});

  // --- Approvals, Questions & Interactions ---

  Future<void> respondApproval({
    required String pendingId,
    required ApprovalDecision decision,
  }) =>
      _callMap('approval/respond', <String, Object?>{
        'pendingId': pendingId,
        'decision': decision.wire,
      });

  Future<void> answerQuestion({
    required UserQuestion question,
    required String text,
  }) =>
      _callMap('question/answer', <String, Object?>{
        'question': question.toJson(),
        'text': text,
      });

  Future<void> respondInteraction({
    required String interactionId,
    required InteractionResponse response,
  }) =>
      _callMap('interaction/respond', <String, Object?>{
        'interactionId': interactionId,
        'response': response.toJson(),
      });

  // --- Services & Models ---

  Future<List<ServiceView>> listServices() async {
    final map = await _callMap('services/list');
    return asJsonList(map['services'])
        .map((Object? e) => ServiceView.fromJson(asJsonMap(e)))
        .toList();
  }

  Future<String> createProvider({
    required String label,
    required ModelProvider provider,
    required ProviderEndpoint endpoint,
    required String apiKey,
    required String model,
    required String baseUrl,
  }) async {
    final map = await _callMap('provider/create', <String, Object?>{
      'label': label,
      'provider': provider.wire,
      'endpoint': endpoint.wire,
      'apiKey': apiKey,
      'model': model,
      'baseUrl': baseUrl,
    });
    return map['profileId']?.toString() ?? '';
  }

  Future<void> saveProvider({
    required ModelProvider provider,
    required ProviderEndpoint endpoint,
    required String model,
    required String baseUrl,
    String apiKey = '',
  }) =>
      _callMap('provider/save', <String, Object?>{
        'provider': provider.wire,
        'apiKey': apiKey,
        'model': model,
        'baseUrl': baseUrl,
        'endpoint': endpoint.wire,
      });

  Future<void> deleteProvider(String profileId) =>
      _callMap('provider/delete', <String, Object?>{'id': profileId});

  Future<List<String>> fetchProviderModels({
    required String profileId,
    required ModelProvider provider,
    required ProviderEndpoint endpoint,
    required String apiKey,
    required String model,
    required String baseUrl,
  }) async {
    final map = await _callMap(
      'provider/fetchModels',
      <String, Object?>{
        'profileId': profileId,
        'provider': provider.wire,
        'endpoint': endpoint.wire,
        'apiKey': apiKey,
        'model': model,
        'baseUrl': baseUrl,
      },
      const Duration(seconds: 30),
    );
    return asJsonList(map['models']).map((Object? e) => '$e').toList();
  }

  Future<void> saveProviderModels({
    required ProviderEditState editor,
    required List<String> models,
  }) =>
      _callMap('provider/saveModels', <String, Object?>{
        'editor': editor.toJson(),
        'models': models,
      });

  Future<void> selectModel({
    ModelProvider? provider,
    String? profileId,
    bool? manualProfileEnabled,
    String? model,
    String? variant,
  }) =>
      _callMap('model/select', <String, Object?>{
        if (provider != null) 'provider': provider.wire,
        'profileId': ?profileId,
        'manualProfileEnabled': ?manualProfileEnabled,
        'model': ?model,
        'variant': ?variant,
      });

  Future<List<ModelSettingsView>> readModelSettings({
    required ProviderEditState profile,
    required List<String> models,
  }) async {
    final map = await _callMap('modelSettings/read', <String, Object?>{
      'profile': profile.toJson(),
      'models': models,
    });
    return asJsonList(map['models'])
        .map((Object? e) => ModelSettingsView.fromJson(asJsonMap(e)))
        .toList();
  }

  Future<void> saveModelSettings({
    required ProviderEditState profile,
    required List<ModelSettingsView> models,
  }) =>
      _callMap('modelSettings/save', <String, Object?>{
        'profile': profile.toJson(),
        'models': models.map((ModelSettingsView m) => m.toJson()).toList(),
      });

  Future<void> setRunSettings({
    ConfirmationMode? confirmationMode,
    bool? simulatedBackend,
    bool toggleStream = false,
  }) =>
      _callMap('run/set', <String, Object?>{
        if (confirmationMode != null) 'confirmationMode': confirmationMode.wire,
        'simulatedBackend': ?simulatedBackend,
        'toggleStream': toggleStream,
      });

  // --- Tools, MCP, Skills, Memory, Usage, Media, Plugins, Data ---

  Future<void> setBasicTool(String name, {required bool enabled}) =>
      _callMap('tools/setBasic', <String, Object?>{'name': name, 'enabled': enabled});

  Future<void> setAndroidUse({required bool on}) =>
      _callMap('tools/setAndroidUse', <String, Object?>{'on': on});

  Future<McpStatusView> readMcpStatus() async =>
      McpStatusView.fromJson(await _callMap('mcp/status'));

  Future<McpToolsView> listMcpTools(String providerId) async =>
      McpToolsView.fromJson(
        await _callMap(
          'mcp/tools',
          <String, Object?>{'id': providerId},
          const Duration(seconds: 30),
        ),
      );

  Future<void> setMcpEnabled(String id, {required bool enabled}) =>
      _callMap('mcp/setEnabled', <String, Object?>{'id': id, 'enabled': enabled});

  Future<SaveResult> saveMcpServer(McpServerDraft draft) async =>
      SaveResult.fromJson(await _callMap('mcp/save', draft.toJson()));

  Future<void> deleteMcpServer(String id) =>
      _callMap('mcp/delete', <String, Object?>{'id': id});

  Future<void> setSkillEnabled(String id, {required bool enabled}) =>
      _callMap('skills/set', <String, Object?>{'id': id, 'enabled': enabled});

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
        await _callMap('pictures/read', <String, Object?>{'reference': reference}),
      );

  Future<List<PluginView>> listPlugins() async {
    final map = await _callMap('plugins/list');
    return asJsonList(map['plugins'])
        .map((Object? e) => PluginView.fromJson(asJsonMap(e)))
        .toList();
  }

  Future<List<PluginView>> setPluginEnabled(String id, {required bool enabled}) async {
    final map = await _callMap(
      'plugins/set',
      <String, Object?>{'id': id, 'enabled': enabled},
    );
    return asJsonList(map['plugins'])
        .map((Object? e) => PluginView.fromJson(asJsonMap(e)))
        .toList();
  }

  Future<bool> clearData({List<String> also = const <String>[]}) async =>
      (await _callMap('data/clear', <String, Object?>{'also': also}))['cleared'] ==
      true;
}
