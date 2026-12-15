import 'dart:async';
import 'dart:convert';

import 'package:material_ui/material_ui.dart';

import '../../design/bothy_theme.dart';
import '../../l10n/app_strings.dart';
import '../../protocol/models.dart';
import '../../state/bothy_store.dart';

/// Reactive modal bottom sheet for tool approval requests, bound to
/// `(connectionGeneration, pendingId)`.
///
/// Updates live when richer reverse-RPC context arrives, blocks blind approval
/// when essential tool context is missing, disables buttons while submitting,
/// and auto-closes immediately on remote resolution, expiry, disconnect, or
/// connection generation change. Dismissing never approves.
class ApprovalSheet extends StatefulWidget {
  const ApprovalSheet({
    super.key,
    required this.store,
    required this.connectionGeneration,
    required this.pendingId,
  });

  final BothyStore store;
  final int connectionGeneration;
  final String pendingId;

  @override
  State<ApprovalSheet> createState() => _ApprovalSheetState();
}

class _ApprovalSheetState extends State<ApprovalSheet> {
  bool _autoClosing = false;
  bool _refreshing = false;
  String? _inlineError;

  @override
  void initState() {
    super.initState();
    widget.store.addListener(_onStoreChanged);
    _checkAutoClose();
  }

  @override
  void dispose() {
    widget.store.removeListener(_onStoreChanged);
    super.dispose();
  }

  bool get _isStillValid {
    final state = widget.store.state;
    return state.connected &&
        state.connectionGeneration == widget.connectionGeneration &&
        state.pendingApprovalById(widget.pendingId) != null;
  }

  void _onStoreChanged() {
    if (!mounted) return;
    if (!_isStillValid) {
      _closeSheet();
      return;
    }
    setState(() {});
  }

  void _checkAutoClose() {
    if (!_isStillValid) {
      WidgetsBinding.instance.addPostFrameCallback((_) => _closeSheet());
    }
  }

  void _closeSheet() {
    if (_autoClosing || !mounted) return;
    _autoClosing = true;
    Navigator.of(context).maybePop();
  }

  Future<void> _decide(ApprovalDecision decision) async {
    if (!_isStillValid) {
      _closeSheet();
      return;
    }
    setState(() => _inlineError = null);
    final result = await widget.store.runScopedAction<bool>(
      () => widget.store.decideApproval(
        widget.pendingId,
        decision,
        expectedGeneration: widget.connectionGeneration,
      ),
    );
    if (!mounted) return;
    if (!result.value) {
      setState(
        () => _inlineError =
            result.error ?? 'Failed to send approval decision.',
      );
    }
  }

  Future<void> _refreshContext() async {
    if (_refreshing || !_isStillValid) return;
    setState(() {
      _refreshing = true;
      _inlineError = null;
    });
    try {
      final result = await widget.store.runScopedAction<bool>(
        widget.store.refreshActiveThread,
      );
      if (mounted && !result.value && result.error != null) {
        setState(() => _inlineError = result.error);
      }
    } finally {
      if (mounted) setState(() => _refreshing = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final state = widget.store.state;
    final approval = state.pendingApprovalById(widget.pendingId);
    if (!state.connected ||
        state.connectionGeneration != widget.connectionGeneration ||
        approval == null) {
      return const SizedBox.shrink();
    }

    final colors = BothyColors.of(context);
    final strings = AppStrings.of(context);
    final formattedArgs = _prettyArgs(approval.argumentsJson);
    final isResponding = state.respondingApprovalIds.contains(widget.pendingId);
    final canApprove = !isResponding && approval.hasEssentialContext;
    final canDeny = !isResponding;

    return SafeArea(
      child: Padding(
        padding: const EdgeInsets.fromLTRB(20, 12, 20, 20),
        child: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Center(
                child: Container(
                  width: 40,
                  height: 4,
                  decoration: BoxDecoration(
                    color: colors.border,
                    borderRadius: BorderRadius.circular(2),
                  ),
                ),
              ),
              const SizedBox(height: 16),
              Row(
                children: [
                  Container(
                    padding: const EdgeInsets.all(8),
                    decoration: BoxDecoration(
                      color: colors.activitySoft,
                      borderRadius: BorderRadius.circular(12),
                    ),
                    child: Icon(
                      Icons.verified_user_outlined,
                      color: colors.activity,
                      size: 22,
                    ),
                  ),
                  const SizedBox(width: 12),
                  Expanded(
                    child: Text(
                      strings.approvalTitle,
                      style: Theme.of(context).textTheme.titleLarge,
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 14),
              if (approval.toolName.isNotEmpty)
                _InfoLine(
                  label: strings.approvalToolLabel,
                  value: approval.toolName,
                ),
              if (approval.domain.isNotEmpty)
                _InfoLine(
                  label: strings.approvalDomainLabel,
                  value: approval.domain,
                ),
              if (!approval.hasEssentialContext) ...[
                const SizedBox(height: 10),
                Container(
                  padding: const EdgeInsets.all(10),
                  decoration: BoxDecoration(
                    color: colors.danger.withValues(alpha: 0.10),
                    borderRadius: BorderRadius.circular(10),
                    border: Border.all(
                      color: colors.danger.withValues(alpha: 0.35),
                    ),
                  ),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Row(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Icon(
                            Icons.warning_amber_rounded,
                            size: 16,
                            color: colors.danger,
                          ),
                          const SizedBox(width: 8),
                          Expanded(
                            child: Text(
                              strings.approvalContextUnavailable,
                              style: Theme.of(context)
                                  .textTheme
                                  .bodySmall
                                  ?.copyWith(color: colors.text),
                            ),
                          ),
                        ],
                      ),
                      const SizedBox(height: 8),
                      Align(
                        alignment: Alignment.centerRight,
                        child: TextButton.icon(
                          onPressed: _refreshing ? null : _refreshContext,
                          icon: const Icon(Icons.refresh_rounded, size: 16),
                          label: Text(strings.refresh),
                        ),
                      ),
                    ],
                  ),
                ),
              ],
              if (formattedArgs != null) ...[
                const SizedBox(height: 10),
                Text(
                  strings.toolArguments,
                  style: Theme.of(context).textTheme.labelMedium,
                ),
                const SizedBox(height: 6),
                ConstrainedBox(
                  constraints: const BoxConstraints(maxHeight: 200),
                  child: Container(
                    width: double.infinity,
                    padding: const EdgeInsets.all(12),
                    decoration: BoxDecoration(
                      color: colors.codeBg,
                      borderRadius: BorderRadius.circular(12),
                      border: Border.all(color: colors.border),
                    ),
                    child: SingleChildScrollView(
                      child: SelectableText(
                        formattedArgs,
                        style: const TextStyle(
                          fontFamily: 'monospace',
                          fontSize: 12,
                          height: 1.45,
                        ),
                      ),
                    ),
                  ),
                ),
              ],
              if (approval.alwaysAsk) ...[
                const SizedBox(height: 12),
                Container(
                  padding: const EdgeInsets.all(10),
                  decoration: BoxDecoration(
                    color: colors.activitySoft,
                    borderRadius: BorderRadius.circular(10),
                  ),
                  child: Row(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Icon(
                        Icons.info_outline_rounded,
                        size: 16,
                        color: colors.activity,
                      ),
                      const SizedBox(width: 8),
                      Expanded(
                        child: Text(
                          strings.approvalAlwaysAskNote,
                          style: Theme.of(context).textTheme.bodySmall?.copyWith(
                                color: colors.text,
                              ),
                        ),
                      ),
                    ],
                  ),
                ),
              ],
              if (_inlineError != null) ...[
                const SizedBox(height: 12),
                Text(
                  _inlineError!,
                  style: Theme.of(context)
                      .textTheme
                      .bodySmall
                      ?.copyWith(color: colors.danger),
                ),
              ],
              const SizedBox(height: 18),
              Row(
                children: [
                  Expanded(
                    child: OutlinedButton(
                      onPressed: canDeny
                          ? () => unawaited(_decide(ApprovalDecision.deny))
                          : null,
                      style: OutlinedButton.styleFrom(
                        foregroundColor: colors.danger,
                        side: BorderSide(
                          color: canDeny ? colors.danger : colors.border,
                        ),
                        padding: const EdgeInsets.symmetric(vertical: 14),
                      ),
                      child: Text(
                        isResponding
                            ? strings.approvalSubmitting
                            : strings.approvalDeny,
                      ),
                    ),
                  ),
                  const SizedBox(width: 12),
                  Expanded(
                    child: FilledButton(
                      onPressed: canApprove
                          ? () => unawaited(_decide(ApprovalDecision.approve))
                          : null,
                      style: FilledButton.styleFrom(
                        padding: const EdgeInsets.symmetric(vertical: 14),
                      ),
                      child: Text(
                        isResponding
                            ? strings.approvalSubmitting
                            : strings.approvalApprove,
                      ),
                    ),
                  ),
                ],
              ),
            ],
          ),
        ),
      ),
    );
  }

  static String? _prettyArgs(String? raw) {
    if (raw == null || raw.trim().isEmpty) return null;
    try {
      final decoded = jsonDecode(raw);
      return const JsonEncoder.withIndent('  ').convert(decoded);
    } on FormatException {
      return raw;
    }
  }
}

class _InfoLine extends StatelessWidget {
  const _InfoLine({required this.label, required this.value});

  final String label;
  final String value;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.only(bottom: 6),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          SizedBox(
            width: 72,
            child: Text(label, style: Theme.of(context).textTheme.bodySmall),
          ),
          Expanded(
            child: SelectableText(
              value,
              style: Theme.of(context).textTheme.bodyMedium?.copyWith(
                    fontWeight: FontWeight.w600,
                  ),
            ),
          ),
        ],
      ),
    );
  }
}
