/// Transport error raised when sending or receiving a JSON-RPC frame fails.
class TransportException implements Exception {
  const TransportException(this.message, [this.cause]);

  final String message;
  final Object? cause;

  @override
  String toString() =>
      cause == null ? 'TransportException: $message' : 'TransportException: $message ($cause)';
}

/// Abstract bidirectional UTF-8 JSON frame transport between Flutter and the Bothy app server.
abstract class BothyTransport {
  /// Ordered stream of inbound JSON-RPC frames from the server.
  Stream<String> get incoming;

  /// Completes when the transport closes cleanly or due to an error.
  Future<void> get done;

  /// Whether this transport has been closed.
  bool get isClosed;

  /// Sends one JSON-RPC frame to the server.
  Future<void> send(String frame);

  /// Closes the transport and releases underlying resources.
  Future<void> close();
}
