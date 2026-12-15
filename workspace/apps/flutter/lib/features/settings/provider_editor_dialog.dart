import 'package:material_ui/material_ui.dart';

import '../../design/bothy_theme.dart';
import '../../l10n/app_strings.dart';
import '../../protocol/settings_models.dart';
import '../../state/bothy_store.dart';

/// Dialog for creating a new provider profile or editing the opened profile.
///
/// Bound explicitly to the `profileId` opened in edit mode. API keys are strictly
/// write-only: same-origin, same-provider edits keep the saved key when left blank,
/// while changing the URL origin (`scheme + host + effectivePort`) or provider type
/// requires entering a fresh non-empty API key.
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

  late final String _openedProfileId;
  late final ModelProvider _openedProvider;
  late final String _openedBaseUrl;
  late final bool _openedHasApiKey;

  late ModelProvider _provider;
  late ProviderEndpoint _endpoint;
  List<String> _fetchedModels = const <String>[];
  bool _fetching = false;
  bool _saving = false;
  String? _statusMessage;
  String? _errorMessage;

  @override
  void initState() {
    super.initState();
    final editor = widget.store.state.configEditor;
    final preset = widget.servicePreset;

    _openedProfileId = widget.isCreate ? '' : editor.profileId;
    _openedProvider = editor.provider;
    _openedBaseUrl = editor.baseUrl;
    _openedHasApiKey = !widget.isCreate && editor.hasApiKey;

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
    _baseUrlController.addListener(_onInputChanged);
    _apiKeyController.addListener(_onInputChanged);
  }

  @override
  void dispose() {
    _baseUrlController.removeListener(_onInputChanged);
    _apiKeyController.removeListener(_onInputChanged);
    _labelController.dispose();
    _baseUrlController.dispose();
    _apiKeyController.dispose();
    _modelController.dispose();
    super.dispose();
  }

  void _onInputChanged() {
    if (!mounted) return;
    setState(() => _errorMessage = null);
  }

  bool get _requiresFreshApiKey {
    if (widget.isCreate || !_openedHasApiKey) return false;
    final providerChanged = _provider != _openedProvider;
    final originChanged =
        !UrlOrigin.sameOrigin(_openedBaseUrl, _baseUrlController.text);
    return providerChanged || originChanged;
  }

  Future<void> _fetchModels() async {
    final strings = AppStrings.of(context);
    if (_requiresFreshApiKey && _apiKeyController.text.trim().isEmpty) {
      setState(() => _errorMessage = strings.providerOriginKeyRequired);
      return;
    }
    setState(() {
      _fetching = true;
      _statusMessage = null;
      _errorMessage = null;
    });
    try {
      final models = await widget.store.fetchProviderModels(
        profileId: _openedProfileId,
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
    final strings = AppStrings.of(context);
    final model = _modelController.text.trim();
    final baseUrl = _baseUrlController.text.trim();
    final apiKey = _apiKeyController.text.trim();
    final label = _labelController.text.trim();

    if (baseUrl.isEmpty || model.isEmpty || UrlOrigin.normalize(baseUrl) == null) {
      setState(() => _errorMessage = strings.providerRequiredFieldsError);
      return;
    }
    if (_requiresFreshApiKey && apiKey.isEmpty) {
      setState(() => _errorMessage = strings.providerOriginKeyRequired);
      return;
    }
    if (!widget.isCreate &&
        _openedProfileId.isNotEmpty &&
        widget.store.state.configEditor.profileId != _openedProfileId) {
      setState(() => _errorMessage = strings.providerProfileChangedError);
      return;
    }

    setState(() {
      _saving = true;
      _errorMessage = null;
    });
    try {
      bool ok;
      if (widget.isCreate) {
        final created = await widget.store.createProvider(
          label: label.isEmpty ? _provider.label : label,
          provider: _provider,
          endpoint: _endpoint,
          apiKey: apiKey,
          model: model,
          baseUrl: baseUrl,
        );
        ok = created != null && created.isNotEmpty;
        if (ok) {
          final selected = await widget.store.selectModel(profileId: created);
          if (!selected) {
            widget.store.consumeLastActionError();
          }
        }
      } else {
        ok = await widget.store.saveProvider(
          provider: _provider,
          endpoint: _endpoint,
          model: model,
          baseUrl: baseUrl,
          apiKey: apiKey,
          expectedProfileId: _openedProfileId,
        );
      }
      if (!mounted) return;
      if (ok) {
        Navigator.of(context).pop(true);
      } else {
        final err = widget.store.consumeLastActionError();
        setState(() => _errorMessage = err ?? strings.connectionFailed);
      }
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    final strings = AppStrings.of(context);
    final endpoints = ProviderEndpoint.optionsFor(_provider);
    final requiresFreshKey = _requiresFreshApiKey;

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
                    _errorMessage = null;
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
                  helperText: requiresFreshKey
                      ? strings.providerOriginKeyRequired
                      : (_openedHasApiKey
                          ? strings.apiKeyBlankKeepsSaved
                          : widget.servicePreset?.keyHint),
                  helperMaxLines: 2,
                ),
              ),
              const SizedBox(height: 12),
              TextField(
                controller: _modelController,
                decoration: InputDecoration(labelText: strings.modelId),
              ),
              if (_errorMessage != null) ...[
                const SizedBox(height: 10),
                Text(
                  _errorMessage!,
                  style: Theme.of(context)
                      .textTheme
                      .bodySmall
                      ?.copyWith(color: colors.danger),
                ),
              ],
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
  late final ProviderEditState _openedProfile;
  List<ModelSettingsView> _rows = const <ModelSettingsView>[];
  final Map<String, TextEditingController> _windowControllers =
      <String, TextEditingController>{};
  final Map<String, String?> _windowErrors = <String, String?>{};
  bool _loading = true;
  bool _saving = false;
  String? _error;
  String? _saveError;

  @override
  void initState() {
    super.initState();
    _openedProfile = widget.store.state.configEditor;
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
    final models = <String>{
      if (_openedProfile.model.isNotEmpty) _openedProfile.model,
      ..._openedProfile.modelOptions,
    }.toList();
    if (models.isEmpty) {
      setState(() => _loading = false);
      return;
    }
    try {
      final fetched = await widget.store.readModelSettings(
        models,
        profile: _openedProfile,
      );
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
    final strings = AppStrings.of(context);
    final nextErrors = <String, String?>{};
    final updated = <ModelSettingsView>[];

    for (final row in _rows) {
      final text = _windowControllers[row.model]?.text.trim() ?? '';
      if (text.isEmpty) {
        updated.add(row.copyWith(clearWindowOverride: true));
      } else {
        final parsed = int.tryParse(text);
        if (parsed == null || parsed <= 0) {
          nextErrors[row.model] = strings.contextWindowInvalidError;
        } else {
          updated.add(row.copyWith(windowOverride: parsed));
        }
      }
    }

    if (nextErrors.isNotEmpty) {
      setState(() {
        _windowErrors
          ..clear()
          ..addAll(nextErrors);
        _saveError = strings.contextWindowInvalidError;
      });
      return;
    }

    setState(() {
      _saving = true;
      _windowErrors.clear();
      _saveError = null;
    });
    try {
      final ok = await widget.store.saveModelSettings(
        updated,
        profile: _openedProfile,
      );
      if (!mounted) return;
      if (ok) {
        Navigator.of(context).pop();
      } else {
        final err = widget.store.consumeLastActionError();
        setState(() => _saveError = err ?? strings.connectionFailed);
      }
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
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
                                    errorText: _windowErrors[row.model],
                                  ),
                                ),
                                SwitchListTile(
                                  contentPadding: EdgeInsets.zero,
                                  title: Text(strings.visionInputLabel),
                                  value: row.imageInput,
                                  onChanged: (bool on) {
                                    setState(() {
                                      final next =
                                          List<ModelSettingsView>.from(_rows);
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
                      if (_saveError != null) ...[
                        const SizedBox(height: 8),
                        Text(
                          _saveError!,
                          style: Theme.of(context)
                              .textTheme
                              .bodySmall
                              ?.copyWith(color: colors.danger),
                        ),
                      ],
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
