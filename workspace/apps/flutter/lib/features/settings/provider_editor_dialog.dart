import 'package:material_ui/material_ui.dart';

import '../../l10n/app_strings.dart';
import '../../protocol/settings_models.dart';
import '../../state/bothy_store.dart';

/// Dialog for creating a new provider profile or editing the active one.
/// API keys are strictly write-only: leaving the field blank when editing keeps the saved key.
class ProviderEditorDialog extends StatefulWidget {
  const ProviderEditorDialog({
    super.key,
    required this.store,
    required this.isCreate,
    this.servicePreset,
  });

  final BothyStore store;
  final bool isCreate;
  final ServiceView? servicePreset;

  @override
  State<ProviderEditorDialog> createState() => _ProviderEditorDialogState();
}

class _ProviderEditorDialogState extends State<ProviderEditorDialog> {
  late final TextEditingController _labelController;
  late final TextEditingController _baseUrlController;
  late final TextEditingController _apiKeyController;
  late final TextEditingController _modelController;

  late ModelProvider _provider;
  late ProviderEndpoint _endpoint;
  List<String> _fetchedModels = const <String>[];
  bool _fetching = false;
  bool _saving = false;
  String? _statusMessage;

  @override
  void initState() {
    super.initState();
    final editor = widget.store.state.configEditor;
    final preset = widget.servicePreset;

    if (preset != null) {
      final firstEp = preset.endpoints.firstOrNull;
      _provider = firstEp?.endpoint.provider ?? ModelProvider.openai;
      _endpoint = firstEp?.endpoint ?? ProviderEndpoint.defaultFor(_provider);
      _labelController = TextEditingController(text: preset.label);
      _baseUrlController = TextEditingController(text: firstEp?.baseUrl ?? '');
      _apiKeyController = TextEditingController();
      _modelController = TextEditingController(
        text: preset.defaultModel.isNotEmpty
            ? preset.defaultModel
            : (preset.models.firstOrNull ?? ''),
      );
      _fetchedModels = List<String>.from(preset.models);
    } else if (widget.isCreate) {
      _provider = ModelProvider.openai;
      _endpoint = ProviderEndpoint.chatCompletions;
      _labelController = TextEditingController();
      _baseUrlController = TextEditingController(text: 'https://api.openai.com/v1');
      _apiKeyController = TextEditingController();
      _modelController = TextEditingController();
    } else {
      _provider = editor.provider;
      _endpoint = editor.endpoint;
      _labelController = TextEditingController(text: editor.profileLabel);
      _baseUrlController = TextEditingController(text: editor.baseUrl);
      _apiKeyController = TextEditingController();
      _modelController = TextEditingController(text: editor.model);
      _fetchedModels = List<String>.from(editor.modelOptions);
    }
  }

  @override
  void dispose() {
    _labelController.dispose();
    _baseUrlController.dispose();
    _apiKeyController.dispose();
    _modelController.dispose();
    super.dispose();
  }

  Future<void> _fetchModels() async {
    setState(() {
      _fetching = true;
      _statusMessage = null;
    });
    try {
      final profileId = widget.isCreate
          ? ''
          : widget.store.state.configEditor.profileId;
      final models = await widget.store.fetchProviderModels(
        profileId: profileId,
        provider: _provider,
        endpoint: _endpoint,
        apiKey: _apiKeyController.text.trim(),
        model: _modelController.text.trim(),
        baseUrl: _baseUrlController.text.trim(),
      );
      if (!mounted) return;
      setState(() {
        _fetchedModels = models;
        if (_modelController.text.trim().isEmpty && models.isNotEmpty) {
          _modelController.text = models.first;
        }
        _statusMessage = '${models.length} models';
      });
    } catch (error) {
      if (!mounted) return;
      setState(() => _statusMessage = error.toString());
    } finally {
      if (mounted) setState(() => _fetching = false);
    }
  }

  Future<void> _save() async {
    final model = _modelController.text.trim();
    final baseUrl = _baseUrlController.text.trim();
    final apiKey = _apiKeyController.text.trim();
    final label = _labelController.text.trim();
    if (baseUrl.isEmpty || model.isEmpty) return;

    setState(() => _saving = true);
    try {
      if (widget.isCreate) {
        final created = await widget.store.createProvider(
          label: label.isEmpty ? _provider.label : label,
          provider: _provider,
          endpoint: _endpoint,
          apiKey: apiKey,
          model: model,
          baseUrl: baseUrl,
        );
        if (created != null && created.isNotEmpty) {
          await widget.store.selectModel(profileId: created);
        }
      } else {
        await widget.store.saveProvider(
          provider: _provider,
          endpoint: _endpoint,
          model: model,
          baseUrl: baseUrl,
          apiKey: apiKey,
        );
      }
      if (!mounted) return;
      Navigator.of(context).pop(true);
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final strings = AppStrings.of(context);
    final endpoints = ProviderEndpoint.optionsFor(_provider);
    final hasSavedKey = !widget.isCreate && widget.store.state.configEditor.hasApiKey;

    return AlertDialog(
      title: Text(
        widget.isCreate ? strings.addCustomProvider : strings.editProfile,
      ),
      content: SizedBox(
        width: 360,
        child: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              if (widget.isCreate) ...[
                TextField(
                  controller: _labelController,
                  decoration: InputDecoration(labelText: strings.profileName),
                ),
                const SizedBox(height: 12),
              ],
              DropdownButtonFormField<ModelProvider>(
                initialValue: _provider,
                decoration: InputDecoration(labelText: strings.providerType),
                items: ModelProvider.values
                    .map(
                      (ModelProvider p) => DropdownMenuItem<ModelProvider>(
                        value: p,
                        child: Text(p.label),
                      ),
                    )
                    .toList(),
                onChanged: (ModelProvider? next) {
                  if (next == null) return;
                  setState(() {
                    _provider = next;
                    _endpoint = ProviderEndpoint.defaultFor(next);
                  });
                },
              ),
              const SizedBox(height: 12),
              DropdownButtonFormField<ProviderEndpoint>(
                initialValue: endpoints.contains(_endpoint)
                    ? _endpoint
                    : endpoints.first,
                decoration: InputDecoration(labelText: strings.endpointType),
                items: endpoints
                    .map(
                      (ProviderEndpoint e) => DropdownMenuItem<ProviderEndpoint>(
                        value: e,
                        child: Text(e.label),
                      ),
                    )
                    .toList(),
                onChanged: (ProviderEndpoint? next) {
                  if (next != null) setState(() => _endpoint = next);
                },
              ),
              const SizedBox(height: 12),
              TextField(
                controller: _baseUrlController,
                keyboardType: TextInputType.url,
                decoration: InputDecoration(labelText: strings.baseUrl),
              ),
              const SizedBox(height: 12),
              TextField(
                controller: _apiKeyController,
                obscureText: true,
                decoration: InputDecoration(
                  labelText: strings.apiKey,
                  helperText: hasSavedKey
                      ? strings.apiKeyBlankKeepsSaved
                      : widget.servicePreset?.keyHint,
                ),
              ),
              const SizedBox(height: 12),
              TextField(
                controller: _modelController,
                decoration: InputDecoration(labelText: strings.modelId),
              ),
              const SizedBox(height: 10),
              Row(
                children: [
                  OutlinedButton.icon(
                    onPressed: _fetching ? null : _fetchModels,
                    icon: _fetching
                        ? const SizedBox(
                            width: 14,
                            height: 14,
                            child: CircularProgressIndicator(strokeWidth: 2),
                          )
                        : const Icon(Icons.cloud_download_outlined, size: 16),
                    label: Text(strings.fetchModels),
                  ),
                  if (_statusMessage != null) ...[
                    const SizedBox(width: 8),
                    Expanded(
                      child: Text(
                        _statusMessage!,
                        style: Theme.of(context).textTheme.bodySmall,
                        maxLines: 2,
                        overflow: TextOverflow.ellipsis,
                      ),
                    ),
                  ],
                ],
              ),
              if (_fetchedModels.isNotEmpty) ...[
                const SizedBox(height: 10),
                Wrap(
                  spacing: 6,
                  runSpacing: 6,
                  children: _fetchedModels
                      .take(12)
                      .map(
                        (String m) => ChoiceChip(
                          label: Text(m),
                          selected: _modelController.text.trim() == m,
                          onSelected: (_) =>
                              setState(() => _modelController.text = m),
                        ),
                      )
                      .toList(),
                ),
              ],
            ],
          ),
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

/// Bottom sheet editing per-model Context Window & Vision (`modelSettings/read` & `modelSettings/save`).
class ModelParametersSheet extends StatefulWidget {
  const ModelParametersSheet({super.key, required this.store});

  final BothyStore store;

  @override
  State<ModelParametersSheet> createState() => _ModelParametersSheetState();
}

class _ModelParametersSheetState extends State<ModelParametersSheet> {
  List<ModelSettingsView> _rows = const <ModelSettingsView>[];
  final Map<String, TextEditingController> _windowControllers =
      <String, TextEditingController>{};
  bool _loading = true;
  bool _saving = false;
  String? _error;

  @override
  void initState() {
    super.initState();
    _load();
  }

  @override
  void dispose() {
    for (final c in _windowControllers.values) {
      c.dispose();
    }
    super.dispose();
  }

  Future<void> _load() async {
    final editor = widget.store.state.configEditor;
    final models = <String>{
      if (editor.model.isNotEmpty) editor.model,
      ...editor.modelOptions,
    }.toList();
    if (models.isEmpty) {
      setState(() => _loading = false);
      return;
    }
    try {
      final fetched = await widget.store.readModelSettings(models);
      if (!mounted) return;
      for (final row in fetched) {
        _windowControllers[row.model] = TextEditingController(
          text: row.windowOverride?.toString() ?? '',
        );
      }
      setState(() {
        _rows = fetched;
        _loading = false;
      });
    } catch (error) {
      if (!mounted) return;
      setState(() {
        _error = error.toString();
        _loading = false;
      });
    }
  }

  Future<void> _save() async {
    setState(() => _saving = true);
    try {
      final updated = _rows.map((ModelSettingsView row) {
        final text = _windowControllers[row.model]?.text.trim() ?? '';
        final parsed = text.isEmpty ? null : int.tryParse(text);
        return row.copyWith(
          windowOverride: parsed,
          clearWindowOverride: parsed == null,
        );
      }).toList();
      await widget.store.saveModelSettings(updated);
      if (!mounted) return;
      Navigator.of(context).pop();
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final strings = AppStrings.of(context);
    return SafeArea(
      child: Padding(
        padding: EdgeInsets.fromLTRB(
          20,
          16,
          20,
          20 + MediaQuery.viewInsetsOf(context).bottom,
        ),
        child: _loading
            ? const SizedBox(
                height: 120,
                child: Center(child: CircularProgressIndicator()),
              )
            : _error != null
                ? Text(_error!)
                : Column(
                    mainAxisSize: MainAxisSize.min,
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    children: [
                      Text(
                        strings.modelParameters,
                        style: Theme.of(context).textTheme.titleLarge,
                      ),
                      const SizedBox(height: 12),
                      Flexible(
                        child: ListView.separated(
                          shrinkWrap: true,
                          itemCount: _rows.length,
                          separatorBuilder: (_, _) => const Divider(height: 20),
                          itemBuilder: (_, int index) {
                            final row = _rows[index];
                            return Column(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              children: [
                                Text(
                                  row.model,
                                  style: Theme.of(context).textTheme.titleMedium,
                                ),
                                const SizedBox(height: 8),
                                TextField(
                                  controller: _windowControllers[row.model],
                                  keyboardType: TextInputType.number,
                                  decoration: InputDecoration(
                                    labelText: strings.contextWindowLabel,
                                    hintText: row.defaultWindow > 0
                                        ? '${row.defaultWindow}'
                                        : strings.contextWindowHint,
                                  ),
                                ),
                                SwitchListTile(
                                  contentPadding: EdgeInsets.zero,
                                  title: Text(strings.visionInputLabel),
                                  value: row.imageInput,
                                  onChanged: (bool on) {
                                    setState(() {
                                      final next = List<ModelSettingsView>.from(_rows);
                                      next[index] = row.copyWith(imageInput: on);
                                      _rows = next;
                                    });
                                  },
                                ),
                              ],
                            );
                          },
                        ),
                      ),
                      const SizedBox(height: 12),
                      FilledButton(
                        onPressed: _saving ? null : _save,
                        child: Text(strings.save),
                      ),
                    ],
                  ),
      ),
    );
  }
}
