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

/// Runs a settings mutation on [store] with action-scoped error ownership and,
/// on failure while still mounted, shows a [SnackBar] on the initiating settings
/// route. Late failures after the route has popped never write to or leak onto
/// `ChatScreen`'s global [BothyStore.lastActionError] slot.
Future<bool> runSettingsAction(
  BuildContext context,
  BothyStore store,
  Future<bool> Function() action, {
  String? fallbackMessage,
  String? sentinelError,
  String? localizedSentinelMessage,
  bool showFallbackWhenNoError = true,
}) async {
  final result = await store.runScopedAction<bool>(action);
  if (!result.value && context.mounted) {
    final raw = result.error;
    if ((raw == null || raw.trim().isEmpty) && !showFallbackWhenNoError) {
      return result.value;
    }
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
  return result.value;
}
