import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:material_ui/material_ui.dart';

import '../../design/bothy_theme.dart';
import '../../l10n/app_strings.dart';
import '../../state/app_preferences.dart';
import '../../state/bothy_store.dart';
import 'settings_action_feedback.dart';

/// Appearance (Light/Dark/System), Language (System/中文/English), and Debug TCP transport settings.
class AppearanceLanguageScreen extends StatefulWidget {
  const AppearanceLanguageScreen({
    super.key,
    required this.store,
    required this.preferences,
  });

  final BothyStore store;
  final AppPreferencesStore preferences;

  @override
  State<AppearanceLanguageScreen> createState() =>
      _AppearanceLanguageScreenState();
}

class _AppearanceLanguageScreenState extends State<AppearanceLanguageScreen> {
  late final TextEditingController _hostController;
  late final TextEditingController _portController;

  @override
  void initState() {
    super.initState();
    _hostController = TextEditingController(text: widget.preferences.tcpHost);
    _portController = TextEditingController(
      text: widget.preferences.tcpPort.toString(),
    );
  }

  @override
  void dispose() {
    _hostController.dispose();
    _portController.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    final strings = AppStrings.of(context);

    return SettingsRouteScope(
      builder: (BuildContext context) => AnimatedBuilder(
        animation: widget.preferences,
        builder: (BuildContext context, Widget? _) {
          final prefs = widget.preferences;

          return Scaffold(
          appBar: AppBar(title: Text(strings.settingsAppearanceTitle)),
          body: ListView(
            padding: const EdgeInsets.symmetric(
              horizontal: kPhoneMargin,
              vertical: 12,
            ),
            children: [
              Padding(
                padding: const EdgeInsets.only(left: 4, bottom: 8),
                child: Text(
                  strings.themeSection,
                  style: Theme.of(context).textTheme.labelMedium,
                ),
              ),
              Card(
                clipBehavior: Clip.antiAlias,
                child: Column(
                  children: [
                    _ChoiceTile<ThemeMode>(
                      title: strings.themeSystem,
                      selected: prefs.themeMode == ThemeMode.system,
                      onTap: () => prefs.setThemeMode(ThemeMode.system),
                    ),
                    Divider(color: colors.borderSubtle),
                    _ChoiceTile<ThemeMode>(
                      title: strings.themeLight,
                      selected: prefs.themeMode == ThemeMode.light,
                      onTap: () => prefs.setThemeMode(ThemeMode.light),
                    ),
                    Divider(color: colors.borderSubtle),
                    _ChoiceTile<ThemeMode>(
                      title: strings.themeDark,
                      selected: prefs.themeMode == ThemeMode.dark,
                      onTap: () => prefs.setThemeMode(ThemeMode.dark),
                    ),
                  ],
                ),
              ),
              const SizedBox(height: 18),
              Padding(
                padding: const EdgeInsets.only(left: 4, bottom: 8),
                child: Text(
                  strings.languageSection,
                  style: Theme.of(context).textTheme.labelMedium,
                ),
              ),
              Card(
                clipBehavior: Clip.antiAlias,
                child: Column(
                  children: [
                    _ChoiceTile<AppLanguage>(
                      title: strings.languageSystem,
                      selected: prefs.language == AppLanguage.system,
                      onTap: () => unawaited(
                        _setLanguage(context, AppLanguage.system),
                      ),
                    ),
                    Divider(color: colors.borderSubtle),
                    _ChoiceTile<AppLanguage>(
                      title: strings.languageZh,
                      selected: prefs.language == AppLanguage.zh,
                      onTap: () => unawaited(
                        _setLanguage(context, AppLanguage.zh),
                      ),
                    ),
                    Divider(color: colors.borderSubtle),
                    _ChoiceTile<AppLanguage>(
                      title: strings.languageEn,
                      selected: prefs.language == AppLanguage.en,
                      onTap: () => unawaited(
                        _setLanguage(context, AppLanguage.en),
                      ),
                    ),
                  ],
                ),
              ),
              if (kDebugMode) ...[
                const SizedBox(height: 18),
                Padding(
                  padding: const EdgeInsets.only(left: 4, bottom: 8),
                  child: Text(
                    strings.debugTransportSection,
                    style: Theme.of(context).textTheme.labelMedium,
                  ),
                ),
                Card(
                  child: Padding(
                    padding: const EdgeInsets.all(16),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        _ChoiceTile<TransportKind>(
                          title: strings.transportEmbedded,
                          selected: prefs.transportKind == TransportKind.embedded,
                          onTap: () => prefs.setTransportConfig(
                            kind: TransportKind.embedded,
                          ),
                        ),
                        _ChoiceTile<TransportKind>(
                          title: strings.transportTcp,
                          selected: prefs.transportKind == TransportKind.tcp,
                          onTap: () => prefs.setTransportConfig(
                            kind: TransportKind.tcp,
                          ),
                        ),
                        if (prefs.transportKind == TransportKind.tcp) ...[
                          const SizedBox(height: 10),
                          TextField(
                            controller: _hostController,
                            decoration: InputDecoration(
                              labelText: strings.tcpHostLabel,
                            ),
                          ),
                          const SizedBox(height: 10),
                          TextField(
                            controller: _portController,
                            keyboardType: TextInputType.number,
                            decoration: InputDecoration(
                              labelText: strings.tcpPortLabel,
                            ),
                          ),
                        ],
                        const SizedBox(height: 12),
                        FilledButton(
                          onPressed: _applyTransportAndReconnect,
                          child: Text(strings.reconnectNow),
                        ),
                      ],
                    ),
                  ),
                ),
              ],
            ],
          ),
        );
        },
      ),
    );
  }

  Future<void> _setLanguage(BuildContext context, AppLanguage language) async {
    await widget.preferences.setLanguage(language);
    if (widget.store.state.connected && context.mounted) {
      await runSettingsAction(
        context,
        widget.store,
        widget.store.notifyLanguageChanged,
      );
    }
  }

  Future<void> _applyTransportAndReconnect() async {
    final port = int.tryParse(_portController.text.trim());
    await widget.preferences.setTransportConfig(
      kind: widget.preferences.transportKind,
      host: _hostController.text.trim(),
      port: port,
    );
    await widget.store.connect();
  }
}

class _ChoiceTile<T> extends StatelessWidget {
  const _ChoiceTile({
    required this.title,
    required this.selected,
    required this.onTap,
  });

  final String title;
  final bool selected;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    return ListTile(
      leading: Icon(
        selected ? Icons.radio_button_checked : Icons.radio_button_off,
        color: selected ? colors.accent : colors.muted,
      ),
      title: Text(title),
      onTap: onTap,
    );
  }
}
