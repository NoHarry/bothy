part of 'bothy_store.dart';

/// Protocol v3 config, catalog, device capability, memory, usage, and media extensions on [BothyStore].
extension BothyStoreSettings on BothyStore {
  Future<void> refreshServices() async {
    final client = _client;
    final generation = _connectGeneration;
    if (client == null || !_state.connected) return;
    try {
      final list = await client.listServices();
      if (_disposed || generation != _connectGeneration) return;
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
    final providerId = label.trim().isEmpty
        ? provider.wire.toLowerCase()
        : label.trim().toLowerCase().replaceAll(RegExp(r'[^a-z0-9._-]+'), '-');
    final ok = await _guardAction(() async {
      final snap = await _requireClient().connectProvider(
        providerId: providerId,
        baseUrl: baseUrl,
        wire: _wireForEndpoint(endpoint),
        model: model,
        apiKey: apiKey.trim().isEmpty ? null : apiKey.trim(),
        setActive: true,
      );
      if (!_disposed) {
        _state = _state.copyWith(config: snap);
        _notifyNow();
      }
    });
    return ok ? providerId : null;
  }

  Future<bool> saveProvider({
    required ModelProvider provider,
    required ProviderEndpoint endpoint,
    required String model,
    required String baseUrl,
    String apiKey = '',
    String? expectedProfileId,
  }) async {
    final editor = _state.configEditor;
    if (expectedProfileId != null &&
        expectedProfileId.isNotEmpty &&
        editor.profileId.isNotEmpty &&
        expectedProfileId != editor.profileId) {
      _recordActionError('Active profile changed while editing.');
      return false;
    }
    final keyChangedBoundary = editor.provider != provider ||
        !UrlOrigin.sameOrigin(editor.baseUrl, baseUrl);
    if (editor.hasApiKey && apiKey.trim().isEmpty && keyChangedBoundary) {
      _recordActionError(
        'Cannot retain saved API key across base URL origin or provider change.',
      );
      return false;
    }
    return _guardAction(() async {
      final snap = await _requireClient().connectProvider(
        providerId: expectedProfileId?.isNotEmpty == true
            ? expectedProfileId
            : (_state.config.providerId.isNotEmpty
                ? _state.config.providerId
                : provider.wire.toLowerCase()),
        baseUrl: baseUrl,
        wire: _wireForEndpoint(endpoint),
        model: model,
        apiKey: apiKey.trim().isEmpty ? null : apiKey.trim(),
        setActive: true,
      );
      if (!_disposed) {
        _state = _state.copyWith(config: snap);
        _notifyNow();
      }
    });
  }

  Future<bool> deleteProvider(String profileId) async {
    _recordActionError('Switch providers via Configure Provider.');
    return false;
  }

  Future<List<String>> fetchProviderModels({
    required String profileId,
    required ModelProvider provider,
    required ProviderEndpoint endpoint,
    required String apiKey,
    required String model,
    required String baseUrl,
  }) =>
      _requireClient().fetchConfigModels(
        providerId: profileId.isNotEmpty ? profileId : provider.wire.toLowerCase(),
        baseUrl: baseUrl.isNotEmpty ? baseUrl : null,
      );

  Future<bool> saveProviderModels(List<String> models) async => true;

  Future<bool> selectModel({
    ModelProvider? provider,
    String? profileId,
    bool? manualProfileEnabled,
    String? model,
    String? variant,
  }) =>
      _guardAction(() async {
        final client = _requireClient();
        ConfigSnapshotDto? snap;
        if (model != null && model.trim().isNotEmpty) {
          snap = await client.setConfigModel(
            providerId: profileId,
            model: model.trim(),
            setActive: true,
          );
        }
        if (variant != null) {
          snap = await client.setConfigOption('reasoningEffort', variant);
        }
        if (snap != null && !_disposed) {
          _state = _state.copyWith(config: snap);
          _notifyNow();
        }
      });

  Future<List<ModelSettingsView>> readModelSettings(
    List<String> models, {
    ProviderEditState? profile,
  }) async =>
      models.map((String m) => ModelSettingsView(model: m)).toList();

  Future<bool> saveModelSettings(
    List<ModelSettingsView> models, {
    ProviderEditState? profile,
  }) async =>
      true;

  Future<bool> setConfirmationMode(ConfirmationMode mode) => _guardAction(() async {
        final target = ApprovalMode.fromConfirmationMode(mode);
        final snap =
            await _requireClient().setConfigOption('approvalMode', target.wire);
        if (!_disposed) {
          _state = _state.copyWith(config: snap);
          _notifyNow();
        }
      });

  Future<bool> setReasoningEffort(String? effort) => _guardAction(() async {
        final snap =
            await _requireClient().setConfigOption('reasoningEffort', effort);
        if (!_disposed) {
          _state = _state.copyWith(config: snap);
          _notifyNow();
        }
      });

  Future<bool> setBasicTool(String name, {required bool enabled}) async => true;

  Future<bool> setAndroidUse({required bool on}) =>
      _guardAction(() => _requireClient().setAndroidUse(on: on));

  Future<void> refreshDeviceStatus() async {
    final status = await _deviceBridge.getDeviceStatus();
    if (_disposed) return;
    _deviceStatus = status;
    _notifyNow();
  }

  Future<bool> openAccessibilitySettings() async {
    try {
      final opened = await _deviceBridge.openAccessibilitySettings();
      unawaited(refreshDeviceStatus());
      if (!opened && !_disposed) {
        _recordActionError(BothyStore.openAccessibilitySettingsFailedError);
      }
      return opened;
    } catch (_) {
      unawaited(refreshDeviceStatus());
      if (!_disposed) {
        _recordActionError(BothyStore.openAccessibilitySettingsFailedError);
      }
      return false;
    }
  }

  Future<bool> openNotificationListenerSettings() async {
    try {
      final opened = await _deviceBridge.openNotificationListenerSettings();
      unawaited(refreshDeviceStatus());
      if (!opened && !_disposed) {
        _recordActionError(
          BothyStore.openNotificationListenerSettingsFailedError,
        );
      }
      return opened;
    } catch (_) {
      unawaited(refreshDeviceStatus());
      if (!_disposed) {
        _recordActionError(
          BothyStore.openNotificationListenerSettingsFailedError,
        );
      }
      return false;
    }
  }

  Future<bool> requestCalendarPermissions() async {
    try {
      final granted = await _deviceBridge.requestCalendarPermissions();
      await refreshDeviceStatus();
      return granted;
    } catch (_) {
      await refreshDeviceStatus();
      if (!_disposed) {
        _recordActionError(BothyStore.requestPermissionFailedError);
      }
      return false;
    }
  }

  Future<bool> requestNotificationPermission() async {
    try {
      final granted = await _deviceBridge.requestNotificationPermission();
      await refreshDeviceStatus();
      return granted;
    } catch (_) {
      await refreshDeviceStatus();
      if (!_disposed) {
        _recordActionError(BothyStore.requestPermissionFailedError);
      }
      return false;
    }
  }

  Future<void> refreshMcpStatus() async {
    // Device tool servers are managed via deviceTools/* on Android.
  }

  Future<McpToolsView> listMcpTools(String providerId) async =>
      const McpToolsView(tools: <McpToolPreview>[]);

  Future<bool> setMcpEnabled(String id, {required bool enabled}) =>
      _guardAction(() => _requireClient().setDeviceToolEnabled(id, enabled: enabled));

  Future<SaveResult> saveMcpServer(
    McpServerDraft draft, {
    String? previousUrl,
  }) async =>
      const SaveResult();

  Future<bool> deleteMcpServer(String id) async => true;

  Future<bool> setSkillEnabled(String id, {required bool enabled}) async => true;

  Future<void> refreshMemory() async {
    final client = _client;
    final generation = _connectGeneration;
    if (client == null || !_state.connected) return;
    try {
      final view = await client.readMemory();
      if (_disposed || generation != _connectGeneration) return;
      _state = _state.copyWith(memory: view);
      _notifyNow();
    } catch (_) {
      // Keep last known memory snapshot on transient failure.
    }
  }

  Future<bool> setMemoryEnabled({required bool on}) => _guardAction(() async {
        await _requireClient().setMemoryEnabled(on: on);
        await refreshMemory();
      });

  Future<MemoryWriteResult> writeMemory({
    required MemoryCategory category,
    required String content,
    String? id,
  }) async {
    try {
      final res = await _requireClient().writeMemory(
        category: category,
        content: content,
        id: id,
      );
      if (res.saved) await refreshMemory();
      return res;
    } catch (error) {
      final message = _describeError(error);
      if (!_disposed) _recordActionError(message);
      return MemoryWriteResult(
        saved: false,
        refusal: Finding(code: 'TEXT', args: <String>[message]),
      );
    }
  }

  Future<bool> deleteMemory(String id) => _guardAction(() async {
        await _requireClient().deleteMemory(id);
        await refreshMemory();
      });

  Future<bool> clearMemory() async {
    var done = false;
    final ok = await _guardAction(() async {
      done = await _requireClient().clearMemory();
      if (done) await refreshMemory();
    });
    if (ok && !done && !_disposed) {
      _recordActionError(BothyStore.clearMemoryFailedError);
    }
    return ok && done;
  }

  Future<bool> refreshUsage() async {
    final client = _client;
    final generation = _connectGeneration;
    final epoch = _dataEpoch;
    if (client == null || !_state.connected) return false;
    return _guardAction(() async {
      final data = await client.readUsage();
      if (_disposed ||
          generation != _connectGeneration ||
          epoch != _dataEpoch) {
        return;
      }
      _usageData = data;
      _notifyNow();
    });
  }

  Future<bool> clearData({bool includeMemory = false}) async {
    final generation = _connectGeneration;
    var cleared = false;
    final ok = await _guardAction(() async {
      cleared = await _requireClient().clearData(
        also: includeMemory ? const <String>['memory'] : const <String>[],
      );
      if (cleared && !_disposed && generation == _connectGeneration) {
        _dataEpoch++;
        _pageCache.clear();
        _pictureCache.clear();
        _usageData = null;
        await refreshSessions();
        if (includeMemory) await refreshMemory();
        _notifyNow();
      }
    });
    if (ok && !cleared && !_disposed && generation == _connectGeneration) {
      _recordActionError(BothyStore.clearDataFailedError);
    }
    return ok && cleared;
  }

  Future<String?> loadPageHtml(String reference) async {
    final generation = _connectGeneration;
    final epoch = _dataEpoch;
    final client = _client;
    if (client == null || !_state.connected) return null;
    final cached = _pageCache.remove(reference);
    if (cached != null) {
      _pageCache[reference] = cached;
      return cached;
    }
    try {
      final result = await client.readPage(reference);
      if (_disposed ||
          generation != _connectGeneration ||
          epoch != _dataEpoch) {
        return null;
      }
      final html = result.html;
      if (html != null && html.isNotEmpty) _putLru(_pageCache, reference, html);
      return html;
    } catch (_) {
      return null;
    }
  }

  Future<Uint8List?> loadPictureBytes(String reference) async {
    final generation = _connectGeneration;
    final epoch = _dataEpoch;
    final client = _client;
    if (client == null || !_state.connected) return null;
    final cached = _pictureCache.remove(reference);
    if (cached != null) {
      _pictureCache[reference] = cached;
      return cached;
    }
    try {
      final result = await client.readPicture(reference);
      if (_disposed ||
          generation != _connectGeneration ||
          epoch != _dataEpoch) {
        return null;
      }
      final raw = result.base64;
      if (raw == null || raw.isEmpty) return null;
      final bytes = base64Decode(raw);
      _putLru(_pictureCache, reference, bytes);
      return bytes;
    } catch (_) {
      return null;
    }
  }

  static String _wireForEndpoint(ProviderEndpoint endpoint) => switch (endpoint) {
        ProviderEndpoint.messages => 'anthropic_messages',
        ProviderEndpoint.responses => 'openai_responses',
        ProviderEndpoint.chatCompletions => 'chat_completions',
      };
}
