import 'dart:async';

import '../transport/bothy_transport.dart';
import 'json_rpc.dart';

/// Handler invoked when the server sends a reverse JSON-RPC request to the client.
typedef ReverseRpcHandler = Future<Object?> Function(JsonRpcRequest request);

/// Reverse JSON-RPC handler that also receives [responseDelivered], which completes
/// when the reverse response frame is sent or errors if transport delivery fails/times out.
typedef TrackedReverseRpcHandler = Future<Object?> Function(
  JsonRpcRequest request,
  Future<void> responseDelivered,
);

/// Callback invoked synchronously when a server notification arrives.
typedef NotificationCallback = void Function(JsonRpcNotification notification);

class _ReverseSendResult {
  const _ReverseSendResult.sent()
      : error = null,
        timedOut = false;

  const _ReverseSendResult.rejected(this.error) : timedOut = false;

  const _ReverseSendResult.timedOut(this.error) : timedOut = true;

  final JsonRpcException? error;
  final bool timedOut;
}

/// Explicit settlement handle for a server-initiated reverse JSON-RPC request.
///
/// Unlike a one-shot [Completer], a definitive non-timeout transport send rejection
/// leaves [isSettled] `false` (unless the peer closed), allowing bounded retry or
/// explicit fallback settlement. A send `TimeoutException` leaves delivery uncertain
/// because Dart's `Future.timeout` does not cancel `_transport.send`, so the
/// responder permanently marks itself [isCompromised] and closes the peer to prevent
/// ever emitting two conflicting wire responses for the same reverse RPC ID.
class ReverseRpcResponder {
  ReverseRpcResponder._({
    required this.requestId,
    required this._sendResponse,
    required this._isPeerClosed,
    required this._closePeerImmediately,
  });

  final JsonRpcId requestId;
  final Future<_ReverseSendResult> Function(JsonRpcResponse response)
      _sendResponse;
  final bool Function() _isPeerClosed;
  final void Function() _closePeerImmediately;

  bool _settled = false;
  bool _settledByError = false;
  bool _compromised = false;
  Completer<void>? _inFlight;

  /// True once a response was delivered, send timed out (compromised), or the peer closed.
  bool get isSettled => _settled || _compromised || _isPeerClosed();

  /// True after a reverse send timed out with an in-flight frame that may still complete.
  bool get isCompromised => _compromised;

  /// True while a wire response delivery is currently in flight.
  bool get isSending => _inFlight != null;

  /// Delivers a JSON-RPC result response for this reverse request.
  Future<void> respondResult(Object? result) => _deliver(
        JsonRpcResponse.result(id: requestId, result: result),
      );

  /// Delivers a JSON-RPC error response for this reverse request.
  Future<void> respondError(int code, String message, {Object? data}) =>
      _deliver(
        JsonRpcResponse.error(
          id: requestId,
          error: JsonRpcError(code: code, message: message, data: data),
        ),
      );

  Future<void> _deliver(JsonRpcResponse response) async {
    while (_inFlight != null) {
      await _inFlight!.future;
    }
    if (_compromised) {
      if (response.isError) return;
      throw const JsonRpcException(
        JsonRpcErrorCodes.connectionClosed,
        'Reverse RPC send timed out; connection closed to prevent duplicate responses.',
        origin: JsonRpcErrorOrigin.timeout,
      );
    }
    if (_settled) {
      if (_settledByError && !response.isError) {
        throw const JsonRpcException(
          JsonRpcErrorCodes.rejected,
          'Reverse RPC already settled with an error response.',
        );
      }
      return;
    }
    if (_isPeerClosed()) {
      _settled = true;
      _settledByError = true;
      if (response.isError) return;
      throw const JsonRpcException(
        JsonRpcErrorCodes.connectionClosed,
        'RPC connection closed before reverse response could be sent.',
        origin: JsonRpcErrorOrigin.transport,
      );
    }
    final gate = Completer<void>();
    _inFlight = gate;
    try {
      final outcome = await _sendResponse(response);
      if (outcome.error == null) {
        _settled = true;
        _settledByError = response.isError;
        return;
      }
      if (outcome.timedOut) {
        _compromised = true;
        _closePeerImmediately();
        throw outcome.error!;
      }
      if (_isPeerClosed()) {
        _settled = true;
        _settledByError = true;
        if (response.isError) return;
      }
      throw outcome.error!;
    } finally {
      if (identical(_inFlight, gate)) {
        _inFlight = null;
      }
      if (!gate.isCompleted) {
        gate.complete();
      }
    }
  }
}

/// Reverse-RPC handler receiving an explicit [ReverseRpcResponder] for managed settlement.
typedef ManagedReverseRpcHandler = void Function(
  JsonRpcRequest request,
  ReverseRpcResponder responder,
);

/// Callback invoked when the underlying transport closes or hits a protocol error.
typedef PeerErrorCallback = void Function(Object error, StackTrace stackTrace);

/// Bidirectional JSON-RPC peer supporting request correlation, unified request
/// timeouts, notifications, and non-blocking reverse RPC dispatch with delivery tracking.
class RpcPeer {
  RpcPeer({
    required this._transport,
    this.onNotification,
    this.onClosed,
    this.onError,
    this.defaultTimeout = const Duration(seconds: 20),
  }) {
    _incomingSub = _transport.incoming.listen(
      _handleFrame,
      onError: (Object error, StackTrace stackTrace) {
        onError?.call(error, stackTrace);
        _failPendingAndClose(error);
      },
      onDone: () => _failPendingAndClose(null),
    );
    unawaited(_transport.done.whenComplete(() => _failPendingAndClose(null)));
  }

  final BothyTransport _transport;
  final NotificationCallback? onNotification;
  final void Function()? onClosed;
  final PeerErrorCallback? onError;
  final Duration defaultTimeout;

  late final StreamSubscription<String> _incomingSub;
  final Map<String, Completer<Object?>> _pending = <String, Completer<Object?>>{};
  final Map<String, TrackedReverseRpcHandler> _handlers =
      <String, TrackedReverseRpcHandler>{};
  final Map<String, ManagedReverseRpcHandler> _managedHandlers =
      <String, ManagedReverseRpcHandler>{};
  int _nextId = 1;
  bool _closed = false;

  bool get isClosed => _closed;

  /// Number of currently tracked in-flight outbound requests (exposed for diagnostics/tests).
  int get pendingRequestCount => _pending.length;

  /// Registers a reverse-RPC handler for server-initiated [method] requests.
  void registerHandler(String method, ReverseRpcHandler handler) {
    _managedHandlers.remove(method);
    _handlers[method] = (JsonRpcRequest request, Future<void> _) => handler(request);
  }

  /// Registers a reverse-RPC handler with explicit response delivery tracking.
  void registerTrackedHandler(String method, TrackedReverseRpcHandler handler) {
    _managedHandlers.remove(method);
    _handlers[method] = handler;
  }

  /// Registers a reverse-RPC handler that explicitly settles [ReverseRpcResponder].
  void registerManagedHandler(String method, ManagedReverseRpcHandler handler) {
    _handlers.remove(method);
    _managedHandlers[method] = handler;
  }

  /// Sends a JSON-RPC request and awaits its response under a single bounded timeout
  /// covering both `transport.send` and awaiting the server reply.
  Future<Object?> request(
    String method, [
    Object? params,
    Duration? timeout,
  ]) async {
    if (_closed) {
      throw const JsonRpcException(
        JsonRpcErrorCodes.connectionClosed,
        'RPC connection is closed.',
        origin: JsonRpcErrorOrigin.transport,
      );
    }
    final id = JsonRpcId.integer(_nextId++);
    // Encode BEFORE registering _pending or timers so non-JSON-encodable params
    // (such as NaN/Infinity doubles) never leak pending entries or dangling timers.
    final String frame;
    try {
      frame = JsonRpcCodec.encode(
        JsonRpcRequest(
          id: id,
          method: method,
          params: params ?? const <String, Object?>{},
        ),
      );
    } catch (error) {
      throw JsonRpcException(
        JsonRpcErrorCodes.invalidParams,
        'Failed to encode $method params: $error',
        origin: JsonRpcErrorOrigin.localValidation,
      );
    }

    final completer = Completer<Object?>();
    unawaited(completer.future.then<void>((_) {}, onError: (Object _) {}));
    _pending[id.key] = completer;

    final effectiveTimeout = timeout ?? defaultTimeout;
    final timer = Timer(effectiveTimeout, () {
      final timedOut = _pending.remove(id.key);
      if (timedOut != null && !timedOut.isCompleted) {
        timedOut.completeError(
          JsonRpcException(
            JsonRpcErrorCodes.internalError,
            'RPC request timed out: $method',
            origin: JsonRpcErrorOrigin.timeout,
          ),
        );
      }
    });

    try {
      final sendFuture = _transport.send(frame);
      unawaited(sendFuture.then<void>((_) {}, onError: (Object _) {}));
      await sendFuture.timeout(effectiveTimeout);
      return await completer.future;
    } on TimeoutException {
      final removed = _pending.remove(id.key);
      final error = JsonRpcException(
        JsonRpcErrorCodes.internalError,
        'RPC request timed out while sending: $method',
        origin: JsonRpcErrorOrigin.timeout,
      );
      if (removed != null && !removed.isCompleted) {
        removed.completeError(error);
      }
      throw error;
    } on JsonRpcException {
      _pending.remove(id.key);
      rethrow;
    } catch (error) {
      final removed = _pending.remove(id.key);
      final wrapped = JsonRpcException(
        JsonRpcErrorCodes.connectionClosed,
        'Failed to send $method: $error',
        origin: JsonRpcErrorOrigin.transport,
      );
      if (removed != null && !removed.isCompleted) {
        removed.completeError(wrapped);
      }
      throw wrapped;
    } finally {
      timer.cancel();
      _pending.remove(id.key);
    }
  }

  /// Sends a JSON-RPC notification (no ID, no response expected).
  Future<void> notify(String method, [Object? params]) async {
    if (_closed) {
      throw const JsonRpcException(
        JsonRpcErrorCodes.connectionClosed,
        'RPC connection is closed.',
        origin: JsonRpcErrorOrigin.transport,
      );
    }
    final String frame;
    try {
      frame = JsonRpcCodec.encode(
        JsonRpcNotification(
          method: method,
          params: params ?? const <String, Object?>{},
        ),
      );
    } catch (error) {
      throw JsonRpcException(
        JsonRpcErrorCodes.invalidParams,
        'Failed to encode $method notification: $error',
        origin: JsonRpcErrorOrigin.localValidation,
      );
    }
    try {
      final sendFuture = _transport.send(frame);
      unawaited(sendFuture.then<void>((_) {}, onError: (Object _) {}));
      await sendFuture.timeout(defaultTimeout);
    } on TimeoutException {
      throw JsonRpcException(
        JsonRpcErrorCodes.internalError,
        'Timed out notifying $method.',
        origin: JsonRpcErrorOrigin.timeout,
      );
    } catch (error) {
      throw JsonRpcException(
        JsonRpcErrorCodes.connectionClosed,
        'Failed to notify $method: $error',
        origin: JsonRpcErrorOrigin.transport,
      );
    }
  }

  /// Bounded deadline for physical transport teardown after logical shutdown.
  static const Duration kDefaultTransportCloseTimeout =
      Duration(milliseconds: 250);

  /// Synchronously closes the logical peer (marking closed, failing pending
  /// outbound requests, firing [onClosed] so reverse handles clear immediately)
  /// and starts bounded asynchronous physical transport cleanup without waiting
  /// on a potentially stalled `transport.close()`.
  void closeImmediately({Duration? transportCloseTimeout}) {
    _failPendingAndClose(null);
    unawaited(
      _cleanupTransportBounded(
        transportCloseTimeout ?? kDefaultTransportCloseTimeout,
      ),
    );
  }

  /// Closes the peer, underlying transport, and fails all in-flight requests cleanly.
  Future<void> close() async {
    _failPendingAndClose(null);
    await _incomingSub.cancel();
    await _transport.close();
  }

  Future<void> _cleanupTransportBounded(Duration timeout) async {
    final closeFuture = _transport.close();
    unawaited(closeFuture.then<void>((_) {}, onError: (Object _) {}));
    final subCancel = _incomingSub.cancel();
    unawaited(subCancel.then<void>((_) {}, onError: (Object _) {}));
    try {
      await Future.wait<void>(<Future<void>>[
        subCancel.catchError((Object _) {}),
        closeFuture.catchError((Object _) {}),
      ]).timeout(timeout);
    } catch (_) {
      // Bounded best-effort physical cleanup; logical peer is already closed.
    }
  }

  void _handleFrame(String frame) {
    final JsonRpcMessage message;
    try {
      message = JsonRpcCodec.decode(frame);
    } on JsonRpcException catch (error, stackTrace) {
      onError?.call(error, stackTrace);
      return;
    }

    switch (message) {
      case JsonRpcResponse():
        _handleResponse(message);
      case JsonRpcNotification():
        try {
          onNotification?.call(message);
        } catch (error, stackTrace) {
          onError?.call(error, stackTrace);
        }
      case JsonRpcRequest():
        unawaited(_dispatchReverseRequest(message));
    }
  }

  void _handleResponse(JsonRpcResponse response) {
    final completer = _pending.remove(response.id.key);
    if (completer == null || completer.isCompleted) return;
    final error = response.error;
    if (error != null) {
      completer.completeError(
        JsonRpcException(error.code, error.message, data: error.data),
      );
      return;
    }
    completer.complete(response.result);
  }

  Future<void> _dispatchReverseRequest(JsonRpcRequest request) async {
    final managed = _managedHandlers[request.method];
    if (managed != null) {
      final responder = ReverseRpcResponder._(
        requestId: request.id,
        sendResponse: _sendResponse,
        isPeerClosed: () => _closed,
        closePeerImmediately: closeImmediately,
      );
      try {
        managed(request, responder);
      } on JsonRpcException catch (error) {
        if (!responder.isSettled) {
          unawaited(
            responder
                .respondError(error.code, error.message, data: error.data)
                .catchError((Object _) {}),
          );
        }
      } catch (error) {
        if (!responder.isSettled) {
          unawaited(
            responder
                .respondError(JsonRpcErrorCodes.internalError, error.toString())
                .catchError((Object _) {}),
          );
        }
      }
      return;
    }
    final handler = _handlers[request.method];
    if (handler == null) {
      final outcome = await _sendResponse(
        JsonRpcResponse.error(
          id: request.id,
          error: JsonRpcError(
            code: JsonRpcErrorCodes.methodNotFound,
            message: 'Unhandled reverse RPC method: ${request.method}',
          ),
        ),
      );
      if (outcome.timedOut) closeImmediately();
      return;
    }
    final delivery = Completer<void>();
    unawaited(delivery.future.then<void>((_) {}, onError: (Object _) {}));

    try {
      final result = await handler(request, delivery.future);
      if (_closed) {
        _completeDeliveryError(
          delivery,
          const JsonRpcException(
            JsonRpcErrorCodes.connectionClosed,
            'RPC connection closed before response could be sent.',
            origin: JsonRpcErrorOrigin.transport,
          ),
        );
        return;
      }
      final outcome = await _sendResponse(
        JsonRpcResponse.result(id: request.id, result: result),
      );
      if (outcome.error == null) {
        if (!delivery.isCompleted) delivery.complete();
      } else {
        if (outcome.timedOut) closeImmediately();
        _completeDeliveryError(delivery, outcome.error!);
      }
    } on JsonRpcException catch (error) {
      if (!_closed) {
        final outcome = await _sendResponse(
          JsonRpcResponse.error(id: request.id, error: error.toError()),
        );
        if (outcome.timedOut) closeImmediately();
      }
      _completeDeliveryError(delivery, error);
    } catch (error) {
      if (!_closed) {
        final outcome = await _sendResponse(
          JsonRpcResponse.error(
            id: request.id,
            error: JsonRpcError(
              code: JsonRpcErrorCodes.internalError,
              message: error.toString(),
            ),
          ),
        );
        if (outcome.timedOut) closeImmediately();
      }
      _completeDeliveryError(delivery, error);
    }
  }

  void _completeDeliveryError(Completer<void> delivery, Object error) {
    if (!delivery.isCompleted) {
      delivery.completeError(error);
    }
  }

  Future<_ReverseSendResult> _sendResponse(JsonRpcResponse response) async {
    if (_closed) {
      return const _ReverseSendResult.rejected(
        JsonRpcException(
          JsonRpcErrorCodes.connectionClosed,
          'RPC connection is closed.',
          origin: JsonRpcErrorOrigin.transport,
        ),
      );
    }
    final String frame;
    try {
      frame = JsonRpcCodec.encode(response);
    } catch (error, stackTrace) {
      onError?.call(error, stackTrace);
      return _ReverseSendResult.rejected(
        JsonRpcException(
          JsonRpcErrorCodes.invalidParams,
          'Failed to encode reverse RPC response: $error',
          origin: JsonRpcErrorOrigin.localValidation,
        ),
      );
    }
    try {
      final sendFuture = _transport.send(frame);
      unawaited(sendFuture.then<void>((_) {}, onError: (Object _) {}));
      await sendFuture.timeout(defaultTimeout);
      return const _ReverseSendResult.sent();
    } on TimeoutException catch (error, stackTrace) {
      const wrapped = JsonRpcException(
        JsonRpcErrorCodes.internalError,
        'Timed out sending reverse RPC response.',
        origin: JsonRpcErrorOrigin.timeout,
      );
      onError?.call(error, stackTrace);
      return const _ReverseSendResult.timedOut(wrapped);
    } catch (error, stackTrace) {
      onError?.call(error, stackTrace);
      return _ReverseSendResult.rejected(
        JsonRpcException(
          JsonRpcErrorCodes.connectionClosed,
          'Failed to send reverse RPC response: $error',
          origin: JsonRpcErrorOrigin.transport,
        ),
      );
    }
  }

  void _failPendingAndClose(Object? cause) {
    if (_closed) return;
    _closed = true;
    final error = JsonRpcException(
      JsonRpcErrorCodes.connectionClosed,
      cause == null ? 'Connection closed.' : 'Connection closed: $cause',
      origin: JsonRpcErrorOrigin.transport,
    );
    final pending = _pending.values.toList();
    _pending.clear();
    for (final completer in pending) {
      if (!completer.isCompleted) completer.completeError(error);
    }
    onClosed?.call();
  }
}
