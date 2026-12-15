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
/// delivery window never stalls waiting for Dart UI or user interaction, and
/// requires exact `'ok'` acknowledgements on outbound sends.
class PlatformChannelTransport implements BothyTransport {
  PlatformChannelTransport._({
    required this._channel,
    required this._controlChannel,
  }) {
    _channel.setMessageHandler(_handlePlatformMessage);
  }

  final BasicMessageChannel<String> _channel;
  final MethodChannel _controlChannel;
  final StreamController<String> _incomingController =
      StreamController<String>.broadcast();
  final Completer<void> _doneCompleter = Completer<void>();
  bool _closed = false;

  /// Attaches the inbound handler first and requests a fresh native connection via `protocol_control`.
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
      final connected =
          await transport._controlChannel.invokeMethod<bool>('connect');
      if (connected == false) {
        await transport._closeLocalOnly();
        throw const TransportException('Native bridge refused connect request.');
      }
      return transport;
    } on PlatformException catch (error) {
      await transport._closeLocalOnly();
      throw TransportException('Native bridge connect failed', error);
    } on MissingPluginException {
      // Allow hosts/tests without a separate control channel to still use protocol channel.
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

  @override
  Future<void> send(String frame) async {
    if (_closed) {
      throw const TransportException('Protocol channel transport is closed.');
    }
    try {
      final ack = await _channel.send(frame);
      if (ack != 'ok') {
        throw TransportException(
          'Platform bridge did not acknowledge frame with "ok" (got: $ack).',
        );
      }
    } on PlatformException catch (error) {
      throw TransportException('Platform channel send failed', error);
    } on MissingPluginException catch (error) {
      throw TransportException('Protocol bridge plugin unavailable', error);
    }
  }

  @override
  Future<void> close() async {
    if (_closed) return;
    await _closeLocalOnly();
    try {
      await _controlChannel.invokeMethod<bool>('disconnect');
    } on PlatformException {
      // Best-effort native disconnect during teardown.
    } on MissingPluginException {
      // No companion control channel registered.
    }
  }

  Future<void> _closeLocalOnly() async {
    if (_closed) return;
    _closed = true;
    _channel.setMessageHandler(null);
    if (!_doneCompleter.isCompleted) {
      _doneCompleter.complete();
    }
    await _incomingController.close();
  }
}
