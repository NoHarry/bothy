import 'dart:async';

import 'package:material_ui/material_ui.dart';

import '../../design/bothy_theme.dart';
import '../../l10n/app_strings.dart';
import '../../protocol/settings_models.dart';
import '../../state/bothy_store.dart';
import 'settings_action_feedback.dart';

/// Usage analytics (`usage/read`) and local data clearing (`data/clear`).
class UsageDataScreen extends StatefulWidget {
  const UsageDataScreen({super.key, required this.store});

  final BothyStore store;

  @override
  State<UsageDataScreen> createState() => _UsageDataScreenState();
}

class _UsageDataScreenState extends State<UsageDataScreen> {
  final GlobalKey<ScaffoldMessengerState> _messengerKey =
      GlobalKey<ScaffoldMessengerState>();

  @override
  void initState() {
    super.initState();
    unawaited(_initialRefresh());
  }

  Future<void> _initialRefresh() async {
    final result = await widget.store.runScopedAction<bool>(
      widget.store.refreshUsage,
    );
    if (!result.value && mounted) {
      final err = result.error;
      if (err != null && err.trim().isNotEmpty) {
        _messengerKey.currentState
          ?..hideCurrentSnackBar()
          ..showSnackBar(SnackBar(content: Text(err)));
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    final strings = AppStrings.of(context);

    return SettingsRouteScope(
      messengerKey: _messengerKey,
      builder: (BuildContext context) => AnimatedBuilder(
        animation: widget.store,
        builder: (BuildContext context, Widget? _) {
          final state = widget.store.state;
          final data = widget.store.usageData ?? const UsageData();
        final byModel = <String, ModelUsage>{};
        var total = const ModelUsage();
        double totalCostUsd = 0;
        var hasCost = false;
        var hasUnpricedModels = false;

        final sortedDays = data.days.keys.toList()
          ..sort((String a, String b) => b.compareTo(a));

        for (final dayModels in data.days.values) {
          for (final entry in dayModels.entries) {
            total = total + entry.value;
            byModel[entry.key] =
                (byModel[entry.key] ?? const ModelUsage()) + entry.value;
          }
        }
        for (final entry in byModel.entries) {
          final usd = data.prices.costUsd(entry.key, entry.value);
          if (usd != null) {
            hasCost = true;
            totalCostUsd += usd;
          } else if (entry.value.totalTokens > 0) {
            hasUnpricedModels = true;
          }
        }

        final modelEntries = byModel.entries.toList()
          ..sort(
            (MapEntry<String, ModelUsage> a, MapEntry<String, ModelUsage> b) =>
                b.value.totalTokens.compareTo(a.value.totalTokens),
          );

        return Scaffold(
          appBar: AppBar(
            title: Text(strings.settingsUsageTitle),
            actions: [
              IconButton(
                icon: const Icon(Icons.refresh_rounded),
                tooltip: strings.refresh,
                onPressed: () => unawaited(
                  runSettingsAction(
                    context,
                    widget.store,
                    widget.store.refreshUsage,
                  ),
                ),
              ),
            ],
          ),
          body: ListView(
            padding: const EdgeInsets.symmetric(
              horizontal: kPhoneMargin,
              vertical: 12,
            ),
            children: [
              Card(
                child: Padding(
                  padding: const EdgeInsets.all(16),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Wrap(
                        spacing: 16,
                        runSpacing: 14,
                        children: [
                          _MetricTile(
                            label: strings.totalTokensLabel,
                            value: _formatInt(total.totalTokens),
                          ),
                          _MetricTile(
                            label: strings.totalRequestsLabel,
                            value: _formatInt(total.requests),
                          ),
                          _MetricTile(
                            label: strings.cacheHitLabel,
                            value: total.cacheHitPercent != null
                                ? '${total.cacheHitPercent}%'
                                : '—',
                          ),
                          if (hasCost)
                            _MetricTile(
                              label: hasUnpricedModels
                                  ? strings.estimatedCostPartialLabel
                                  : strings.estimatedCostLabel,
                              value: '\$${totalCostUsd.toStringAsFixed(3)}',
                            ),
                        ],
                      ),
                      if (hasCost && hasUnpricedModels) ...[
                        const SizedBox(height: 10),
                        Text(
                          strings.estimatedCostPartialNote,
                          style: Theme.of(context)
                              .textTheme
                              .bodySmall
                              ?.copyWith(color: colors.muted),
                        ),
                      ],
                    ],
                  ),
                ),
              ),
              const SizedBox(height: 18),
              Padding(
                padding: const EdgeInsets.only(left: 4, bottom: 8),
                child: Text(
                  strings.usageByModelSection,
                  style: Theme.of(context).textTheme.labelMedium,
                ),
              ),
              if (modelEntries.isEmpty)
                Card(
                  child: Padding(
                    padding: const EdgeInsets.all(16),
                    child: Text(
                      strings.noUsageYet,
                      style: TextStyle(color: colors.muted),
                    ),
                  ),
                )
              else
                Card(
                  clipBehavior: Clip.antiAlias,
                  child: Column(
                    children: [
                      for (var i = 0; i < modelEntries.length; i++) ...[
                        if (i > 0) Divider(color: colors.borderSubtle),
                        ListTile(
                          title: Text(modelEntries[i].key),
                          subtitle: Text(
                            'In ${_formatInt(modelEntries[i].value.inputTokens)} · '
                            'Out ${_formatInt(modelEntries[i].value.outputTokens)}'
                            '${modelEntries[i].value.cacheHitPercent != null ? ' · Cache ${modelEntries[i].value.cacheHitPercent}%' : ''}',
                          ),
                          trailing: Text(
                            _formatInt(modelEntries[i].value.totalTokens),
                            style: Theme.of(context).textTheme.labelLarge,
                          ),
                        ),
                      ],
                    ],
                  ),
                ),
              if (sortedDays.isNotEmpty) ...[
                const SizedBox(height: 18),
                Padding(
                  padding: const EdgeInsets.only(left: 4, bottom: 8),
                  child: Text(
                    strings.usageByDaySection,
                    style: Theme.of(context).textTheme.labelMedium,
                  ),
                ),
                Card(
                  clipBehavior: Clip.antiAlias,
                  child: Column(
                    children: [
                      for (var i = 0; i < sortedDays.take(14).length; i++) ...[
                        if (i > 0) Divider(color: colors.borderSubtle),
                        _DayRow(
                          day: sortedDays[i],
                          models: data.days[sortedDays[i]]!,
                        ),
                      ],
                    ],
                  ),
                ),
              ],
              const SizedBox(height: 22),
              Padding(
                padding: const EdgeInsets.only(left: 4, bottom: 8),
                child: Text(
                  strings.localDataSection,
                  style: Theme.of(context).textTheme.labelMedium,
                ),
              ),
              Card(
                clipBehavior: Clip.antiAlias,
                child: Column(
                  children: [
                    ListTile(
                      leading: Icon(Icons.delete_outline_rounded, color: colors.danger),
                      title: Text(strings.clearConversations),
                      onTap: state.connected
                          ? () => _confirmClear(context, includeMemory: false)
                          : null,
                    ),
                    Divider(color: colors.borderSubtle),
                    ListTile(
                      leading: Icon(Icons.delete_forever_outlined, color: colors.danger),
                      title: Text(strings.clearAllData),
                      onTap: state.connected
                          ? () => _confirmClear(context, includeMemory: true)
                          : null,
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

  Future<void> _confirmClear(
    BuildContext context, {
    required bool includeMemory,
  }) async {
    final strings = AppStrings.of(context);
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (BuildContext dialogContext) => AlertDialog(
        title: Text(
          includeMemory ? strings.clearAllData : strings.clearConversations,
        ),
        content: Text(
          includeMemory
              ? strings.clearAllDataConfirm
              : strings.clearConversationsConfirm,
        ),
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
    if (confirmed == true && context.mounted) {
      final cleared = await runSettingsAction(
        context,
        widget.store,
        () => widget.store.clearData(includeMemory: includeMemory),
        fallbackMessage: strings.clearDataFailed,
        sentinelError: BothyStore.clearDataFailedError,
        localizedSentinelMessage: strings.clearDataFailed,
      );
      if (cleared && context.mounted) {
        ScaffoldMessenger.of(context)
          ..hideCurrentSnackBar()
          ..showSnackBar(SnackBar(content: Text(strings.clearDataSuccess)));
      }
    }
  }
}

class _DayRow extends StatelessWidget {
  const _DayRow({required this.day, required this.models});

  final String day;
  final Map<String, ModelUsage> models;

  @override
  Widget build(BuildContext context) {
    final sum = models.values.fold<ModelUsage>(
      const ModelUsage(),
      (ModelUsage acc, ModelUsage u) => acc + u,
    );
    return ListTile(
      dense: true,
      title: Text(day),
      subtitle: Text('${sum.requests} req'),
      trailing: Text(_formatInt(sum.totalTokens)),
    );
  }
}

class _MetricTile extends StatelessWidget {
  const _MetricTile({required this.label, required this.value});

  final String label;
  final String value;

  @override
  Widget build(BuildContext context) {
    return SizedBox(
      width: 132,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(label, style: Theme.of(context).textTheme.bodySmall),
          const SizedBox(height: 4),
          Text(value, style: Theme.of(context).textTheme.titleLarge),
        ],
      ),
    );
  }
}

String _formatInt(int value) {
  final str = value.toString();
  final buf = StringBuffer();
  for (var i = 0; i < str.length; i++) {
    if (i > 0 && (str.length - i) % 3 == 0) buf.write(',');
    buf.write(str[i]);
  }
  return buf.toString();
}
