import 'dart:async';

import 'package:material_ui/material_ui.dart';

import '../../design/bothy_theme.dart';
import '../../l10n/app_strings.dart';
import '../../protocol/settings_models.dart';
import '../../state/bothy_store.dart';
import 'settings_action_feedback.dart';

/// Memory management screen (`memory/read`, `memory/setEnabled`, `memory/write`, `memory/delete`, `memory/clear`).
class MemoryScreen extends StatefulWidget {
  const MemoryScreen({super.key, required this.store});

  final BothyStore store;

  @override
  State<MemoryScreen> createState() => _MemoryScreenState();
}

class _MemoryScreenState extends State<MemoryScreen> {
  @override
  void initState() {
    super.initState();
    unawaited(widget.store.refreshMemory());
  }

  BothyStore get store => widget.store;

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    final strings = AppStrings.of(context);

    return SettingsRouteScope(
      builder: (BuildContext context) => AnimatedBuilder(
        animation: store,
        builder: (BuildContext context, Widget? _) {
          final state = store.state;
          final memory = state.memory;

        final grouped = <MemoryCategory, List<UserMemory>>{};
        for (final item in memory.memories) {
          grouped.putIfAbsent(item.category, () => <UserMemory>[]).add(item);
        }

        return Scaffold(
          appBar: AppBar(
            title: Text(strings.settingsMemoryTitle),
            actions: [
              if (memory.memories.isNotEmpty)
                IconButton(
                  icon: const Icon(Icons.delete_sweep_outlined),
                  tooltip: strings.clearAllMemories,
                  onPressed: state.connected
                      ? () => _confirmClearAll(context)
                      : null,
                ),
              IconButton(
                icon: const Icon(Icons.add_rounded),
                tooltip: strings.addMemory,
                onPressed: state.connected
                    ? () => _openMemoryDialog(context)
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
              Card(
                child: SwitchListTile(
                  title: Text(strings.memoryMasterToggle),
                  subtitle: Text(strings.memoryMasterSubtitle),
                  value: memory.enabled,
                  onChanged: state.connected
                      ? (bool on) => unawaited(
                            runSettingsAction(
                              context,
                              store,
                              () => store.setMemoryEnabled(on: on),
                            ),
                          )
                      : null,
                ),
              ),
              const SizedBox(height: 16),
              if (memory.memories.isEmpty)
                Card(
                  child: Padding(
                    padding: const EdgeInsets.all(20),
                    child: Center(
                      child: Text(
                        strings.noMemories,
                        style: TextStyle(color: colors.muted),
                      ),
                    ),
                  ),
                )
              else
                for (final cat in MemoryCategory.values)
                  if (grouped.containsKey(cat)) ...[
                    Padding(
                      padding: const EdgeInsets.only(left: 4, top: 6, bottom: 8),
                      child: Text(
                        strings.memoryCategoryName(cat),
                        style: Theme.of(context).textTheme.labelMedium,
                      ),
                    ),
                    Card(
                      clipBehavior: Clip.antiAlias,
                      child: Column(
                        children: [
                          for (var i = 0; i < grouped[cat]!.length; i++) ...[
                            if (i > 0) Divider(color: colors.borderSubtle),
                            ListTile(
                              title: Text(grouped[cat]![i].content),
                              onTap: state.connected
                                  ? () => _openMemoryDialog(
                                        context,
                                        existing: grouped[cat]![i],
                                      )
                                  : null,
                              trailing: IconButton(
                                icon: Icon(
                                  Icons.delete_outline_rounded,
                                  color: colors.muted,
                                ),
                                tooltip: strings.delete,
                                onPressed: state.connected
                                    ? () => unawaited(
                                          runSettingsAction(
                                            context,
                                            store,
                                            () => store.deleteMemory(
                                              grouped[cat]![i].id,
                                            ),
                                          ),
                                        )
                                    : null,
                              ),
                            ),
                          ],
                        ],
                      ),
                    ),
                    const SizedBox(height: 12),
                  ],
            ],
          ),
        );
        },
      ),
    );
  }

  Future<void> _openMemoryDialog(
    BuildContext context, {
    UserMemory? existing,
  }) async {
    await showDialog<bool>(
      context: context,
      builder: (BuildContext _) => _MemoryEditorDialog(
        store: store,
        existing: existing,
      ),
    );
  }

  Future<void> _confirmClearAll(BuildContext context) async {
    final strings = AppStrings.of(context);
    final ok = await showDialog<bool>(
      context: context,
      builder: (BuildContext dialogContext) => AlertDialog(
        title: Text(strings.clearAllMemories),
        content: Text(strings.clearMemoryConfirm),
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
            child: Text(strings.delete),
          ),
        ],
      ),
    );
    if (ok == true && context.mounted) {
      await runSettingsAction(
        context,
        store,
        store.clearMemory,
        fallbackMessage: strings.clearMemoryFailed,
        sentinelError: BothyStore.clearMemoryFailedError,
        localizedSentinelMessage: strings.clearMemoryFailed,
      );
    }
  }
}

class _MemoryEditorDialog extends StatefulWidget {
  const _MemoryEditorDialog({required this.store, this.existing});

  final BothyStore store;
  final UserMemory? existing;

  @override
  State<_MemoryEditorDialog> createState() => _MemoryEditorDialogState();
}

class _MemoryEditorDialogState extends State<_MemoryEditorDialog> {
  late MemoryCategory _category;
  late final TextEditingController _contentCtrl;
  bool _saving = false;
  String? _errorMessage;

  @override
  void initState() {
    super.initState();
    _category = widget.existing?.category ?? MemoryCategory.other;
    _contentCtrl = TextEditingController(text: widget.existing?.content ?? '');
  }

  @override
  void dispose() {
    _contentCtrl.dispose();
    super.dispose();
  }

  Future<void> _save() async {
    final strings = AppStrings.of(context);
    final content = _contentCtrl.text.trim();
    if (content.isEmpty) {
      setState(() => _errorMessage = strings.fieldRequiredError);
      return;
    }
    setState(() {
      _saving = true;
      _errorMessage = null;
    });
    try {
      final scoped = await widget.store.runScopedAction<MemoryWriteResult>(
        () => widget.store.writeMemory(
          category: _category,
          content: content,
          id: widget.existing?.id,
        ),
      );
      if (!mounted) return;
      final res = scoped.value;
      if (res.saved) {
        Navigator.of(context).pop(true);
      } else {
        setState(
          () => _errorMessage =
              res.refusal?.describe() ??
              scoped.error ??
              strings.connectionFailed,
        );
      }
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    final strings = AppStrings.of(context);
    return AlertDialog(
      title: Text(
        widget.existing == null ? strings.addMemory : strings.editMemory,
      ),
      content: SizedBox(
        width: 340,
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            DropdownButtonFormField<MemoryCategory>(
              initialValue: _category,
              decoration: InputDecoration(
                labelText: strings.memoryCategoryLabel,
              ),
              items: MemoryCategory.values
                  .map(
                    (MemoryCategory cat) => DropdownMenuItem<MemoryCategory>(
                      value: cat,
                      child: Text(strings.memoryCategoryName(cat)),
                    ),
                  )
                  .toList(),
              onChanged: _saving
                  ? null
                  : (MemoryCategory? next) {
                      if (next != null) setState(() => _category = next);
                    },
            ),
            const SizedBox(height: 12),
            TextField(
              controller: _contentCtrl,
              enabled: !_saving,
              maxLength: 100,
              maxLines: 3,
              decoration: InputDecoration(
                labelText: strings.memoryContentLabel,
              ),
            ),
            if (_errorMessage != null) ...[
              const SizedBox(height: 8),
              Text(
                _errorMessage!,
                style: Theme.of(context)
                    .textTheme
                    .bodySmall
                    ?.copyWith(color: colors.danger),
              ),
            ],
          ],
        ),
      ),
      actions: [
        TextButton(
          onPressed: _saving ? null : () => Navigator.of(context).pop(false),
          child: Text(strings.cancel),
        ),
        FilledButton(
          onPressed: _saving ? null : _save,
          child: Text(strings.save),
        ),
      ],
    );
  }
}
