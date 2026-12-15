import 'dart:async';

import 'package:material_ui/material_ui.dart';

import 'design/bothy_theme.dart';
import 'features/chat/chat_screen.dart';
import 'features/settings/appearance_language_screen.dart';
import 'features/settings/model_settings_screen.dart';
import 'features/settings/settings_home_screen.dart';
import 'features/settings/usage_data_screen.dart';
import 'state/app_preferences.dart';
import 'state/bothy_store.dart';
import 'transport/device_bridge.dart';

/// Root widget for Bothy Mobile (Phone Edition).
class BothyMobileApp extends StatefulWidget {
  const BothyMobileApp({
    super.key,
    this.transportFactory,
    this.deviceBridge,
    this.preferences,
    this.store,
  });

  final BothyTransportFactory? transportFactory;
  final DeviceBridge? deviceBridge;
  final AppPreferencesStore? preferences;
  final BothyStore? store;

  @override
  State<BothyMobileApp> createState() => _BothyMobileAppState();
}

class _BothyMobileAppState extends State<BothyMobileApp>
    with WidgetsBindingObserver {
  late final AppPreferencesStore _preferences;
  late final bool _ownsPreferences;
  late final BothyStore _store;
  late final bool _ownsStore;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);

    _ownsPreferences = widget.preferences == null;
    _preferences = widget.preferences ?? AppPreferencesStore();

    _ownsStore = widget.store == null;
    _store = widget.store ??
        BothyStore(
          transportFactory: widget.transportFactory,
          deviceBridge: widget.deviceBridge,
          preferences: _preferences,
        );

    unawaited(_bootstrap());
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    switch (state) {
      case AppLifecycleState.resumed:
        unawaited(_store.setAppInFront(true));
      case AppLifecycleState.inactive:
      case AppLifecycleState.hidden:
      case AppLifecycleState.paused:
      case AppLifecycleState.detached:
        unawaited(_store.setAppInFront(false));
    }
  }

  Future<void> _bootstrap() async {
    if (_ownsPreferences) {
      await _preferences.load();
    }
    if (!mounted) return;
    if (_ownsStore) {
      await _store.connect();
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    if (_ownsStore) _store.dispose();
    if (_ownsPreferences) _preferences.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return AnimatedBuilder(
      animation: _preferences,
      builder: (BuildContext context, Widget? _) {
        return MaterialApp(
          title: 'Bothy',
          debugShowCheckedModeBanner: false,
          theme: buildBothyTheme(Brightness.light),
          darkTheme: buildBothyTheme(Brightness.dark),
          themeMode: _preferences.themeMode,
          locale: _preferences.language.locale,
          supportedLocales: const <Locale>[
            Locale('en'),
            Locale('zh'),
          ],
          localizationsDelegates: GlobalMaterialLocalizations.delegates,
          home: Builder(
            builder: (BuildContext navContext) => ChatScreen(
              store: _store,
              preferences: _preferences,
              onOpenSettings: () => _push(
                navContext,
                SettingsHomeScreen(store: _store, preferences: _preferences),
              ),
              onOpenModelSettings: () => _push(
                navContext,
                ModelSettingsScreen(store: _store),
              ),
              onOpenUsage: () => _push(
                navContext,
                UsageDataScreen(store: _store),
              ),
              onOpenAppearance: () => _push(
                navContext,
                AppearanceLanguageScreen(
                  store: _store,
                  preferences: _preferences,
                ),
              ),
            ),
          ),
        );
      },
    );
  }

  void _push(BuildContext context, Widget screen) {
    Navigator.of(context).push(
      MaterialPageRoute<void>(builder: (_) => screen),
    );
  }
}
