part of 'bothy_store.dart';

/// Settings, device capability, MCP, memory, usage, and media extensions on [BothyStore].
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
    String? createdId;
    final ok = await _guardAction(() async {
      createdId = await _requireClient().createProvider(
        label: label,
        provider: provider,
        endpoint: endpoint,
        apiKey: apiKey,
        model: model,
        baseUrl: baseUrl,
      );
    });
    return ok ? createdId : null;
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
        editor.profileId != expectedProfileId) {
      _recordActionError(
        'Active profile changed while editing ($expectedProfileId != ${editor.profileId}).',
      );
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
    return _guardAction(
      () => _requireClient().saveProvider(
        provider: provider,
        endpoint: endpoint,
        model: model,
        baseUrl: baseUrl,
        apiKey: apiKey,
      ),
    );
  }

  Future<bool> deleteProvider(String profileId) =>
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

  Future<bool> saveProviderModels(List<String> models) => _guardAction(
        () => _requireClient().saveProviderModels(
          editor: _state.configEditor,
          models: models,
        ),
      );

  Future<bool> selectModel({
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

  Future<List<ModelSettingsView>> readModelSettings(
    List<String> models, {
    ProviderEditState? profile,
  }) =>
      _requireClient().readModelSettings(
        profile: profile ?? _state.configEditor,
        models: models,
      );

  Future<bool> saveModelSettings(
    List<ModelSettingsView> models, {
    ProviderEditState? profile,
  }) =>
      _guardAction(
        () => _requireClient().saveModelSettings(
          profile: profile ?? _state.configEditor,
          models: models,
        ),
      );

  Future<bool> setConfirmationMode(ConfirmationMode mode) => _guardAction(
        () => _requireClient().setRunSettings(confirmationMode: mode),
      );

  /// Drives streaming state toward [desired], serializing in-flight toggles,
  /// awaiting authoritative `ModelSection` confirmation before releasing busy state,
  /// coalescing repeated/opposite requests against the pending target, marking
  /// [BothyState.streamStateUncertain] whenever a transmitted toggle hits either a
  /// confirmation timeout OR an uncertain RPC timeout/transport error (while keeping
  /// explicit remote JSON-RPC rejections recoverable), and refusing further raw
  /// toggles until authoritative state arrives.
  Future<bool> setStreamEnabled(bool desired) async {
    if (_disposed || !_state.connected) return false;
    if (_state.streamStateUncertain) {
      _uncertainDesiredStreamTarget = desired;
      _recordActionError(BothyStore.streamConfirmTimeoutError);
      return false;
    }
    _desiredStreamTarget = desired;
    if (_streamToggleInFlight) return true;
    if (_state.stream == desired) {
      _desiredStreamTarget = null;
      return true;
    }

    final generation = _connectGeneration;
    _streamToggleInFlight = true;
    _notifyNow();

    var ok = true;
    try {
      while (!_disposed &&
          generation == _connectGeneration &&
          _state.connected &&
          !_state.streamStateUncertain &&
          _desiredStreamTarget != null &&
          _state.stream != _desiredStreamTarget) {
        final targetForStep = _desiredStreamTarget!;
        _pendingStreamTarget = targetForStep;
        _notifyNow();
        try {
          await _requireClient().setRunSettings(toggleStream: true);
        } catch (error) {
          ok = false;
          if (!_disposed && generation == _connectGeneration) {
            final knownNotApplied = error is JsonRpcException &&
                (error.isRemoteRejection ||
                    error.origin == JsonRpcErrorOrigin.localValidation);
            if (!knownNotApplied &&
                _state.connected &&
                _state.stream != targetForStep) {
              _uncertainDesiredStreamTarget =
                  _desiredStreamTarget ?? targetForStep;
              _state = _state.copyWith(streamStateUncertain: true);
              _recordActionError(
                BothyStore.streamConfirmTimeoutError,
                notify: false,
              );
            } else {
              _recordActionError(_describeError(error), notify: false);
            }
          }
          break;
        }
        if (_disposed || generation != _connectGeneration) {
          ok = false;
          break;
        }
        if (_state.stream != targetForStep) {
          final confirmed = await _waitForStreamConfirmation(
            generation,
            targetForStep,
          );
          if (!confirmed || _disposed || generation != _connectGeneration) {
            if (!_disposed &&
                generation == _connectGeneration &&
                _state.connected &&
                _state.stream != targetForStep) {
              _uncertainDesiredStreamTarget =
                  _desiredStreamTarget ?? targetForStep;
              _state = _state.copyWith(streamStateUncertain: true);
              _recordActionError(
                BothyStore.streamConfirmTimeoutError,
                notify: false,
              );
            }
            ok = false;
            break;
          }
        }
      }
      return ok && !_disposed && generation == _connectGeneration;
    } finally {
      if (generation == _connectGeneration) {
        _completeStreamConfirmWait(false);
        _streamToggleInFlight = false;
        _pendingStreamTarget = null;
        _desiredStreamTarget = null;
        if (!_disposed) _notifyNow();
      }
    }
  }

  Future<bool> toggleStream() => setStreamEnabled(!effectiveStream);

  void _onStateChangedForStream(JsonRpcNotification notification) {
    _checkStreamConfirmation();
    final rawSection = asJsonMap(notification.params)['section'];
    if (rawSection is Map<Object?, Object?> &&
        asJsonMap(rawSection)['type']?.toString() == 'model' &&
        !_state.streamStateUncertain &&
        _uncertainDesiredStreamTarget != null) {
      final desired = _uncertainDesiredStreamTarget!;
      _uncertainDesiredStreamTarget = null;
      if (!_streamToggleInFlight && _state.stream != desired) {
        unawaited(setStreamEnabled(desired));
      }
    }
  }

  void _checkStreamConfirmation() {
    final target = _pendingStreamTarget;
    if (target != null && _state.stream == target) {
      _completeStreamConfirmWait(true);
    }
  }

  Future<bool> _waitForStreamConfirmation(int generation, bool target) {
    if (_disposed || generation != _connectGeneration || !_state.connected) {
      return Future<bool>.value(false);
    }
    if (_state.stream == target) return Future<bool>.value(true);
    _completeStreamConfirmWait(false);
    final completer = Completer<bool>();
    _streamConfirmCompleter = completer;
    _streamConfirmTimer = Timer(_streamConfirmTimeout, () {
      _completeStreamConfirmWait(false);
    });
    return completer.future;
  }

  void _completeStreamConfirmWait(bool confirmed) {
    _streamConfirmTimer?.cancel();
    _streamConfirmTimer = null;
    final completer = _streamConfirmCompleter;
    _streamConfirmCompleter = null;
    if (completer != null && !completer.isCompleted) {
      completer.complete(confirmed);
    }
  }

  void _resetStreamToggleState() {
    _completeStreamConfirmWait(false);
    _streamToggleInFlight = false;
    _pendingStreamTarget = null;
    _desiredStreamTarget = null;
    _uncertainDesiredStreamTarget = null;
  }

  Future<bool> setBasicTool(String name, {required bool enabled}) =>
      _guardAction(
        () => _requireClient().setBasicTool(name, enabled: enabled),
      );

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
    final client = _client;
    final generation = _connectGeneration;
    if (client == null || !_state.connected) return;
    try {
      final status = await client.readMcpStatus();
      if (_disposed || generation != _connectGeneration) return;
      _mcpStatus = status;
      _notifyNow();
    } catch (_) {
      // Keep last status on transient error.
    }
  }

  Future<McpToolsView> listMcpTools(String providerId) =>
      _requireClient().listMcpTools(providerId);

  Future<bool> setMcpEnabled(String id, {required bool enabled}) =>
      _guardAction(() async {
        await _requireClient().setMcpEnabled(id, enabled: enabled);
        await refreshMcpStatus();
      });

  Future<SaveResult> saveMcpServer(
    McpServerDraft draft, {
    String? previousUrl,
  }) async {
    if (draft.id != null && draft.id!.isNotEmpty) {
      final existingUrl = previousUrl ?? _existingMcpUrl(draft.id!);
      final originChanged = existingUrl != null &&
          existingUrl.isNotEmpty &&
          !UrlOrigin.sameOrigin(existingUrl, draft.url);
      final hasReplacement = draft.token.trim().isNotEmpty ||
          draft.headers.trim().isNotEmpty ||
          draft.query.isNotEmpty;
      if (originChanged && !draft.clearSecrets && !hasReplacement) {
        return const SaveResult(
          error: Finding(
            code: 'SAVED_KEY_MOVES',
            args: <String>[
              'Server URL origin changed. Check "Clear saved credentials" or provide replacement credentials.',
            ],
          ),
        );
      }
    }
    try {
      final result = await _requireClient().saveMcpServer(draft);
      if (result.ok) {
        await refreshMcpStatus();
      }
      return result;
    } catch (error) {
      final message = _describeError(error);
      if (!_disposed) {
        _recordActionError(message);
      }
      return SaveResult(
        error: Finding(code: 'TEXT', args: <String>[message]),
      );
    }
  }

  String? _existingMcpUrl(String id) {
    for (final provider in _state.mcpProviders) {
      if (provider.id == id && provider.server != null) {
        return provider.server!.url;
      }
    }
    return null;
  }

  Future<bool> deleteMcpServer(String id) => _guardAction(() async {
        await _requireClient().deleteMcpServer(id);
        await refreshMcpStatus();
      });

  Future<bool> setSkillEnabled(String id, {required bool enabled}) =>
      _guardAction(() => _requireClient().setSkillEnabled(id, enabled: enabled));

  Future<bool> setMemoryEnabled({required bool on}) =>
      _guardAction(() => _requireClient().setMemoryEnabled(on: on));

  Future<MemoryWriteResult> writeMemory({
    required MemoryCategory category,
    required String content,
    String? id,
  }) async {
    try {
      return await _requireClient().writeMemory(
        category: category,
        content: content,
        id: id,
      );
    } catch (error) {
      final message = _describeError(error);
      if (!_disposed) {
        _recordActionError(message);
      }
      return MemoryWriteResult(
        saved: false,
        refusal: Finding(code: 'TEXT', args: <String>[message]),
      );
    }
  }

  Future<bool> deleteMemory(String id) =>
      _guardAction(() => _requireClient().deleteMemory(id));

  Future<bool> clearMemory() async {
    var done = false;
    final ok = await _guardAction(() async {
      done = await _requireClient().clearMemory();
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
      if (html != null && html.isNotEmpty) {
        _putLru(_pageCache, reference, html);
      }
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
}
