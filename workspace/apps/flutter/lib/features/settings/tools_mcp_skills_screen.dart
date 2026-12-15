import 'dart:async';

import 'package:material_ui/material_ui.dart';

import '../../design/bothy_theme.dart';
import '../../l10n/app_strings.dart';
import '../../protocol/models.dart';
import '../../protocol/settings_models.dart';
import '../../state/bothy_store.dart';
import 'settings_action_feedback.dart';

/// Settings screen for Basic Tools, Streamable HTTP MCP servers, and Runtime Skills.
class ToolsMcpSkillsScreen extends StatefulWidget {
  const ToolsMcpSkillsScreen({super.key, required this.store});

  final BothyStore store;

  @override
  State<ToolsMcpSkillsScreen> createState() => _ToolsMcpSkillsScreenState();
}

class _ToolsMcpSkillsScreenState extends State<ToolsMcpSkillsScreen> {
  static const Set<String> _deviceServerIds = <String>{
    DeviceToolServerIds.calendar,
    DeviceToolServerIds.notifications,
    DeviceToolServerIds.media,
  };

  @override
  void initState() {
    super.initState();
    unawaited(widget.store.refreshMcpStatus());
  }

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    final strings = AppStrings.of(context);

    return SettingsRouteScope(
      builder: (BuildContext context) => AnimatedBuilder(
        animation: widget.store,
        builder: (BuildContext context, Widget? _) {
          final state = widget.store.state;
          final basicTools = state.preferences.basicTools;
          final skills = state.preferences.runtimeSkills;
          final mcpServers = state.mcpProviders
              .where((McpProviderState p) => !_deviceServerIds.contains(p.id))
              .toList();

          return Scaffold(
          appBar: AppBar(
            title: Text(strings.settingsToolsTitle),
            actions: [
              IconButton(
                icon: const Icon(Icons.add_rounded),
                tooltip: strings.addMcpServer,
                onPressed: state.connected
                    ? () => _openMcpEditor(context)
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
              if (basicTools.isNotEmpty) ...[
                _Header(strings.basicToolsSection),
                Card(
                  clipBehavior: Clip.antiAlias,
                  child: Column(
                    children: [
                      for (var i = 0; i < basicTools.length; i++) ...[
                        if (i > 0) Divider(color: colors.borderSubtle),
                        SwitchListTile(
                          title: Text(basicTools[i].name),
                          subtitle: basicTools[i].description.isNotEmpty
                              ? Text(basicTools[i].description)
                              : null,
                          value: basicTools[i].enabled,
                          onChanged: state.connected && !basicTools[i].required
                              ? (bool on) => unawaited(
                                    runSettingsAction(
                                      context,
                                      widget.store,
                                      () => widget.store.setBasicTool(
                                        basicTools[i].name,
                                        enabled: on,
                                      ),
                                    ),
                                  )
                              : null,
                        ),
                      ],
                    ],
                  ),
                ),
                const SizedBox(height: 18),
              ],
              Row(
                children: [
                  Expanded(child: _Header(strings.mcpServersSection)),
                  TextButton.icon(
                    onPressed: state.connected
                        ? () => _openMcpEditor(context)
                        : null,
                    icon: const Icon(Icons.add_rounded, size: 18),
                    label: Text(strings.addMcpServer),
                  ),
                ],
              ),
              if (mcpServers.isEmpty)
                Card(
                  child: Padding(
                    padding: const EdgeInsets.all(16),
                    child: Text(
                      strings.noMcpServers,
                      style: TextStyle(color: colors.muted),
                    ),
                  ),
                )
              else
                Card(
                  clipBehavior: Clip.antiAlias,
                  child: Column(
                    children: [
                      for (var i = 0; i < mcpServers.length; i++) ...[
                        if (i > 0) Divider(color: colors.borderSubtle),
                        _McpProviderTile(
                          provider: mcpServers[i],
                          title: widget.store.mcpStatus.titles[mcpServers[i].id] ??
                              mcpServers[i].label,
                          connected: state.connected,
                          onToggle: (bool on) => unawaited(
                            runSettingsAction(
                              context,
                              widget.store,
                              () => widget.store.setMcpEnabled(
                                mcpServers[i].id,
                                enabled: on,
                              ),
                            ),
                          ),
                          onInspect: () => _inspectTools(
                            context,
                            mcpServers[i].id,
                            mcpServers[i].label,
                          ),
                          onEdit: mcpServers[i].server != null
                              ? () => _openMcpEditor(
                                    context,
                                    existing: mcpServers[i].server,
                                  )
                              : null,
                          onDelete: mcpServers[i].server != null
                              ? () => _confirmDeleteMcp(context, mcpServers[i])
                              : null,
                        ),
                      ],
                    ],
                  ),
                ),
              const SizedBox(height: 18),
              _Header(strings.skillsSection),
              if (skills.isEmpty)
                Card(
                  child: Padding(
                    padding: const EdgeInsets.all(16),
                    child: Text(
                      strings.noSkills,
                      style: TextStyle(color: colors.muted),
                    ),
                  ),
                )
              else
                Card(
                  clipBehavior: Clip.antiAlias,
                  child: Column(
                    children: [
                      for (var i = 0; i < skills.length; i++) ...[
                        if (i > 0) Divider(color: colors.borderSubtle),
                        SwitchListTile(
                          title: Text(skills[i].label),
                          subtitle: skills[i].description.isNotEmpty
                              ? Text(skills[i].description)
                              : null,
                          value: skills[i].enabled,
                          onChanged: state.connected
                              ? (bool on) => unawaited(
                                    runSettingsAction(
                                      context,
                                      widget.store,
                                      () => widget.store.setSkillEnabled(
                                        skills[i].id,
                                        enabled: on,
                                      ),
                                    ),
                                  )
                              : null,
                        ),
                      ],
                    ],
                  ),
                ),
            ],
          ),
        );
        },
      ),
    );
  }

  Future<void> _openMcpEditor(
    BuildContext context, {
    McpServer? existing,
  }) async {
    final secrets = existing != null
        ? (widget.store.mcpStatus.secrets[existing.id] ?? const McpSecretsView())
        : const McpSecretsView();
    await showDialog<bool>(
      context: context,
      builder: (BuildContext _) => _McpServerEditorDialog(
        store: widget.store,
        existing: existing,
        existingSecrets: secrets,
      ),
    );
  }

  Future<void> _inspectTools(
    BuildContext context,
    String providerId,
    String label,
  ) {
    final strings = AppStrings.of(context);
    return showModalBottomSheet<void>(
      context: context,
      isScrollControlled: true,
      builder: (BuildContext sheetContext) {
        return SafeArea(
          child: Padding(
            padding: const EdgeInsets.fromLTRB(20, 16, 20, 20),
            child: FutureBuilder<McpToolsView>(
              future: widget.store.listMcpTools(providerId),
              builder: (BuildContext context, AsyncSnapshot<McpToolsView> snap) {
                if (snap.connectionState == ConnectionState.waiting) {
                  return const SizedBox(
                    height: 120,
                    child: Center(child: CircularProgressIndicator()),
                  );
                }
                final view = snap.data;
                final tools = view?.tools ?? const <McpToolPreview>[];
                return Column(
                  mainAxisSize: MainAxisSize.min,
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    Text(label, style: Theme.of(context).textTheme.titleLarge),
                    const SizedBox(height: 12),
                    if (snap.hasError)
                      Text('${snap.error}')
                    else if (view?.unavailable != null)
                      Text(view!.unavailable!.describe())
                    else if (tools.isEmpty)
                      Text(strings.noToolsExposed)
                    else
                      Flexible(
                        child: ListView.separated(
                          shrinkWrap: true,
                          itemCount: tools.length,
                          separatorBuilder: (_, _) => const Divider(height: 12),
                          itemBuilder: (_, int i) {
                            final tool = tools[i];
                            return ListTile(
                              contentPadding: EdgeInsets.zero,
                              title: Text(
                                tool.title.isNotEmpty ? tool.title : tool.name,
                              ),
                              subtitle: Text(
                                tool.description.isNotEmpty
                                    ? tool.description
                                    : tool.name,
                              ),
                            );
                          },
                        ),
                      ),
                  ],
                );
              },
            ),
          ),
        );
      },
    );
  }

  Future<void> _confirmDeleteMcp(
    BuildContext context,
    McpProviderState provider,
  ) async {
    final strings = AppStrings.of(context);
    final ok = await showDialog<bool>(
      context: context,
      builder: (BuildContext dialogContext) => AlertDialog(
        title: Text(strings.deleteMcpConfirm),
        content: Text(provider.label),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(dialogContext).pop(false),
            child: Text(strings.cancel),
          ),
          FilledButton(
            onPressed: () => Navigator.of(dialogContext).pop(true),
            child: Text(strings.delete),
          ),
        ],
      ),
    );
    if (ok == true && context.mounted) {
      await runSettingsAction(
        context,
        widget.store,
        () => widget.store.deleteMcpServer(provider.id),
      );
    }
  }
}

/// Stateful MCP server add/edit dialog enforcing cross-origin credential protection,
/// preserving inputs on validation or server `Finding` errors, and disposing controllers cleanly.
class _McpServerEditorDialog extends StatefulWidget {
  const _McpServerEditorDialog({
    required this.store,
    this.existing,
    required this.existingSecrets,
  });

  final BothyStore store;
  final McpServer? existing;
  final McpSecretsView existingSecrets;

  @override
  State<_McpServerEditorDialog> createState() => _McpServerEditorDialogState();
}

class _McpServerEditorDialogState extends State<_McpServerEditorDialog> {
  late final TextEditingController _labelCtrl;
  late final TextEditingController _urlCtrl;
  late final TextEditingController _tokenCtrl;
  late final TextEditingController _headersCtrl;

  bool _clearSecrets = false;
  bool _saving = false;
  String? _errorMessage;

  @override
  void initState() {
    super.initState();
    _labelCtrl = TextEditingController(text: widget.existing?.label ?? '');
    _urlCtrl = TextEditingController(text: widget.existing?.url ?? '');
    _tokenCtrl = TextEditingController();
    _headersCtrl = TextEditingController();
    _urlCtrl.addListener(_onInputChanged);
    _tokenCtrl.addListener(_onInputChanged);
    _headersCtrl.addListener(_onInputChanged);
  }

  @override
  void dispose() {
    _urlCtrl.removeListener(_onInputChanged);
    _tokenCtrl.removeListener(_onInputChanged);
    _headersCtrl.removeListener(_onInputChanged);
    _labelCtrl.dispose();
    _urlCtrl.dispose();
    _tokenCtrl.dispose();
    _headersCtrl.dispose();
    super.dispose();
  }

  void _onInputChanged() {
    if (!mounted) return;
    setState(() => _errorMessage = null);
  }

  bool get _originChanged {
    final existing = widget.existing;
    if (existing == null || existing.url.trim().isEmpty) return false;
    return !UrlOrigin.sameOrigin(existing.url, _urlCtrl.text);
  }

  Future<void> _save() async {
    final strings = AppStrings.of(context);
    final label = _labelCtrl.text.trim();
    final url = _urlCtrl.text.trim();
    final token = _tokenCtrl.text.trim();
    final headers = _headersCtrl.text.trim();

    if (label.isEmpty || UrlOrigin.normalize(url) == null) {
      setState(() => _errorMessage = strings.mcpRequiredFieldsError);
      return;
    }

    final hasReplacement = token.isNotEmpty || headers.isNotEmpty;
    if (widget.existing != null &&
        _originChanged &&
        !_clearSecrets &&
        !hasReplacement) {
      setState(() => _errorMessage = strings.mcpOriginSecretsRequired);
      return;
    }

    setState(() {
      _saving = true;
      _errorMessage = null;
    });
    try {
      final scoped = await widget.store.runScopedAction<SaveResult>(
        () => widget.store.saveMcpServer(
          McpServerDraft(
            id: widget.existing?.id,
            label: label,
            url: url,
            token: token,
            headers: headers,
            clearSecrets: _clearSecrets,
          ),
          previousUrl: widget.existing?.url,
        ),
      );
      if (!mounted) return;
      final result = scoped.value;
      if (result.ok) {
        Navigator.of(context).pop(true);
      } else {
        setState(
          () => _errorMessage =
              result.error?.describe() ??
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
    final existing = widget.existing;
    final originChanged = _originChanged;

    return AlertDialog(
      title: Text(existing == null ? strings.addMcpServer : strings.edit),
      content: SizedBox(
        width: 360,
        child: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              TextField(
                controller: _labelCtrl,
                enabled: !_saving,
                decoration: InputDecoration(labelText: strings.mcpName),
              ),
              const SizedBox(height: 10),
              TextField(
                controller: _urlCtrl,
                enabled: !_saving,
                keyboardType: TextInputType.url,
                decoration: InputDecoration(labelText: strings.mcpUrl),
              ),
              const SizedBox(height: 10),
              TextField(
                controller: _tokenCtrl,
                enabled: !_saving,
                obscureText: true,
                decoration: InputDecoration(
                  labelText: strings.mcpToken,
                  helperText: widget.existingSecrets.token && !originChanged
                      ? strings.mcpSavedTokenHint
                      : null,
                ),
              ),
              const SizedBox(height: 10),
              TextField(
                controller: _headersCtrl,
                enabled: !_saving,
                maxLines: 3,
                decoration: InputDecoration(
                  labelText: strings.mcpHeaders,
                  helperText:
                      widget.existingSecrets.headers > 0 && !originChanged
                          ? strings.mcpSavedHeadersHint(
                              widget.existingSecrets.headers,
                            )
                          : null,
                ),
              ),
              if (existing != null) ...[
                const SizedBox(height: 8),
                CheckboxListTile(
                  contentPadding: EdgeInsets.zero,
                  controlAffinity: ListTileControlAffinity.leading,
                  title: Text(strings.mcpClearSecretsLabel),
                  subtitle: Text(
                    originChanged
                        ? strings.mcpOriginSecretsRequired
                        : strings.mcpClearSecretsHint,
                    style: Theme.of(context).textTheme.bodySmall,
                  ),
                  value: _clearSecrets,
                  onChanged: _saving
                      ? null
                      : (bool? checked) => setState(() {
                            _clearSecrets = checked == true;
                            _errorMessage = null;
                          }),
                ),
              ],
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

class _McpProviderTile extends StatelessWidget {
  const _McpProviderTile({
    required this.provider,
    required this.title,
    required this.connected,
    required this.onToggle,
    required this.onInspect,
    this.onEdit,
    this.onDelete,
  });

  final McpProviderState provider;
  final String title;
  final bool connected;
  final ValueChanged<bool> onToggle;
  final VoidCallback onInspect;
  final VoidCallback? onEdit;
  final VoidCallback? onDelete;

  @override
  Widget build(BuildContext context) {
    final strings = AppStrings.of(context);
    return Padding(
      padding: const EdgeInsets.fromLTRB(16, 10, 12, 10),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      title,
                      style: Theme.of(context)
                          .textTheme
                          .bodyLarge
                          ?.copyWith(fontWeight: FontWeight.w500),
                    ),
                    if (provider.server != null &&
                        provider.server!.url.isNotEmpty)
                      Text(
                        provider.server!.url,
                        style: Theme.of(context).textTheme.bodySmall,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                      ),
                  ],
                ),
              ),
              Switch(
                value: provider.enabled,
                onChanged: connected ? onToggle : null,
              ),
            ],
          ),
          const SizedBox(height: 4),
          Wrap(
            spacing: 8,
            children: [
              TextButton(
                onPressed: connected ? onInspect : null,
                child: Text(strings.inspectTools),
              ),
              if (onEdit != null)
                TextButton(
                  onPressed: connected ? onEdit : null,
                  child: Text(strings.edit),
                ),
              if (onDelete != null)
                TextButton(
                  onPressed: connected ? onDelete : null,
                  child: Text(strings.delete),
                ),
            ],
          ),
        ],
      ),
    );
  }
}

class _Header extends StatelessWidget {
  const _Header(this.text);

  final String text;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.only(left: 4, bottom: 8),
      child: Text(text, style: Theme.of(context).textTheme.labelMedium),
    );
  }
}
