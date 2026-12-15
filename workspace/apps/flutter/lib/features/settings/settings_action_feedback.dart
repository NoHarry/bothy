import 'package:material_ui/material_ui.dart';

import '../../l10n/app_strings.dart';
import '../../state/bothy_store.dart';

/// Wraps a settings route in a route-local [ScaffoldMessenger] so settings
/// feedback SnackBars appear immediately on the settings route and never
/// linger or reappear on `ChatScreen` after popping back.
class SettingsRouteScope extends StatelessWidget {
  const SettingsRouteScope({
    super.key,
    required this.builder,
    this.messengerKey,
  });

  final WidgetBuilder builder;
  final GlobalKey<ScaffoldMessengerState>? messengerKey;

  @override
  Widget build(BuildContext context) {
    return ScaffoldMessenger(
      key: messengerKey,
      child: Builder(builder: builder),
    );
  }
}

/// Runs a settings mutation on [store] and, on failure, atomically consumes
/// [BothyStore.lastActionError] and shows a [SnackBar] on the current settings
/// route so failures are never invisible or leaked onto `ChatScreen`.
Future<bool> runSettingsAction(
  BuildContext context,
  BothyStore store,
  Future<bool> Function() action, {
  String? fallbackMessage,
  String? sentinelError,
  String? localizedSentinelMessage,
}) async {
  final ok = await action();
  if (!ok && context.mounted) {
    final raw = store.consumeLastActionError();
    final strings = AppStrings.of(context);
    final defaultMsg = fallbackMessage ?? strings.settingsActionFailed;
    final message = (raw == null || raw.trim().isEmpty)
        ? defaultMsg
        : (sentinelError != null && raw == sentinelError)
            ? (localizedSentinelMessage ?? defaultMsg)
            : raw;
    ScaffoldMessenger.of(context)
      ..hideCurrentSnackBar()
      ..showSnackBar(SnackBar(content: Text(message)));
  }
  return ok;
}
