import 'package:material_ui/material_ui.dart';

import '../../design/bothy_theme.dart';
import '../../l10n/app_strings.dart';
import '../../protocol/settings_models.dart';
import '../../state/bothy_store.dart';

/// Memory management screen (`memory/setEnabled`, `memory/write`, `memory/delete`, `memory/clear`).
class MemoryScreen extends StatelessWidget {
  const MemoryScreen({super.key, required this.store});

  final BothyStore store;

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    final strings = AppStrings.of(context);

    return AnimatedBuilder(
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
                      ? (bool on) => store.setMemoryEnabled(on: on)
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
                                    ? () => store.deleteMemory(grouped[cat]![i].id)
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
    );
  }

  Future<void> _openMemoryDialog(
    BuildContext context, {
    UserMemory? existing,
  }) async {
    final strings = AppStrings.of(context);
    var category = existing?.category ?? MemoryCategory.other;
    final contentCtrl = TextEditingController(text: existing?.content ?? '');

    final submitted = await showDialog<bool>(
      context: context,
      builder: (BuildContext dialogContext) {
        return StatefulBuilder(
          builder: (BuildContext context, StateSetter setLocalState) {
            return AlertDialog(
              title: Text(
                existing == null ? strings.addMemory : strings.editMemory,
              ),
              content: SizedBox(
                width: 340,
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    DropdownButtonFormField<MemoryCategory>(
                      initialValue: category,
                      decoration: InputDecoration(
                        labelText: strings.memoryCategoryLabel,
                      ),
                      items: MemoryCategory.values
                          .map(
                            (MemoryCategory cat) =>
                                DropdownMenuItem<MemoryCategory>(
                              value: cat,
                              child: Text(strings.memoryCategoryName(cat)),
                            ),
                          )
                          .toList(),
                      onChanged: (MemoryCategory? next) {
                        if (next != null) setLocalState(() => category = next);
                      },
                    ),
                    const SizedBox(height: 12),
                    TextField(
                      controller: contentCtrl,
                      maxLength: 100,
                      maxLines: 3,
                      decoration: InputDecoration(
                        labelText: strings.memoryContentLabel,
                      ),
                    ),
                  ],
                ),
              ),
              actions: [
                TextButton(
                  onPressed: () => Navigator.of(dialogContext).pop(false),
                  child: Text(strings.cancel),
                ),
                FilledButton(
                  onPressed: () => Navigator.of(dialogContext).pop(true),
                  child: Text(strings.save),
                ),
              ],
            );
          },
        );
      },
    );

    if (submitted == true && contentCtrl.text.trim().isNotEmpty) {
      final res = await store.writeMemory(
        category: category,
        content: contentCtrl.text.trim(),
        id: existing?.id,
      );
      if (!res.saved && res.refusal != null && context.mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text(res.refusal!.describe())),
        );
      }
    }
    contentCtrl.dispose();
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
    if (ok == true) {
      await store.clearMemory();
    }
  }
}
