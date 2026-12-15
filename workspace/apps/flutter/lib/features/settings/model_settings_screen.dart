import 'dart:async';

import 'package:material_ui/material_ui.dart';

import '../../design/bothy_theme.dart';
import '../../l10n/app_strings.dart';
import '../../protocol/models.dart';
import '../../protocol/settings_models.dart';
import '../../state/bothy_store.dart';
import 'provider_editor_dialog.dart';
import 'settings_action_feedback.dart';

/// Models & Services settings: catalog quick-setup, custom providers,
/// per-model context/vision settings, confirmation policy, and streaming toggle.
class ModelSettingsScreen extends StatefulWidget {
  const ModelSettingsScreen({super.key, required this.store});

  final BothyStore store;

  @override
  State<ModelSettingsScreen> createState() => _ModelSettingsScreenState();
}

class _ModelSettingsScreenState extends State<ModelSettingsScreen> {
  @override
  void initState() {
    super.initState();
    unawaited(widget.store.refreshServices());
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
          final editor = state.configEditor;

          return Scaffold(
          appBar: AppBar(
            title: Text(strings.settingsModelsTitle),
            actions: [
              IconButton(
                icon: const Icon(Icons.add_rounded),
                tooltip: strings.addCustomProvider,
                onPressed: state.connected
                    ? () => _openProviderDialog(context, isCreate: true)
                    : null,
              ),
            ],
          ),
          body: ListView(
            padding: const EdgeInsets.symmetric(
              horizontal: kPhoneMargin,
              vertical: 12,
            ),
            children: [
              _SectionTitle(strings.activeProfileSection),
              Card(
                child: Padding(
                  padding: const EdgeInsets.all(16),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Row(
                        children: [
                          Expanded(
                            child: Text(
                              editor.profileLabel.isNotEmpty
                                  ? editor.profileLabel
                                  : (state.providerLabel.isNotEmpty
                                      ? state.providerLabel
                                      : strings.notConfigured),
                              style: Theme.of(context).textTheme.titleMedium,
                            ),
                          ),
                          _KeyBadge(hasKey: editor.hasApiKey),
                        ],
                      ),
                      const SizedBox(height: 6),
                      Text(
                        '${editor.provider.label} · ${editor.endpoint.label}',
                        style: Theme.of(context).textTheme.bodySmall,
                      ),
                      if (editor.model.isNotEmpty)
                        Text(
                          editor.model,
                          style: Theme.of(context).textTheme.bodyMedium,
                        ),
                      if (editor.baseUrl.isNotEmpty)
                        Text(
                          editor.baseUrl,
                          style: Theme.of(context).textTheme.bodySmall,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                        ),
                      const SizedBox(height: 12),
                      Wrap(
                        spacing: 8,
                        runSpacing: 8,
                        children: [
                          FilledButton.tonal(
                            onPressed: state.connected
                                ? () => _openProviderDialog(context, isCreate: false)
                                : null,
                            child: Text(strings.editProfile),
                          ),
                          OutlinedButton(
                            onPressed: state.connected && editor.model.isNotEmpty
                                ? () => _openModelParameters(context)
                                : null,
                            child: Text(strings.modelParameters),
                          ),
                        ],
                      ),
                    ],
                  ),
                ),
              ),
              if (editor.profileOptions.isNotEmpty) ...[
                const SizedBox(height: 18),
                _SectionTitle(strings.savedProfilesSection),
                Card(
                  clipBehavior: Clip.antiAlias,
                  child: Column(
                    children: [
                      for (var i = 0; i < editor.profileOptions.length; i++) ...[
                        if (i > 0) Divider(color: colors.borderSubtle),
                        _ProfileTile(
                          profile: editor.profileOptions[i],
                          onSelect: () => unawaited(
                            runSettingsAction(
                              context,
                              widget.store,
                              () => widget.store.selectModel(
                                profileId: editor.profileOptions[i].id,
                              ),
                            ),
                          ),
                          onDelete: editor.profileOptions[i].canDelete
                              ? () => _confirmDeleteProfile(
                                    context,
                                    editor.profileOptions[i],
                                  )
                              : null,
                        ),
                      ],
                    ],
                  ),
                ),
              ],
              if (widget.store.services.isNotEmpty) ...[
                const SizedBox(height: 18),
                _SectionTitle(strings.serviceCatalogSection),
                Wrap(
                  spacing: 8,
                  runSpacing: 8,
                  children: widget.store.services
                      .map(
                        (ServiceView service) => ActionChip(
                          avatar: Icon(
                            Icons.add_circle_outline_rounded,
                            size: 16,
                            color: colors.accent,
                          ),
                          label: Text(service.label),
                          onPressed: state.connected
                              ? () => _openProviderDialog(
                                    context,
                                    isCreate: true,
                                    preset: service,
                                  )
                              : null,
                        ),
                      )
                      .toList(),
                ),
              ],
              const SizedBox(height: 18),
              _SectionTitle(strings.approvalModeSection),
              Card(
                clipBehavior: Clip.antiAlias,
                child: Column(
                  children: [
                    for (var i = 0; i < ConfirmationMode.values.length; i++) ...[
                      if (i > 0) Divider(color: colors.borderSubtle),
                      ListTile(
                        leading: Icon(
                          state.confirmationMode == ConfirmationMode.values[i]
                              ? Icons.radio_button_checked
                              : Icons.radio_button_off,
                          color: state.confirmationMode ==
                                  ConfirmationMode.values[i]
                              ? colors.accent
                              : colors.muted,
                        ),
                        title: Text(
                          strings.confirmationModeLabel(
                            ConfirmationMode.values[i],
                          ),
                        ),
                        onTap: state.connected
                            ? () => _selectConfirmationMode(
                                  context,
                                  ConfirmationMode.values[i],
                                )
                            : null,
                      ),
                    ],
                    Divider(color: colors.borderSubtle),
                    SwitchListTile(
                      title: Text(strings.streamingReplyLabel),
                      subtitle: state.streamStateUncertain
                          ? Text(
                              strings.streamStateUncertainSubtitle,
                              style: Theme.of(context)
                                  .textTheme
                                  .bodySmall
                                  ?.copyWith(color: colors.danger),
                            )
                          : null,
                      value: widget.store.effectiveStream,
                      onChanged: state.connected &&
                              !widget.store.isStreamToggleInFlight &&
                              !state.streamStateUncertain
                          ? (bool next) => unawaited(
                                runSettingsAction(
                                  context,
                                  widget.store,
                                  () => widget.store.setStreamEnabled(next),
                                  sentinelError:
                                      BothyStore.streamConfirmTimeoutError,
                                  localizedSentinelMessage:
                                      strings.streamConfirmTimeoutError,
                                ),
                              )
                          : null,
                    ),
                    if (state.streamStateUncertain)
                      Padding(
                        padding: const EdgeInsets.fromLTRB(16, 0, 16, 12),
                        child: Align(
                          alignment: Alignment.centerRight,
                          child: TextButton.icon(
                            onPressed: () => unawaited(widget.store.connect()),
                            icon: const Icon(Icons.refresh_rounded, size: 16),
                            label: Text(strings.refresh),
                          ),
                        ),
                      ),
                  ],
                ),
              ),
              const SizedBox(height: 24),
            ],
          ),
        );
        },
      ),
    );
  }

  Future<void> _selectConfirmationMode(
    BuildContext context,
    ConfirmationMode mode,
  ) async {
    if (mode == ConfirmationMode.allowAllSession &&
        widget.store.state.confirmationMode !=
            ConfirmationMode.allowAllSession) {
      final strings = AppStrings.of(context);
      final confirmed = await showDialog<bool>(
        context: context,
        builder: (BuildContext dialogContext) => AlertDialog(
          title: Text(strings.allowAllConfirmTitle),
          content: Text(strings.allowAllConfirmBody),
          actions: [
            TextButton(
              onPressed: () => Navigator.of(dialogContext).pop(false),
              child: Text(strings.cancel),
            ),
            FilledButton(
              onPressed: () => Navigator.of(dialogContext).pop(true),
              style: FilledButton.styleFrom(
                backgroundColor: BothyColors.of(dialogContext).danger,
              ),
              child: Text(strings.confirm),
            ),
          ],
        ),
      );
      if (confirmed != true) return;
    }
    if (!context.mounted) return;
    await runSettingsAction(
      context,
      widget.store,
      () => widget.store.setConfirmationMode(mode),
    );
  }

  Future<void> _openProviderDialog(
    BuildContext context, {
    required bool isCreate,
    ServiceView? preset,
  }) async {
    await showDialog<bool>(
      context: context,
      builder: (_) => ProviderEditorDialog(
        store: widget.store,
        isCreate: isCreate,
        servicePreset: preset,
      ),
    );
  }

  Future<void> _openModelParameters(BuildContext context) {
    return showModalBottomSheet<void>(
      context: context,
      isScrollControlled: true,
      builder: (_) => ModelParametersSheet(store: widget.store),
    );
  }

  Future<void> _confirmDeleteProfile(
    BuildContext context,
    ProviderProfileOption profile,
  ) async {
    final strings = AppStrings.of(context);
    final ok = await showDialog<bool>(
      context: context,
      builder: (BuildContext dialogContext) => AlertDialog(
        title: Text(strings.deleteProfileConfirm),
        content: Text(profile.label),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(dialogContext).pop(false),
            child: Text(strings.cancel),
          ),
          FilledButton(
            onPressed: () => Navigator.of(dialogContext).pop(true),
            child: Text(strings.delete),
          ),
        ],
      ),
    );
    if (ok == true && context.mounted) {
      await runSettingsAction(
        context,
        widget.store,
        () => widget.store.deleteProvider(profile.id),
      );
    }
  }
}

class _SectionTitle extends StatelessWidget {
  const _SectionTitle(this.text);

  final String text;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.only(left: 4, bottom: 8),
      child: Text(text, style: Theme.of(context).textTheme.labelMedium),
    );
  }
}

class _KeyBadge extends StatelessWidget {
  const _KeyBadge({required this.hasKey});

  final bool hasKey;

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    final strings = AppStrings.of(context);
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 3),
      decoration: BoxDecoration(
        color: hasKey ? colors.accentSoft : colors.activitySoft,
        borderRadius: BorderRadius.circular(10),
      ),
      child: Text(
        hasKey ? strings.apiKeySavedBadge : strings.apiKeyMissingBadge,
        style: Theme.of(context).textTheme.labelSmall?.copyWith(
              color: hasKey ? colors.accent : colors.activity,
            ),
      ),
    );
  }
}

class _ProfileTile extends StatelessWidget {
  const _ProfileTile({
    required this.profile,
    required this.onSelect,
    this.onDelete,
  });

  final ProviderProfileOption profile;
  final VoidCallback onSelect;
  final VoidCallback? onDelete;

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    return ListTile(
      leading: Icon(
        profile.selected ? Icons.radio_button_checked : Icons.radio_button_off,
        color: profile.selected ? colors.accent : colors.muted,
      ),
      title: Text(profile.label),
      subtitle: Text(
        '${profile.provider.label} · ${profile.model.isEmpty ? profile.endpoint.label : profile.model}',
        maxLines: 1,
        overflow: TextOverflow.ellipsis,
      ),
      trailing: onDelete != null
          ? IconButton(
              icon: Icon(Icons.delete_outline_rounded, color: colors.muted),
              onPressed: onDelete,
            )
          : null,
      onTap: onSelect,
    );
  }
}
