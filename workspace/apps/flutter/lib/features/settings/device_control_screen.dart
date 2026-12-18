import 'dart:async';

import 'package:material_ui/material_ui.dart';

import '../../design/bothy_theme.dart';
import '../../l10n/app_strings.dart';
import '../../protocol/models.dart';
import '../../protocol/settings_models.dart';
import '../../state/bothy_store.dart';
import 'settings_action_feedback.dart';

/// Android Device & Screen Control settings (`agent-kit` AndroidUsePlugin + `agent-device-capabilities`).
class DeviceControlScreen extends StatefulWidget {
  const DeviceControlScreen({super.key, required this.store});

  final BothyStore store;

  @override
  State<DeviceControlScreen> createState() => _DeviceControlScreenState();
}

class _DeviceControlScreenState extends State<DeviceControlScreen> {
  @override
  void initState() {
    super.initState();
    unawaited(widget.store.refreshDeviceStatus());
    unawaited(widget.store.refreshMcpStatus());
  }

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    final strings = AppStrings.of(context);

    return SettingsRouteScope(
      builder: (BuildContext context) => AnimatedBuilder(
        animation: widget.store,
        builder: (BuildContext context, Widget? _) {
          final state = widget.store.state;
          final device = widget.store.deviceStatus;
          final androidUse = state.preferences.androidUse;

        final calendarProvider = _findProvider(
          state.mcpProviders,
          DeviceToolServerIds.calendar,
        );
        final notificationProvider = _findProvider(
          state.mcpProviders,
          DeviceToolServerIds.notifications,
        );
        final mediaProvider = _findProvider(
          state.mcpProviders,
          DeviceToolServerIds.media,
        );
        final mediaGranted = device.isAndroid
            ? device.notificationListenerEnabled
            : widget.store.mcpStatus.mediaAccess;

        return Scaffold(
          appBar: AppBar(
            title: Text(strings.settingsDeviceTitle),
            actions: [
              IconButton(
                icon: const Icon(Icons.refresh_rounded),
                tooltip: strings.refresh,
                onPressed: () {
                  unawaited(widget.store.refreshDeviceStatus());
                  unawaited(widget.store.refreshMcpStatus());
                },
              ),
            ],
          ),
          body: ListView(
            padding: const EdgeInsets.symmetric(
              horizontal: kPhoneMargin,
              vertical: 12,
            ),
            children: [
              Padding(
                padding: const EdgeInsets.only(left: 4, bottom: 8),
                child: Text(
                  strings.screenControlSection,
                  style: Theme.of(context).textTheme.labelMedium,
                ),
              ),
              Card(
                child: Padding(
                  padding: const EdgeInsets.all(16),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      SwitchListTile(
                        contentPadding: EdgeInsets.zero,
                        title: Text(strings.screenControlSection),
                        subtitle: Text(strings.screenControlDesc),
                        value: androidUse.enabled,
                        onChanged: state.connected
                            ? (bool on) => unawaited(
                                  runSettingsAction(
                                    context,
                                    widget.store,
                                    () => widget.store.setAndroidUse(on: on),
                                  ),
                                )
                            : null,
                      ),
                      const SizedBox(height: 8),
                      Wrap(
                        spacing: 8,
                        runSpacing: 8,
                        children: [
                          _StatusBadge(
                            label: strings.androidUseStateLabel(androidUse.state),
                            ok: androidUse.state == AndroidUseState.connected,
                          ),
                          _StatusBadge(
                            label: '${strings.accessibilityService}: '
                                '${device.accessibilityConnected ? strings.accessibilityConnectedLabel : (device.accessibilityEnabled ? strings.accessibilityWaitingLabel : strings.disabled)}',
                            ok: device.accessibilityConnected ||
                                device.accessibilityEnabled,
                          ),
                        ],
                      ),
                      const SizedBox(height: 12),
                      FilledButton.tonalIcon(
                        onPressed: () => unawaited(
                          runSettingsAction(
                            context,
                            widget.store,
                            widget.store.openAccessibilitySettings,
                            fallbackMessage:
                                strings.openAccessibilitySettingsFailed,
                            sentinelError:
                                BothyStore.openAccessibilitySettingsFailedError,
                            localizedSentinelMessage:
                                strings.openAccessibilitySettingsFailed,
                          ),
                        ),
                        icon: const Icon(Icons.accessibility_new_rounded, size: 18),
                        label: Text(strings.openAccessibilitySettings),
                      ),
                    ],
                  ),
                ),
              ),
              const SizedBox(height: 20),
              Padding(
                padding: const EdgeInsets.only(left: 4, bottom: 8),
                child: Text(
                  strings.deviceToolsSection,
                  style: Theme.of(context).textTheme.labelMedium,
                ),
              ),
              Card(
                clipBehavior: Clip.antiAlias,
                child: Column(
                  children: [
                    _DeviceCapabilityTile(
                      icon: Icons.calendar_today_outlined,
                      title: widget.store.mcpStatus
                              .titles[DeviceToolServerIds.calendar] ??
                          strings.calendarTool,
                      enabled: calendarProvider?.enabled ?? false,
                      permissionOk: device.calendarPermissionGranted,
                      actionLabel: strings.grantPermission,
                      onToggle: state.connected && calendarProvider != null
                          ? (bool on) => unawaited(
                                runSettingsAction(
                                  context,
                                  widget.store,
                                  () => widget.store.setMcpEnabled(
                                    DeviceToolServerIds.calendar,
                                    enabled: on,
                                  ),
                                ),
                              )
                          : null,
                      onAction: () => unawaited(
                        runSettingsAction(
                          context,
                          widget.store,
                          widget.store.requestCalendarPermissions,
                          fallbackMessage:
                              strings.devicePermissionRequestFailed,
                          sentinelError:
                              BothyStore.requestPermissionFailedError,
                          localizedSentinelMessage:
                              strings.devicePermissionRequestFailed,
                          showFallbackWhenNoError: false,
                        ),
                      ),
                    ),
                    Divider(color: colors.borderSubtle),
                    _DeviceCapabilityTile(
                      icon: Icons.notifications_outlined,
                      title: widget.store.mcpStatus
                              .titles[DeviceToolServerIds.notifications] ??
                          strings.notificationTool,
                      enabled: notificationProvider?.enabled ?? false,
                      permissionOk: device.notificationPermissionGranted,
                      actionLabel: strings.grantPermission,
                      onToggle: state.connected && notificationProvider != null
                          ? (bool on) => unawaited(
                                runSettingsAction(
                                  context,
                                  widget.store,
                                  () => widget.store.setMcpEnabled(
                                    DeviceToolServerIds.notifications,
                                    enabled: on,
                                  ),
                                ),
                              )
                          : null,
                      onAction: () => unawaited(
                        runSettingsAction(
                          context,
                          widget.store,
                          widget.store.requestNotificationPermission,
                          fallbackMessage:
                              strings.devicePermissionRequestFailed,
                          sentinelError:
                              BothyStore.requestPermissionFailedError,
                          localizedSentinelMessage:
                              strings.devicePermissionRequestFailed,
                          showFallbackWhenNoError: false,
                        ),
                      ),
                    ),
                    Divider(color: colors.borderSubtle),
                    _DeviceCapabilityTile(
                      icon: Icons.music_note_outlined,
                      title: widget.store.mcpStatus
                              .titles[DeviceToolServerIds.media] ??
                          strings.mediaTool,
                      enabled: mediaProvider?.enabled ?? false,
                      permissionOk: mediaGranted,
                      actionLabel: strings.openNotificationAccess,
                      onToggle: state.connected && mediaProvider != null
                          ? (bool on) => unawaited(
                                runSettingsAction(
                                  context,
                                  widget.store,
                                  () => widget.store.setMcpEnabled(
                                    DeviceToolServerIds.media,
                                    enabled: on,
                                  ),
                                ),
                              )
                          : null,
                      onAction: () => unawaited(
                        runSettingsAction(
                          context,
                          widget.store,
                          widget.store.openNotificationListenerSettings,
                          fallbackMessage: strings.openNotificationAccessFailed,
                          sentinelError: BothyStore
                              .openNotificationListenerSettingsFailedError,
                          localizedSentinelMessage:
                              strings.openNotificationAccessFailed,
                        ),
                      ),
                    ),
                  ],
                ),
              ),
            ],
          ),
        );
        },
      ),
    );
  }

  McpProviderState? _findProvider(List<McpProviderState> list, String id) {
    for (final p in list) {
      if (p.id == id) return p;
    }
    return null;
  }
}

class _DeviceCapabilityTile extends StatelessWidget {
  const _DeviceCapabilityTile({
    required this.icon,
    required this.title,
    required this.enabled,
    required this.permissionOk,
    required this.actionLabel,
    required this.onToggle,
    required this.onAction,
  });

  final IconData icon;
  final String title;
  final bool enabled;
  final bool permissionOk;
  final String actionLabel;
  final ValueChanged<bool>? onToggle;
  final VoidCallback onAction;

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    final strings = AppStrings.of(context);

    return Padding(
      padding: const EdgeInsets.fromLTRB(16, 12, 16, 12),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(icon, size: 20, color: colors.accent),
              const SizedBox(width: 10),
              Expanded(
                child: Text(
                  title,
                  style: Theme.of(context)
                      .textTheme
                      .bodyLarge
                      ?.copyWith(fontWeight: FontWeight.w500),
                ),
              ),
              Switch(value: enabled, onChanged: onToggle),
            ],
          ),
          const SizedBox(height: 6),
          Row(
            children: [
              _StatusBadge(
                label: permissionOk
                    ? strings.permissionGranted
                    : strings.permissionNeeded,
                ok: permissionOk,
              ),
              const Spacer(),
              if (!permissionOk)
                OutlinedButton(
                  onPressed: onAction,
                  child: Text(actionLabel),
                ),
            ],
          ),
        ],
      ),
    );
  }
}

class _StatusBadge extends StatelessWidget {
  const _StatusBadge({required this.label, required this.ok});

  final String label;
  final bool ok;

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
      decoration: BoxDecoration(
        color: ok ? colors.accentSoft : colors.activitySoft,
        borderRadius: BorderRadius.circular(10),
      ),
      child: Text(
        label,
        style: Theme.of(context).textTheme.labelSmall?.copyWith(
              color: ok ? colors.accent : colors.activity,
            ),
      ),
    );
  }
}
