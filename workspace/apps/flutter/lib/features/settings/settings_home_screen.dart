import 'package:material_ui/material_ui.dart';

import '../../design/bothy_theme.dart';
import '../../l10n/app_strings.dart';
import '../../protocol/models.dart';
import '../../state/app_preferences.dart';
import '../../state/bothy_store.dart';
import 'appearance_language_screen.dart';
import 'device_control_screen.dart';
import 'memory_screen.dart';
import 'model_settings_screen.dart';
import 'tools_mcp_skills_screen.dart';
import 'usage_data_screen.dart';

/// Grouped Stitch phone settings home screen.
class SettingsHomeScreen extends StatelessWidget {
  const SettingsHomeScreen({
    super.key,
    required this.store,
    required this.preferences,
  });

  final BothyStore store;
  final AppPreferencesStore preferences;

  @override
  Widget build(BuildContext context) {
    final strings = AppStrings.of(context);
    final colors = BothyColors.of(context);

    return AnimatedBuilder(
      animation: Listenable.merge(<Listenable>[store, preferences]),
      builder: (BuildContext context, Widget? _) {
        final state = store.state;
        final showDevice = state.isDeviceControlVisible(store.deviceStatus);
        final showMemory = state.features.contains(ServerFeatures.memory) ||
            state.memory.memories.isNotEmpty;

        return Scaffold(
          appBar: AppBar(title: Text(strings.settings)),
          body: ListView(
            padding: const EdgeInsets.symmetric(
              horizontal: kPhoneMargin,
              vertical: 12,
            ),
            children: [
              _SettingsGroupCard(
                children: [
                  _SettingsNavTile(
                    icon: Icons.auto_awesome_outlined,
                    title: strings.settingsModelsTitle,
                    subtitle: strings.settingsModelsSubtitle,
                    trailingText: state.configEditor.model.isNotEmpty
                        ? state.configEditor.model
                        : null,
                    onTap: () => _push(
                      context,
                      ModelSettingsScreen(store: store),
                    ),
                  ),
                  if (showDevice) ...[
                    Divider(color: colors.borderSubtle),
                    _SettingsNavTile(
                      icon: Icons.phone_android_rounded,
                      title: strings.settingsDeviceTitle,
                      subtitle: strings.settingsDeviceSubtitle,
                      onTap: () => _push(
                        context,
                        DeviceControlScreen(store: store),
                      ),
                    ),
                  ],
                  Divider(color: colors.borderSubtle),
                  _SettingsNavTile(
                    icon: Icons.extension_outlined,
                    title: strings.settingsToolsTitle,
                    subtitle: strings.settingsToolsSubtitle,
                    onTap: () => _push(
                      context,
                      ToolsMcpSkillsScreen(store: store),
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 14),
              _SettingsGroupCard(
                children: [
                  if (showMemory) ...[
                    _SettingsNavTile(
                      icon: Icons.bookmark_border_rounded,
                      title: strings.settingsMemoryTitle,
                      subtitle: strings.settingsMemorySubtitle,
                      trailingText: state.memory.memories.isNotEmpty
                          ? '${state.memory.memories.length}'
                          : null,
                      onTap: () => _push(
                        context,
                        MemoryScreen(store: store),
                      ),
                    ),
                    Divider(color: colors.borderSubtle),
                  ],
                  _SettingsNavTile(
                    icon: Icons.bar_chart_rounded,
                    title: strings.settingsUsageTitle,
                    subtitle: strings.settingsUsageSubtitle,
                    onTap: () => _push(
                      context,
                      UsageDataScreen(store: store),
                    ),
                  ),
                  Divider(color: colors.borderSubtle),
                  _SettingsNavTile(
                    icon: Icons.palette_outlined,
                    title: strings.settingsAppearanceTitle,
                    subtitle: strings.settingsAppearanceSubtitle,
                    onTap: () => _push(
                      context,
                      AppearanceLanguageScreen(
                        store: store,
                        preferences: preferences,
                      ),
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 20),
              Center(
                child: Text(
                  'Bothy Mobile · v$kBothyMobileVersion'
                  '${state.serverInfo.name.isNotEmpty ? ' · ${state.serverInfo.name}' : ''}',
                  style: Theme.of(context).textTheme.bodySmall,
                ),
              ),
            ],
          ),
        );
      },
    );
  }

  void _push(BuildContext context, Widget page) {
    Navigator.of(context).push(
      MaterialPageRoute<void>(builder: (_) => page),
    );
  }
}

class _SettingsGroupCard extends StatelessWidget {
  const _SettingsGroupCard({required this.children});

  final List<Widget> children;

  @override
  Widget build(BuildContext context) {
    return Card(
      clipBehavior: Clip.antiAlias,
      child: Column(
        mainAxisSize: MainAxisSize.min,
        children: children,
      ),
    );
  }
}

class _SettingsNavTile extends StatelessWidget {
  const _SettingsNavTile({
    required this.icon,
    required this.title,
    required this.subtitle,
    required this.onTap,
    this.trailingText,
  });

  final IconData icon;
  final String title;
  final String subtitle;
  final VoidCallback onTap;
  final String? trailingText;

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    return ListTile(
      contentPadding: const EdgeInsets.symmetric(horizontal: 16, vertical: 6),
      leading: Container(
        width: 38,
        height: 38,
        decoration: BoxDecoration(
          color: colors.panel,
          borderRadius: BorderRadius.circular(11),
        ),
        child: Icon(icon, size: 20, color: colors.accent),
      ),
      title: Text(
        title,
        style: Theme.of(context)
            .textTheme
            .bodyLarge
            ?.copyWith(fontWeight: FontWeight.w500),
      ),
      subtitle: Text(
        subtitle,
        style: Theme.of(context).textTheme.bodySmall,
      ),
      trailing: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          if (trailingText != null && trailingText!.isNotEmpty)
            ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 96),
              child: Text(
                trailingText!,
                style: Theme.of(context).textTheme.labelSmall,
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
              ),
            ),
          const SizedBox(width: 4),
          Icon(Icons.chevron_right_rounded, color: colors.muted),
        ],
      ),
      onTap: onTap,
    );
  }
}
