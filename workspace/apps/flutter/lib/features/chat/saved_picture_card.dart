import 'dart:typed_data';

import 'package:material_ui/material_ui.dart';

import '../../design/bothy_theme.dart';
import '../../l10n/app_strings.dart';
import '../../state/bothy_store.dart';

/// Displays a saved server picture loaded on demand via `pictures/read` (base64).
class SavedPictureCard extends StatefulWidget {
  const SavedPictureCard({
    super.key,
    required this.store,
    required this.reference,
    this.caption,
    this.height = 180,
  });

  final BothyStore store;
  final String reference;
  final String? caption;
  final double height;

  @override
  State<SavedPictureCard> createState() => _SavedPictureCardState();
}

class _SavedPictureCardState extends State<SavedPictureCard> {
  late Future<Uint8List?> _future;
  int _loadedDataEpoch = -1;
  int _loadedGeneration = -1;
  bool _loadedWhileConnected = false;
  int _loadToken = 0;

  @override
  void initState() {
    super.initState();
    _syncLoad(force: true);
    widget.store.addListener(_onStoreChanged);
  }

  @override
  void didUpdateWidget(covariant SavedPictureCard oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (!identical(oldWidget.store, widget.store)) {
      oldWidget.store.removeListener(_onStoreChanged);
      widget.store.addListener(_onStoreChanged);
    }
    final targetChanged = oldWidget.reference != widget.reference ||
        !identical(oldWidget.store, widget.store);
    _syncLoad(force: targetChanged);
  }

  @override
  void dispose() {
    widget.store.removeListener(_onStoreChanged);
    super.dispose();
  }

  bool _syncLoad({bool force = false}) {
    final connected = widget.store.state.connected;
    final gen = widget.store.connectionGeneration;
    final epoch = widget.store.dataEpoch;
    final invalidated =
        force || gen != _loadedGeneration || epoch != _loadedDataEpoch;
    final connectionChanged = connected != _loadedWhileConnected;
    if (!invalidated && !connectionChanged) return false;

    _loadedGeneration = gen;
    _loadedDataEpoch = epoch;
    _loadedWhileConnected = connected;
    _loadToken++;
    _future = connected
        ? widget.store.loadPictureBytes(widget.reference)
        : Future<Uint8List?>.value(null);
    return true;
  }

  void _onStoreChanged() {
    if (!mounted) return;
    if (_syncLoad()) {
      setState(() {});
    }
  }

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    final strings = AppStrings.of(context);

    return FutureBuilder<Uint8List?>(
      key: ValueKey<String>(
        '${widget.reference}|$_loadedGeneration|$_loadedDataEpoch|$_loadToken',
      ),
      future: _future,
      builder: (BuildContext context, AsyncSnapshot<Uint8List?> snapshot) {
        if (snapshot.connectionState != ConnectionState.done) {
          return Container(
            height: widget.height,
            decoration: BoxDecoration(
              color: colors.panel,
              borderRadius: BorderRadius.circular(14),
              border: Border.all(color: colors.border),
            ),
            alignment: Alignment.center,
            child: Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                const SizedBox(
                  width: 16,
                  height: 16,
                  child: CircularProgressIndicator(strokeWidth: 2),
                ),
                const SizedBox(width: 10),
                Text(strings.pictureLoading, style: TextStyle(color: colors.muted)),
              ],
            ),
          );
        }
        final bytes = snapshot.data;
        if (bytes == null || bytes.isEmpty) {
          return Container(
            padding: const EdgeInsets.all(14),
            decoration: BoxDecoration(
              color: colors.panel,
              borderRadius: BorderRadius.circular(14),
              border: Border.all(color: colors.border),
            ),
            child: Row(
              children: [
                Icon(Icons.broken_image_outlined, size: 18, color: colors.muted),
                const SizedBox(width: 8),
                Expanded(
                  child: Text(
                    strings.pictureUnavailable,
                    style: TextStyle(color: colors.muted),
                  ),
                ),
              ],
            ),
          );
        }

        return InkWell(
          borderRadius: BorderRadius.circular(14),
          onTap: () => _openFullScreen(context, bytes),
          child: ClipRRect(
            borderRadius: BorderRadius.circular(14),
            child: Container(
              decoration: BoxDecoration(
                border: Border.all(color: colors.border),
                borderRadius: BorderRadius.circular(14),
              ),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  Image.memory(
                    bytes,
                    height: widget.height,
                    fit: BoxFit.cover,
                    errorBuilder: (_, _, _) => SizedBox(
                      height: widget.height,
                      child: Center(
                        child: Text(
                          strings.pictureUnavailable,
                          style: TextStyle(color: colors.muted),
                        ),
                      ),
                    ),
                  ),
                  if (widget.caption != null && widget.caption!.isNotEmpty)
                    Container(
                      color: colors.elevated,
                      padding: const EdgeInsets.symmetric(
                        horizontal: 12,
                        vertical: 8,
                      ),
                      child: Text(
                        widget.caption!,
                        style: Theme.of(context).textTheme.bodySmall,
                        maxLines: 2,
                        overflow: TextOverflow.ellipsis,
                      ),
                    ),
                ],
              ),
            ),
          ),
        );
      },
    );
  }

  Future<void> _openFullScreen(BuildContext context, Uint8List bytes) {
    final strings = AppStrings.of(context);
    return showDialog<void>(
      context: context,
      builder: (BuildContext dialogContext) {
        return Dialog.fullscreen(
          child: Scaffold(
            appBar: AppBar(
              title: Text(widget.caption ?? strings.previewTab),
              leading: IconButton(
                icon: const Icon(Icons.close),
                tooltip: strings.close,
                onPressed: () => Navigator.of(dialogContext).pop(),
              ),
            ),
            body: InteractiveViewer(
              minScale: 0.8,
              maxScale: 4.0,
              child: Center(child: Image.memory(bytes, fit: BoxFit.contain)),
            ),
          ),
        );
      },
    );
  }
}
