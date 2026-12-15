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
/// streaming transcript, scroll-preserving paging, offers/questions, and
/// serialized safe approval/elicitation modals.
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
  bool _isSheetOpen = false;
  bool _isNearBottom = true;
  bool _userScrolledAway = false;
  bool _pendingInitialScroll = false;
  bool _programmaticScroll = false;
  int _lastConnectionGeneration = 0;
  int _lastSelectionEpoch = 0;
  int _lastTranscriptRevision = 0;
  String _lastThreadId = '';

  @override
  void initState() {
    super.initState();
    final state = widget.store.state;
    _lastConnectionGeneration = state.connectionGeneration;
    _lastSelectionEpoch = widget.store.selectionEpoch;
    _lastThreadId = state.activeThreadId;
    _lastTranscriptRevision = widget.store.transcriptRevision;
    widget.store.addListener(_onStoreChanged);
    _scrollController.addListener(_onScroll);
    if (state.items.isNotEmpty) {
      _pendingInitialScroll = true;
      _scheduleScrollToBottom(
        generation: state.connectionGeneration,
        threadId: state.activeThreadId,
        selectionEpoch: widget.store.selectionEpoch,
        remainingRetries: 4,
      );
    }
    _maybeScheduleNextModal();
  }

  @override
  void dispose() {
    widget.store.removeListener(_onStoreChanged);
    _scrollController.removeListener(_onScroll);
    _scrollController.dispose();
    super.dispose();
  }

  void _onScroll() {
    if (_programmaticScroll || !_scrollController.hasClients) return;
    final pos = _scrollController.position;
    final nearBottom = (pos.maxScrollExtent - pos.pixels) < 120;
    _isNearBottom = nearBottom;
    if (!nearBottom) {
      _userScrolledAway = true;
      _pendingInitialScroll = false;
    } else {
      _userScrolledAway = false;
    }
    if (!_pendingInitialScroll &&
        pos.pixels <= 48 &&
        widget.store.state.canLoadOlder) {
      unawaited(_loadOlderPreservingScroll());
    }
  }

  Future<void> _loadOlderPreservingScroll() async {
    final startThreadId = widget.store.state.activeThreadId;
    final startGeneration = widget.store.state.connectionGeneration;
    final startSelectionEpoch = widget.store.selectionEpoch;
    final beforeMax = _scrollController.hasClients
        ? _scrollController.position.maxScrollExtent
        : 0.0;
    final beforePixels =
        _scrollController.hasClients ? _scrollController.position.pixels : 0.0;
    final loaded = await widget.store.loadOlder();
    if (!loaded || !mounted) return;
    if (widget.store.state.activeThreadId != startThreadId ||
        widget.store.state.connectionGeneration != startGeneration ||
        widget.store.selectionEpoch != startSelectionEpoch) {
      return;
    }
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || !_scrollController.hasClients) return;
      if (widget.store.state.activeThreadId != startThreadId ||
          widget.store.state.connectionGeneration != startGeneration ||
          widget.store.selectionEpoch != startSelectionEpoch) {
        return;
      }
      final delta = _scrollController.position.maxScrollExtent - beforeMax;
      if (delta > 0) {
        _jumpScrollTo(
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
    final revision = widget.store.transcriptRevision;
    final selectionEpoch = widget.store.selectionEpoch;
    final switchedContext =
        state.connectionGeneration != _lastConnectionGeneration ||
        state.activeThreadId != _lastThreadId ||
        selectionEpoch != _lastSelectionEpoch;

    if (switchedContext) {
      _lastConnectionGeneration = state.connectionGeneration;
      _lastThreadId = state.activeThreadId;
      _lastSelectionEpoch = selectionEpoch;
      _lastTranscriptRevision = revision;
      _isNearBottom = true;
      _userScrolledAway = false;
      _pendingInitialScroll = true;
      if (state.items.isNotEmpty) {
        _scheduleScrollToBottom(
          generation: state.connectionGeneration,
          threadId: state.activeThreadId,
          selectionEpoch: selectionEpoch,
          remainingRetries: 4,
        );
      }
    } else if (revision != _lastTranscriptRevision) {
      _lastTranscriptRevision = revision;
      if (_pendingInitialScroll && state.items.isNotEmpty && !_userScrolledAway) {
        _scheduleScrollToBottom(
          generation: state.connectionGeneration,
          threadId: state.activeThreadId,
          selectionEpoch: selectionEpoch,
          remainingRetries: 4,
        );
      } else {
        final nearBottomBeforeLayout = _scrollController.hasClients
            ? (_scrollController.position.maxScrollExtent -
                    _scrollController.position.pixels) <
                120
            : _isNearBottom;
        _isNearBottom = nearBottomBeforeLayout;
        if (!state.isLoadingOlderForActive &&
            nearBottomBeforeLayout &&
            !_userScrolledAway) {
          _scheduleScrollToBottom(
            generation: state.connectionGeneration,
            threadId: state.activeThreadId,
            selectionEpoch: selectionEpoch,
            remainingRetries: 1,
          );
        }
      }
    }

    final isCurrentRoute = ModalRoute.of(context)?.isCurrent ?? true;
    if (!_isSheetOpen && isCurrentRoute) {
      final actionError = widget.store.consumeLastActionError();
      if (actionError != null) {
        WidgetsBinding.instance.addPostFrameCallback((_) {
          if (!mounted) return;
          ScaffoldMessenger.of(context).showSnackBar(
            SnackBar(content: Text(actionError)),
          );
        });
      }
    }

    _maybeScheduleNextModal();
  }

  void _maybeScheduleNextModal() {
    if (!mounted || _isSheetOpen) return;
    final state = widget.store.state;
    if (!state.connected) return;

    final approval = state.nextApprovalModal;
    if (approval != null) {
      _isSheetOpen = true;
      final generation = state.connectionGeneration;
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (!mounted) {
          _isSheetOpen = false;
          return;
        }
        unawaited(_presentApprovalSheet(generation, approval.pendingId));
      });
      WidgetsBinding.instance.ensureVisualUpdate();
      return;
    }

    final interaction = state.nextInteractionModal;
    if (interaction != null) {
      _isSheetOpen = true;
      final generation = state.connectionGeneration;
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (!mounted) {
          _isSheetOpen = false;
          return;
        }
        unawaited(_presentInteractionSheet(generation, interaction));
      });
      WidgetsBinding.instance.ensureVisualUpdate();
    }
  }

  void _jumpScrollTo(double offset) {
    if (!_scrollController.hasClients) return;
    _programmaticScroll = true;
    try {
      _scrollController.jumpTo(offset);
    } finally {
      _programmaticScroll = false;
    }
  }

  void _scheduleScrollToBottom({
    required int generation,
    required String threadId,
    required int selectionEpoch,
    required int remainingRetries,
  }) {
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || _userScrolledAway) return;
      final state = widget.store.state;
      if (state.connectionGeneration != generation ||
          state.activeThreadId != threadId ||
          widget.store.selectionEpoch != selectionEpoch) {
        return;
      }
      if (!_scrollController.hasClients) {
        if (remainingRetries > 0 && state.items.isNotEmpty) {
          _scheduleScrollToBottom(
            generation: generation,
            threadId: threadId,
            selectionEpoch: selectionEpoch,
            remainingRetries: remainingRetries - 1,
          );
        }
        return;
      }
      final pos = _scrollController.position;
      final target = pos.maxScrollExtent;
      final moved = target > pos.pixels + 0.5;
      if (moved) {
        _jumpScrollTo(target);
      }
      if (moved && remainingRetries > 0) {
        _scheduleScrollToBottom(
          generation: generation,
          threadId: threadId,
          selectionEpoch: selectionEpoch,
          remainingRetries: remainingRetries - 1,
        );
      } else {
        _pendingInitialScroll = false;
      }
    });
    WidgetsBinding.instance.ensureVisualUpdate();
  }

  Future<void> _presentApprovalSheet(
    int generation,
    String pendingId, {
    bool allowResponding = false,
  }) async {
    var showed = false;
    try {
      final state = widget.store.state;
      if (!mounted ||
          !state.connected ||
          state.connectionGeneration != generation ||
          state.pendingApprovalById(pendingId) == null ||
          (!allowResponding && state.respondingApprovalIds.contains(pendingId))) {
        return;
      }
      showed = true;
      await showModalBottomSheet<void>(
        context: context,
        isScrollControlled: true,
        builder: (BuildContext _) {
          return ApprovalSheet(
            store: widget.store,
            connectionGeneration: generation,
            pendingId: pendingId,
          );
        },
      );
    } finally {
      _isSheetOpen = false;
      if (mounted) {
        if (showed) {
          final state = widget.store.state;
          final stillPending = state.connected &&
              state.connectionGeneration == generation &&
              state.pendingApprovalById(pendingId) != null;
          if (stillPending && !state.respondingApprovalIds.contains(pendingId)) {
            // Dismissing NEVER approves — leaves persistent banner visible.
            widget.store.dismissApprovalModal(pendingId);
          }
        }
        _maybeScheduleNextModal();
      }
    }
  }

  Future<void> _presentInteractionSheet(
    int generation,
    InteractionRequest request,
  ) async {
    var showed = false;
    bool? resolved;
    try {
      final state = widget.store.state;
      if (!mounted ||
          !state.connected ||
          state.connectionGeneration != generation ||
          !state.pendingInteractions
              .any((InteractionRequest r) => r.interactionId == request.interactionId)) {
        return;
      }
      showed = true;
      resolved = await showModalBottomSheet<bool>(
        context: context,
        isScrollControlled: true,
        builder: (BuildContext _) {
          return ElicitationSheet(
            request: request,
            store: widget.store,
            connectionGeneration: generation,
            onRespond: (InteractionResponse r) =>
                widget.store.respondInteraction(request.interactionId, r),
          );
        },
      );
    } finally {
      _isSheetOpen = false;
      if (mounted) {
        if (showed && resolved != true) {
          final state = widget.store.state;
          final stillPending = state.connected &&
              state.connectionGeneration == generation &&
              state.pendingInteractions
                  .any((InteractionRequest r) => r.interactionId == request.interactionId);
          if (stillPending) {
            widget.store.dismissInteractionModal(request.interactionId);
          }
        }
        _maybeScheduleNextModal();
      }
    }
  }

  void _reopenApproval(PendingApproval approval) {
    widget.store.reopenApprovalModal(approval.pendingId);
    if (!_isSheetOpen) {
      _isSheetOpen = true;
      unawaited(
        _presentApprovalSheet(
          widget.store.state.connectionGeneration,
          approval.pendingId,
          allowResponding: true,
        ),
      );
    }
  }

  void _reopenInteraction(String interactionId) {
    widget.store.reopenInteractionModal(interactionId);
    final match = widget.store.state.pendingInteractions
        .where((InteractionRequest r) => r.interactionId == interactionId)
        .firstOrNull;
    if (match != null && !_isSheetOpen) {
      _isSheetOpen = true;
      unawaited(
        _presentInteractionSheet(
          widget.store.state.connectionGeneration,
          match,
        ),
      );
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
    final pictures = state.activeOfferPictures;

    if (state.items.isEmpty &&
        offer == null &&
        questions.isEmpty &&
        pictures.isEmpty) {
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
            canReviewApproval: item is ApprovalItem
                ? state.connected &&
                    !state.isApprovalTerminal(item.pendingId) &&
                    !state.isApprovalSuspended(item.pendingId) &&
                    state.approvalEvidence[item.pendingId]?.terminal != true &&
                    state.pendingApprovalById(item.pendingId) != null
                : null,
            onReviewApproval: (String pendingId) {
              if (!state.connected ||
                  state.isApprovalTerminal(pendingId) ||
                  state.isApprovalSuspended(pendingId) ||
                  state.approvalEvidence[pendingId]?.terminal == true) {
                return;
              }
              final match = state.pendingApprovalById(pendingId);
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
