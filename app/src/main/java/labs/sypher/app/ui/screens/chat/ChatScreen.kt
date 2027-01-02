package labs.sypher.app.ui.screens.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import labs.sypher.app.domain.model.ActiveChatSelection
import labs.sypher.app.domain.model.ChatMessage
import labs.sypher.app.domain.model.ChatMessageStatus
import labs.sypher.app.domain.model.ChatRole
import labs.sypher.app.domain.model.ChatUnavailableReason
import labs.sypher.app.domain.model.CloudAuthState
import labs.sypher.app.domain.model.CloudCatalogState
import labs.sypher.app.domain.model.CloudConversationSummary
import labs.sypher.app.domain.model.CuratedLocalModels
import labs.sypher.app.domain.model.LocalDownloadStatus
import labs.sypher.app.domain.model.LocalModelAvailability
import labs.sypher.app.domain.model.ModelDescriptor
import labs.sypher.app.domain.model.PromptStarter
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderKind
import labs.sypher.app.ui.components.EmptyStatePanel
import labs.sypher.app.ui.components.NoticeBanner
import labs.sypher.app.ui.components.OutlinedMonoButton
import labs.sypher.app.ui.components.PrimaryMonoButton
import labs.sypher.app.ui.components.StatusPill
import labs.sypher.app.ui.components.SypherCard
import labs.sypher.app.ui.theme.LocalSypherSpacing
import labs.sypher.app.ui.theme.LocalSypherTokens
import labs.sypher.app.ui.theme.MonoCodeStyle

@Composable
fun ChatScreen(
    uiState: ChatUiState,
    onComposerTextChange: (String) -> Unit,
    onApplyStarter: (PromptStarter) -> Unit,
    onSendPrompt: () -> Unit,
    onCancelResponse: () -> Unit,
    onRetryLastTurn: () -> Unit,
    onClearSession: () -> Unit,
    onOpenModelPicker: () -> Unit,
    onDismissModelPicker: () -> Unit,
    onSelectConnectionAndModel: (String, String) -> Unit,
    onNavigateToConnections: () -> Unit,
    modifier: Modifier = Modifier,
    onSelectCloudModel: (String) -> Unit = {},
    onOpenChatsDrawer: () -> Unit = {},
    onDismissChatsDrawer: () -> Unit = {},
    onNewConversation: () -> Unit = onClearSession,
    onOpenConversation: (String) -> Unit = {},
    onLoadMoreConversations: () -> Unit = {},
    onLoadOlderMessages: () -> Unit = {},
    onRenameConversation: (String, String) -> Unit = { _, _ -> },
    onDeleteConversation: (String) -> Unit = {},
    onOpenAccountAccess: () -> Unit = {},
    onDismissGuestBanner: () -> Unit = {},
    onDismissAuthNotice: () -> Unit = {},
    onDismissConversationError: () -> Unit = {},
    onRetryCloudCatalog: () -> Unit = {},
    onWarmupLocalModel: () -> Unit = {},
    onUnloadLocalModel: () -> Unit = {},
) {
    val tokens = LocalSypherTokens.current
    val spacing = LocalSypherSpacing.current
    val listState = rememberLazyListState()

    val lastMessageContentLen = uiState.messages.lastOrNull()?.content?.length ?: 0
    LaunchedEffect(uiState.messages.size, lastMessageContentLen) {
        if (uiState.messages.isNotEmpty()) {
            listState.animateScrollToItem(uiState.messages.lastIndex)
        }
    }

    val byokSelection = uiState.activeSelection as? ActiveChatSelection.Ready
    val cloudSelection = uiState.activeSelection as? ActiveChatSelection.CloudReady
    val unavailableSelection = uiState.activeSelection as? ActiveChatSelection.Unavailable
    val isReady = byokSelection != null || cloudSelection != null
    val hasMultipleModels =
        (uiState.cloudModels.size + uiState.verifiedConnections.sumOf { it.discoveredModels.size }) > 1
    val canPickModel = uiState.cloudModels.isNotEmpty() || uiState.verifiedConnections.isNotEmpty()

    Column(
        modifier = modifier
            .fillMaxSize()
            .imePadding(),
    ) {
        // Active connection / model status bar + Chats / New controls
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = tokens.insetSurface,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = spacing.screenHorizontal, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(999.dp))
                        .clickable(
                            role = Role.Button,
                            onClick = {
                                if (canPickModel) {
                                    onOpenModelPicker()
                                } else {
                                    onNavigateToConnections()
                                }
                            },
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    when {
                        cloudSelection != null -> {
                            StatusPill(
                                text = "Sypher Cloud · ${cloudSelection.model.id}",
                                inverted = true,
                                leadingDot = true,
                            )
                        }
                        byokSelection != null -> {
                            StatusPill(
                                text = "${byokSelection.connection.displayName} · ${byokSelection.model.id}",
                                inverted = true,
                                leadingDot = true,
                            )
                        }
                        else -> {
                            StatusPill(
                                text = unavailableSelection?.headline ?: "No Verified Provider",
                                leadingDot = true,
                            )
                        }
                    }
                    if (hasMultipleModels) {
                        Icon(
                            imageVector = Icons.Outlined.SwapHoriz,
                            contentDescription = "Switch connection or model",
                            tint = tokens.secondaryText,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (cloudSelection != null || uiState.cloudAuthState is CloudAuthState.SignedIn) {
                        TextButton(
                            onClick = onOpenChatsDrawer,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.History,
                                contentDescription = "Open Chats Menu",
                                tint = tokens.primaryText,
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(modifier = Modifier.size(4.dp))
                            Text(
                                text = "Chats",
                                style = MaterialTheme.typography.labelLarge,
                                color = tokens.primaryText,
                            )
                        }
                    }

                    if (uiState.messages.isNotEmpty()) {
                        TextButton(
                            onClick = onClearSession,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.DeleteOutline,
                                contentDescription = null,
                                tint = tokens.secondaryText,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.size(4.dp))
                            Text(
                                text = if (cloudSelection != null) "New" else "Clear",
                                style = MaterialTheme.typography.labelLarge,
                                color = tokens.secondaryText,
                            )
                        }
                    } else if (byokSelection == null && cloudSelection == null) {
                        TextButton(
                            onClick = onNavigateToConnections,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Hub,
                                contentDescription = null,
                                tint = tokens.primaryText,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.size(4.dp))
                            Text(
                                text = "Connections",
                                style = MaterialTheme.typography.labelLarge,
                                color = tokens.primaryText,
                            )
                        }
                    }
                }
            }
        }
        HorizontalDivider(thickness = 1.dp, color = tokens.hairline)

        // Mode & guest status strip when using Sypher Cloud or Signed-In account
        val auth = uiState.cloudAuthState
        if (cloudSelection != null || auth is CloudAuthState.SignedIn) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = tokens.canvas,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = spacing.screenHorizontal, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = when (auth) {
                            is CloudAuthState.SignedIn -> {
                                val titlePart = uiState.activeConversationTitle?.let { " · $it" } ?: " · New Saved Chat"
                                "Signed In (@${auth.username})$titlePart"
                            }
                            is CloudAuthState.Guest ->
                                "Guest Mode · Temporary chat (not saved in Chats)"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = tokens.secondaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (auth is CloudAuthState.Guest && !uiState.isGuestBannerDismissed) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(
                                onClick = onOpenAccountAccess,
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            ) {
                                Text(
                                    text = "Sign in to save chats",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = tokens.primaryText,
                                )
                            }
                            IconButton(
                                onClick = onDismissGuestBanner,
                                modifier = Modifier.size(24.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Close,
                                    contentDescription = "Dismiss guest notice",
                                    tint = tokens.subtleText,
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                        }
                    }
                }
            }
            HorizontalDivider(thickness = 1.dp, color = tokens.hairline)
        }

        if (byokSelection?.connection?.kind == ProviderKind.LOCAL_INFERENCE) {
            val localStatus = uiState.localAvailability
            when (localStatus) {
                is LocalModelAvailability.InitializationFailed -> {
                    NoticeBanner(
                        icon = Icons.Outlined.ErrorOutline,
                        title = "Local Model Initialization Failed",
                        message = localStatus.errorMessage,
                        modifier = Modifier.padding(horizontal = spacing.screenHorizontal, vertical = 8.dp),
                        actionLabel = "Retry Init",
                        onAction = onWarmupLocalModel,
                        strongBorder = true,
                    )
                }
                is LocalModelAvailability.Ready -> {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        color = tokens.canvas,
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = spacing.screenHorizontal, vertical = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = when {
                                    localStatus.isInitializing ->
                                        "On-Device · Initializing LiteRT-LM engine..."
                                    localStatus.isEngineLoaded -> {
                                        val backendLabel = localStatus.activeBackend?.name ?: "CPU"
                                        val fallbackPart = localStatus.fallbackNotice?.let { " · $it" }.orEmpty()
                                        "On-Device Ready · Engine Loaded ($backendLabel)$fallbackPart"
                                    }
                                    else ->
                                        "On-Device Downloaded · Ready (initializes on first turn)"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = tokens.secondaryText,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (localStatus.isEngineLoaded) {
                                TextButton(
                                    onClick = onUnloadLocalModel,
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                ) {
                                    Text(
                                        text = "Unload",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = tokens.primaryText,
                                    )
                                }
                            } else if (!localStatus.isInitializing) {
                                TextButton(
                                    onClick = onWarmupLocalModel,
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                ) {
                                    Text(
                                        text = "Load Engine",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = tokens.primaryText,
                                    )
                                }
                            }
                        }
                    }
                    HorizontalDivider(thickness = 1.dp, color = tokens.hairline)
                }
                else -> Unit
            }
        }

        val statusNotice = auth.statusNotice
        val showStatusNoticeBanner = statusNotice != null && (
            uiState.cloudCatalogState !is CloudCatalogState.Error ||
                uiState.messages.isNotEmpty() ||
                statusNotice.contains("expired", ignoreCase = true)
            )
        if (showStatusNoticeBanner && statusNotice != null) {
            NoticeBanner(
                icon = Icons.Outlined.ErrorOutline,
                title = "Sypher Cloud Session Notice",
                message = statusNotice,
                modifier = Modifier.padding(horizontal = spacing.screenHorizontal, vertical = 8.dp),
                actionLabel = if (auth is CloudAuthState.Guest) "Sign In" else "Dismiss",
                onAction = {
                    onDismissAuthNotice()
                    if (auth is CloudAuthState.Guest) {
                        onOpenAccountAccess()
                    }
                },
                strongBorder = true,
            )
        }

        val convError = uiState.conversationError
        if (convError != null) {
            NoticeBanner(
                icon = Icons.Outlined.CloudOff,
                title = "Cloud Sync Notice",
                message = convError,
                modifier = Modifier.padding(horizontal = spacing.screenHorizontal, vertical = 8.dp),
                actionLabel = "Dismiss",
                onAction = onDismissConversationError,
                strongBorder = true,
            )
        }

        // Conversation canvas
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(
                horizontal = spacing.screenHorizontal,
                vertical = spacing.sectionGap,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (uiState.hasMoreOlderMessages) {
                item(key = "load-older-msgs") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        OutlinedMonoButton(
                            text = if (uiState.isMessagesLoading) "Loading..." else "Load earlier messages",
                            enabled = !uiState.isMessagesLoading,
                            onClick = onLoadOlderMessages,
                        )
                    }
                }
            }

            if (uiState.isMessagesLoading && uiState.messages.isEmpty()) {
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 24.dp),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(24.dp),
                            strokeWidth = 2.dp,
                            color = tokens.primaryText,
                        )
                    }
                }
            } else if (uiState.messages.isEmpty()) {
                if (unavailableSelection != null) {
                    val cloudState = uiState.cloudCatalogState
                    val transfer = unavailableSelection.transferProgress
                    when {
                        unavailableSelection.reason == ChatUnavailableReason.LOCAL_DOWNLOADING && transfer != null -> {
                            item {
                                SypherCard {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.Download,
                                            contentDescription = null,
                                            tint = tokens.primaryText,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Text(
                                            text = unavailableSelection.headline,
                                            style = MaterialTheme.typography.titleMedium,
                                            color = tokens.primaryText,
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Text(
                                        text = if (transfer.status == LocalDownloadStatus.VERIFYING) {
                                            "Verifying cryptographic SHA-256 checksum and .litertlm container header..."
                                        } else {
                                            unavailableSelection.explanation
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = tokens.secondaryText,
                                    )
                                    Spacer(modifier = Modifier.height(10.dp))
                                    val fraction = transfer.progressFraction
                                    if (transfer.status == LocalDownloadStatus.VERIFYING || fraction == null) {
                                        LinearProgressIndicator(
                                            modifier = Modifier.fillMaxWidth(),
                                            color = tokens.primaryText,
                                            trackColor = tokens.hairline,
                                        )
                                    } else {
                                        LinearProgressIndicator(
                                            progress = { fraction },
                                            modifier = Modifier.fillMaxWidth(),
                                            color = tokens.primaryText,
                                            trackColor = tokens.hairline,
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(12.dp))
                                    OutlinedMonoButton(
                                        text = "Manage Download in Connections",
                                        onClick = onNavigateToConnections,
                                        icon = Icons.Outlined.Hub,
                                    )
                                }
                            }
                        }

                        unavailableSelection.reason == ChatUnavailableReason.LOCAL_INITIALIZING -> {
                            item {
                                NoticeBanner(
                                    icon = Icons.Outlined.Memory,
                                    title = unavailableSelection.headline,
                                    message = unavailableSelection.explanation,
                                )
                            }
                        }

                        unavailableSelection.reason == ChatUnavailableReason.LOCAL_INIT_FAILED -> {
                            item {
                                EmptyStatePanel(
                                    icon = Icons.Outlined.ErrorOutline,
                                    title = unavailableSelection.headline,
                                    description = unavailableSelection.explanation,
                                    primaryActionLabel = "Retry Local Engine",
                                    onPrimaryAction = onWarmupLocalModel,
                                    secondaryActionLabel = "Open Connections",
                                    onSecondaryAction = onNavigateToConnections,
                                )
                            }
                        }

                        unavailableSelection.reason == ChatUnavailableReason.LOCAL_CORRUPTED -> {
                            item {
                                EmptyStatePanel(
                                    icon = Icons.Outlined.ErrorOutline,
                                    title = unavailableSelection.headline,
                                    description = unavailableSelection.explanation,
                                    primaryActionLabel = "Open Connections",
                                    onPrimaryAction = onNavigateToConnections,
                                    secondaryActionLabel = if (auth is CloudAuthState.Guest) "Sypher Cloud Setup" else null,
                                    onSecondaryAction = if (auth is CloudAuthState.Guest) onOpenAccountAccess else null,
                                )
                            }
                        }

                        unavailableSelection.reason == ChatUnavailableReason.LOCAL_DEVICE_UNAVAILABLE -> {
                            item {
                                EmptyStatePanel(
                                    icon = Icons.Outlined.Memory,
                                    title = unavailableSelection.headline,
                                    description = unavailableSelection.explanation,
                                    primaryActionLabel = "Open Connections",
                                    onPrimaryAction = onNavigateToConnections,
                                    secondaryActionLabel = if (auth is CloudAuthState.Guest) "Sypher Cloud Setup" else null,
                                    onSecondaryAction = if (auth is CloudAuthState.Guest) onOpenAccountAccess else null,
                                )
                            }
                        }

                        cloudState is CloudCatalogState.Loading -> {
                            item {
                                NoticeBanner(
                                    icon = Icons.Outlined.Cloud,
                                    title = unavailableSelection.headline,
                                    message = unavailableSelection.explanation,
                                )
                            }
                        }

                        unavailableSelection.reason == ChatUnavailableReason.CLOUD_UNAVAILABLE ||
                            cloudState is CloudCatalogState.Error ||
                            cloudState is CloudCatalogState.Empty -> {
                            item {
                                EmptyStatePanel(
                                    icon = Icons.Outlined.CloudOff,
                                    title = unavailableSelection.headline,
                                    description = unavailableSelection.explanation,
                                    primaryActionLabel = "Retry Sypher Cloud",
                                    onPrimaryAction = onRetryCloudCatalog,
                                    secondaryActionLabel = "Open Connections",
                                    onSecondaryAction = onNavigateToConnections,
                                )
                            }
                        }

                        else -> {
                            item {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    EmptyStatePanel(
                                        icon = Icons.Outlined.CloudOff,
                                        title = unavailableSelection.headline,
                                        description = unavailableSelection.explanation,
                                        primaryActionLabel = "Open Connections",
                                        onPrimaryAction = onNavigateToConnections,
                                        secondaryActionLabel = if (auth is CloudAuthState.Guest) "Sypher Cloud Setup" else null,
                                        onSecondaryAction = if (auth is CloudAuthState.Guest) onOpenAccountAccess else null,
                                    )
                                    val localAvail = uiState.localAvailability
                                    if (localAvail is LocalModelAvailability.DeviceUnavailable) {
                                        NoticeBanner(
                                            icon = Icons.Outlined.Memory,
                                            title = "Local AI Unavailable on This Device",
                                            message = localAvail.reason,
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else if (cloudSelection != null) {
                    item {
                        NoticeBanner(
                            icon = Icons.Outlined.Cloud,
                            title = "Sypher Cloud · ${cloudSelection.model.displayName}",
                            message = when (auth) {
                                is CloudAuthState.SignedIn ->
                                    "Conversations are persisted to your @${auth.username} account and synced across devices."
                                is CloudAuthState.Guest ->
                                    "Guest session active. Messages stay temporary in this session and may be lost when the session ends."
                            },
                            actionLabel = if (hasMultipleModels) "Switch Model" else null,
                            onAction = if (hasMultipleModels) onOpenModelPicker else null,
                        )
                    }

                    item {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Prompt Starters",
                            style = MaterialTheme.typography.titleSmall,
                            color = tokens.secondaryText,
                        )
                    }

                    items(uiState.starters, key = { it.id }) { starter ->
                        StarterCard(starter = starter, onClick = { onApplyStarter(starter) })
                    }
                } else if (byokSelection != null) {
                    item {
                        NoticeBanner(
                            icon = Icons.Outlined.Hub,
                            title = "Ready · ${byokSelection.connection.displayName}",
                            message = "Streaming responses via ${byokSelection.model.id}. History persists locally across sessions.",
                            actionLabel = if (canPickModel) "Switch Model" else null,
                            onAction = if (canPickModel) onOpenModelPicker else null,
                        )
                    }

                    item {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Prompt Starters",
                            style = MaterialTheme.typography.titleSmall,
                            color = tokens.secondaryText,
                        )
                    }

                    items(uiState.starters, key = { it.id }) { starter ->
                        StarterCard(starter = starter, onClick = { onApplyStarter(starter) })
                    }
                }
            } else {
                if (unavailableSelection != null) {
                    item {
                        NoticeBanner(
                            icon = Icons.Outlined.CloudOff,
                            title = unavailableSelection.headline,
                            message = unavailableSelection.explanation,
                            actionLabel = "Connections",
                            onAction = onNavigateToConnections,
                            strongBorder = true,
                        )
                    }
                }

                items(uiState.messages, key = { it.id }) { message ->
                    val isLast = uiState.messages.lastOrNull()?.id == message.id
                    ChatMessageBubble(
                        message = message,
                        showRetry = isLast &&
                            !uiState.isStreaming &&
                            isReady &&
                            message.retryable &&
                            (message.status == ChatMessageStatus.FAILED || message.status == ChatMessageStatus.CANCELLED),
                        onRetry = onRetryLastTurn,
                        onOpenConnections = onNavigateToConnections,
                        showConnectionsShortcut = message.role == ChatRole.ERROR && !isReady,
                    )
                }
            }
        }

        // Composer bar
        HorizontalDivider(thickness = 1.dp, color = tokens.hairline)
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = tokens.canvas,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = spacing.screenHorizontal, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                uiState.validationError?.let { errorMsg ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.ErrorOutline,
                            contentDescription = null,
                            tint = tokens.primaryText,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = errorMsg,
                            style = MaterialTheme.typography.bodySmall,
                            color = tokens.primaryText,
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val activeModelName = cloudSelection?.model?.id ?: byokSelection?.model?.id
                    OutlinedTextField(
                        value = uiState.composerText,
                        onValueChange = onComposerTextChange,
                        modifier = Modifier.weight(1f),
                        maxLines = 4,
                        enabled = !uiState.isStreaming,
                        shape = RoundedCornerShape(14.dp),
                        placeholder = {
                            Text(
                                text = if (activeModelName != null) {
                                    "Message $activeModelName..."
                                } else {
                                    "Configure Sypher Cloud or verify a BYOK connection..."
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = tokens.subtleText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = tokens.strongBorder,
                            unfocusedBorderColor = tokens.hairline,
                            disabledBorderColor = tokens.hairline,
                            focusedContainerColor = tokens.cardSurface,
                            unfocusedContainerColor = tokens.cardSurface,
                            disabledContainerColor = tokens.insetSurface,
                            focusedTextColor = tokens.primaryText,
                            unfocusedTextColor = tokens.primaryText,
                            cursorColor = tokens.primaryText,
                        ),
                    )

                    if (uiState.isStreaming) {
                        IconButton(
                            onClick = onCancelResponse,
                            modifier = Modifier
                                .size(50.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(tokens.invertedBg)
                                .border(
                                    width = 1.dp,
                                    color = tokens.invertedBg,
                                    shape = RoundedCornerShape(14.dp),
                                ),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Stop,
                                contentDescription = "Cancel streaming response",
                                tint = tokens.invertedFg,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    } else {
                        val canSend = uiState.composerText.isNotBlank() && uiState.canSend
                        IconButton(
                            onClick = onSendPrompt,
                            enabled = canSend,
                            modifier = Modifier
                                .size(50.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (canSend) tokens.invertedBg else tokens.elevatedSurface)
                                .border(
                                    width = 1.dp,
                                    color = if (canSend) tokens.invertedBg else tokens.hairline,
                                    shape = RoundedCornerShape(14.dp),
                                ),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.Send,
                                contentDescription = "Send prompt",
                                tint = if (canSend) tokens.invertedFg else tokens.subtleText,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
            }
        }
    }

    if (uiState.showModelPicker) {
        ConnectionModelPickerDialog(
            cloudModels = uiState.cloudModels,
            connections = uiState.verifiedConnections,
            activeConnectionId = when {
                cloudSelection != null -> ModelDescriptor.SYPHER_CLOUD_CONNECTION_ID
                else -> byokSelection?.connection?.id
            },
            activeModelId = cloudSelection?.model?.id ?: byokSelection?.model?.id,
            onSelectCloudModel = onSelectCloudModel,
            onSelectByok = onSelectConnectionAndModel,
            onDismiss = onDismissModelPicker,
            onManageConnections = {
                onDismissModelPicker()
                onNavigateToConnections()
            },
        )
    }

    if (uiState.showChatsDrawer) {
        ChatsMenuDialog(
            authState = uiState.cloudAuthState,
            conversations = uiState.savedConversations,
            activeConversationId = uiState.activeConversationId,
            hasMoreConversations = uiState.hasMoreConversations,
            isLoading = uiState.isConversationsLoading,
            error = uiState.conversationError,
            onNewConversation = onNewConversation,
            onOpenConversation = onOpenConversation,
            onLoadMore = onLoadMoreConversations,
            onRenameConversation = onRenameConversation,
            onDeleteConversation = onDeleteConversation,
            onOpenAccountAccess = {
                onDismissChatsDrawer()
                onOpenAccountAccess()
            },
            onDismiss = onDismissChatsDrawer,
        )
    }
}

@Composable
private fun StarterCard(
    starter: PromptStarter,
    onClick: () -> Unit,
) {
    val tokens = LocalSypherTokens.current
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = tokens.cardSurface,
        border = BorderStroke(1.dp, tokens.hairline),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = starter.label,
                style = MaterialTheme.typography.titleSmall,
                color = tokens.primaryText,
            )
            Text(
                text = starter.prompt,
                style = MaterialTheme.typography.bodySmall,
                color = tokens.secondaryText,
            )
        }
    }
}

@Composable
private fun ChatMessageBubble(
    message: ChatMessage,
    showRetry: Boolean,
    onRetry: () -> Unit,
    onOpenConnections: () -> Unit,
    showConnectionsShortcut: Boolean,
) {
    val tokens = LocalSypherTokens.current
    val isUser = message.role == ChatRole.USER
    val isFailureOrCancel = message.role == ChatRole.ERROR ||
        message.status == ChatMessageStatus.FAILED ||
        message.status == ChatMessageStatus.CANCELLED

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
    ) {
        Surface(
            modifier = Modifier.widthIn(max = 330.dp),
            shape = RoundedCornerShape(16.dp),
            color = if (isUser) tokens.invertedBg else tokens.cardSurface,
            border = BorderStroke(
                width = if (isFailureOrCancel) 1.5.dp else 1.dp,
                color = when {
                    isUser -> tokens.invertedBg
                    isFailureOrCancel -> tokens.strongBorder
                    else -> tokens.hairline
                },
            ),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (message.status == ChatMessageStatus.STREAMING) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(11.dp),
                            strokeWidth = 1.5.dp,
                            color = tokens.primaryText,
                            trackColor = tokens.hairline,
                        )
                    }
                    Text(
                        text = message.statusLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isUser) tokens.invertedFg.copy(alpha = 0.72f) else tokens.secondaryText,
                    )
                }

                if (message.content.isNotEmpty()) {
                    Text(
                        text = message.content,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (isUser) tokens.invertedFg else tokens.primaryText,
                    )
                } else if (message.status == ChatMessageStatus.STREAMING) {
                    Text(
                        text = "Waiting for first token...",
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.secondaryText,
                    )
                }

                message.errorDetail?.let { detail ->
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.secondaryText,
                    )
                }

                if (!isUser && (message.sourceId != null || message.fallbackUsed)) {
                    val routingMeta = buildList {
                        message.sourceId?.let { add("src:$it") }
                        if (message.billingTier != labs.sypher.app.domain.model.BillingTier.UNKNOWN) {
                            add(message.billingTier.name.lowercase())
                        }
                        if (message.fallbackUsed) add("fallback")
                    }.joinToString(" · ")
                    if (routingMeta.isNotEmpty()) {
                        Text(
                            text = routingMeta,
                            style = MonoCodeStyle,
                            color = tokens.subtleText,
                        )
                    }
                }

                message.formattedUsageSummary()?.let { usageSummary ->
                    Text(
                        text = usageSummary,
                        style = MonoCodeStyle,
                        color = tokens.subtleText,
                    )
                }

                if (showRetry || showConnectionsShortcut) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        if (showRetry) {
                            TextButton(
                                onClick = onRetry,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Refresh,
                                    contentDescription = null,
                                    tint = tokens.primaryText,
                                    modifier = Modifier.size(14.dp),
                                )
                                Spacer(modifier = Modifier.size(4.dp))
                                Text(
                                    text = "Retry",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = tokens.primaryText,
                                )
                            }
                        }
                        if (showConnectionsShortcut) {
                            TextButton(
                                onClick = onOpenConnections,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text = "Connections",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = tokens.primaryText,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectionModelPickerDialog(
    cloudModels: List<ModelDescriptor>,
    connections: List<ProviderConnectionProfile>,
    activeConnectionId: String?,
    activeModelId: String?,
    onSelectCloudModel: (String) -> Unit,
    onSelectByok: (String, String) -> Unit,
    onDismiss: () -> Unit,
    onManageConnections: () -> Unit,
) {
    val tokens = LocalSypherTokens.current

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            shape = RoundedCornerShape(18.dp),
            color = tokens.cardSurface,
            border = BorderStroke(1.dp, tokens.hairline),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "Select Provider & Model",
                    style = MaterialTheme.typography.titleLarge,
                    color = tokens.primaryText,
                )

                if (cloudModels.isEmpty() && connections.isEmpty()) {
                    Text(
                        text = "No Sypher Cloud or verified BYOK models are available yet.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = tokens.secondaryText,
                    )
                } else {
                    if (cloudModels.isNotEmpty()) {
                        Text(
                            text = "Sypher Cloud · Managed Gateway",
                            style = MaterialTheme.typography.titleSmall,
                            color = tokens.primaryText,
                        )
                        cloudModels.forEach { model ->
                            val selected = activeConnectionId == ModelDescriptor.SYPHER_CLOUD_CONNECTION_ID &&
                                model.id == activeModelId
                            ModelPickerRow(
                                label = model.id,
                                secondary = model.cloudProviderName,
                                selected = selected,
                                onClick = { onSelectCloudModel(model.id) },
                            )
                        }
                    }

                    connections.forEach { profile ->
                        Text(
                            text = "${profile.displayName} · ${profile.kind.shortLabel} (BYOK)",
                            style = MaterialTheme.typography.titleSmall,
                            color = tokens.primaryText,
                        )
                        profile.discoveredModels.forEach { model ->
                            val selected = profile.id == activeConnectionId && model.id == activeModelId
                            ModelPickerRow(
                                label = model.id,
                                secondary = null,
                                selected = selected,
                                onClick = { onSelectByok(profile.id, model.id) },
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedMonoButton(
                        text = "Connections",
                        onClick = onManageConnections,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedMonoButton(
                        text = "Close",
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun ModelPickerRow(
    label: String,
    secondary: String?,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val tokens = LocalSypherTokens.current
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = if (selected) tokens.invertedBg else tokens.insetSurface,
        border = BorderStroke(
            width = 1.dp,
            color = if (selected) tokens.invertedBg else tokens.hairline,
        ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    style = MonoCodeStyle,
                    color = if (selected) tokens.invertedFg else tokens.primaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                secondary?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (selected) tokens.invertedFg.copy(alpha = 0.7f) else tokens.secondaryText,
                    )
                }
            }
            if (selected) {
                Icon(
                    imageVector = Icons.Outlined.Check,
                    contentDescription = "Selected",
                    tint = tokens.invertedFg,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
private fun ChatsMenuDialog(
    authState: CloudAuthState,
    conversations: List<CloudConversationSummary>,
    activeConversationId: String?,
    hasMoreConversations: Boolean,
    isLoading: Boolean,
    error: String?,
    onNewConversation: () -> Unit,
    onOpenConversation: (String) -> Unit,
    onLoadMore: () -> Unit,
    onRenameConversation: (String, String) -> Unit,
    onDeleteConversation: (String) -> Unit,
    onOpenAccountAccess: () -> Unit,
    onDismiss: () -> Unit,
) {
    val tokens = LocalSypherTokens.current
    var renamingTarget by remember { mutableStateOf<CloudConversationSummary?>(null) }
    var renameText by remember { mutableStateOf("") }
    var deleteTarget by remember { mutableStateOf<CloudConversationSummary?>(null) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            shape = RoundedCornerShape(18.dp),
            color = tokens.cardSurface,
            border = BorderStroke(1.dp, tokens.hairline),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Chats",
                        style = MaterialTheme.typography.titleLarge,
                        color = tokens.primaryText,
                    )
                    StatusPill(
                        text = when (authState) {
                            is CloudAuthState.SignedIn -> "@${authState.username}"
                            is CloudAuthState.Guest -> "Guest · Temporary"
                        },
                        inverted = authState is CloudAuthState.SignedIn,
                        leadingDot = false,
                    )
                }

                when (authState) {
                    is CloudAuthState.Guest -> {
                        Text(
                            text = "Guest conversations stay temporary for your current session and are never listed in Saved Chats. Sign in to save, rename, delete, and sync conversations across devices.",
                            style = MaterialTheme.typography.bodySmall,
                            color = tokens.secondaryText,
                        )
                        PrimaryMonoButton(
                            text = "Sign in to save chats",
                            onClick = onOpenAccountAccess,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedMonoButton(
                            text = "Start New Guest Chat",
                            icon = Icons.Outlined.Add,
                            onClick = onNewConversation,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    is CloudAuthState.SignedIn -> {
                        PrimaryMonoButton(
                            text = "New Saved Chat",
                            icon = Icons.Outlined.Add,
                            onClick = onNewConversation,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        error?.let {
                            Text(
                                text = it,
                                style = MaterialTheme.typography.bodySmall,
                                color = tokens.primaryText,
                            )
                        }

                        if (isLoading && conversations.isEmpty()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 12.dp),
                                horizontalArrangement = Arrangement.Center,
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                    color = tokens.primaryText,
                                )
                            }
                        } else if (conversations.isEmpty()) {
                            Text(
                                text = "No saved conversations yet. Send a message in Chat to start your first saved thread.",
                                style = MaterialTheme.typography.bodySmall,
                                color = tokens.secondaryText,
                            )
                        } else {
                            conversations.forEach { conv ->
                                val isActive = conv.id == activeConversationId
                                Surface(
                                    onClick = { onOpenConversation(conv.id) },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (isActive) tokens.invertedBg else tokens.insetSurface,
                                    border = BorderStroke(
                                        1.dp,
                                        if (isActive) tokens.invertedBg else tokens.hairline,
                                    ),
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.ChatBubbleOutline,
                                            contentDescription = null,
                                            tint = if (isActive) tokens.invertedFg else tokens.primaryText,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = conv.title,
                                                style = MaterialTheme.typography.titleSmall,
                                                color = if (isActive) tokens.invertedFg else tokens.primaryText,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = "${conv.messageCount} msg" + (conv.activeModelId?.let { " · $it" } ?: ""),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = if (isActive) tokens.invertedFg.copy(alpha = 0.72f) else tokens.secondaryText,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        IconButton(
                                            onClick = {
                                                renamingTarget = conv
                                                renameText = conv.title
                                            },
                                            modifier = Modifier.size(32.dp),
                                        ) {
                                            Icon(
                                                imageVector = Icons.Outlined.Edit,
                                                contentDescription = "Rename conversation",
                                                tint = if (isActive) tokens.invertedFg else tokens.secondaryText,
                                                modifier = Modifier.size(16.dp),
                                            )
                                        }
                                        IconButton(
                                            onClick = { deleteTarget = conv },
                                            modifier = Modifier.size(32.dp),
                                        ) {
                                            Icon(
                                                imageVector = Icons.Outlined.DeleteOutline,
                                                contentDescription = "Delete conversation",
                                                tint = if (isActive) tokens.invertedFg else tokens.secondaryText,
                                                modifier = Modifier.size(16.dp),
                                            )
                                        }
                                    }
                                }
                            }

                            if (hasMoreConversations) {
                                OutlinedMonoButton(
                                    text = if (isLoading) "Loading..." else "Load more chats",
                                    enabled = !isLoading,
                                    onClick = onLoadMore,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }

                OutlinedMonoButton(
                    text = "Close",
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    renamingTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renamingTarget = null },
            containerColor = tokens.cardSurface,
            titleContentColor = tokens.primaryText,
            textContentColor = tokens.secondaryText,
            title = { Text("Rename Chat") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                    label = { Text("Title") },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = tokens.primaryText,
                        unfocusedBorderColor = tokens.hairline,
                        focusedTextColor = tokens.primaryText,
                        unfocusedTextColor = tokens.primaryText,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = renameText.isNotBlank(),
                    onClick = {
                        onRenameConversation(target.id, renameText)
                        renamingTarget = null
                    },
                ) {
                    Text("Save", color = tokens.primaryText)
                }
            },
            dismissButton = {
                TextButton(onClick = { renamingTarget = null }) {
                    Text("Cancel", color = tokens.secondaryText)
                }
            },
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            containerColor = tokens.cardSurface,
            titleContentColor = tokens.primaryText,
            textContentColor = tokens.secondaryText,
            title = { Text("Delete Saved Chat?") },
            text = {
                Text("Delete \"${target.title}\" permanently from your account and local cache?")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeleteConversation(target.id)
                        deleteTarget = null
                    },
                ) {
                    Text("Delete", color = tokens.primaryText)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) {
                    Text("Cancel", color = tokens.secondaryText)
                }
            },
        )
    }
}
