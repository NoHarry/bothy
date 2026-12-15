import 'dart:async';

import 'package:material_ui/material_ui.dart';

import '../../design/bothy_theme.dart';
import '../../l10n/app_strings.dart';
import '../../protocol/interaction_models.dart';
import '../../protocol/models.dart';
import '../../state/app_preferences.dart';
import '../../state/bothy_state.dart';
import '../../state/bothy_store.dart';
import '../interactions/approval_sheet.dart';
import '../interactions/elicitation_sheet.dart';
import '../threads/thread_drawer.dart';
import 'chat_banners.dart';
import 'chat_composer.dart';
import 'offer_cards_widget.dart';
import 'question_card_widget.dart';
import 'saved_picture_card.dart';
import 'transcript_item_widgets.dart';

/// Main Stitch phone chat shell with thread drawer, quick model switcher,
/// streaming transcript, scroll-preserving paging, offers/questions, and safe approval/elicitation modals.
class ChatScreen extends StatefulWidget {
  const ChatScreen({
    super.key,
    required this.store,
    required this.preferences,
    required this.onOpenSettings,
    required this.onOpenModelSettings,
    required this.onOpenUsage,
    required this.onOpenAppearance,
  });

  final BothyStore store;
  final AppPreferencesStore preferences;
  final VoidCallback onOpenSettings;
  final VoidCallback onOpenModelSettings;
  final VoidCallback onOpenUsage;
  final VoidCallback onOpenAppearance;

  @override
  State<ChatScreen> createState() => _ChatScreenState();
}

class _ChatScreenState extends State<ChatScreen> {
  final ScrollController _scrollController = ScrollController();
  String? _shownApprovalId;
  String? _shownInteractionId;
  int _lastItemCount = 0;
  String _lastThreadId = '';

  @override
  void initState() {
    super.initState();
    widget.store.addListener(_onStoreChanged);
    _scrollController.addListener(_onScroll);
  }

  @override
  void dispose() {
    widget.store.removeListener(_onStoreChanged);
    _scrollController.removeListener(_onScroll);
    _scrollController.dispose();
    super.dispose();
  }

  void _onScroll() {
    if (!_scrollController.hasClients) return;
    if (_scrollController.position.pixels <= 48 &&
        widget.store.state.canLoadOlder) {
      unawaited(_loadOlderPreservingScroll());
    }
  }

  Future<void> _loadOlderPreservingScroll() async {
    final beforeMax = _scrollController.hasClients
        ? _scrollController.position.maxScrollExtent
        : 0.0;
    final beforePixels =
        _scrollController.hasClients ? _scrollController.position.pixels : 0.0;
    final loaded = await widget.store.loadOlder();
    if (!loaded || !mounted) return;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || !_scrollController.hasClients) return;
      final delta = _scrollController.position.maxScrollExtent - beforeMax;
      if (delta > 0) {
        _scrollController.jumpTo(
          (beforePixels + delta).clamp(
            0.0,
            _scrollController.position.maxScrollExtent,
          ),
        );
      }
    });
  }

  void _onStoreChanged() {
    if (!mounted) return;
    final state = widget.store.state;

    if (state.activeThreadId != _lastThreadId) {
      _lastThreadId = state.activeThreadId;
      _lastItemCount = state.items.length;
    } else if (state.items.length > _lastItemCount &&
        !state.isLoadingOlderForActive) {
      _lastItemCount = state.items.length;
      _scrollToBottomIfNearBottom();
    } else {
      _lastItemCount = state.items.length;
    }

    final actionError = widget.store.lastActionError;
    if (actionError != null) {
      widget.store.clearActionError();
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (!mounted) return;
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text(actionError)),
        );
      });
    }

    final approval = state.nextApprovalModal;
    if (approval != null && _shownApprovalId != approval.pendingId) {
      _shownApprovalId = approval.pendingId;
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (!mounted) return;
        unawaited(_presentApprovalSheet(approval));
      });
      return;
    }

    final interaction = state.nextInteractionModal;
    if (interaction != null &&
        _shownApprovalId == null &&
        _shownInteractionId != interaction.interactionId) {
      _shownInteractionId = interaction.interactionId;
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (!mounted) return;
        unawaited(_presentInteractionSheet(interaction));
      });
    }
  }

  void _scrollToBottomIfNearBottom() {
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || !_scrollController.hasClients) return;
      final pos = _scrollController.position;
      if (pos.maxScrollExtent - pos.pixels < 180) {
        _scrollController.jumpTo(pos.maxScrollExtent);
      }
    });
  }

  Future<void> _presentApprovalSheet(PendingApproval approval) async {
    ApprovalDecision? chosen;
    try {
      chosen = await showModalBottomSheet<ApprovalDecision>(
        context: context,
        isScrollControlled: true,
        builder: (BuildContext sheetContext) {
          return ApprovalSheet(
            approval: approval,
            onDecide: (ApprovalDecision decision) =>
                Navigator.of(sheetContext).pop(decision),
          );
        },
      );
    } finally {
      _shownApprovalId = null;
    }
    if (!mounted) return;
    if (chosen != null) {
      await widget.store.decideApproval(approval.pendingId, chosen);
    } else {
      // Dismissing NEVER approves — leaves persistent banner visible.
      widget.store.dismissApprovalModal(approval.pendingId);
    }
  }

  Future<void> _presentInteractionSheet(InteractionRequest request) async {
    InteractionResponse? response;
    try {
      response = await showModalBottomSheet<InteractionResponse>(
        context: context,
        isScrollControlled: true,
        builder: (BuildContext sheetContext) {
          return ElicitationSheet(
            request: request,
            onRespond: (InteractionResponse r) =>
                Navigator.of(sheetContext).pop(r),
          );
        },
      );
    } finally {
      _shownInteractionId = null;
    }
    if (!mounted) return;
    if (response != null) {
      await widget.store.respondInteraction(request.interactionId, response);
    } else {
      widget.store.dismissInteractionModal(request.interactionId);
    }
  }

  void _reopenApproval(PendingApproval approval) {
    widget.store.reopenApprovalModal(approval.pendingId);
    if (_shownApprovalId == null) {
      _shownApprovalId = approval.pendingId;
      unawaited(_presentApprovalSheet(approval));
    }
  }

  void _reopenInteraction(String interactionId) {
    widget.store.reopenInteractionModal(interactionId);
    final match = widget.store.state.pendingInteractions
        .where((InteractionRequest r) => r.interactionId == interactionId)
        .firstOrNull;
    if (match != null && _shownInteractionId == null) {
      _shownInteractionId = match.interactionId;
      unawaited(_presentInteractionSheet(match));
    }
  }

  @override
  Widget build(BuildContext context) {
    final colors = BothyColors.of(context);
    final strings = AppStrings.of(context);

    return AnimatedBuilder(
      animation: widget.store,
      builder: (BuildContext context, Widget? _) {
        final state = widget.store.state;
        final modelLabel = _activeModelLabel(state, strings);

        return Scaffold(
          drawer: ThreadDrawer(
            state: state,
            onNewChat: widget.store.startNewThread,
            onSelectThread: widget.store.selectThread,
            onDeleteThread: widget.store.deleteThread,
            onOpenUsage: widget.onOpenUsage,
            onOpenSettings: widget.onOpenSettings,
          ),
          appBar: AppBar(
            leading: Builder(
              builder: (BuildContext innerContext) => IconButton(
                icon: const Icon(Icons.menu_rounded),
                tooltip: strings.openThreads,
                onPressed: () => Scaffold.of(innerContext).openDrawer(),
              ),
            ),
            title: InkWell(
              borderRadius: BorderRadius.circular(20),
              onTap: state.connected
                  ? () => showQuickModelSwitcher(
                        context,
                        store: widget.store,
                        onManageModels: widget.onOpenModelSettings,
                      )
                  : null,
              child: Container(
                padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
                decoration: BoxDecoration(
                  color: colors.panel,
                  borderRadius: BorderRadius.circular(20),
                  border: Border.all(color: colors.border),
                ),
                child: Row(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Icon(
                      Icons.auto_awesome_rounded,
                      size: 14,
                      color: state.hasModelReady ? colors.accent : colors.activity,
                    ),
                    const SizedBox(width: 6),
                    Flexible(
                      child: Text(
                        modelLabel,
                        style: Theme.of(context).textTheme.labelLarge,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                      ),
                    ),
                    const SizedBox(width: 2),
                    Icon(Icons.expand_more_rounded, size: 16, color: colors.muted),
                  ],
                ),
              ),
            ),
            centerTitle: true,
            actions: [
              IconButton(
                icon: const Icon(Icons.edit_square),
                tooltip: strings.newChat,
                onPressed: state.connected ? widget.store.startNewThread : null,
              ),
              IconButton(
                icon: const Icon(Icons.settings_outlined),
                tooltip: strings.settings,
                onPressed: widget.onOpenSettings,
              ),
            ],
          ),
          body: Column(
            children: [
              ChatConnectionBanner(
                state: state,
                onRetry: widget.store.connect,
                onOpenAppearance: widget.onOpenAppearance,
              ),
              ChatPendingBanners(
                state: state,
                onReviewApproval: _reopenApproval,
                onReviewInteraction: _reopenInteraction,
              ),
              Expanded(child: _buildTranscript(context, state, strings)),
              ChatComposer(
                connected: state.connected,
                isRunning: state.isRunning,
                activity: state.activity,
                activityTool: state.activityTool,
                contextUsage: state.contextUsage,
                onSend: widget.store.sendMessage,
                onSteer: widget.store.steerMessage,
                onInterrupt: widget.store.interruptTurn,
              ),
            ],
          ),
        );
      },
    );
  }

  Widget _buildTranscript(
    BuildContext context,
    BothyState state,
    AppStrings strings,
  ) {
    final offer = state.activeOffer;
    final questions = state.questionCards;
    final pictures = state.offerPictures.values.toList();

    if (state.items.isEmpty && offer == null && questions.isEmpty) {
      return ChatWelcomeView(
        state: state,
        onConfigureModels: widget.onOpenModelSettings,
      );
    }

    return ListView(
      controller: _scrollController,
      padding: const EdgeInsets.symmetric(horizontal: kPhoneMargin, vertical: 14),
      children: [
        if (state.hasOlderForActive)
          Padding(
            padding: const EdgeInsets.only(bottom: 12),
            child: Center(
              child: OutlinedButton(
                onPressed: state.isLoadingOlderForActive
                    ? null
                    : _loadOlderPreservingScroll,
                child: Text(
                  state.isLoadingOlderForActive
                      ? strings.loadingOlder
                      : strings.loadOlder,
                ),
              ),
            ),
          ),
        for (final item in state.items) ...[
          TranscriptItemTile(
            key: ValueKey<int>(item.id),
            store: widget.store,
            item: item,
            folded: state.isFolded(item),
            onToggleFold: () => widget.store.toggleItemFold(item),
            onReviewApproval: (String pendingId) {
              final match = state.pendingApprovals
                  .where((PendingApproval a) => a.pendingId == pendingId)
                  .firstOrNull;
              if (match != null) _reopenApproval(match);
            },
          ),
          const SizedBox(height: 10),
        ],
        for (final pic in pictures) ...[
          if (pic.reference != null && pic.reference!.isNotEmpty)
            SavedPictureCard(
              store: widget.store,
              reference: pic.reference!,
              caption: pic.prompt,
            )
          else
            Card(
              child: Padding(
                padding: const EdgeInsets.all(14),
                child: Row(
                  children: [
                    const SizedBox(
                      width: 16,
                      height: 16,
                      child: CircularProgressIndicator(strokeWidth: 2),
                    ),
                    const SizedBox(width: 10),
                    Expanded(child: Text(strings.pictureDrawing)),
                  ],
                ),
              ),
            ),
          const SizedBox(height: 10),
        ],
        if (offer != null) ...[
          OfferCardsWidget(
            store: widget.store,
            offer: offer,
            onSendText: widget.store.sendMessage,
          ),
          const SizedBox(height: 10),
        ],
        if (questions.isNotEmpty)
          QuestionCardsWidget(
            entries: questions,
            onAnswer: widget.store.answerQuestion,
          ),
      ],
    );
  }

  String _activeModelLabel(BothyState state, AppStrings strings) {
    final model = state.configEditor.model.trim();
    if (model.isNotEmpty) return model;
    final provider = state.providerLabel.trim();
    if (provider.isNotEmpty) return provider;
    return strings.notConfigured;
  }
}
