import 'dart:async';
import 'dart:convert';

import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';

const String kProtocolChannelName = 'cc.noharry.bothy.mobile/protocol';
const String kDeviceChannelName = 'cc.noharry.bothy.mobile/device';

void main() {
  runApp(const BothyMobileApp());
}

/// Phase 0 smoke snapshot returned by the embedded mobile server and device channel.
class HandshakeSnapshot {
  const HandshakeSnapshot({
    required this.serverName,
    required this.serverVersion,
    required this.protocolVersion,
    required this.features,
    required this.serviceCount,
    required this.serviceLabels,
    required this.deviceStatus,
  });

  final String serverName;
  final String serverVersion;
  final int protocolVersion;
  final List<String> features;
  final int serviceCount;
  final List<String> serviceLabels;
  final Map<String, Object?> deviceStatus;
}

/// Minimal JSON-RPC + device channel client used by the Phase 0 smoke screen.
class BothySmokeClient {
  BothySmokeClient({
    BasicMessageChannel<String>? protocolChannel,
    MethodChannel? deviceChannel,
  })  : _protocolChannel = protocolChannel ??
            const BasicMessageChannel<String>(
              kProtocolChannelName,
              StringCodec(),
            ),
        _deviceChannel = deviceChannel ?? const MethodChannel(kDeviceChannelName);

  final BasicMessageChannel<String> _protocolChannel;
  final MethodChannel _deviceChannel;
  final Map<int, Completer<Map<String, Object?>>> _pending = {};
  int _nextId = 1;
  bool _listening = false;

  /// Performs `initialize` -> `initialized` -> `app/inFront` -> `services/list`
  /// and fetches native device capability status.
  Future<HandshakeSnapshot> handshake() async {
    _ensureListening();
    final initResult = await _request('initialize', {
      'clientInfo': {
        'name': 'bothy-mobile',
        'version': '0.1.0',
        'title': 'Bothy Mobile',
      },
      'capabilities': {
        'approvals': true,
        'questions': true,
        'state': true,
      },
    });
    await _notify('initialized', const <String, Object?>{});
    await _request('app/inFront', const <String, Object?>{'on': true});
    final servicesResult =
        await _request('services/list', const <String, Object?>{});
    final deviceStatus = await fetchDeviceStatus();
    return _buildSnapshot(initResult, servicesResult, deviceStatus);
  }

  /// Queries `getDeviceStatus` over the native device MethodChannel.
  Future<Map<String, Object?>> fetchDeviceStatus() async {
    final raw = await _deviceChannel.invokeMethod<Object?>('getDeviceStatus');
    if (raw is Map<Object?, Object?>) {
      return raw.map((key, value) => MapEntry('$key', value));
    }
    return const <String, Object?>{};
  }

  /// Invokes an action on the native device MethodChannel.
  Future<Object?> invokeDeviceAction(String method) =>
      _deviceChannel.invokeMethod<Object?>(method);

  /// Detaches the protocol message handler and fails any in-flight requests.
  void dispose() {
    if (_listening) {
      _protocolChannel.setMessageHandler(null);
      _listening = false;
    }
    for (final completer in _pending.values) {
      if (!completer.isCompleted) {
        completer.completeError(StateError('Bridge client disposed'));
      }
    }
    _pending.clear();
  }

  void _ensureListening() {
    if (_listening) return;
    _listening = true;
    _protocolChannel.setMessageHandler((String? frame) async {
      if (frame != null && frame.isNotEmpty) {
        _handleIncomingFrame(frame);
      }
      return 'ok';
    });
  }

  void _handleIncomingFrame(String frame) {
    final decoded = jsonDecode(frame);
    if (decoded is! Map<String, Object?>) return;
    final rawId = decoded['id'];
    if (rawId is! int) return;
    final completer = _pending.remove(rawId);
    if (completer == null || completer.isCompleted) return;
    final error = decoded['error'];
    if (error != null) {
      completer.completeError(StateError('RPC error: ${jsonEncode(error)}'));
      return;
    }
    final result = decoded['result'];
    if (result is Map<String, Object?>) {
      completer.complete(result);
      return;
    }
    completer.complete(const <String, Object?>{});
  }

  Future<Map<String, Object?>> _request(
    String method,
    Map<String, Object?> params,
  ) async {
    final id = _nextId++;
    final completer = Completer<Map<String, Object?>>();
    _pending[id] = completer;
    final payload = jsonEncode(<String, Object?>{
      'id': id,
      'method': method,
      'params': params,
    });
    final ack = await _protocolChannel.send(payload);
    if (ack != null && ack != 'ok') {
      _pending.remove(id);
      throw StateError('Transport send failed ($method): $ack');
    }
    return completer.future.timeout(const Duration(seconds: 15));
  }

  Future<void> _notify(String method, Map<String, Object?> params) async {
    final payload = jsonEncode(<String, Object?>{
      'method': method,
      'params': params,
    });
    final ack = await _protocolChannel.send(payload);
    if (ack != null && ack != 'ok') {
      throw StateError('Transport notify failed ($method): $ack');
    }
  }

  HandshakeSnapshot _buildSnapshot(
    Map<String, Object?> initResult,
    Map<String, Object?> servicesResult,
    Map<String, Object?> deviceStatus,
  ) {
    final info = (initResult['serverInfo'] as Map<String, Object?>?) ??
        const <String, Object?>{};
    final rawFeatures = (info['features'] as List<Object?>?) ?? const [];
    final features = rawFeatures.map((item) => '$item').toList()..sort();
    final rawServices =
        (servicesResult['services'] as List<Object?>?) ?? const [];
    final labels = rawServices
        .whereType<Map<String, Object?>>()
        .map((service) => '${service['label'] ?? service['id'] ?? ''}')
        .where((label) => label.isNotEmpty)
        .toList();
    return HandshakeSnapshot(
      serverName: '${info['name'] ?? 'unknown'}',
      serverVersion: '${info['version'] ?? ''}',
      protocolVersion: (initResult['protocolVersion'] as num?)?.toInt() ?? 0,
      features: features,
      serviceCount: rawServices.length,
      serviceLabels: labels,
      deviceStatus: deviceStatus,
    );
  }
}

/// Root widget for the Phase 0 Bothy Mobile verification app.
class BothyMobileApp extends StatelessWidget {
  const BothyMobileApp({super.key, this.client});

  final BothySmokeClient? client;

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'Bothy',
      theme: ThemeData(
        colorScheme: ColorScheme.fromSeed(seedColor: const Color(0xFF1F6FEB)),
        useMaterial3: true,
      ),
      home: HandshakeSmokePage(client: client),
    );
  }
}

/// Displays the live handshake result and device capability status.
class HandshakeSmokePage extends StatefulWidget {
  const HandshakeSmokePage({super.key, this.client});

  final BothySmokeClient? client;

  @override
  State<HandshakeSmokePage> createState() => _HandshakeSmokePageState();
}

class _HandshakeSmokePageState extends State<HandshakeSmokePage> {
  late final BothySmokeClient _client;
  late final bool _ownsClient;
  HandshakeSnapshot? _snapshot;
  String? _error;
  bool _loading = true;

  @override
  void initState() {
    super.initState();
    _ownsClient = widget.client == null;
    _client = widget.client ?? BothySmokeClient();
    unawaited(_runHandshake());
  }

  @override
  void dispose() {
    if (_ownsClient) {
      _client.dispose();
    }
    super.dispose();
  }

  Future<void> _runHandshake() async {
    setState(() {
      _loading = true;
      _error = null;
    });
    try {
      final snapshot = await _client.handshake();
      if (!mounted) return;
      setState(() {
        _snapshot = snapshot;
        _loading = false;
      });
    } catch (error) {
      if (!mounted) return;
      setState(() {
        _error = '$error';
        _loading = false;
      });
    }
  }

  Future<void> _refreshDeviceStatus() async {
    try {
      final deviceStatus = await _client.fetchDeviceStatus();
      final current = _snapshot;
      if (!mounted || current == null) return;
      setState(() {
        _snapshot = HandshakeSnapshot(
          serverName: current.serverName,
          serverVersion: current.serverVersion,
          protocolVersion: current.protocolVersion,
          features: current.features,
          serviceCount: current.serviceCount,
          serviceLabels: current.serviceLabels,
          deviceStatus: deviceStatus,
        );
      });
    } catch (error) {
      if (!mounted) return;
      setState(() => _error = '$error');
    }
  }

  Future<void> _triggerDeviceAction(String method) async {
    try {
      await _client.invokeDeviceAction(method);
      await _refreshDeviceStatus();
    } catch (error) {
      if (!mounted) return;
      setState(() => _error = '$error');
    }
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        title: const Text('Bothy Mobile · Phase 0'),
        actions: [
          IconButton(
            onPressed: _loading ? null : _runHandshake,
            icon: const Icon(Icons.refresh),
            tooltip: 'Re-run handshake',
          ),
        ],
      ),
      body: _buildBody(context),
    );
  }

  Widget _buildBody(BuildContext context) {
    if (_loading) {
      return const Center(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            CircularProgressIndicator(),
            SizedBox(height: 12),
            Text('Connecting to embedded Bothy Mobile server...'),
          ],
        ),
      );
    }
    if (_error != null) {
      return Padding(
        padding: const EdgeInsets.all(20),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              'Handshake failed',
              style: Theme.of(context).textTheme.titleLarge,
            ),
            const SizedBox(height: 8),
            SelectableText(_error!),
            const SizedBox(height: 16),
            FilledButton(
              onPressed: _runHandshake,
              child: const Text('Retry'),
            ),
          ],
        ),
      );
    }
    final snapshot = _snapshot!;
    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        _buildServerCard(context, snapshot),
        const SizedBox(height: 12),
        _buildFeaturesCard(context, snapshot),
        const SizedBox(height: 12),
        _buildDeviceCard(context, snapshot.deviceStatus),
      ],
    );
  }

  Widget _buildServerCard(BuildContext context, HandshakeSnapshot snapshot) {
    final preview = snapshot.serviceLabels.take(6).join(', ');
    return Card(
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              'Server Connected',
              style: Theme.of(context).textTheme.titleMedium,
            ),
            const SizedBox(height: 8),
            Text('Server: ${snapshot.serverName}'),
            Text('Protocol: v${snapshot.protocolVersion}'),
            if (snapshot.serverVersion.isNotEmpty)
              Text('Version: ${snapshot.serverVersion}'),
            Text('Model services: ${snapshot.serviceCount}'),
            if (preview.isNotEmpty) Text('Catalog: $preview'),
          ],
        ),
      ),
    );
  }

  Widget _buildFeaturesCard(BuildContext context, HandshakeSnapshot snapshot) {
    return Card(
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              'Active Features (${snapshot.features.length})',
              style: Theme.of(context).textTheme.titleMedium,
            ),
            const SizedBox(height: 8),
            Wrap(
              spacing: 8,
              runSpacing: 8,
              children: snapshot.features
                  .map((feature) => Chip(label: Text(feature)))
                  .toList(),
            ),
          ],
        ),
      ),
    );
  }

  Widget _buildDeviceCard(
    BuildContext context,
    Map<String, Object?> status,
  ) {
    final entries = status.entries.toList()
      ..sort((a, b) => a.key.compareTo(b.key));
    return Card(
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              'Device Capabilities',
              style: Theme.of(context).textTheme.titleMedium,
            ),
            const SizedBox(height: 8),
            ...entries.map((entry) => Text('${entry.key}: ${entry.value}')),
            const SizedBox(height: 12),
            Wrap(
              spacing: 8,
              runSpacing: 8,
              children: [
                OutlinedButton(
                  onPressed: () =>
                      _triggerDeviceAction('openAccessibilitySettings'),
                  child: const Text('Accessibility'),
                ),
                OutlinedButton(
                  onPressed: () =>
                      _triggerDeviceAction('openNotificationListenerSettings'),
                  child: const Text('Media Access'),
                ),
                OutlinedButton(
                  onPressed: () =>
                      _triggerDeviceAction('requestCalendarPermissions'),
                  child: const Text('Calendar'),
                ),
                OutlinedButton(
                  onPressed: () =>
                      _triggerDeviceAction('requestNotificationPermission'),
                  child: const Text('Notifications'),
                ),
              ],
            ),
          ],
        ),
      ),
    );
  }
}
