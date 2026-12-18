import 'package:flutter/services.dart';

/// Platform channel name for native device capability checks and Android settings/permissions.
const String kDeviceChannelName = 'cc.noharry.bothy.mobile/device';

/// Snapshot of host platform device capabilities returned by `getDeviceStatus`.
class DeviceStatus {
  const DeviceStatus({
    this.platform = 'unknown',
    this.embeddedRuntime = false,
    this.androidUseSupported = false,
    this.deviceToolsSupported = false,
    this.accessibilityEnabled = false,
    this.accessibilityConnected = false,
    this.notificationListenerEnabled = false,
    this.calendarPermissionGranted = false,
    this.notificationPermissionGranted = false,
    this.androidApiLevel,
  });

  final String platform;
  final bool embeddedRuntime;
  final bool androidUseSupported;
  final bool deviceToolsSupported;
  final bool accessibilityEnabled;
  final bool accessibilityConnected;
  final bool notificationListenerEnabled;
  final bool calendarPermissionGranted;
  final bool notificationPermissionGranted;
  final int? androidApiLevel;

  bool get isAndroid => platform.toLowerCase() == 'android';
  bool get isIos => platform.toLowerCase() == 'ios';

  factory DeviceStatus.fromMap(Map<Object?, Object?> raw) {
    bool readBool(String key) => raw[key] == true;
    int? readInt(String key) {
      final value = raw[key];
      return value is num ? value.toInt() : null;
    }

    return DeviceStatus(
      platform: raw['platform']?.toString() ?? 'unknown',
      embeddedRuntime: readBool('embeddedRuntime'),
      androidUseSupported: readBool('androidUseSupported'),
      deviceToolsSupported: readBool('deviceToolsSupported'),
      accessibilityEnabled: readBool('accessibilityEnabled'),
      accessibilityConnected: readBool('accessibilityConnected'),
      notificationListenerEnabled: readBool('notificationListenerEnabled'),
      calendarPermissionGranted: readBool('calendarPermissionGranted'),
      notificationPermissionGranted: readBool('notificationPermissionGranted'),
      androidApiLevel: readInt('androidApiLevel'),
    );
  }
}

/// Exception thrown when a native device settings intent or permission request
/// fails at the platform channel layer (distinct from ordinary user denial).
class DeviceBridgeException implements Exception {
  const DeviceBridgeException({
    required this.code,
    required this.message,
  });

  final String code;
  final String message;

  @override
  String toString() =>
      message.trim().isNotEmpty ? message : 'Device action failed ($code).';
}

/// Abstract wrapper for the `cc.noharry.bothy.mobile/device` native helper channel.
abstract class DeviceBridge {
  Future<DeviceStatus> getDeviceStatus();
  Future<bool> openAccessibilitySettings();
  Future<bool> openNotificationListenerSettings();
  Future<bool> requestCalendarPermissions();
  Future<bool> requestNotificationPermission();
}

/// Default [DeviceBridge] backed by Flutter's `MethodChannel('cc.noharry.bothy.mobile/device')`.
class MethodChannelDeviceBridge implements DeviceBridge {
  MethodChannelDeviceBridge({MethodChannel? channel})
      : _channel = channel ?? const MethodChannel(kDeviceChannelName);

  final MethodChannel _channel;

  @override
  Future<DeviceStatus> getDeviceStatus() async {
    try {
      final raw = await _channel.invokeMethod<Object?>('getDeviceStatus');
      if (raw is Map<Object?, Object?>) {
        return DeviceStatus.fromMap(raw);
      }
      return const DeviceStatus();
    } on MissingPluginException {
      return const DeviceStatus();
    } on PlatformException {
      return const DeviceStatus();
    }
  }

  @override
  Future<bool> openAccessibilitySettings() =>
      _invokeSettingsIntent('openAccessibilitySettings');

  @override
  Future<bool> openNotificationListenerSettings() =>
      _invokeSettingsIntent('openNotificationListenerSettings');

  @override
  Future<bool> requestCalendarPermissions() =>
      _invokePermissionRequest('requestCalendarPermissions');

  @override
  Future<bool> requestNotificationPermission() =>
      _invokePermissionRequest('requestNotificationPermission');

  Future<bool> _invokeSettingsIntent(String method) async {
    try {
      final result = await _channel.invokeMethod<Object?>(method);
      return result == true;
    } on PlatformException catch (error) {
      throw DeviceBridgeException(
        code: error.code,
        message: error.message ?? 'Unable to open system settings.',
      );
    } on MissingPluginException catch (error) {
      throw DeviceBridgeException(
        code: 'UNSUPPORTED',
        message: error.message ?? 'Device settings action is unavailable.',
      );
    }
  }

  Future<bool> _invokePermissionRequest(String method) async {
    try {
      final result = await _channel.invokeMethod<Object?>(method);
      return result == true;
    } on PlatformException catch (error) {
      throw DeviceBridgeException(
        code: error.code,
        message: error.message ?? 'Unable to request system permission.',
      );
    } on MissingPluginException catch (error) {
      throw DeviceBridgeException(
        code: 'UNSUPPORTED',
        message: error.message ?? 'Permission request is unavailable.',
      );
    }
  }
}
