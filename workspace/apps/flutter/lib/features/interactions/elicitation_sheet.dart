import 'dart:async';

import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';

import '../../design/bothy_theme.dart';
import '../../l10n/app_strings.dart';
import '../../protocol/interaction_models.dart';
import '../../state/bothy_store.dart';

/// Modal bottom sheet handling MCP Elicitation (`form` and `url`) requests.
///
/// Validates finite numbers before encoding, preserves user inputs if submission
/// fails, and auto-closes when remotely resolved or disconnected.
class ElicitationSheet extends StatefulWidget {
  const ElicitationSheet({
    super.key,
    required this.request,
    required this.onRespond,
    this.store,
    this.connectionGeneration,
  });

  final InteractionRequest request;
  final Future<bool> Function(InteractionResponse response) onRespond;
  final BothyStore? store;
  final int? connectionGeneration;

  @override
  State<ElicitationSheet> createState() => _ElicitationSheetState();
}

class _ElicitationSheetState extends State<ElicitationSheet> {
  final GlobalKey<FormState> _formKey = GlobalKey<FormState>();
  final Map<String, TextEditingController> _textControllers =
      <String, TextEditingController>{};
  final Map<String, bool> _boolValues = <String, bool>{};
  final Map<String, String?> _enumValues = <String, String?>{};
  bool _submitting = false;
  bool _autoClosing = false;
  String? _inlineError;

  @override
  void initState() {
    super.initState();
    for (final field in widget.request.fields) {
      switch (field.kind) {
        case InteractionFieldKind.boolean:
          _boolValues[field.name] = field.defaultValue == true;
        case InteractionFieldKind.enumeration:
          final def = field.defaultValue?.toString();
          _enumValues[field.name] = (def != null && field.options.contains(def))
              ? def
              : (field.options.isNotEmpty ? field.options.first : null);
        case InteractionFieldKind.string:
        case InteractionFieldKind.integer:
        case InteractionFieldKind.number:
          _textControllers[field.name] = TextEditingController(
            text: field.defaultValue?.toString() ?? '',
          );
      }
    }
    widget.store?.addListener(_onStoreChanged);
  }

  @override
  void dispose() {
    widget.store?.removeListener(_onStoreChanged);
    for (final c in _textControllers.values) {
      c.dispose();
    }
    super.dispose();
  }

  void _onStoreChanged() {
    if (!mounted) return;
    final store = widget.store;
    if (store == null) return;
    final state = store.state;
    final stillPending = state.pendingInteractions.any(
      (InteractionRequest r) => r.interactionId == widget.request.interactionId,
    );
    final genMatches = widget.connectionGeneration == null ||
        state.connectionGeneration == widget.connectionGeneration;
    if (!state.connected || !genMatches || !stillPending) {
      if (!_autoClosing) {
        _autoClosing = true;
        Navigator.of(context).maybePop(true);
      }
    }
  }

  Future<void> _submitResponse(InteractionResponse response) async {
    if (_submitting) return;
    setState(() {
      _submitting = true;
      _inlineError = null;
    });
    try {
      final ok = await widget.onRespond(response);
      if (!mounted) return;
      if (ok) {
        if (!_autoClosing) {
          _autoClosing = true;
          Navigator.of(context).pop(true);
        }
      } else {
        final err = widget.store?.lastActionError;
        if (err != null) widget.store?.clearActionError();
        setState(() => _inlineError = err ?? 'Failed to submit response.');
      }
    } finally {
      if (mounted) setState(() => _submitting = false);
    }
  }

  Future<void> _submitAccept() async {
    if (widget.request.mode == InteractionMode.url) {
      await _submitResponse(
        const InteractionResponse(decision: InteractionDecision.accept),
      );
      return;
    }
    if (!(_formKey.currentState?.validate() ?? false)) return;
    final values = <String, Object?>{};
    for (final field in widget.request.fields) {
      switch (field.kind) {
        case InteractionFieldKind.boolean:
          values[field.name] = _boolValues[field.name] ?? false;
        case InteractionFieldKind.enumeration:
          final selected = _enumValues[field.name];
          if (selected != null) values[field.name] = selected;
        case InteractionFieldKind.integer:
          final raw = _textControllers[field.name]!.text.trim();
          if (raw.isNotEmpty) {
            final parsed = int.tryParse(raw);
            if (parsed == null) return;
            values[field.name] = parsed;
          }
        case InteractionFieldKind.number:
          final raw = _textControllers[field.name]!.text.trim();
          if (raw.isNotEmpty) {
            final parsed = double.tryParse(raw);
            if (parsed == null || !parsed.isFinite) return;
            values[field.name] = parsed;
          }
        case InteractionFieldKind.string:
          final raw = _textControllers[field.name]!.text;
          if (raw.isNotEmpty || field.required) values[field.name] = raw;
      }
    }
    await _submitResponse(
      InteractionResponse(
        decision: InteractionDecision.accept,
        values: values,
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    final strings = AppStrings.of(context);
    final req = widget.request;
    final title = req.title.isNotEmpty ? req.title : strings.interactionTitle;

    return SafeArea(
      child: Padding(
        padding: EdgeInsets.fromLTRB(
          20,
          12,
          20,
          20 + MediaQuery.viewInsetsOf(context).bottom,
        ),
        child: SingleChildScrollView(
          child: Form(
            key: _formKey,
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
                Text(title, style: Theme.of(context).textTheme.titleLarge),
                if (req.source.isNotEmpty) ...[
                  const SizedBox(height: 2),
                  Text(req.source, style: Theme.of(context).textTheme.bodySmall),
                ],
                const SizedBox(height: 10),
                Text(req.message, style: Theme.of(context).textTheme.bodyMedium),
                const SizedBox(height: 14),
                if (req.mode == InteractionMode.url)
                  _buildUrlBody(context, colors, strings, req)
                else
                  ...req.fields.map(
                    (InteractionFieldSpec f) => _buildField(context, f, strings),
                  ),
                if (_inlineError != null) ...[
                  const SizedBox(height: 8),
                  Text(
                    _inlineError!,
                    style: Theme.of(context)
                        .textTheme
                        .bodySmall
                        ?.copyWith(color: colors.danger),
                  ),
                ],
                const SizedBox(height: 16),
                Row(
                  children: [
                    TextButton(
                      onPressed: _submitting
                          ? null
                          : () => unawaited(
                                _submitResponse(
                                  const InteractionResponse(
                                    decision: InteractionDecision.cancel,
                                  ),
                                ),
                              ),
                      child: Text(strings.cancel),
                    ),
                    const Spacer(),
                    OutlinedButton(
                      onPressed: _submitting
                          ? null
                          : () => unawaited(
                                _submitResponse(
                                  const InteractionResponse(
                                    decision: InteractionDecision.decline,
                                  ),
                                ),
                              ),
                      child: Text(strings.interactionDecline),
                    ),
                    const SizedBox(width: 10),
                    FilledButton(
                      onPressed: _submitting
                          ? null
                          : () => unawaited(_submitAccept()),
                      child: Text(strings.interactionAccept),
                    ),
                  ],
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }

  Widget _buildUrlBody(
    BuildContext context,
    BothyColors colors,
    AppStrings strings,
    InteractionRequest req,
  ) {
    final url = req.url ?? '';
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Text(strings.interactionUrlNotice, style: Theme.of(context).textTheme.bodySmall),
        const SizedBox(height: 8),
        Container(
          padding: const EdgeInsets.all(12),
          decoration: BoxDecoration(
            color: colors.codeBg,
            borderRadius: BorderRadius.circular(12),
            border: Border.all(color: colors.border),
          ),
          child: Row(
            children: [
              Expanded(
                child: SelectableText(
                  url,
                  style: const TextStyle(fontFamily: 'monospace', fontSize: 12),
                ),
              ),
              IconButton(
                icon: const Icon(Icons.copy_rounded, size: 18),
                tooltip: strings.copy,
                onPressed: url.isEmpty
                    ? null
                    : () async {
                        await Clipboard.setData(ClipboardData(text: url));
                        if (!context.mounted) return;
                        ScaffoldMessenger.of(context).showSnackBar(
                          SnackBar(content: Text(strings.copied)),
                        );
                      },
              ),
            ],
          ),
        ),
      ],
    );
  }

  Widget _buildField(
    BuildContext context,
    InteractionFieldSpec field,
    AppStrings strings,
  ) {
    return Padding(
      padding: const EdgeInsets.only(bottom: 12),
      child: switch (field.kind) {
        InteractionFieldKind.boolean => SwitchListTile(
            contentPadding: EdgeInsets.zero,
            title: Text(field.displayLabel),
            subtitle:
                field.description.isNotEmpty ? Text(field.description) : null,
            value: _boolValues[field.name] ?? false,
            onChanged: _submitting
                ? null
                : (bool v) => setState(() => _boolValues[field.name] = v),
          ),
        InteractionFieldKind.enumeration => DropdownButtonFormField<String>(
            initialValue: _enumValues[field.name],
            decoration: InputDecoration(
              labelText: field.displayLabel,
              helperText: field.description.isNotEmpty ? field.description : null,
            ),
            items: field.options
                .map(
                  (String value) => DropdownMenuItem<String>(
                    value: value,
                    child: Text(field.optionLabels[value] ?? value),
                  ),
                )
                .toList(),
            validator: (String? v) =>
                field.required && (v == null || v.isEmpty)
                    ? strings.fieldRequiredError
                    : null,
            onChanged: _submitting
                ? null
                : (String? v) => setState(() => _enumValues[field.name] = v),
          ),
        InteractionFieldKind.string ||
        InteractionFieldKind.integer ||
        InteractionFieldKind.number =>
          TextFormField(
            controller: _textControllers[field.name],
            enabled: !_submitting,
            obscureText: field.sensitive,
            keyboardType: switch (field.kind) {
              InteractionFieldKind.integer => TextInputType.number,
              InteractionFieldKind.number =>
                const TextInputType.numberWithOptions(decimal: true),
              _ => TextInputType.text,
            },
            decoration: InputDecoration(
              labelText: field.required
                  ? '${field.displayLabel} *'
                  : field.displayLabel,
              helperText:
                  field.description.isNotEmpty ? field.description : null,
            ),
            validator: (String? raw) => _validateText(field, raw ?? '', strings),
          ),
      },
    );
  }

  String? _validateText(
    InteractionFieldSpec field,
    String raw,
    AppStrings strings,
  ) {
    final trimmed = raw.trim();
    if (field.required && trimmed.isEmpty) return strings.fieldRequiredError;
    if (trimmed.isEmpty) return null;

    if (field.kind == InteractionFieldKind.integer) {
      final parsed = int.tryParse(trimmed);
      if (parsed == null) return strings.fieldInvalidIntError;
      if (field.minimum != null && parsed < field.minimum!) {
        return '>= ${field.minimum}';
      }
      if (field.maximum != null && parsed > field.maximum!) {
        return '<= ${field.maximum}';
      }
      return null;
    }

    if (field.kind == InteractionFieldKind.number) {
      final parsed = double.tryParse(trimmed);
      if (parsed == null || !parsed.isFinite) {
        return strings.fieldInvalidNumberError;
      }
      if (field.minimum != null && parsed < field.minimum!) {
        return '>= ${field.minimum}';
      }
      if (field.maximum != null && parsed > field.maximum!) {
        return '<= ${field.maximum}';
      }
      return null;
    }

    if (field.minLength != null && raw.length < field.minLength!) {
      return '>= ${field.minLength} chars';
    }
    if (field.maxLength != null && raw.length > field.maxLength!) {
      return '<= ${field.maxLength} chars';
    }
    return null;
  }
}
