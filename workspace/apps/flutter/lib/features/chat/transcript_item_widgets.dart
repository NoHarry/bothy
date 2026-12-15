import 'package:material_ui/material_ui.dart';

import '../../design/bothy_theme.dart';
import '../../l10n/app_strings.dart';
import '../../protocol/models.dart';
import '../../state/approval_context.dart';
import '../../state/bothy_store.dart';
import 'drawn_page_card.dart';
import 'markdown_message.dart';

/// Renders one server-ordered [ConversationItem] inside the chat timeline.
class TranscriptItemTile extends StatelessWidget {
  const TranscriptItemTile({
    super.key,
    required this.store,
    required this.item,
    required this.folded,
    required this.onToggleFold,
    required this.onReviewApproval,
    this.canReviewApproval,
  });

  final BothyStore store;
  final ConversationItem item;
  final bool folded;
  final VoidCallback onToggleFold;
  final ValueChanged<String> onReviewApproval;
  final bool? canReviewApproval;

  @override
  Widget build(BuildContext context) {
    return switch (item) {
      UserMessageItem() => _UserBubble(item: item as UserMessageItem),
      MessageItem() => _MessageRow(
          item: item as MessageItem,
          folded: folded,
          onToggleFold: onToggleFold,
        ),
      ToolCallItem() => _ToolCallRow(
          store: store,
          item: item as ToolCallItem,
          folded: folded,
          onToggleFold: onToggleFold,
        ),
      ApprovalItem() => _buildApprovalRow(item as ApprovalItem),
      RuntimePhaseItem() => _RuntimePhaseRow(
          item: item as RuntimePhaseItem,
          folded: folded,
          onToggleFold: onToggleFold,
        ),
      UnknownConversationItem() => const SizedBox.shrink(),
    };
  }

  Widget _buildApprovalRow(ApprovalItem approval) {
    final state = store.state;
    final evidence = state.approvalEvidence[approval.pendingId];
    final effectiveStatus = canonicalApprovalStatus(approval.status, evidence);
    final isTerminal = effectiveStatus != ConfirmationStatus.pending ||
        evidence?.terminal == true ||
        state.isApprovalTerminal(approval.pendingId);
    final isActionable = state.connected &&
        !isTerminal &&
        !state.isApprovalSuspended(approval.pendingId) &&
        (canReviewApproval ??
            state.pendingApprovalById(approval.pendingId) != null);
    return _ApprovalRow(
      item: approval,
      effectiveStatus: effectiveStatus,
      isTerminal: isTerminal,
      isActionable: isActionable,
      onReview: () => onReviewApproval(approval.pendingId),
    );
  }
}

class _UserBubble extends StatelessWidget {
  const _UserBubble({required this.item});

  final UserMessageItem item;

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    final strings = AppStrings.of(context);
    final text = item.fullText.isNotEmpty ? item.fullText : item.preview;

    return Align(
      alignment: Alignment.centerRight,
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 320),
        child: Container(
          padding: const EdgeInsets.symmetric(horizontal: 15, vertical: 11),
          decoration: BoxDecoration(
            color: colors.userBubble,
            borderRadius: const BorderRadius.only(
              topLeft: Radius.circular(18),
              topRight: Radius.circular(18),
              bottomLeft: Radius.circular(18),
              bottomRight: Radius.circular(6),
            ),
          ),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              if (item.isSteering)
                Padding(
                  padding: const EdgeInsets.only(bottom: 4),
                  child: Text(
                    strings.userSteeringBadge,
                    style: Theme.of(context).textTheme.labelSmall?.copyWith(
                          color: colors.accent,
                        ),
                  ),
                ),
              SelectableText(
                text,
                style: Theme.of(context).textTheme.bodyLarge,
              ),
            ],
          ),
        ),
      ),
    );
  }
}

class _MessageRow extends StatelessWidget {
  const _MessageRow({
    required this.item,
    required this.folded,
    required this.onToggleFold,
  });

  final MessageItem item;
  final bool folded;
  final VoidCallback onToggleFold;

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    final strings = AppStrings.of(context);

    switch (item.role) {
      case TranscriptRole.assistant:
        return Padding(
          padding: const EdgeInsets.symmetric(vertical: 2),
          child: MarkdownMessage(data: item.content),
        );
      case TranscriptRole.thinking:
      case TranscriptRole.runtime:
      case TranscriptRole.status:
        final title = item.role == TranscriptRole.thinking
            ? strings.thinkingTitle
            : item.role.wire;
        return _CollapsiblePill(
          icon: item.role == TranscriptRole.thinking
              ? Icons.psychology_outlined
              : Icons.info_outline_rounded,
          title: title,
          subtitle: folded ? _previewLine(item.content) : null,
          folded: folded,
          onToggle: onToggleFold,
          child: SelectableText(
            item.content,
            style: Theme.of(context).textTheme.bodySmall?.copyWith(
                  color: colors.muted,
                  height: 1.5,
                ),
          ),
        );
      case TranscriptRole.error:
        return Container(
          padding: const EdgeInsets.all(12),
          decoration: BoxDecoration(
            color: colors.danger.withValues(alpha: 0.10),
            borderRadius: BorderRadius.circular(12),
            border: Border.all(color: colors.danger.withValues(alpha: 0.35)),
          ),
          child: Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Icon(Icons.error_outline_rounded, size: 18, color: colors.danger),
              const SizedBox(width: 8),
              Expanded(
                child: SelectableText(
                  item.content,
                  style: Theme.of(context)
                      .textTheme
                      .bodyMedium
                      ?.copyWith(color: colors.danger),
                ),
              ),
            ],
          ),
        );
      case TranscriptRole.notice:
        return Container(
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
          decoration: BoxDecoration(
            color: colors.panel,
            borderRadius: BorderRadius.circular(12),
            border: Border.all(color: colors.borderSubtle),
          ),
          child: Text(
            item.content,
            style: Theme.of(context).textTheme.bodySmall,
          ),
        );
    }
  }
}

class _ToolCallRow extends StatelessWidget {
  const _ToolCallRow({
    required this.store,
    required this.item,
    required this.folded,
    required this.onToggleFold,
  });

  final BothyStore store;
  final ToolCallItem item;
  final bool folded;
  final VoidCallback onToggleFold;

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    final strings = AppStrings.of(context);
    final shownPage = item.shownPage();

    final statusColor = switch (item.status) {
      ToolCallStatus.running => colors.activity,
      ToolCallStatus.done => colors.success,
      ToolCallStatus.failed => colors.danger,
      ToolCallStatus.unknown => colors.muted,
    };
    final durationText = _formatDuration(item.startedAt, item.finishedAt);

    final pill = _CollapsiblePill(
      icon: switch (item.status) {
        ToolCallStatus.running => Icons.sync_rounded,
        ToolCallStatus.done => Icons.check_circle_outline_rounded,
        ToolCallStatus.failed => Icons.error_outline_rounded,
        ToolCallStatus.unknown => Icons.build_outlined,
      },
      iconColor: statusColor,
      title: item.toolName,
      trailingText: [
        strings.toolStatusLabel(item.status),
        ?durationText,
      ].join(' · '),
      folded: folded,
      onToggle: onToggleFold,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          if (item.argumentsJson != null && item.argumentsJson!.isNotEmpty) ...[
            Text(strings.toolArguments, style: Theme.of(context).textTheme.labelSmall),
            const SizedBox(height: 4),
            _MonoBox(text: _prettyJson(item.argumentsJson!)),
          ],
          if (item.resultJson != null && item.resultJson!.isNotEmpty) ...[
            const SizedBox(height: 8),
            Text(strings.toolResult, style: Theme.of(context).textTheme.labelSmall),
            const SizedBox(height: 4),
            _MonoBox(text: _prettyJson(item.resultJson!)),
          ],
        ],
      ),
    );

    if (shownPage == null) return pill;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        pill,
        const SizedBox(height: 8),
        DrawnPageCard(store: store, page: shownPage),
      ],
    );
  }
}

class _ApprovalRow extends StatelessWidget {
  const _ApprovalRow({
    required this.item,
    required this.effectiveStatus,
    required this.isTerminal,
    required this.isActionable,
    required this.onReview,
  });

  final ApprovalItem item;
  final ConfirmationStatus effectiveStatus;
  final bool isTerminal;
  final bool isActionable;
  final VoidCallback onReview;

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    final strings = AppStrings.of(context);
    final pending = !isTerminal &&
        effectiveStatus == ConfirmationStatus.pending &&
        isActionable;
    final statusLabel =
        isTerminal && effectiveStatus == ConfirmationStatus.pending
            ? strings.approvalResolved
            : strings.approvalStatusLabel(effectiveStatus);

    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
      decoration: BoxDecoration(
        color: pending ? colors.activitySoft : colors.panel,
        borderRadius: BorderRadius.circular(12),
        border: Border.all(
          color: pending ? colors.activity : colors.borderSubtle,
        ),
      ),
      child: Row(
        children: [
          Icon(
            pending ? Icons.gpp_maybe_outlined : Icons.verified_user_outlined,
            size: 18,
            color: pending ? colors.activity : colors.muted,
          ),
          const SizedBox(width: 8),
          Expanded(
            child: Text(
              [
                statusLabel,
                if (item.domain.isNotEmpty) item.domain,
              ].join(' · '),
              style: Theme.of(context).textTheme.bodySmall?.copyWith(
                    color: pending ? colors.text : colors.muted,
                    fontWeight: pending ? FontWeight.w600 : FontWeight.normal,
                  ),
            ),
          ),
          if (isActionable)
            TextButton(
              onPressed: onReview,
              child: Text(strings.approvalReview),
            ),
        ],
      ),
    );
  }
}

class _RuntimePhaseRow extends StatelessWidget {
  const _RuntimePhaseRow({
    required this.item,
    required this.folded,
    required this.onToggleFold,
  });

  final RuntimePhaseItem item;
  final bool folded;
  final VoidCallback onToggleFold;

  @override
  Widget build(BuildContext context) {
    return _CollapsiblePill(
      icon: Icons.layers_outlined,
      title: item.title,
      folded: folded,
      onToggle: onToggleFold,
      child: item.markdown
          ? MarkdownMessage(
              data: item.body,
              textStyle: Theme.of(context).textTheme.bodySmall,
            )
          : SelectableText(
              item.body,
              style: Theme.of(context).textTheme.bodySmall,
            ),
    );
  }
}

class _CollapsiblePill extends StatelessWidget {
  const _CollapsiblePill({
    required this.icon,
    required this.title,
    required this.folded,
    required this.onToggle,
    required this.child,
    this.subtitle,
    this.trailingText,
    this.iconColor,
  });

  final IconData icon;
  final Color? iconColor;
  final String title;
  final String? subtitle;
  final String? trailingText;
  final bool folded;
  final VoidCallback onToggle;
  final Widget child;

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    return Container(
      decoration: BoxDecoration(
        color: colors.panel,
        borderRadius: BorderRadius.circular(12),
        border: Border.all(color: colors.borderSubtle),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          InkWell(
            borderRadius: BorderRadius.circular(12),
            onTap: onToggle,
            child: Padding(
              padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 9),
              child: Row(
                children: [
                  Icon(icon, size: 16, color: iconColor ?? colors.muted),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Text(
                      subtitle != null && subtitle!.isNotEmpty
                          ? '$title · $subtitle'
                          : title,
                      style: Theme.of(context).textTheme.labelMedium?.copyWith(
                            color: colors.inkSoft,
                          ),
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                    ),
                  ),
                  if (trailingText != null && trailingText!.isNotEmpty) ...[
                    const SizedBox(width: 8),
                    Text(
                      trailingText!,
                      style: Theme.of(context).textTheme.labelSmall,
                    ),
                  ],
                  const SizedBox(width: 4),
                  Icon(
                    folded
                        ? Icons.keyboard_arrow_down_rounded
                        : Icons.keyboard_arrow_up_rounded,
                    size: 18,
                    color: colors.muted,
                  ),
                ],
              ),
            ),
          ),
          if (!folded) ...[
            Divider(height: 1, color: colors.borderSubtle),
            Padding(
              padding: const EdgeInsets.all(12),
              child: child,
            ),
          ],
        ],
      ),
    );
  }
}

class _MonoBox extends StatelessWidget {
  const _MonoBox({required this.text});

  final String text;

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    return Container(
      width: double.infinity,
      padding: const EdgeInsets.all(10),
      decoration: BoxDecoration(
        color: colors.codeBg,
        borderRadius: BorderRadius.circular(8),
      ),
      child: SelectableText(
        text,
        style: TextStyle(
          fontFamily: 'monospace',
          fontSize: 12,
          color: colors.text,
        ),
      ),
    );
  }
}

String _previewLine(String content) =>
    content.replaceAll(RegExp(r'\s+'), ' ').trim();

String? _formatDuration(int startedAt, int? finishedAt) {
  if (startedAt <= 0 || finishedAt == null || finishedAt < startedAt) {
    return null;
  }
  final ms = finishedAt - startedAt;
  if (ms < 1000) return '${ms}ms';
  return '${(ms / 1000).toStringAsFixed(1)}s';
}

String _prettyJson(String raw) {
  try {
    return formatLosslessJson(raw);
  } catch (_) {
    return raw;
  }
}
