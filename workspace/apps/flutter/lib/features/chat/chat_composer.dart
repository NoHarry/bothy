import 'package:material_ui/material_ui.dart';

import '../../design/bothy_theme.dart';
import '../../l10n/app_strings.dart';
import '../../protocol/models.dart';

/// Bottom message composer switching cleanly between Send (idle) and Steer + Stop (running).
class ChatComposer extends StatefulWidget {
  const ChatComposer({
    super.key,
    required this.connected,
    required this.isRunning,
    required this.activity,
    required this.activityTool,
    required this.contextUsage,
    required this.onSend,
    required this.onSteer,
    required this.onInterrupt,
  });

  final bool connected;
  final bool isRunning;
  final RunActivity activity;
  final String activityTool;
  final ContextUsage contextUsage;
  final Future<bool> Function(String text) onSend;
  final Future<bool> Function(String text) onSteer;
  final Future<void> Function() onInterrupt;

  @override
  State<ChatComposer> createState() => _ChatComposerState();
}

class _ChatComposerState extends State<ChatComposer> {
  final TextEditingController _controller = TextEditingController();
  bool _hasText = false;
  bool _submitting = false;

  @override
  void initState() {
    super.initState();
    _controller.addListener(_onTextChanged);
  }

  @override
  void dispose() {
    _controller.removeListener(_onTextChanged);
    _controller.dispose();
    super.dispose();
  }

  void _onTextChanged() {
    final nonEmpty = _controller.text.trim().isNotEmpty;
    if (nonEmpty != _hasText) {
      setState(() => _hasText = nonEmpty);
    }
  }

  Future<void> _submit() async {
    final text = _controller.text.trim();
    if (text.isEmpty || !widget.connected || _submitting) return;
    setState(() => _submitting = true);
    try {
      final ok = widget.isRunning
          ? await widget.onSteer(text)
          : await widget.onSend(text);
      if (ok && mounted && _controller.text.trim() == text) {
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
    final statusText = widget.isRunning
        ? strings.activityLabel(widget.activity, widget.activityTool)
        : '';
    final contextPercent = widget.contextUsage.percentText;

    return Container(
      decoration: BoxDecoration(
        color: colors.bg,
        border: Border(top: BorderSide(color: colors.borderSubtle)),
      ),
      padding: EdgeInsets.fromLTRB(
        16,
        8,
        16,
        12 + MediaQuery.viewPaddingOf(context).bottom,
      ),
      child: Column(
        mainAxisSize: MainAxisSize.min,
        children: [
          if (statusText.isNotEmpty || contextPercent != null)
            Padding(
              padding: const EdgeInsets.only(bottom: 8),
              child: Row(
                children: [
                  if (statusText.isNotEmpty) ...[
                    SizedBox(
                      width: 12,
                      height: 12,
                      child: CircularProgressIndicator(
                        strokeWidth: 2,
                        color: colors.activity,
                      ),
                    ),
                    const SizedBox(width: 8),
                    Expanded(
                      child: Text(
                        statusText,
                        style: Theme.of(context).textTheme.bodySmall?.copyWith(
                              color: colors.activity,
                              fontWeight: FontWeight.w500,
                            ),
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                      ),
                    ),
                  ] else
                    const Spacer(),
                  if (contextPercent != null)
                    Container(
                      padding: const EdgeInsets.symmetric(
                        horizontal: 8,
                        vertical: 2,
                      ),
                      decoration: BoxDecoration(
                        color: colors.panel,
                        borderRadius: BorderRadius.circular(10),
                        border: Border.all(color: colors.borderSubtle),
                      ),
                      child: Text(
                        '${strings.contextUsageLabel} $contextPercent',
                        style: Theme.of(context).textTheme.labelSmall,
                      ),
                    ),
                ],
              ),
            ),
          Row(
            crossAxisAlignment: CrossAxisAlignment.end,
            children: [
              Expanded(
                child: TextField(
                  controller: _controller,
                  enabled: widget.connected,
                  minLines: 1,
                  maxLines: 5,
                  textInputAction: TextInputAction.newline,
                  decoration: InputDecoration(
                    hintText: widget.isRunning
                        ? strings.composerSteerHint
                        : strings.composerHint,
                  ),
                ),
              ),
              const SizedBox(width: 8),
              if (widget.isRunning && _hasText)
                IconButton.filled(
                  onPressed: widget.connected && !_submitting ? _submit : null,
                  tooltip: strings.steer,
                  style: IconButton.styleFrom(
                    backgroundColor: colors.activity,
                    foregroundColor: colors.isDark
                        ? const Color(0xFF2D1600)
                        : Colors.white,
                  ),
                  icon: const Icon(Icons.alt_route_rounded),
                )
              else if (widget.isRunning)
                IconButton.filled(
                  onPressed: widget.connected ? widget.onInterrupt : null,
                  tooltip: strings.stop,
                  style: IconButton.styleFrom(
                    backgroundColor: colors.danger,
                    foregroundColor: colors.isDark
                        ? const Color(0xFF410002)
                        : Colors.white,
                  ),
                  icon: const Icon(Icons.stop_rounded),
                )
              else
                IconButton.filled(
                  onPressed:
                      widget.connected && _hasText && !_submitting ? _submit : null,
                  tooltip: strings.send,
                  icon: const Icon(Icons.arrow_upward_rounded),
                ),
              if (widget.isRunning && _hasText) ...[
                const SizedBox(width: 6),
                IconButton.outlined(
                  onPressed: widget.connected ? widget.onInterrupt : null,
                  tooltip: strings.stop,
                  icon: Icon(Icons.stop_rounded, color: colors.danger),
                ),
              ],
            ],
          ),
        ],
      ),
    );
  }
}
