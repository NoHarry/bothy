import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'bothy_transport.dart';

/// Default host for debug TCP server connections.
const String kDefaultTcpHost = '127.0.0.1';

/// Default port for debug TCP server connections.
const int kDefaultTcpPort = 8792;

/// Newline-delimited UTF-8 JSON transport over a TCP [Socket].
///
/// Useful for desktop, iOS simulator, and local debug server testing.
class TcpLineTransport implements BothyTransport {
  TcpLineTransport._(this._socket) {
    _subscription = _socket
        .cast<List<int>>()
        .transform(utf8.decoder)
        .transform(const LineSplitter())
        .listen(
          (String line) {
            if (!_closed && line.trim().isNotEmpty) {
              _incomingController.add(line);
            }
          },
          onError: (Object error, StackTrace stackTrace) {
            if (!_closed) {
              _incomingController.addError(
                TransportException('TCP read error', error),
                stackTrace,
              );
            }
            unawaited(_finalizeClose());
          },
          onDone: () {
            unawaited(_finalizeClose());
          },
          cancelOnError: true,
        );
  }

  final Socket _socket;
  final StreamController<String> _incomingController =
      StreamController<String>.broadcast();
  final Completer<void> _doneCompleter = Completer<void>();
  late final StreamSubscription<String> _subscription;
  Future<void> _writeChain = Future<void>.value();
  bool _closed = false;

  /// Connects to a line-framed JSON-RPC server at [host]:[port].
  static Future<TcpLineTransport> connect({
    String host = kDefaultTcpHost,
    int port = kDefaultTcpPort,
    Duration timeout = const Duration(seconds: 10),
  }) async {
    try {
      final socket = await Socket.connect(host, port, timeout: timeout);
      socket.setOption(SocketOption.tcpNoDelay, true);
      return TcpLineTransport._(socket);
    } on SocketException catch (error) {
      throw TransportException(
        'Failed to connect to TCP server $host:$port',
        error,
      );
    } on TimeoutException catch (error) {
      throw TransportException(
        'Timed out connecting to TCP server $host:$port',
        error,
      );
    }
  }

  @override
  Stream<String> get incoming => _incomingController.stream;

  @override
  Future<void> get done => _doneCompleter.future;

  @override
  bool get isClosed => _closed;

  @override
  Future<void> send(String frame) {
    if (_closed) {
      return Future<void>.error(
        const TransportException('TCP transport is closed.'),
      );
    }
    final sanitized = frame.replaceAll('\r', ' ').replaceAll('\n', ' ');
    final next = _writeChain.then((_) async {
      if (_closed) {
        throw const TransportException('TCP transport is closed.');
      }
      try {
        _socket.add(utf8.encode('$sanitized\n'));
        await _socket.flush();
      } on SocketException catch (error) {
        unawaited(_finalizeClose());
        throw TransportException('TCP write failed', error);
      } on StateError catch (error) {
        unawaited(_finalizeClose());
        throw TransportException('TCP socket closed during write', error);
      }
    });
    _writeChain = next.catchError((Object _) {});
    return next;
  }

  static const Duration _kSocketCloseTimeout = Duration(milliseconds: 250);

  @override
  Future<void> close() => _finalizeClose();

  Future<void> _finalizeClose() async {
    if (_closed) return;
    _closed = true;
    if (!_doneCompleter.isCompleted) {
      _doneCompleter.complete();
    }
    unawaited(_subscription.cancel().catchError((Object _) {}));
    unawaited(_incomingController.close().catchError((Object _) {}));
    try {
      final closeFuture = _socket.close();
      unawaited(closeFuture.then<void>((_) {}, onError: (Object _) {}));
      await closeFuture.timeout(_kSocketCloseTimeout);
    } on TimeoutException {
      _socket.destroy();
    } on SocketException {
      _socket.destroy();
    } on StateError {
      _socket.destroy();
    }
  }
}
