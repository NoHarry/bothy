part of 'app_strings.dart';

/// Settings, Device Control, MCP, Memory, Usage, and Appearance strings.
extension AppStringsSettings on AppStrings {
  // --- Settings Home ---
  String get settingsModelsTitle => _t('模型与服务', 'Models & Services');
  String get settingsModelsSubtitle => _t('服务商预设、API Key、模型参数与确认策略', 'Providers, API keys, context window & approval mode');
  String get settingsDeviceTitle => _t('设备与屏幕控制', 'Device & Screen Control');
  String get settingsDeviceSubtitle => _t('屏幕自动化、日历、通知与媒体控制', 'Android Use, calendar, notifications & media tools');
  String get settingsToolsTitle => _t('工具、MCP 与技能', 'Tools, MCP & Skills');
  String get settingsToolsSubtitle => _t('基础工具、HTTP MCP 服务与运行时技能', 'Basic tools, HTTP MCP servers & runtime skills');
  String get settingsMemoryTitle => _t('记忆管理', 'Memory');
  String get settingsMemorySubtitle => _t('查看、添加或清除小博记住的信息', 'View, add, edit, or clear remembered facts');
  String get settingsUsageTitle => _t('用量与数据', 'Usage & Data');
  String get settingsUsageSubtitle => _t('Token 统计、缓存命中率与清理本地数据', 'Token breakdown, cache hit rate & clear local data');
  String get settingsAppearanceTitle => _t('外观与语言', 'Appearance & Language');
  String get settingsAppearanceSubtitle => _t('主题模式、界面语言与调试连接', 'Theme mode, display language & debug transport');

  // --- Models & Services ---
  String get activeProfileSection => _t('当前配置', 'Active Profile');
  String get savedProfilesSection => _t('已保存配置', 'Saved Profiles');
  String get serviceCatalogSection => _t('快速添加官方服务', 'Quick Setup from Services');
  String get addCustomProvider => _t('添加自定义服务', 'Add Custom Provider');
  String get editProfile => _t('编辑当前配置', 'Edit Current Profile');
  String get profileName => _t('配置名称', 'Profile Name');
  String get providerType => _t('协议类型', 'Provider');
  String get endpointType => _t('接口协议', 'Endpoint');
  String get baseUrl => _t('接口地址 (Base URL)', 'Base URL');
  String get apiKey => _t('API Key', 'API Key');
  String get apiKeyBlankKeepsSaved => _t('留空则保留已保存密钥', 'Leave blank to keep saved key');
  String get providerOriginKeyRequired => _t(
        '接口地址来源或协议类型已变更，请重新输入新的 API Key。',
        'Base URL origin or provider changed. Enter a new API key.',
      );
  String get providerProfileChangedError => _t(
        '当前激活的配置在编辑期间已切换，请关闭后重新打开目标配置。',
        'Active profile changed while editing. Close and reopen the target profile.',
      );
  String get providerRequiredFieldsError => _t(
        '请填写有效的接口地址和模型名称。',
        'Enter a valid Base URL and model name.',
      );
  String get contextWindowInvalidError => _t(
        '上下文窗口必须是正整数（留空则使用默认值）。',
        'Context window must be a positive whole number (or blank for default).',
      );
  String get allowAllConfirmTitle => _t('确认开启「全部放行」？', 'Enable "Allow all"?');
  String get allowAllConfirmBody => _t(
        '开启后，本会话内的常规工具调用将不再逐次弹窗确认（敏感高风险操作仍会强制询问）。请仅在可信环境中使用。',
        'Normal tool calls in this session will run without per-call prompts (sensitive actions still ask). Use only in trusted environments.',
      );
  String get apiKeySavedBadge => _t('已保存密钥', 'Key saved');
  String get apiKeyMissingBadge => _t('未设密钥', 'No key');
  String get modelId => _t('模型名称', 'Model');
  String get fetchModels => _t('拉取模型列表', 'Fetch Models');
  String get modelParameters => _t('模型上下文与视觉设置', 'Model Context & Vision');
  String get contextWindowLabel => _t('上下文窗口（Token）', 'Context Window (tokens)');
  String get contextWindowHint => _t('留空使用默认值', 'Blank for default');
  String get visionInputLabel => _t('支持图像输入', 'Image Input (Vision)');
  String get approvalModeSection => _t('工具调用确认策略', 'Tool Approval Policy');
  String get streamingReplyLabel => _t('流式输出回复', 'Stream Responses');
  String get streamStateUncertainSubtitle => _t(
        '流式状态待服务端确认，请刷新同步后再切换',
        'Streaming state awaiting server confirmation; refresh to sync before toggling.',
      );
  String get streamConfirmTimeoutError => _t(
        '流式开关状态未收到服务端确认，请刷新或重连后再试。',
        'Streaming state update was not confirmed by server. Refresh or reconnect before retrying.',
      );
  String get settingsActionFailed => _t('设置操作失败，请重试。', 'Settings update failed. Please try again.');
  String get deleteProfileConfirm => _t('删除该模型配置？', 'Delete this provider profile?');

  String confirmationModeLabel(ConfirmationMode mode) => switch (mode) {
        ConfirmationMode.askEveryTime => _t('每次询问（推荐）', 'Ask every time'),
        ConfirmationMode.allowConfirmedDomains => _t('已确认域放行', 'Allow confirmed domains'),
        ConfirmationMode.allowAllSession => _t('全部放行（慎用）', 'Allow all'),
        ConfirmationMode.denyAll => _t('全部拒绝', 'Deny all'),
      };

  // --- Device & Screen Control ---
  String get screenControlSection => _t('屏幕控制 (Android Use)', 'Screen Control (Android Use)');
  String get screenControlDesc => _t(
        '允许小博通过 Android 无障碍服务读取并操作手机屏幕。',
        'Allow Bothy to inspect and operate your phone screen via Android Accessibility.',
      );
  String get accessibilityService => _t('无障碍服务', 'Accessibility Service');
  String get openAccessibilitySettings => _t('打开无障碍设置', 'Open Accessibility Settings');
  String get openAccessibilitySettingsFailed => _t(
        '无法打开系统无障碍设置，请前往系统设置手动开启。',
        'Unable to open Accessibility settings. Please open system settings manually.',
      );
  String get deviceToolsSection => _t('本机设备工具', 'Device Tools');
  String get calendarTool => _t('日历', 'Calendar');
  String get notificationTool => _t('通知', 'Notifications');
  String get mediaTool => _t('媒体控制', 'Media Control');
  String get permissionGranted => _t('已授权', 'Granted');
  String get permissionNeeded => _t('需要权限', 'Permission needed');
  String get grantPermission => _t('申请权限', 'Grant Permission');
  String get openNotificationAccess => _t('打开通知使用权', 'Open Notification Access');
  String get openNotificationAccessFailed => _t(
        '无法打开通知使用权设置，请前往系统设置手动开启。',
        'Unable to open Notification Access settings. Please open system settings manually.',
      );
  String get devicePermissionRequestFailed => _t(
        '无法发起系统权限申请，请稍后重试。',
        'Unable to request system permission. Please try again.',
      );
  String get accessibilityConnectedLabel => _t('已连接', 'Connected');
  String get accessibilityWaitingLabel => _t('等待系统绑定', 'Waiting for service');

  String androidUseStateLabel(AndroidUseState state) => switch (state) {
        AndroidUseState.off => _t('已关闭', 'Off'),
        AndroidUseState.connected => _t('运行中', 'Connected'),
        AndroidUseState.waiting => _t('等待授权/绑定', 'Waiting'),
        AndroidUseState.failed => _t('连接异常', 'Failed'),
      };

  // --- Tools, MCP & Skills ---
  String get basicToolsSection => _t('基础工具', 'Basic Tools');
  String get mcpServersSection => _t('HTTP MCP 服务', 'HTTP MCP Servers');
  String get skillsSection => _t('运行时技能', 'Runtime Skills');
  String get addMcpServer => _t('添加 MCP 服务', 'Add MCP Server');
  String get mcpName => _t('名称', 'Label');
  String get mcpUrl => _t('服务地址 (URL)', 'Server URL');
  String get mcpToken => _t('Bearer Token（选填）', 'Bearer Token (optional)');
  String get mcpHeaders => _t('请求头（每行 Key: Value）', 'Headers (Key: Value per line)');
  String get mcpClearSecretsLabel => _t('清除已保存凭据', 'Clear saved credentials');
  String get mcpClearSecretsHint => _t(
        '勾选后将清除原保存的 Token、请求头和查询凭据',
        'Check to clear saved token, headers, and query credentials',
      );
  String get mcpOriginSecretsRequired => _t(
        '服务地址域名已变更。请勾选「清除已保存凭据」或填写新的认证凭据。',
        'Server URL origin changed. Check "Clear saved credentials" or provide replacement credentials.',
      );
  String get mcpRequiredFieldsError => _t(
        '请填写服务名称和有效的服务地址。',
        'Enter a server label and valid server URL.',
      );
  String get mcpSavedTokenHint => _t(
        '已保存 Token（同源编辑留空可保留）',
        'Saved token kept on same-origin edit',
      );
  String mcpSavedHeadersHint(int count) => _t(
        '已保存 $count 个请求头（同源编辑留空可保留）',
        '$count saved headers kept on same-origin edit',
      );
  String get inspectTools => _t('查看工具', 'Inspect Tools');
  String get noMcpServers => _t('尚未添加外部 HTTP MCP 服务', 'No custom HTTP MCP servers');
  String get noSkills => _t('当前无可用技能', 'No runtime skills available');
  String get noToolsExposed => _t('该服务未返回工具', 'No tools reported');
  String get deleteMcpConfirm => _t('删除该 MCP 服务？', 'Delete this MCP server?');

  // --- Memory ---
  String get memoryMasterToggle => _t('启用长期记忆', 'Enable Long-Term Memory');
  String get memoryMasterSubtitle => _t(
        '在对话中记住你的偏好、常用地点与个人信息。',
        'Remember preferences, places, and facts across chats.',
      );
  String get addMemory => _t('添加记忆', 'Add Memory');
  String get editMemory => _t('编辑记忆', 'Edit Memory');
  String get clearAllMemories => _t('清空全部记忆', 'Clear All Memories');
  String get clearMemoryConfirm => _t('确定清空所有已保存的记忆？', 'Clear all saved memories?');
  String get clearMemoryFailed => _t('清空记忆失败，请重试。', 'Failed to clear memories. Please try again.');
  String get noMemories => _t('还没有保存的记忆', 'No memories saved yet');
  String get memoryCategoryLabel => _t('分类', 'Category');
  String get memoryContentLabel => _t('记忆内容（最多 100 字）', 'Memory content (max 100 chars)');

  String memoryCategoryName(MemoryCategory category) => switch (category) {
        MemoryCategory.identity => _t('个人身份', 'Identity'),
        MemoryCategory.places => _t('常用地点', 'Places'),
        MemoryCategory.home => _t('家庭与设备', 'Home'),
        MemoryCategory.media => _t('影音偏好', 'Media'),
        MemoryCategory.travel => _t('出行习惯', 'Travel'),
        MemoryCategory.people => _t('联系人', 'People'),
        MemoryCategory.other => _t('其他', 'Other'),
      };

  // --- Usage & Data ---
  String get totalTokensLabel => _t('总 Token', 'Total Tokens');
  String get totalRequestsLabel => _t('请求次数', 'Requests');
  String get cacheHitLabel => _t('缓存命中率', 'Cache Hit');
  String get estimatedCostLabel => _t('估算费用', 'Est. Cost');
  String get estimatedCostPartialLabel => _t('估算费用（部分）', 'Est. Cost (partial)');
  String get estimatedCostPartialNote => _t(
        '部分已使用模型缺少价格信息，估算费用仅覆盖已定价模型。',
        'Some models lack pricing data; estimate covers priced models only.',
      );
  String get usageByModelSection => _t('按模型统计', 'By Model');
  String get usageByDaySection => _t('按日期统计', 'By Day');
  String get noUsageYet => _t('暂无用量记录', 'No usage recorded yet');
  String get localDataSection => _t('本地数据管理', 'Local Data');
  String get clearConversations => _t('清空所有对话', 'Clear All Conversations');
  String get clearAllData => _t('清空对话与记忆', 'Clear Conversations & Memory');
  String get clearDataSuccess => _t('已清空所选数据', 'Selected data cleared');
  String get clearDataFailed => _t('清空数据失败，请重试。', 'Failed to clear data. Please try again.');
  String get clearConversationsConfirm => _t(
        '将删除本机所有对话历史（保留记忆与模型配置）。',
        'Deletes all local conversation history while keeping memories and provider settings.',
      );
  String get clearAllDataConfirm => _t(
        '将删除本机所有对话历史与长期记忆（保留模型配置）。',
        'Deletes all local conversations and long-term memories while keeping provider settings.',
      );

  // --- Appearance & Language ---
  String get themeSection => _t('主题外观', 'Theme');
  String get themeSystem => _t('跟随系统', 'System');
  String get themeLight => _t('浅色纸感', 'Light');
  String get themeDark => _t('深色炭黑', 'Dark');
  String get languageSection => _t('显示语言', 'Language');
  String get languageSystem => _t('跟随系统', 'System');
  String get languageZh => '中文';
  String get languageEn => 'English';
  String get debugTransportSection => _t('调试传输通道 (Debug)', 'Debug Transport');
  String get transportEmbedded => _t('内置引擎 (PlatformChannel)', 'Embedded (PlatformChannel)');
  String get transportTcp => _t('调试 TCP (Socket)', 'Debug TCP (Socket)');
  String get tcpHostLabel => _t('主机地址', 'Host');
  String get tcpPortLabel => _t('端口', 'Port');
  String get reconnectNow => _t('保存并重连', 'Save & Reconnect');
}
