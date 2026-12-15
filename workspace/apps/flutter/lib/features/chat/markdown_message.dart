import 'package:flutter/services.dart';
import 'package:markdown/markdown.dart' as md;
import 'package:material_ui/material_ui.dart';

import '../../design/bothy_theme.dart';
import '../../l10n/app_strings.dart';

/// Stitch-styled Markdown renderer built on pure-Dart `package:markdown` AST.
/// Supports headings, paragraphs, emphasis, inline code, fenced code blocks with copy,
/// lists, blockquotes, horizontal rules, and tables.
class MarkdownMessage extends StatelessWidget {
  const MarkdownMessage({
    super.key,
    required this.data,
    this.textStyle,
  });

  final String data;
  final TextStyle? textStyle;

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    final baseStyle = textStyle ?? Theme.of(context).textTheme.bodyLarge!;
    final document = md.Document(
      extensionSet: md.ExtensionSet.gitHubFlavored,
      encodeHtml: false,
    );
    final nodes = document.parseLines(data.replaceAll('\r\n', '\n').split('\n'));
    if (nodes.isEmpty) {
      return SelectableText(data, style: baseStyle);
    }

    final widgets = <Widget>[];
    for (final node in nodes) {
      final widget = _buildBlock(context, node, baseStyle, colors);
      if (widget != null) {
        if (widgets.isNotEmpty) widgets.add(const SizedBox(height: 8));
        widgets.add(widget);
      }
    }
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      mainAxisSize: MainAxisSize.min,
      children: widgets,
    );
  }

  Widget? _buildBlock(
    BuildContext context,
    md.Node node,
    TextStyle baseStyle,
    BothyColors colors,
  ) {
    if (node is md.Text) {
      final text = node.text.trim();
      if (text.isEmpty) return null;
      return SelectableText(text, style: baseStyle);
    }
    if (node is! md.Element) return null;

    switch (node.tag) {
      case 'h1':
      case 'h2':
      case 'h3':
      case 'h4':
      case 'h5':
      case 'h6':
        final scale = switch (node.tag) {
          'h1' => 1.35,
          'h2' => 1.22,
          'h3' => 1.12,
          _ => 1.04,
        };
        final headingStyle = baseStyle.copyWith(
          fontSize: (baseStyle.fontSize ?? 16) * scale,
          fontWeight: FontWeight.w600,
        );
        return SelectableText.rich(
          _inlineSpan(node.children, headingStyle, colors),
        );
      case 'p':
        return SelectableText.rich(
          _inlineSpan(node.children, baseStyle, colors),
        );
      case 'pre':
        return _CodeBlockView(node: node, colors: colors);
      case 'blockquote':
        return Container(
          padding: const EdgeInsets.only(left: 12, top: 4, bottom: 4),
          decoration: BoxDecoration(
            border: Border(left: BorderSide(color: colors.accent, width: 3)),
          ),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: (node.children ?? const <md.Node>[])
                .map(
                  (md.Node child) => _buildBlock(
                    context,
                    child,
                    baseStyle.copyWith(color: colors.muted),
                    colors,
                  ),
                )
                .whereType<Widget>()
                .toList(),
          ),
        );
      case 'ul':
      case 'ol':
        return _buildList(context, node, baseStyle, colors, ordered: node.tag == 'ol');
      case 'hr':
        return Divider(color: colors.border);
      case 'table':
        return _buildTable(node, baseStyle, colors);
      default:
        return SelectableText.rich(
          _inlineSpan(node.children, baseStyle, colors),
        );
    }
  }

  Widget _buildList(
    BuildContext context,
    md.Element listElement,
    TextStyle baseStyle,
    BothyColors colors, {
    required bool ordered,
  }) {
    final items = (listElement.children ?? const <md.Node>[])
        .whereType<md.Element>()
        .where((md.Element e) => e.tag == 'li')
        .toList();
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        for (var i = 0; i < items.length; i++)
          Padding(
            padding: EdgeInsets.only(top: i == 0 ? 0 : 4),
            child: Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                SizedBox(
                  width: ordered ? 24 : 16,
                  child: Text(
                    ordered ? '${i + 1}.' : '•',
                    style: baseStyle.copyWith(
                      color: colors.muted,
                      fontWeight: FontWeight.w600,
                    ),
                  ),
                ),
                Expanded(
                  child: SelectableText.rich(
                    _inlineSpan(items[i].children, baseStyle, colors),
                  ),
                ),
              ],
            ),
          ),
      ],
    );
  }

  Widget _buildTable(
    md.Element tableElement,
    TextStyle baseStyle,
    BothyColors colors,
  ) {
    final rows = <List<String>>[];
    for (final section in (tableElement.children ?? const <md.Node>[])) {
      if (section is! md.Element) continue;
      for (final row in (section.children ?? const <md.Node>[])) {
        if (row is! md.Element || row.tag != 'tr') continue;
        final cells = (row.children ?? const <md.Node>[])
            .whereType<md.Element>()
            .map((md.Element cell) => cell.textContent.trim())
            .toList();
        if (cells.isNotEmpty) rows.add(cells);
      }
    }
    if (rows.isEmpty) return const SizedBox.shrink();
    final colCount = rows.fold<int>(0, (int m, List<String> r) => r.length > m ? r.length : m);

    return SingleChildScrollView(
      scrollDirection: Axis.horizontal,
      child: Table(
        defaultColumnWidth: const IntrinsicColumnWidth(),
        border: TableBorder.all(color: colors.border, borderRadius: BorderRadius.circular(8)),
        children: [
          for (var r = 0; r < rows.length; r++)
            TableRow(
              decoration: r == 0 ? BoxDecoration(color: colors.panel) : null,
              children: [
                for (var c = 0; c < colCount; c++)
                  Padding(
                    padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
                    child: Text(
                      c < rows[r].length ? rows[r][c] : '',
                      style: baseStyle.copyWith(
                        fontSize: 13,
                        fontWeight: r == 0 ? FontWeight.w600 : FontWeight.normal,
                      ),
                    ),
                  ),
              ],
            ),
        ],
      ),
    );
  }

  TextSpan _inlineSpan(
    List<md.Node>? children,
    TextStyle style,
    BothyColors colors,
  ) {
    if (children == null || children.isEmpty) return TextSpan(style: style);
    final spans = <InlineSpan>[];
    for (final child in children) {
      if (child is md.Text) {
        spans.add(TextSpan(text: child.text, style: style));
      } else if (child is md.Element) {
        switch (child.tag) {
          case 'strong':
            spans.add(
              _inlineSpan(
                child.children,
                style.copyWith(fontWeight: FontWeight.w600),
                colors,
              ),
            );
          case 'em':
            spans.add(
              _inlineSpan(
                child.children,
                style.copyWith(fontStyle: FontStyle.italic),
                colors,
              ),
            );
          case 'del':
            spans.add(
              _inlineSpan(
                child.children,
                style.copyWith(decoration: TextDecoration.lineThrough),
                colors,
              ),
            );
          case 'code':
            spans.add(
              TextSpan(
                text: child.textContent,
                style: style.copyWith(
                  fontFamily: 'monospace',
                  fontSize: (style.fontSize ?? 15) * 0.88,
                  backgroundColor: colors.codeBg,
                ),
              ),
            );
          case 'a':
            spans.add(
              _inlineSpan(
                child.children,
                style.copyWith(
                  color: colors.accent,
                  decoration: TextDecoration.underline,
                ),
                colors,
              ),
            );
          case 'br':
            spans.add(const TextSpan(text: '\n'));
          default:
            spans.add(_inlineSpan(child.children, style, colors));
        }
      }
    }
    return TextSpan(style: style, children: spans);
  }
}

class _CodeBlockView extends StatelessWidget {
  const _CodeBlockView({required this.node, required this.colors});

  final md.Element node;
  final BothyColors colors;

  @override
  Widget build(BuildContext context) {
    final strings = AppStrings.of(context);
    var language = '';
    var code = node.textContent;
    final first = node.children?.firstOrNull;
    if (first is md.Element && first.tag == 'code') {
      code = first.textContent;
      final cls = first.attributes['class'] ?? '';
      if (cls.startsWith('language-')) {
        language = cls.substring('language-'.length);
      }
    }
    code = code.trimRight();

    return Container(
      width: double.infinity,
      decoration: BoxDecoration(
        color: colors.codeBg,
        borderRadius: BorderRadius.circular(12),
        border: Border.all(color: colors.border),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Padding(
            padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
            child: Row(
              children: [
                Text(
                  language.isEmpty ? 'code' : language,
                  style: TextStyle(
                    fontSize: 11,
                    fontWeight: FontWeight.w600,
                    color: colors.muted,
                  ),
                ),
                const Spacer(),
                InkWell(
                  borderRadius: BorderRadius.circular(8),
                  onTap: () async {
                    await Clipboard.setData(ClipboardData(text: code));
                    if (!context.mounted) return;
                    ScaffoldMessenger.of(context).showSnackBar(
                      SnackBar(
                        content: Text(strings.copied),
                        duration: const Duration(seconds: 1),
                      ),
                    );
                  },
                  child: Padding(
                    padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
                    child: Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        Icon(Icons.copy_rounded, size: 14, color: colors.muted),
                        const SizedBox(width: 4),
                        Text(
                          strings.copy,
                          style: TextStyle(fontSize: 12, color: colors.muted),
                        ),
                      ],
                    ),
                  ),
                ),
              ],
            ),
          ),
          Divider(height: 1, color: colors.borderSubtle),
          SingleChildScrollView(
            scrollDirection: Axis.horizontal,
            padding: const EdgeInsets.all(12),
            child: SelectableText(
              code,
              style: TextStyle(
                fontFamily: 'monospace',
                fontSize: 13,
                height: 1.45,
                color: colors.text,
              ),
            ),
          ),
        ],
      ),
    );
  }
}
