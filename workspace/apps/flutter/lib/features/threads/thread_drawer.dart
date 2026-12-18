import 'package:material_ui/material_ui.dart';

import '../../design/bothy_theme.dart';
import '../../l10n/app_strings.dart';
import '../../protocol/models.dart';
import '../../state/bothy_state.dart';

/// Date-grouped navigation drawer for threads plus quick Settings & Usage links.
class ThreadDrawer extends StatelessWidget {
  const ThreadDrawer({
    super.key,
    required this.state,
    required this.onNewChat,
    required this.onSelectThread,
    required this.onDeleteThread,
    required this.onOpenUsage,
    required this.onOpenSettings,
  });

  final BothyState state;
  final VoidCallback onNewChat;
  final ValueChanged<String> onSelectThread;
  final ValueChanged<String> onDeleteThread;
  final VoidCallback onOpenUsage;
  final VoidCallback onOpenSettings;

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    final strings = AppStrings.of(context);
    final groups = _groupByDate(state.sessions, strings);

    return Drawer(
      child: SafeArea(
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Padding(
              padding: const EdgeInsets.fromLTRB(16, 14, 12, 10),
              child: Row(
                children: [
                  Expanded(
                    child: Text(
                      strings.threadsTitle,
                      style: Theme.of(context).textTheme.titleMedium,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                    ),
                  ),
                  const SizedBox(width: 8),
                  FilledButton.tonalIcon(
                    style: FilledButton.styleFrom(
                      padding: const EdgeInsets.symmetric(
                        horizontal: 10,
                        vertical: 6,
                      ),
                      visualDensity: VisualDensity.compact,
                    ),
                    onPressed: state.connected
                        ? () {
                            Navigator.of(context).pop();
                            onNewChat();
                          }
                        : null,
                    icon: const Icon(Icons.add_rounded, size: 16),
                    label: Text(strings.newChat),
                  ),
                ],
              ),
            ),
            Divider(color: colors.borderSubtle),
            Expanded(
              child: state.sessions.isEmpty
                  ? Center(
                      child: Padding(
                        padding: const EdgeInsets.all(24),
                        child: Text(
                          state.sessionsLoading
                              ? strings.loading
                              : strings.noThreads,
                          style: TextStyle(color: colors.muted),
                        ),
                      ),
                    )
                  : ListView(
                      padding: const EdgeInsets.symmetric(
                        horizontal: 10,
                        vertical: 8,
                      ),
                      children: [
                        for (final group in groups) ...[
                          Padding(
                            padding: const EdgeInsets.fromLTRB(10, 10, 10, 4),
                            child: Text(
                              group.label,
                              style: Theme.of(context).textTheme.labelSmall,
                            ),
                          ),
                          for (final thread in group.threads)
                            _ThreadTile(
                              thread: thread,
                              selected: thread.sessionId == state.focusedSessionId,
                              running: state.isThreadRunning(thread.sessionId),
                              hasApproval:
                                  state.threadHasPendingApproval(thread.sessionId),
                              onTap: () {
                                Navigator.of(context).pop();
                                onSelectThread(thread.sessionId);
                              },
                              onDelete: () =>
                                  _confirmDelete(context, thread, strings),
                            ),
                        ],
                      ],
                    ),
            ),
            Divider(color: colors.borderSubtle),
            ListTile(
              leading: Icon(Icons.bar_chart_rounded, color: colors.muted),
              title: Text(strings.settingsUsageTitle),
              onTap: () {
                Navigator.of(context).pop();
                onOpenUsage();
              },
            ),
            ListTile(
              leading: Icon(Icons.settings_outlined, color: colors.muted),
              title: Text(strings.settings),
              onTap: () {
                Navigator.of(context).pop();
                onOpenSettings();
              },
            ),
          ],
        ),
      ),
    );
  }

  Future<void> _confirmDelete(
    BuildContext context,
    SessionSummary thread,
    AppStrings strings,
  ) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (BuildContext dialogContext) {
        return AlertDialog(
          title: Text(strings.deleteThreadTitle),
          content: Text(strings.deleteThreadBody),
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
        );
      },
    );
    if (confirmed == true) {
      onDeleteThread(thread.sessionId);
    }
  }
}

class _ThreadTile extends StatelessWidget {
  const _ThreadTile({
    required this.thread,
    required this.selected,
    required this.running,
    required this.hasApproval,
    required this.onTap,
    required this.onDelete,
  });

  final SessionSummary thread;
  final bool selected;
  final bool running;
  final bool hasApproval;
  final VoidCallback onTap;
  final VoidCallback onDelete;

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    final strings = AppStrings.of(context);
    final title = _displayTitle(thread.title, strings);

    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 2),
      child: ListTile(
        dense: true,
        tileColor: selected ? colors.accentSoft : null,
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(12)),
        onTap: onTap,
        leading: hasApproval
            ? Icon(Icons.circle, size: 10, color: colors.activity)
            : running
                ? SizedBox(
                    width: 14,
                    height: 14,
                    child: CircularProgressIndicator(
                      strokeWidth: 2,
                      color: colors.accent,
                    ),
                  )
                : Icon(
                    Icons.chat_bubble_outline_rounded,
                    size: 16,
                    color: selected ? colors.accent : colors.muted,
                  ),
        title: Text(
          title,
          maxLines: 1,
          overflow: TextOverflow.ellipsis,
          style: Theme.of(context).textTheme.bodyMedium?.copyWith(
                fontWeight: selected ? FontWeight.w600 : FontWeight.normal,
              ),
        ),
        trailing: IconButton(
          icon: Icon(Icons.delete_outline_rounded, size: 18, color: colors.muted),
          tooltip: strings.delete,
          onPressed: onDelete,
        ),
      ),
    );
  }

  String _displayTitle(String raw, AppStrings strings) {
    final trimmed = raw.trim();
    if (trimmed.isEmpty ||
        trimmed == 'New session' ||
        trimmed == 'Debug session') {
      return strings.untitledThread;
    }
    return trimmed;
  }
}

class _ThreadGroup {
  const _ThreadGroup(this.label, this.threads);

  final String label;
  final List<SessionSummary> threads;
}

List<_ThreadGroup> _groupByDate(
  List<SessionSummary> threads,
  AppStrings strings,
) {
  final now = DateTime.now();
  final todayStart = DateTime(now.year, now.month, now.day);
  final yesterdayStart = todayStart.subtract(const Duration(days: 1));
  final weekStart = todayStart.subtract(const Duration(days: 7));

  final today = <SessionSummary>[];
  final yesterday = <SessionSummary>[];
  final last7 = <SessionSummary>[];
  final older = <SessionSummary>[];

  for (final thread in threads) {
    final dt = DateTime.fromMillisecondsSinceEpoch(thread.updatedAtEpochMillis);
    if (!dt.isBefore(todayStart)) {
      today.add(thread);
    } else if (!dt.isBefore(yesterdayStart)) {
      yesterday.add(thread);
    } else if (!dt.isBefore(weekStart)) {
      last7.add(thread);
    } else {
      older.add(thread);
    }
  }

  return <_ThreadGroup>[
    if (today.isNotEmpty) _ThreadGroup(strings.groupToday, today),
    if (yesterday.isNotEmpty) _ThreadGroup(strings.groupYesterday, yesterday),
    if (last7.isNotEmpty) _ThreadGroup(strings.groupLast7Days, last7),
    if (older.isNotEmpty) _ThreadGroup(strings.groupOlder, older),
  ];
}
