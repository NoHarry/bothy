import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';

import '../../design/bothy_theme.dart';
import '../../l10n/app_strings.dart';
import '../../protocol/models.dart';
import '../../state/bothy_store.dart';

/// Safe zero-network, zero-script inline card & full-screen viewer for `show_html` pages.
///
/// Loads page HTML via `pages/read` and renders a clean read-only semantic preview
/// (stripping scripts, styles, iframes, and external links) plus a formatted HTML source tab.
class DrawnPageCard extends StatefulWidget {
  const DrawnPageCard({
    super.key,
    required this.store,
    required this.page,
  });

  final BothyStore store;
  final ShownPage page;

  @override
  State<DrawnPageCard> createState() => _DrawnPageCardState();
}

class _DrawnPageCardState extends State<DrawnPageCard> {
  late Future<String?> _future;
  int _loadedDataEpoch = -1;
  int _loadedGeneration = -1;
  bool _loadedWhileConnected = false;
  int _loadToken = 0;

  @override
  void initState() {
    super.initState();
    _syncLoad(force: true);
    widget.store.addListener(_onStoreChanged);
  }

  @override
  void didUpdateWidget(covariant DrawnPageCard oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (!identical(oldWidget.store, widget.store)) {
      oldWidget.store.removeListener(_onStoreChanged);
      widget.store.addListener(_onStoreChanged);
    }
    final targetChanged = oldWidget.page.reference != widget.page.reference ||
        !identical(oldWidget.store, widget.store);
    _syncLoad(force: targetChanged);
  }

  @override
  void dispose() {
    widget.store.removeListener(_onStoreChanged);
    super.dispose();
  }

  bool _syncLoad({bool force = false}) {
    final connected = widget.store.state.connected;
    final gen = widget.store.connectionGeneration;
    final epoch = widget.store.dataEpoch;
    final invalidated =
        force || gen != _loadedGeneration || epoch != _loadedDataEpoch;
    final connectionChanged = connected != _loadedWhileConnected;
    if (!invalidated && !connectionChanged) return false;

    _loadedGeneration = gen;
    _loadedDataEpoch = epoch;
    _loadedWhileConnected = connected;
    _loadToken++;
    _future = connected
        ? widget.store.loadPageHtml(widget.page.reference)
        : Future<String?>.value(null);
    return true;
  }

  void _onStoreChanged() {
    if (!mounted) return;
    if (_syncLoad()) {
      setState(() {});
    }
  }

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    final strings = AppStrings.of(context);
    final title = widget.page.title.isNotEmpty
        ? widget.page.title
        : widget.page.reference.split('/').last;

    return Card(
      child: FutureBuilder<String?>(
        key: ValueKey<String>(
          '${widget.page.reference}|$_loadedGeneration|$_loadedDataEpoch|$_loadToken',
        ),
        future: _future,
        builder: (BuildContext context, AsyncSnapshot<String?> snapshot) {
          final isDone = snapshot.connectionState == ConnectionState.done;
          final html = isDone ? snapshot.data : null;
          final loading = !isDone;
          final blocks = html == null || html.isEmpty
              ? const <_HtmlBlock>[]
              : _extractSafeBlocks(html);

          return Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Padding(
                padding: const EdgeInsets.fromLTRB(16, 10, 8, 10),
                child: Row(
                  children: [
                    Icon(Icons.web_asset_rounded, size: 18, color: colors.accent),
                    const SizedBox(width: 8),
                    Expanded(
                      child: Text(
                        title,
                        style: Theme.of(context).textTheme.bodyMedium?.copyWith(
                              fontWeight: FontWeight.w600,
                            ),
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                      ),
                    ),
                    if (isDone && html != null && html.isNotEmpty)
                      IconButton(
                        icon: Icon(Icons.open_in_full_rounded, size: 18, color: colors.muted),
                        tooltip: strings.openPageViewer,
                        onPressed: () => _openFullViewer(context, title, html, blocks),
                      ),
                  ],
                ),
              ),
              Divider(height: 1, color: colors.borderSubtle),
              if (loading)
                Padding(
                  padding: const EdgeInsets.all(16),
                  child: Row(
                    children: [
                      const SizedBox(
                        width: 16,
                        height: 16,
                        child: CircularProgressIndicator(strokeWidth: 2),
                      ),
                      const SizedBox(width: 10),
                      Text(strings.loading, style: TextStyle(color: colors.muted)),
                    ],
                  ),
                )
              else if (html == null || html.isEmpty)
                Padding(
                  padding: const EdgeInsets.all(16),
                  child: Text(
                    strings.pageUnavailable,
                    style: TextStyle(color: colors.muted),
                  ),
                )
              else
                Padding(
                  padding: const EdgeInsets.all(14),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      ...blocks.take(6).map((_HtmlBlock b) => _BlockTile(block: b)),
                      if (blocks.length > 6)
                        Padding(
                          padding: const EdgeInsets.only(top: 6),
                          child: TextButton(
                            onPressed: () =>
                                _openFullViewer(context, title, html, blocks),
                            child: Text(strings.openPageViewer),
                          ),
                        ),
                    ],
                  ),
                ),
            ],
          );
        },
      ),
    );
  }

  Future<void> _openFullViewer(
    BuildContext context,
    String title,
    String html,
    List<_HtmlBlock> blocks,
  ) {
    final strings = AppStrings.of(context);
    final colors = BothyColors.of(context);
    return showDialog<void>(
      context: context,
      builder: (BuildContext dialogContext) {
        return Dialog.fullscreen(
          child: DefaultTabController(
            length: 2,
            child: Scaffold(
              appBar: AppBar(
                title: Text(title),
                leading: IconButton(
                  icon: const Icon(Icons.close),
                  tooltip: strings.close,
                  onPressed: () => Navigator.of(dialogContext).pop(),
                ),
                actions: [
                  IconButton(
                    icon: const Icon(Icons.copy_rounded),
                    tooltip: strings.copy,
                    onPressed: () async {
                      await Clipboard.setData(ClipboardData(text: html));
                      if (!dialogContext.mounted) return;
                      ScaffoldMessenger.of(dialogContext).showSnackBar(
                        SnackBar(content: Text(strings.copied)),
                      );
                    },
                  ),
                ],
                bottom: TabBar(
                  tabs: [
                    Tab(text: strings.previewTab),
                    Tab(text: strings.htmlSourceTab),
                  ],
                ),
              ),
              body: TabBarView(
                children: [
                  ListView.separated(
                    padding: const EdgeInsets.all(18),
                    itemCount: blocks.length,
                    separatorBuilder: (_, _) => const SizedBox(height: 8),
                    itemBuilder: (_, int index) => _BlockTile(block: blocks[index]),
                  ),
                  SingleChildScrollView(
                    padding: const EdgeInsets.all(16),
                    child: Container(
                      padding: const EdgeInsets.all(14),
                      decoration: BoxDecoration(
                        color: colors.codeBg,
                        borderRadius: BorderRadius.circular(12),
                        border: Border.all(color: colors.border),
                      ),
                      child: SelectableText(
                        html,
                        style: const TextStyle(
                          fontFamily: 'monospace',
                          fontSize: 12,
                          height: 1.45,
                        ),
                      ),
                    ),
                  ),
                ],
              ),
            ),
          ),
        );
      },
    );
  }
}

enum _BlockKind { heading, bullet, row, paragraph }

class _HtmlBlock {
  const _HtmlBlock(this.kind, this.text);

  final _BlockKind kind;
  final String text;
}

class _BlockTile extends StatelessWidget {
  const _BlockTile({required this.block});

  final _HtmlBlock block;

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    final textTheme = Theme.of(context).textTheme;
    return switch (block.kind) {
      _BlockKind.heading => Padding(
          padding: const EdgeInsets.only(bottom: 4),
          child: Text(
            block.text,
            style: textTheme.titleMedium?.copyWith(fontSize: 16),
          ),
        ),
      _BlockKind.bullet => Padding(
          padding: const EdgeInsets.only(bottom: 4),
          child: Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text('• ', style: TextStyle(color: colors.accent, fontWeight: FontWeight.w700)),
              Expanded(child: Text(block.text, style: textTheme.bodyMedium)),
            ],
          ),
        ),
      _BlockKind.row => Container(
          margin: const EdgeInsets.only(bottom: 4),
          padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
          decoration: BoxDecoration(
            color: colors.panel,
            borderRadius: BorderRadius.circular(8),
          ),
          child: Text(block.text, style: textTheme.bodySmall?.copyWith(color: colors.text)),
        ),
      _BlockKind.paragraph => Padding(
          padding: const EdgeInsets.only(bottom: 6),
          child: SelectableText(block.text, style: textTheme.bodyMedium),
        ),
    };
  }
}

/// Extracts readable blocks from untrusted HTML without running scripts or loading remote resources.
List<_HtmlBlock> _extractSafeBlocks(String rawHtml) {
  final cleaned = rawHtml
      .replaceAll(RegExp(r'<script\b[^>]*>[\s\S]*?</script>', caseSensitive: false), ' ')
      .replaceAll(RegExp(r'<style\b[^>]*>[\s\S]*?</style>', caseSensitive: false), ' ')
      .replaceAll(RegExp(r'<iframe\b[^>]*>[\s\S]*?</iframe>', caseSensitive: false), ' ')
      .replaceAll(RegExp(r'<!--[\s\S]*?-->'), ' ');

  final blocks = <_HtmlBlock>[];
  final blockRegex = RegExp(
    r'<(h[1-6]|li|tr|p|div|section)[^>]*>([\s\S]*?)</\1>',
    caseSensitive: false,
  );
  for (final match in blockRegex.allMatches(cleaned)) {
    final tag = match.group(1)!.toLowerCase();
    final inner = match.group(2)!;
    // Skip container tags that wrap other block elements so we don't duplicate text.
    if ((tag == 'div' || tag == 'section') &&
        RegExp(r'<(h[1-6]|li|tr|p|div|section)\b', caseSensitive: false).hasMatch(inner)) {
      continue;
    }
    final text = _stripTagsAndEntities(inner);
    if (text.isEmpty) continue;
    final kind = tag.startsWith('h')
        ? _BlockKind.heading
        : tag == 'li'
            ? _BlockKind.bullet
            : tag == 'tr'
                ? _BlockKind.row
                : _BlockKind.paragraph;
    blocks.add(_HtmlBlock(kind, text));
  }

  if (blocks.isEmpty) {
    final plain = _stripTagsAndEntities(cleaned);
    if (plain.isNotEmpty) blocks.add(_HtmlBlock(_BlockKind.paragraph, plain));
  }
  return blocks;
}

String _stripTagsAndEntities(String input) {
  return input
      .replaceAll(RegExp(r'<br\s*/?>', caseSensitive: false), '\n')
      .replaceAll(RegExp(r'</t[dh]>', caseSensitive: false), '  |  ')
      .replaceAll(RegExp(r'<[^>]+>'), ' ')
      .replaceAll('&nbsp;', ' ')
      .replaceAll('&amp;', '&')
      .replaceAll('&lt;', '<')
      .replaceAll('&gt;', '>')
      .replaceAll('&quot;', '"')
      .replaceAll('&#39;', "'")
      .replaceAll(RegExp(r'[ \t]+'), ' ')
      .replaceAll(RegExp(r'\s*\|\s*$'), '')
      .trim();
}
