part of 'bothy_store.dart';

/// Settings, device capability, MCP, memory, usage, and media extensions on [BothyStore].
extension BothyStoreSettings on BothyStore {
  Future<void> refreshServices() async {
    final client = _client;
    if (client == null || !_state.connected) return;
    try {
      final list = await client.listServices();
      if (_disposed) return;
      _services = list;
      _notifyNow();
    } catch (_) {
      // Keep last known catalog on transient failure.
    }
  }

  Future<String?> createProvider({
    required String label,
    required ModelProvider provider,
    required ProviderEndpoint endpoint,
    required String apiKey,
    required String model,
    required String baseUrl,
  }) async {
    String? createdId;
    await _guardAction(() async {
      createdId = await _requireClient().createProvider(
        label: label,
        provider: provider,
        endpoint: endpoint,
        apiKey: apiKey,
        model: model,
        baseUrl: baseUrl,
      );
    });
    return createdId;
  }

  Future<void> saveProvider({
    required ModelProvider provider,
    required ProviderEndpoint endpoint,
    required String model,
    required String baseUrl,
    String apiKey = '',
  }) =>
      _guardAction(
        () => _requireClient().saveProvider(
          provider: provider,
          endpoint: endpoint,
          model: model,
          baseUrl: baseUrl,
          apiKey: apiKey,
        ),
      );

  Future<void> deleteProvider(String profileId) =>
      _guardAction(() => _requireClient().deleteProvider(profileId));

  Future<List<String>> fetchProviderModels({
    required String profileId,
    required ModelProvider provider,
    required ProviderEndpoint endpoint,
    required String apiKey,
    required String model,
    required String baseUrl,
  }) =>
      _requireClient().fetchProviderModels(
        profileId: profileId,
        provider: provider,
        endpoint: endpoint,
        apiKey: apiKey,
        model: model,
        baseUrl: baseUrl,
      );

  Future<void> saveProviderModels(List<String> models) => _guardAction(
        () => _requireClient().saveProviderModels(
          editor: _state.configEditor,
          models: models,
        ),
      );

  Future<void> selectModel({
    ModelProvider? provider,
    String? profileId,
    bool? manualProfileEnabled,
    String? model,
    String? variant,
  }) =>
      _guardAction(
        () => _requireClient().selectModel(
          provider: provider,
          profileId: profileId,
          manualProfileEnabled: manualProfileEnabled,
          model: model,
          variant: variant,
        ),
      );

  Future<List<ModelSettingsView>> readModelSettings(List<String> models) =>
      _requireClient().readModelSettings(
        profile: _state.configEditor,
        models: models,
      );

  Future<void> saveModelSettings(List<ModelSettingsView> models) =>
      _guardAction(
        () => _requireClient().saveModelSettings(
          profile: _state.configEditor,
          models: models,
        ),
      );

  Future<void> setConfirmationMode(ConfirmationMode mode) => _guardAction(
        () => _requireClient().setRunSettings(confirmationMode: mode),
      );

  Future<void> toggleStream() =>
      _guardAction(() => _requireClient().setRunSettings(toggleStream: true));

  Future<void> setBasicTool(String name, {required bool enabled}) =>
      _guardAction(
        () => _requireClient().setBasicTool(name, enabled: enabled),
      );

  Future<void> setAndroidUse({required bool on}) =>
      _guardAction(() => _requireClient().setAndroidUse(on: on));

  Future<void> refreshDeviceStatus() async {
    final status = await _deviceBridge.getDeviceStatus();
    if (_disposed) return;
    _deviceStatus = status;
    _notifyNow();
  }

  Future<bool> openAccessibilitySettings() async {
    final opened = await _deviceBridge.openAccessibilitySettings();
    unawaited(refreshDeviceStatus());
    return opened;
  }

  Future<bool> openNotificationListenerSettings() async {
    final opened = await _deviceBridge.openNotificationListenerSettings();
    unawaited(refreshDeviceStatus());
    return opened;
  }

  Future<bool> requestCalendarPermissions() async {
    final granted = await _deviceBridge.requestCalendarPermissions();
    await refreshDeviceStatus();
    return granted;
  }

  Future<bool> requestNotificationPermission() async {
    final granted = await _deviceBridge.requestNotificationPermission();
    await refreshDeviceStatus();
    return granted;
  }

  Future<void> refreshMcpStatus() async {
    final client = _client;
    if (client == null || !_state.connected) return;
    try {
      final status = await client.readMcpStatus();
      if (_disposed) return;
      _mcpStatus = status;
      _notifyNow();
    } catch (_) {
      // Keep last status on transient error.
    }
  }

  Future<McpToolsView> listMcpTools(String providerId) =>
      _requireClient().listMcpTools(providerId);

  Future<void> setMcpEnabled(String id, {required bool enabled}) =>
      _guardAction(() async {
        await _requireClient().setMcpEnabled(id, enabled: enabled);
        await refreshMcpStatus();
      });

  Future<SaveResult> saveMcpServer(McpServerDraft draft) async {
    final result = await _requireClient().saveMcpServer(draft);
    await refreshMcpStatus();
    return result;
  }

  Future<void> deleteMcpServer(String id) => _guardAction(() async {
        await _requireClient().deleteMcpServer(id);
        await refreshMcpStatus();
      });

  Future<void> setSkillEnabled(String id, {required bool enabled}) =>
      _guardAction(() => _requireClient().setSkillEnabled(id, enabled: enabled));

  Future<void> setMemoryEnabled({required bool on}) =>
      _guardAction(() => _requireClient().setMemoryEnabled(on: on));

  Future<MemoryWriteResult> writeMemory({
    required MemoryCategory category,
    required String content,
    String? id,
  }) =>
      _requireClient().writeMemory(category: category, content: content, id: id);

  Future<void> deleteMemory(String id) =>
      _guardAction(() => _requireClient().deleteMemory(id));

  Future<bool> clearMemory() => _requireClient().clearMemory();

  Future<void> refreshUsage() async {
    final client = _client;
    if (client == null || !_state.connected) return;
    await _guardAction(() async {
      final data = await client.readUsage();
      if (_disposed) return;
      _usageData = data;
      _notifyNow();
    });
  }

  Future<bool> clearData({bool includeMemory = false}) async {
    final cleared = await _requireClient().clearData(
      also: includeMemory ? const <String>['memory'] : const <String>[],
    );
    if (cleared) {
      _pageCache.clear();
      _pictureCache.clear();
    }
    return cleared;
  }

  Future<String?> loadPageHtml(String reference) async {
    final cached = _pageCache.remove(reference);
    if (cached != null) {
      _pageCache[reference] = cached;
      return cached;
    }
    final client = _client;
    if (client == null || !_state.connected) return null;
    try {
      final result = await client.readPage(reference);
      final html = result.html;
      if (html != null && html.isNotEmpty) {
        _putLru(_pageCache, reference, html);
      }
      return html;
    } catch (_) {
      return null;
    }
  }

  Future<Uint8List?> loadPictureBytes(String reference) async {
    final cached = _pictureCache.remove(reference);
    if (cached != null) {
      _pictureCache[reference] = cached;
      return cached;
    }
    final client = _client;
    if (client == null || !_state.connected) return null;
    try {
      final result = await client.readPicture(reference);
      final raw = result.base64;
      if (raw == null || raw.isEmpty) return null;
      final bytes = base64Decode(raw);
      _putLru(_pictureCache, reference, bytes);
      return bytes;
    } catch (_) {
      return null;
    }
  }
}
