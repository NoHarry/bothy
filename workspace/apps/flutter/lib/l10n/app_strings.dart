import 'package:material_ui/material_ui.dart';

import '../protocol/models.dart';
import '../protocol/settings_models.dart';

part 'app_strings_settings.dart';

/// Bilingual (中文 & English) localized strings for Bothy Mobile.
class AppStrings {
  const AppStrings({required this.isZh});

  final bool isZh;

  static AppStrings of(BuildContext context) {
    final locale = Localizations.maybeLocaleOf(context);
    return forLocale(locale);
  }

  static AppStrings forLocale(Locale? locale) {
    final code = locale?.languageCode.toLowerCase() ?? 'en';
    return AppStrings(isZh: code == 'zh');
  }

  String _t(String zh, String en) => isZh ? zh : en;

  // --- Common ---
  String get appTitle => 'Bothy';
  String get ok => _t('确定', 'OK');
  String get cancel => _t('取消', 'Cancel');
  String get save => _t('保存', 'Save');
  String get delete => _t('删除', 'Delete');
  String get add => _t('添加', 'Add');
  String get edit => _t('编辑', 'Edit');
  String get retry => _t('重试', 'Retry');
  String get refresh => _t('刷新', 'Refresh');
  String get copy => _t('复制', 'Copy');
  String get copied => _t('已复制', 'Copied');
  String get close => _t('关闭', 'Close');
  String get done => _t('完成', 'Done');
  String get loading => _t('加载中…', 'Loading…');
  String get confirm => _t('确认', 'Confirm');
  String get openSettings => _t('前往设置', 'Open Settings');
  String get enabled => _t('已开启', 'Enabled');
  String get disabled => _t('未开启', 'Disabled');
  String get notConfigured => _t('未配置模型', 'No model set');

  // --- Connection & Shell ---
  String get connectingServer => _t('正在连接 Bothy 服务…', 'Connecting to Bothy server…');
  String get disconnectedBanner => _t('服务连接已断开', 'Disconnected from server');
  String get connectionFailed => _t('连接失败', 'Connection failed');
  String get iosRuntimePendingTitle => _t('iOS 内置服务尚未就绪', 'Embedded iOS Runtime Pending');
  String get iosRuntimePendingBody => _t(
        'iOS KMP 后端将在 Phase 3 合入。请在「外观与语言」中开启调试 TCP 传输连接本地服务。',
        'The embedded iOS KMP backend arrives in Phase 3. Switch to Debug TCP transport in Appearance & Language to test against a local server.',
      );

  // --- Chat & Composer ---
  String get newChat => _t('新对话', 'New chat');
  String get openThreads => _t('对话列表', 'Threads');
  String get settings => _t('设置', 'Settings');
  String get welcomeTitle => _t('你好，我是小博', 'Hi, I am Bothy');
  String get welcomeSubtitle => _t(
        '我可以帮你查资料、整理日程、执行任务与控制手机。',
        'Ask anything, search the web, manage tasks, or automate your phone.',
      );
  String get setupModelTitle => _t('先配置一个模型服务', 'Set up a model provider first');
  String get setupModelBody => _t(
        '填入你的 API Key 或选择模型预设后即可开始对话。密钥仅保存在本机。',
        'Add an API key or choose a model service to start chatting. Keys stay on this device.',
      );
  String get setupModelAction => _t('配置模型', 'Configure Models');
  String get composerHint => _t('给小博发消息…', 'Message Bothy…');
  String get composerSteerHint => _t('补充指令或纠正方向…', 'Steer the current run…');
  String get send => _t('发送', 'Send');
  String get steer => _t('插话引导', 'Steer');
  String get stop => _t('停止', 'Stop');
  String get loadOlder => _t('加载更早消息', 'Load earlier messages');
  String get loadingOlder => _t('正在加载更早消息…', 'Loading earlier messages…');
  String get switchModel => _t('切换模型', 'Switch Model');
  String get manageModels => _t('管理模型与服务', 'Manage Models & Services');
  String get userSteeringBadge => _t('中途补充', 'Steering');
  String get thinkingTitle => _t('思考过程', 'Thinking');
  String get toolArguments => _t('调用参数', 'Arguments');
  String get toolResult => _t('返回结果', 'Result');
  String get previewTab => _t('预览', 'Preview');
  String get htmlSourceTab => _t('HTML 源码', 'HTML Source');
  String get openPageViewer => _t('查看完整页面', 'Open Full View');
  String get pageUnavailable => _t('页面内容已不可用', 'Page content unavailable');
  String get pictureLoading => _t('正在读取图片…', 'Loading image…');
  String get pictureDrawing => _t('正在生成图片…', 'Generating image…');
  String get pictureUnavailable => _t('图片已不可用', 'Image unavailable');
  String get confirmControls => _t('确认调整', 'Apply changes');
  String get contextUsageLabel => _t('上下文', 'Context');

  String activityLabel(RunActivity activity, String tool) {
    return switch (activity) {
      RunActivity.idle => '',
      RunActivity.starting => _t('准备中…', 'Starting…'),
      RunActivity.working => _t('处理中…', 'Working…'),
      RunActivity.thinking => _t('正在思考…', 'Thinking…'),
      RunActivity.runningTool => tool.isEmpty
          ? _t('正在调用工具…', 'Running tool…')
          : _t('调用 $tool…', 'Running $tool…'),
      RunActivity.waitingForApproval => _t('等待你确认操作', 'Waiting for approval'),
      RunActivity.blocked => _t('已暂停', 'Blocked'),
      RunActivity.failed => _t('运行失败', 'Failed'),
      RunActivity.stopped => _t('已停止', 'Stopped'),
    };
  }

  String toolStatusLabel(ToolCallStatus status) => switch (status) {
        ToolCallStatus.running => _t('运行中', 'Running'),
        ToolCallStatus.done => _t('已完成', 'Done'),
        ToolCallStatus.failed => _t('失败', 'Failed'),
        ToolCallStatus.unknown => _t('未知', 'Unknown'),
      };

  // --- Threads Drawer ---
  String get threadsTitle => _t('对话记录', 'Conversations');
  String get noThreads => _t('还没有对话记录', 'No conversations yet');
  String get untitledThread => _t('新对话', 'New conversation');
  String get groupToday => _t('今天', 'Today');
  String get groupYesterday => _t('昨天', 'Yesterday');
  String get groupLast7Days => _t('最近 7 天', 'Last 7 days');
  String get groupOlder => _t('更早', 'Older');
  String get deleteThreadTitle => _t('删除对话？', 'Delete conversation?');
  String get deleteThreadBody => _t(
        '删除后该对话将从本机日志移除，无法恢复。',
        'This conversation will be removed from local history and cannot be undone.',
      );

  // --- Approvals, Questions, Elicitations ---
  String get approvalTitle => _t('需要你的确认', 'Approval Required');
  String get approvalBannerPrefix => _t('待确认操作：', 'Pending approval: ');
  String get approvalReview => _t('查看并决定', 'Review');
  String get approvalApprove => _t('允许', 'Approve');
  String get approvalDeny => _t('拒绝', 'Deny');
  String get approvalAlwaysAskNote => _t(
        '此敏感操作每次都会单独询问，本次允许不会记住授权。',
        'This sensitive action always asks before running. Approving applies to this call only.',
      );
  String get approvalDomainLabel => _t('作用域', 'Domain');
  String get approvalToolLabel => _t('工具', 'Tool');
  String get approvalSubmitting => _t('提交中…', 'Submitting…');
  String get approvalResolved => _t('已结束', 'Resolved');
  String get approvalContextUnavailable => _t(
        '工具名称或参数尚在加载中，暂不可直接允许。请刷新后查看，或直接拒绝。',
        'Tool details are still loading or unavailable. Refresh to load context or deny instead of approving blindly.',
      );
  String approvalStatusLabel(ConfirmationStatus status) => switch (status) {
        ConfirmationStatus.pending => _t('待确认', 'Pending'),
        ConfirmationStatus.approved => _t('已允许', 'Approved'),
        ConfirmationStatus.denied => _t('已拒绝', 'Denied'),
        ConfirmationStatus.autoApproved => _t('自动允许', 'Auto-approved'),
        ConfirmationStatus.autoDenied => _t('自动拒绝', 'Auto-denied'),
        ConfirmationStatus.consumed => _t('已执行', 'Consumed'),
        ConfirmationStatus.expired => _t('已过期', 'Expired'),
        ConfirmationStatus.failed => _t('失败', 'Failed'),
      };

  String get questionRunningHint => _t('正在等待你的回答', 'Waiting for your answer');
  String get questionEndedHint => _t('可作为新消息继续回答', 'Answer to continue as a new turn');
  String get questionInputLabel => _t('输入你的回答', 'Type your answer');
  String get questionSubmit => _t('提交回答', 'Submit');
  String get questionAnswered => _t('已回答', 'Answered');
  String get questionClosed => _t('已关闭', 'Closed');

  String get interactionTitle => _t('补充信息请求', 'Input Requested');
  String get interactionBannerPrefix => _t('等待填写信息：', 'Input needed: ');
  String get interactionAccept => _t('提交', 'Submit');
  String get interactionDecline => _t('拒绝', 'Decline');
  String get interactionUrlNotice => _t(
        '该工具要求你在外部链接完成操作。请确认链接来源可信后再继续。',
        'This tool requests an external URL flow. Verify the link before continuing.',
      );
  String get fieldRequiredError => _t('此项为必填', 'Required');
  String get fieldInvalidNumberError => _t('请输入有效数字', 'Enter a valid number');
  String get fieldInvalidIntError => _t('请输入整数', 'Enter a whole number');
}
