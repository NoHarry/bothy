package cc.noharry.bothy.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Input
import androidx.compose.material.icons.outlined.GppMaybe
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircleOutline
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.RadioButtonChecked
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cc.noharry.agent.appserver.protocol.InteractionRequest
import cc.noharry.agent.appserver.protocol.ProviderProfileOption
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.ConnectionPhase
import cc.noharry.bothy.client.state.PendingApproval
import cc.noharry.bothy.client.state.selectModel
import cc.noharry.bothy.ui.design.BothyCard
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.BothyPhoneMargin
import cc.noharry.bothy.ui.design.BothySheetHandle
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import kotlinx.coroutines.launch

/** Connection status banner (connecting or disconnected/error with retry action). */
@Composable
fun ChatConnectionBanner(
    state: BothyState,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenAppearance: () -> Unit = {},
) {
    when (state.connectionPhase) {
        ConnectionPhase.CONNECTING -> ConnectingBannerRow(modifier = modifier)
        ConnectionPhase.ERROR,
        ConnectionPhase.DISCONNECTED,
        -> DisconnectedBannerRow(
            errorMessage = state.connectionError,
            onRetry = onRetry,
            modifier = modifier,
        )
        ConnectionPhase.CONNECTED -> {
            if (false) onOpenAppearance()
        }
    }
}

@Composable
private fun ConnectingBannerRow(modifier: Modifier = Modifier) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.panel)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(14.dp),
            strokeWidth = 2.dp,
            color = colors.accent,
        )
        Spacer(modifier = Modifier.width(10.dp))
        Text(text = strings.connectingServer, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun DisconnectedBannerRow(
    errorMessage: String?,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.danger.copy(alpha = 0.10f))
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Rounded.CloudOff,
            contentDescription = null,
            tint = colors.danger,
            modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = errorMessage ?: strings.disconnectedBanner,
            style = MaterialTheme.typography.bodySmall,
            color = colors.danger,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onRetry) { Text(strings.retry) }
    }
}

/** Persistent banners for unresolved tool approvals and pending MCP elicitations. */
@Composable
fun ChatPendingBanners(
    state: BothyState,
    onReviewApproval: (PendingApproval) -> Unit,
    onReviewInteraction: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val approvals = if (state.connected) state.pendingApprovals else emptyList()
    val interactions = if (state.connected) state.pendingInteractions else emptyList()
    if (approvals.isEmpty() && interactions.isEmpty()) return

    Column(modifier = modifier.fillMaxWidth()) {
        approvals.forEach { approval ->
            PendingApprovalBannerRow(approval = approval, onReview = { onReviewApproval(approval) })
        }
        interactions.forEach { request ->
            PendingInteractionBannerRow(request = request, onReview = { onReviewInteraction(request.interactionId) })
        }
    }
}

@Composable
private fun PendingApprovalBannerRow(
    approval: PendingApproval,
    onReview: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val target = approval.toolName.ifEmpty { approval.domain }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.activitySoft)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Outlined.GppMaybe,
            contentDescription = null,
            tint = colors.activity,
            modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = "${strings.approvalBannerPrefix}$target",
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        FilledTonalButton(onClick = onReview) { Text(strings.approvalReview) }
    }
}

@Composable
private fun PendingInteractionBannerRow(
    request: InteractionRequest,
    onReview: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val label = request.title.ifEmpty { request.message }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.accentSoft)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.Input,
            contentDescription = null,
            tint = colors.accent,
            modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = "${strings.interactionBannerPrefix}$label",
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        FilledTonalButton(onClick = onReview) { Text(strings.approvalReview) }
    }
}

/** Dismissible info and action-error banners surfaced from [BothyState]. */
@Composable
fun ChatFeedbackBanners(
    state: BothyState,
    onDismissBanner: () -> Unit,
    onDismissError: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val banner = state.bannerMessage?.takeIf { it.isNotBlank() }
    val error = state.lastActionError?.takeIf { it.isNotBlank() }
    if (banner == null && error == null) return

    Column(modifier = modifier.fillMaxWidth()) {
        if (banner != null) {
            DismissibleMessageBar(
                message = banner,
                containerColor = colors.accentSoft,
                contentColor = colors.text,
                icon = Icons.Outlined.Info,
                iconTint = colors.accent,
                closeLabel = strings.close,
                onDismiss = onDismissBanner,
            )
        }
        if (error != null) {
            DismissibleMessageBar(
                message = error,
                containerColor = colors.danger.copy(alpha = 0.10f),
                contentColor = colors.danger,
                icon = Icons.Rounded.ErrorOutline,
                iconTint = colors.danger,
                closeLabel = strings.close,
                onDismiss = onDismissError,
            )
        }
    }
}

@Composable
private fun DismissibleMessageBar(
    message: String,
    containerColor: androidx.compose.ui.graphics.Color,
    contentColor: androidx.compose.ui.graphics.Color,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    iconTint: androidx.compose.ui.graphics.Color,
    closeLabel: String,
    onDismiss: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(containerColor)
            .padding(start = 16.dp, top = 4.dp, end = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(18.dp))
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = contentColor,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        IconButton(onClick = onDismiss) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = closeLabel,
                tint = contentColor,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/** Welcome view with explicit setup CTA when no model profile is ready. */
@Composable
fun ChatWelcomeView(
    state: BothyState,
    onConfigureModels: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current

    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier
                .widthIn(max = 460.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = BothyPhoneMargin, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            WelcomeSparkleBadge()
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = strings.welcomeTitle,
                style = MaterialTheme.typography.headlineMedium,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = strings.welcomeSubtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.muted,
                textAlign = TextAlign.Center,
            )
            if (state.connected && !state.hasModelReady) {
                Spacer(modifier = Modifier.height(24.dp))
                SetupModelPromptCard(onConfigureModels = onConfigureModels)
            }
        }
    }
}

@Composable
private fun WelcomeSparkleBadge() {
    val colors = LocalBothyColors.current
    Box(
        modifier = Modifier
            .size(56.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(colors.accentSoft),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Rounded.AutoAwesome,
            contentDescription = null,
            tint = colors.accent,
            modifier = Modifier.size(28.dp),
        )
    }
}

@Composable
private fun SetupModelPromptCard(onConfigureModels: () -> Unit) {
    val strings = LocalAppStrings.current
    BothyCard(modifier = Modifier.fillMaxWidth()) {
        Text(text = strings.setupModelTitle, style = MaterialTheme.typography.titleMedium)
        Spacer(modifier = Modifier.height(6.dp))
        Text(text = strings.setupModelBody, style = MaterialTheme.typography.bodySmall)
        Spacer(modifier = Modifier.height(14.dp))
        Button(
            onClick = onConfigureModels,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(strings.setupModelAction)
        }
    }
}

/** Quick model & profile switcher modal bottom sheet triggered from the chat top bar pill. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QuickModelSwitcherSheet(
    store: BothyStore,
    state: BothyState,
    onDismiss: () -> Unit,
    onManageModels: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val scope = rememberCoroutineScope()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = colors.elevated,
        dragHandle = {
            Box(modifier = Modifier.padding(top = 12.dp, bottom = 6.dp)) { BothySheetHandle() }
        },
    ) {
        QuickModelSwitcherBody(
            editor = state.configEditor,
            onSelectProfile = { profile ->
                onDismiss()
                scope.launch { store.selectModel(profileId = profile.id, model = profile.model.ifEmpty { null }) }
            },
            onSelectModel = { model ->
                onDismiss()
                scope.launch { store.selectModel(model = model) }
            },
            onManageModels = {
                onDismiss()
                onManageModels()
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuickModelSwitcherBody(
    editor: cc.noharry.agent.appserver.protocol.ProviderEditState,
    onSelectProfile: (ProviderProfileOption) -> Unit,
    onSelectModel: (String) -> Unit,
    onManageModels: () -> Unit,
) {
    val strings = LocalAppStrings.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(start = 16.dp, top = 4.dp, end = 16.dp, bottom = 16.dp),
    ) {
        Text(text = strings.switchModel, style = MaterialTheme.typography.titleMedium)
        Spacer(modifier = Modifier.height(10.dp))
        editor.profileOptions.forEach { profile ->
            ProfileOptionRow(profile = profile, onClick = { onSelectProfile(profile) })
        }
        if (editor.modelOptions.size > 1) {
            BothyDivider(modifier = Modifier.padding(vertical = 10.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                editor.modelOptions.forEach { model ->
                    FilterChip(
                        selected = model == editor.model,
                        onClick = { onSelectModel(model) },
                        label = { Text(model) },
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(12.dp))
        OutlinedButton(onClick = onManageModels, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Rounded.Tune, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text(strings.manageModels)
        }
    }
}

@Composable
private fun ProfileOptionRow(
    profile: ProviderProfileOption,
    onClick: () -> Unit,
) {
    val colors = LocalBothyColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (profile.selected) {
                Icons.Rounded.RadioButtonChecked
            } else {
                Icons.Rounded.RadioButtonUnchecked
            },
            contentDescription = null,
            tint = if (profile.selected) colors.accent else colors.muted,
            modifier = Modifier.size(20.dp),
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = profile.label, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = profile.model.ifEmpty { profile.provider.label },
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (profile.ready) {
            Icon(
                imageVector = Icons.Rounded.CheckCircleOutline,
                contentDescription = null,
                tint = colors.success,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}
