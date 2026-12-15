import 'dart:async';

import '../transport/bothy_transport.dart';
import 'json_rpc.dart';

/// Handler invoked when the server sends a reverse JSON-RPC request to the client.
typedef ReverseRpcHandler = Future<Object?> Function(JsonRpcRequest request);

/// Callback invoked synchronously when a server notification arrives.
typedef NotificationCallback = void Function(JsonRpcNotification notification);

/// Callback invoked when the underlying transport closes or hits a protocol error.
typedef PeerErrorCallback = void Function(Object error, StackTrace stackTrace);

/// Bidirectional JSON-RPC peer supporting request correlation, unified request
/// timeouts, notifications, and non-blocking reverse RPC dispatch.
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
  final Map<String, ReverseRpcHandler> _handlers = <String, ReverseRpcHandler>{};
  int _nextId = 1;
  bool _closed = false;

  bool get isClosed => _closed;

  /// Registers a reverse-RPC handler for server-initiated [method] requests.
  void registerHandler(String method, ReverseRpcHandler handler) {
    _handlers[method] = handler;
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
      );
    }
    final id = JsonRpcId.integer(_nextId++);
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
          ),
        );
      }
    });

    final frame = JsonRpcCodec.encode(
      JsonRpcRequest(
        id: id,
        method: method,
        params: params ?? const <String, Object?>{},
      ),
    );

    try {
      await _transport.send(frame).timeout(effectiveTimeout);
      return await completer.future;
    } on TimeoutException {
      final removed = _pending.remove(id.key);
      final error = JsonRpcException(
        JsonRpcErrorCodes.internalError,
        'RPC request timed out while sending: $method',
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
      );
    }
    final frame = JsonRpcCodec.encode(
      JsonRpcNotification(
        method: method,
        params: params ?? const <String, Object?>{},
      ),
    );
    try {
      await _transport.send(frame).timeout(defaultTimeout);
    } catch (error) {
      throw JsonRpcException(
        JsonRpcErrorCodes.connectionClosed,
        'Failed to notify $method: $error',
      );
    }
  }

  /// Closes the peer, underlying transport, and fails all in-flight requests cleanly.
  Future<void> close() async {
    _failPendingAndClose(null);
    await _incomingSub.cancel();
    await _transport.close();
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
    final handler = _handlers[request.method];
    if (handler == null) {
      await _sendResponse(
        JsonRpcResponse.error(
          id: request.id,
          error: JsonRpcError(
            code: JsonRpcErrorCodes.methodNotFound,
            message: 'Unhandled reverse RPC method: ${request.method}',
          ),
        ),
      );
      return;
    }
    try {
      final result = await handler(request);
      if (_closed) return;
      await _sendResponse(JsonRpcResponse.result(id: request.id, result: result));
    } on JsonRpcException catch (error) {
      if (_closed) return;
      await _sendResponse(
        JsonRpcResponse.error(id: request.id, error: error.toError()),
      );
    } catch (error) {
      if (_closed) return;
      await _sendResponse(
        JsonRpcResponse.error(
          id: request.id,
          error: JsonRpcError(
            code: JsonRpcErrorCodes.internalError,
            message: error.toString(),
          ),
        ),
      );
    }
  }

  Future<void> _sendResponse(JsonRpcResponse response) async {
    if (_closed) return;
    try {
      await _transport.send(JsonRpcCodec.encode(response));
    } catch (error, stackTrace) {
      onError?.call(error, stackTrace);
    }
  }

  void _failPendingAndClose(Object? cause) {
    if (_closed) return;
    _closed = true;
    final error = JsonRpcException(
      JsonRpcErrorCodes.connectionClosed,
      cause == null ? 'Connection closed.' : 'Connection closed: $cause',
    );
    final pending = _pending.values.toList();
    _pending.clear();
    for (final completer in pending) {
      if (!completer.isCompleted) completer.completeError(error);
    }
    onClosed?.call();
  }
}
