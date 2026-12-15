import 'package:material_ui/material_ui.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../transport/tcp_line_transport.dart';

/// Language preference for the mobile UI.
enum AppLanguage {
  system('system'),
  zh('zh'),
  en('en');

  const AppLanguage(this.wire);
  final String wire;

  Locale? get locale => switch (this) {
        AppLanguage.system => null,
        AppLanguage.zh => const Locale('zh'),
        AppLanguage.en => const Locale('en'),
      };

  static AppLanguage fromWire(String? value) {
    for (final lang in values) {
      if (lang.wire == value) return lang;
    }
    return AppLanguage.system;
  }
}

/// Transport mode (Debug TCP is only exposed in debug builds).
enum TransportKind {
  embedded('embedded'),
  tcp('tcp');

  const TransportKind(this.wire);
  final String wire;

  static TransportKind fromWire(String? value) =>
      value == 'tcp' ? TransportKind.tcp : TransportKind.embedded;
}

/// Persists UI-only preferences (`themeMode`, `language`, debug TCP config).
/// Never stores conversation state, API keys, or server data.
class AppPreferencesStore extends ChangeNotifier {
  AppPreferencesStore({
    this._themeMode = ThemeMode.system,
    this._language = AppLanguage.system,
    this._transportKind = TransportKind.embedded,
    this._tcpHost = kDefaultTcpHost,
    this._tcpPort = kDefaultTcpPort,
    this._prefs,
  });

  static const String _keyTheme = 'bothy.ui.themeMode';
  static const String _keyLanguage = 'bothy.ui.language';
  static const String _keyTransport = 'bothy.debug.transport';
  static const String _keyTcpHost = 'bothy.debug.tcpHost';
  static const String _keyTcpPort = 'bothy.debug.tcpPort';

  SharedPreferences? _prefs;
  ThemeMode _themeMode;
  AppLanguage _language;
  TransportKind _transportKind;
  String _tcpHost;
  int _tcpPort;

  ThemeMode get themeMode => _themeMode;
  AppLanguage get language => _language;
  TransportKind get transportKind => _transportKind;
  String get tcpHost => _tcpHost;
  int get tcpPort => _tcpPort;

  Future<void> load() async {
    try {
      final prefs = _prefs ?? await SharedPreferences.getInstance();
      _prefs = prefs;
      _themeMode = _parseTheme(prefs.getString(_keyTheme));
      _language = AppLanguage.fromWire(prefs.getString(_keyLanguage));
      _transportKind = TransportKind.fromWire(prefs.getString(_keyTransport));
      _tcpHost = prefs.getString(_keyTcpHost)?.trim().isNotEmpty == true
          ? prefs.getString(_keyTcpHost)!.trim()
          : kDefaultTcpHost;
      _tcpPort = prefs.getInt(_keyTcpPort) ?? kDefaultTcpPort;
      notifyListeners();
    } catch (_) {
      // Fall back safely to defaults when plugin storage is unavailable.
    }
  }

  Future<void> setThemeMode(ThemeMode mode) async {
    if (_themeMode == mode) return;
    _themeMode = mode;
    notifyListeners();
    await _prefs?.setString(_keyTheme, mode.name);
  }

  Future<void> setLanguage(AppLanguage language) async {
    if (_language == language) return;
    _language = language;
    notifyListeners();
    await _prefs?.setString(_keyLanguage, language.wire);
  }

  Future<void> setTransportConfig({
    required TransportKind kind,
    String? host,
    int? port,
  }) async {
    _transportKind = kind;
    if (host != null && host.trim().isNotEmpty) {
      _tcpHost = host.trim();
    }
    if (port != null && port > 0 && port <= 65535) {
      _tcpPort = port;
    }
    notifyListeners();
    await _prefs?.setString(_keyTransport, _transportKind.wire);
    await _prefs?.setString(_keyTcpHost, _tcpHost);
    await _prefs?.setInt(_keyTcpPort, _tcpPort);
  }

  static ThemeMode _parseTheme(String? raw) {
    return switch (raw) {
      'light' => ThemeMode.light,
      'dark' => ThemeMode.dark,
      _ => ThemeMode.system,
    };
  }
}
