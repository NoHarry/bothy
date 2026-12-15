import 'dart:async';

import 'package:material_ui/material_ui.dart';

import '../../design/bothy_theme.dart';
import '../../l10n/app_strings.dart';
import '../../protocol/interaction_models.dart';
import '../../state/bothy_state.dart';
import '../../state/bothy_store.dart';

/// Connection status banner (connecting, iOS runtime pending, or error/disconnected).
class ChatConnectionBanner extends StatelessWidget {
  const ChatConnectionBanner({
    super.key,
    required this.state,
    required this.onRetry,
    required this.onOpenAppearance,
  });

  final BothyState state;
  final VoidCallback onRetry;
  final VoidCallback onOpenAppearance;

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    final strings = AppStrings.of(context);

    if (state.connectionPhase == ConnectionPhase.connecting) {
      return Container(
        width: double.infinity,
        color: colors.panel,
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
        child: Row(
          children: [
            const SizedBox(
              width: 14,
              height: 14,
              child: CircularProgressIndicator(strokeWidth: 2),
            ),
            const SizedBox(width: 10),
            Text(
              strings.connectingServer,
              style: Theme.of(context).textTheme.bodySmall,
            ),
          ],
        ),
      );
    }

    if (state.isIosRuntimePending) {
      return Container(
        width: double.infinity,
        color: colors.activitySoft,
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 10),
        child: Row(
          children: [
            Icon(Icons.phone_iphone_rounded, color: colors.activity, size: 20),
            const SizedBox(width: 10),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    strings.iosRuntimePendingTitle,
                    style: Theme.of(context).textTheme.labelLarge,
                  ),
                  Text(
                    strings.iosRuntimePendingBody,
                    style: Theme.of(context).textTheme.bodySmall,
                  ),
                ],
              ),
            ),
            TextButton(
              onPressed: onOpenAppearance,
              child: Text(strings.openSettings),
            ),
          ],
        ),
      );
    }

    if (state.connectionPhase == ConnectionPhase.error ||
        state.connectionPhase == ConnectionPhase.disconnected) {
      return Container(
        width: double.infinity,
        color: colors.danger.withValues(alpha: 0.10),
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
        child: Row(
          children: [
            Icon(Icons.cloud_off_rounded, size: 18, color: colors.danger),
            const SizedBox(width: 10),
            Expanded(
              child: Text(
                state.connectionError ?? strings.disconnectedBanner,
                style: Theme.of(context)
                    .textTheme
                    .bodySmall
                    ?.copyWith(color: colors.danger),
                maxLines: 2,
                overflow: TextOverflow.ellipsis,
              ),
            ),
            TextButton(onPressed: onRetry, child: Text(strings.retry)),
          ],
        ),
      );
    }

    return const SizedBox.shrink();
  }
}

/// Persistent banners for unresolved tool approvals and pending MCP elicitations.
class ChatPendingBanners extends StatelessWidget {
  const ChatPendingBanners({
    super.key,
    required this.state,
    required this.onReviewApproval,
    required this.onReviewInteraction,
  });

  final BothyState state;
  final ValueChanged<PendingApproval> onReviewApproval;
  final ValueChanged<String> onReviewInteraction;

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    final strings = AppStrings.of(context);
    final approvals =
        state.connected ? state.pendingApprovals : const <PendingApproval>[];
    final interactions = state.connected
        ? state.pendingInteractions
        : const <InteractionRequest>[];
    if (approvals.isEmpty && interactions.isEmpty) {
      return const SizedBox.shrink();
    }

    return Column(
      children: [
        for (final approval in approvals)
          Container(
            width: double.infinity,
            color: colors.activitySoft,
            padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
            child: Row(
              children: [
                Icon(
                  Icons.gpp_maybe_outlined,
                  size: 18,
                  color: colors.activity,
                ),
                const SizedBox(width: 8),
                Expanded(
                  child: Text(
                    '${strings.approvalBannerPrefix}'
                    '${approval.toolName.isNotEmpty ? approval.toolName : approval.domain}',
                    style: Theme.of(context).textTheme.labelLarge,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                  ),
                ),
                FilledButton.tonal(
                  onPressed: () => onReviewApproval(approval),
                  child: Text(strings.approvalReview),
                ),
              ],
            ),
          ),
        for (final req in interactions)
          Container(
            width: double.infinity,
            color: colors.accentSoft,
            padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
            child: Row(
              children: [
                Icon(Icons.input_rounded, size: 18, color: colors.accent),
                const SizedBox(width: 8),
                Expanded(
                  child: Text(
                    '${strings.interactionBannerPrefix}'
                    '${req.title.isNotEmpty ? req.title : req.message}',
                    style: Theme.of(context).textTheme.labelLarge,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                  ),
                ),
                FilledButton.tonal(
                  onPressed: () => onReviewInteraction(req.interactionId),
                  child: Text(strings.approvalReview),
                ),
              ],
            ),
          ),
      ],
    );
  }
}

/// Welcome view with explicit setup CTA when no model profile is ready.
class ChatWelcomeView extends StatelessWidget {
  const ChatWelcomeView({
    super.key,
    required this.state,
    required this.onConfigureModels,
  });

  final BothyState state;
  final VoidCallback onConfigureModels;

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    final strings = AppStrings.of(context);

    return Center(
      child: SingleChildScrollView(
        padding: const EdgeInsets.symmetric(
          horizontal: kPhoneMargin,
          vertical: 24,
        ),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Container(
              width: 56,
              height: 56,
              decoration: BoxDecoration(
                color: colors.accentSoft,
                borderRadius: BorderRadius.circular(18),
              ),
              child: Icon(
                Icons.auto_awesome_rounded,
                color: colors.accent,
                size: 28,
              ),
            ),
            const SizedBox(height: 16),
            Text(
              strings.welcomeTitle,
              style: Theme.of(context).textTheme.headlineMedium,
              textAlign: TextAlign.center,
            ),
            const SizedBox(height: 8),
            Text(
              strings.welcomeSubtitle,
              style: Theme.of(context)
                  .textTheme
                  .bodyMedium
                  ?.copyWith(color: colors.muted),
              textAlign: TextAlign.center,
            ),
            if (state.connected && !state.hasModelReady) ...[
              const SizedBox(height: 24),
              Card(
                child: Padding(
                  padding: const EdgeInsets.all(16),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    children: [
                      Text(
                        strings.setupModelTitle,
                        style: Theme.of(context).textTheme.titleMedium,
                      ),
                      const SizedBox(height: 6),
                      Text(
                        strings.setupModelBody,
                        style: Theme.of(context).textTheme.bodySmall,
                      ),
                      const SizedBox(height: 14),
                      FilledButton(
                        onPressed: onConfigureModels,
                        child: Text(strings.setupModelAction),
                      ),
                    ],
                  ),
                ),
              ),
            ],
          ],
        ),
      ),
    );
  }
}

/// Quick model & profile switcher bottom sheet triggered from the chat top bar pill.
Future<void> showQuickModelSwitcher(
  BuildContext context, {
  required BothyStore store,
  required VoidCallback onManageModels,
}) {
  final strings = AppStrings.of(context);
  final editor = store.state.configEditor;
  return showModalBottomSheet<void>(
    context: context,
    builder: (BuildContext sheetContext) {
      final colors = BothyColors.of(sheetContext);
      return SafeArea(
        child: ListView(
          shrinkWrap: true,
          padding: const EdgeInsets.fromLTRB(16, 12, 16, 16),
          children: [
            Text(
              strings.switchModel,
              style: Theme.of(sheetContext).textTheme.titleMedium,
            ),
            const SizedBox(height: 10),
            for (final profile in editor.profileOptions)
              ListTile(
                shape: RoundedRectangleBorder(
                  borderRadius: BorderRadius.circular(12),
                ),
                leading: Icon(
                  profile.selected
                      ? Icons.radio_button_checked
                      : Icons.radio_button_off,
                  color: profile.selected ? colors.accent : colors.muted,
                ),
                title: Text(profile.label),
                subtitle: Text(
                  profile.model.isEmpty ? profile.provider.label : profile.model,
                ),
                trailing: profile.ready
                    ? Icon(
                        Icons.check_circle_outline,
                        size: 18,
                        color: colors.success,
                      )
                    : null,
                onTap: () {
                  Navigator.of(sheetContext).pop();
                  unawaited(store.selectModel(profileId: profile.id));
                },
              ),
            if (editor.modelOptions.length > 1) ...[
              const Divider(),
              Wrap(
                spacing: 8,
                runSpacing: 8,
                children: editor.modelOptions
                    .map(
                      (String model) => ChoiceChip(
                        label: Text(model),
                        selected: model == editor.model,
                        onSelected: (_) {
                          Navigator.of(sheetContext).pop();
                          unawaited(store.selectModel(model: model));
                        },
                      ),
                    )
                    .toList(),
              ),
            ],
            const SizedBox(height: 12),
            OutlinedButton.icon(
              onPressed: () {
                Navigator.of(sheetContext).pop();
                onManageModels();
              },
              icon: const Icon(Icons.tune_rounded, size: 18),
              label: Text(strings.manageModels),
            ),
          ],
        ),
      );
    },
  );
}
