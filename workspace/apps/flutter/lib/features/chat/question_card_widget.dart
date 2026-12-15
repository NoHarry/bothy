import 'package:material_ui/material_ui.dart';

import '../../design/bothy_theme.dart';
import '../../l10n/app_strings.dart';
import '../../protocol/models.dart';

/// Displays active or late-answerable `QuestionCards` projected from trajectory records.
class QuestionCardsWidget extends StatelessWidget {
  const QuestionCardsWidget({
    super.key,
    required this.entries,
    required this.onAnswer,
  });

  final List<QuestionCardEntry> entries;
  final Future<bool> Function(UserQuestion question, String answer) onAnswer;

  @override
  Widget build(BuildContext context) {
    if (entries.isEmpty) return const SizedBox.shrink();
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        for (var i = 0; i < entries.length; i++) ...[
          if (i > 0) const SizedBox(height: 10),
          _SingleQuestionCard(
            key: ValueKey<String>(
              '${entries[i].question.sessionId}:${entries[i].question.runId}:${entries[i].question.id}',
            ),
            entry: entries[i],
            onAnswer: onAnswer,
          ),
        ],
      ],
    );
  }
}

class _SingleQuestionCard extends StatefulWidget {
  const _SingleQuestionCard({
    super.key,
    required this.entry,
    required this.onAnswer,
  });

  final QuestionCardEntry entry;
  final Future<bool> Function(UserQuestion question, String answer) onAnswer;

  @override
  State<_SingleQuestionCard> createState() => _SingleQuestionCardState();
}

class _SingleQuestionCardState extends State<_SingleQuestionCard> {
  final TextEditingController _controller = TextEditingController();
  bool _submitting = false;

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  Future<void> _submit(String text) async {
    final trimmed = text.trim();
    if (trimmed.isEmpty || _submitting) return;
    setState(() => _submitting = true);
    try {
      final ok = await widget.onAnswer(widget.entry.question, trimmed);
      if (!mounted) return;
      if (ok && _controller.text.trim() == trimmed) {
        _controller.clear();
      }
    } finally {
      if (mounted) setState(() => _submitting = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    final strings = AppStrings.of(context);
    final question = widget.entry.question;
    final mode = widget.entry.mode;

    return Card(
      color: colors.elevated,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(16),
        side: BorderSide(
          color: mode == QuestionAnswerMode.none ? colors.border : colors.accent,
        ),
      ),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(Icons.help_outline_rounded, size: 18, color: colors.accent),
                const SizedBox(width: 8),
                Expanded(
                  child: Text(
                    question.title,
                    style: Theme.of(context).textTheme.bodyLarge?.copyWith(
                          fontWeight: FontWeight.w600,
                        ),
                  ),
                ),
              ],
            ),
            const SizedBox(height: 6),
            if (mode != QuestionAnswerMode.none) ...[
              Text(
                mode == QuestionAnswerMode.active
                    ? strings.questionRunningHint
                    : strings.questionEndedHint,
                style: Theme.of(context).textTheme.bodySmall,
              ),
              if (question.options.isNotEmpty) ...[
                const SizedBox(height: 10),
                Wrap(
                  spacing: 8,
                  runSpacing: 8,
                  children: question.options
                      .map(
                        (String option) => ActionChip(
                          label: Text(option),
                          backgroundColor: colors.accentSoft,
                          side: BorderSide(color: colors.border),
                          onPressed: _submitting ? null : () => _submit(option),
                        ),
                      )
                      .toList(),
                ),
              ],
              const SizedBox(height: 10),
              Row(
                children: [
                  Expanded(
                    child: TextField(
                      controller: _controller,
                      enabled: !_submitting,
                      decoration: InputDecoration(
                        hintText: strings.questionInputLabel,
                        isDense: true,
                      ),
                      onSubmitted: _submit,
                    ),
                  ),
                  const SizedBox(width: 8),
                  FilledButton(
                    onPressed: _submitting
                        ? null
                        : () => _submit(_controller.text),
                    child: Text(strings.questionSubmit),
                  ),
                ],
              ),
            ] else
              Text(
                question.state == 'ANSWERED' ||
                        question.state == 'ANSWER_RECEIVED'
                    ? strings.questionAnswered
                    : strings.questionClosed,
                style: TextStyle(color: colors.muted, fontSize: 13),
              ),
          ],
        ),
      ),
    );
  }
}
