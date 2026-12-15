import 'dart:async';

import 'package:flutter/services.dart';

import 'bothy_transport.dart';

/// Platform channel name for JSON-RPC frames bridged to the embedded mobile server.
const String kProtocolChannelName = 'cc.noharry.bothy.mobile/protocol';

/// Companion MethodChannel for deterministic connect/disconnect lifecycle control.
const String kProtocolControlChannelName =
    'cc.noharry.bothy.mobile/protocol_control';

/// Transport over Flutter's `BasicMessageChannel<String>` (`StringCodec`).
///
/// Immediately acknowledges inbound frames with `'ok'` so the native bridge's
/// delivery window never stalls waiting for Dart UI or user interaction, requires
/// exact `'ok'` acknowledgements on outbound sends, tracks native connection
/// generations, and closes cleanly on unsolicited `onDisconnected` or terminal ACKs.
class PlatformChannelTransport implements BothyTransport {
  PlatformChannelTransport._({
    required this._channel,
    required this._controlChannel,
  }) {
    _activeOwners[_channel.name] = this;
    _channel.setMessageHandler(_handlePlatformMessage);
    _controlChannel.setMethodCallHandler(_handleControlCall);
  }

  static final Map<String, PlatformChannelTransport> _activeOwners =
      <String, PlatformChannelTransport>{};

  final BasicMessageChannel<String> _channel;
  final MethodChannel _controlChannel;
  final StreamController<String> _incomingController =
      StreamController<String>.broadcast();
  final Completer<void> _doneCompleter = Completer<void>();
  bool _closed = false;
  bool _connectInFlight = true;
  int? _generation;
  final List<int?> _bufferedDisconnects = <int?>[];

  /// Generation assigned by native `protocol_control` `"connect"`, if supported.
  int? get generation => _generation;

  /// Attaches handlers first and requests a fresh native connection via `protocol_control`.
  ///
  /// Buffers any `onDisconnected` events arriving while `connect` is in flight so a
  /// stale generation's disconnect can never close the brand-new transport, and refuses
  /// to return an already-closed transport.
  static Future<PlatformChannelTransport> open({
    BasicMessageChannel<String>? channel,
    MethodChannel? controlChannel,
  }) async {
    final transport = PlatformChannelTransport._(
      channel: channel ??
          const BasicMessageChannel<String>(
            kProtocolChannelName,
            StringCodec(),
          ),
      controlChannel:
          controlChannel ?? const MethodChannel(kProtocolControlChannelName),
    );
    try {
      final result = await transport._controlChannel.invokeMethod<Object?>('connect');
      if (result == false) {
        transport._connectInFlight = false;
        transport._bufferedDisconnects.clear();
        await transport._closeLocalOnly();
        throw const TransportException('Native bridge refused connect request.');
      }
      if (result is num) {
        final gen = result.toInt();
        if (gen <= 0) {
          transport._connectInFlight = false;
          transport._bufferedDisconnects.clear();
          await transport._closeLocalOnly();
          throw TransportException(
            'Native bridge returned invalid connection generation: $gen',
          );
        }
        transport._generation = gen;
        final matchedDisconnect =
            transport._bufferedDisconnects.any((int? reported) => reported == gen);
        transport._bufferedDisconnects.clear();
        transport._connectInFlight = false;
        if (matchedDisconnect || transport._closed) {
          await transport._closeLocalOnly();
          throw TransportException(
            'Native bridge connection generation $gen closed before connect completed.',
          );
        }
        return transport;
      }
      transport._bufferedDisconnects.clear();
      transport._connectInFlight = false;
      if (transport._closed) {
        await transport._closeLocalOnly();
        throw const TransportException('Transport closed before connect completed.');
      }
      return transport;
    } on PlatformException catch (error) {
      transport._connectInFlight = false;
      transport._bufferedDisconnects.clear();
      await transport._closeLocalOnly();
      throw TransportException('Native bridge connect failed', error);
    } on MissingPluginException {
      // Allow hosts/tests without a separate control channel to still use protocol channel.
      transport._bufferedDisconnects.clear();
      transport._connectInFlight = false;
      if (transport._closed) {
        await transport._closeLocalOnly();
        throw const TransportException('Transport closed before connect completed.');
      }
      return transport;
    }
  }

  @override
  Stream<String> get incoming => _incomingController.stream;

  @override
  Future<void> get done => _doneCompleter.future;

  @override
  bool get isClosed => _closed;

  Future<String> _handlePlatformMessage(String? frame) async {
    if (!_closed && frame != null && frame.isNotEmpty) {
      _incomingController.add(frame);
    }
    return 'ok';
  }

  Future<Object?> _handleControlCall(MethodCall call) async {
    if (call.method != 'onDisconnected') return null;
    final int? reportedGen = _extractGeneration(call.arguments);
    if (_connectInFlight) {
      _bufferedDisconnects.add(reportedGen);
      return true;
    }
    if (reportedGen == null || _generation == null || reportedGen == _generation) {
      unawaited(_closeLocalOnly());
    }
    return true;
  }

  @override
  Future<void> send(String frame) async {
    if (_closed) {
      throw const TransportException('Protocol channel transport is closed.');
    }
    try {
      final ack = await _channel.send(frame);
      if (ack != 'ok') {
        if (_isTerminalAck(ack)) {
          await _closeLocalOnly();
        }
        throw TransportException(
          'Platform bridge did not acknowledge frame with "ok" (got: $ack).',
        );
      }
    } on PlatformException catch (error) {
      if (error.code == 'DETACHED' || error.code == 'NOT_CONNECTED') {
        await _closeLocalOnly();
      }
      throw TransportException('Platform channel send failed', error);
    } on MissingPluginException catch (error) {
      await _closeLocalOnly();
      throw TransportException('Protocol bridge plugin unavailable', error);
    }
  }

  static const Duration _kDisconnectTimeout = Duration(milliseconds: 250);

  @override
  Future<void> close() async {
    if (_closed) return;
    final owned = identical(_activeOwners[_channel.name], this);
    final gen = _generation;
    await _closeLocalOnly();
    if (gen == null && !owned) return;
    try {
      final disconnectFuture = gen != null
          ? _controlChannel.invokeMethod<Object?>(
              'disconnect',
              <String, Object?>{'generation': gen},
            )
          : _controlChannel.invokeMethod<Object?>('disconnect');
      unawaited(disconnectFuture.then<void>((_) {}, onError: (Object _) {}));
      await disconnectFuture.timeout(_kDisconnectTimeout);
    } on TimeoutException {
      // Bounded native disconnect during teardown.
    } on PlatformException {
      // Best-effort native disconnect during teardown.
    } on MissingPluginException {
      // No companion control channel registered.
    }
  }

  Future<void> _closeLocalOnly() async {
    if (_closed) return;
    _closed = true;
    if (identical(_activeOwners[_channel.name], this)) {
      _activeOwners.remove(_channel.name);
      _channel.setMessageHandler(null);
      _controlChannel.setMethodCallHandler(null);
    }
    if (!_doneCompleter.isCompleted) {
      _doneCompleter.complete();
    }
    await _incomingController.close();
  }

  static bool _isTerminalAck(String? ack) {
    if (ack == null) return true;
    if (ack == 'error:outbound_buffer_full' || ack == 'error:empty_frame') {
      return false;
    }
    return true;
  }

  static int? _extractGeneration(Object? args) {
    if (args is num) return args.toInt();
    if (args is Map<Object?, Object?>) {
      final value = args['generation'];
      if (value is num) return value.toInt();
    }
    return null;
  }
}
