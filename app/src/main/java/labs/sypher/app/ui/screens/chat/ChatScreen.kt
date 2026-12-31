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
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import labs.sypher.app.domain.model.PromptStarter
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.ui.components.EmptyStatePanel
import labs.sypher.app.ui.components.NoticeBanner
import labs.sypher.app.ui.components.OutlinedMonoButton
import labs.sypher.app.ui.components.StatusPill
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

    val readySelection = uiState.activeSelection as? ActiveChatSelection.Ready
    val unavailableSelection = uiState.activeSelection as? ActiveChatSelection.Unavailable

    Column(
        modifier = modifier
            .fillMaxSize()
            .imePadding(),
    ) {
        // Active connection / model status bar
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
                                if (uiState.verifiedConnections.isNotEmpty()) {
                                    onOpenModelPicker()
                                } else {
                                    onNavigateToConnections()
                                }
                            },
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (readySelection != null) {
                        StatusPill(
                            text = "${readySelection.connection.displayName} · ${readySelection.model.id}",
                            inverted = true,
                            leadingDot = true,
                        )
                        if (uiState.verifiedConnections.sumOf { it.discoveredModels.size } > 1) {
                            Icon(
                                imageVector = Icons.Outlined.SwapHoriz,
                                contentDescription = "Switch connection or model",
                                tint = tokens.secondaryText,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    } else {
                        StatusPill(
                            text = unavailableSelection?.headline ?: "No Verified Provider",
                            leadingDot = true,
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
                            text = "Clear",
                            style = MaterialTheme.typography.labelLarge,
                            color = tokens.secondaryText,
                        )
                    }
                } else {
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
        HorizontalDivider(thickness = 1.dp, color = tokens.hairline)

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
            if (uiState.messages.isEmpty()) {
                if (unavailableSelection != null) {
                    item {
                        EmptyStatePanel(
                            icon = Icons.Outlined.CloudOff,
                            title = unavailableSelection.headline,
                            description = unavailableSelection.explanation,
                            primaryActionLabel = "Open Connections",
                            onPrimaryAction = onNavigateToConnections,
                        )
                    }
                } else if (readySelection != null) {
                    item {
                        NoticeBanner(
                            icon = Icons.Outlined.Hub,
                            title = "Ready · ${readySelection.connection.displayName}",
                            message = "Streaming responses via ${readySelection.model.id}. History persists locally across sessions.",
                            actionLabel = if (uiState.verifiedConnections.isNotEmpty()) "Switch Model" else null,
                            onAction = if (uiState.verifiedConnections.isNotEmpty()) onOpenModelPicker else null,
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
                        Surface(
                            onClick = { onApplyStarter(starter) },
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
                            readySelection != null &&
                            message.retryable &&
                            (message.status == ChatMessageStatus.FAILED || message.status == ChatMessageStatus.CANCELLED),
                        onRetry = onRetryLastTurn,
                        onOpenConnections = onNavigateToConnections,
                        showConnectionsShortcut = message.role == ChatRole.ERROR && readySelection == null,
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
                    OutlinedTextField(
                        value = uiState.composerText,
                        onValueChange = onComposerTextChange,
                        modifier = Modifier.weight(1f),
                        maxLines = 4,
                        enabled = !uiState.isStreaming,
                        shape = RoundedCornerShape(14.dp),
                        placeholder = {
                            Text(
                                text = if (readySelection != null) {
                                    "Message ${readySelection.model.id}..."
                                } else {
                                    "Verify a connection in Connections to chat..."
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
            connections = uiState.verifiedConnections,
            activeConnectionId = readySelection?.connection?.id,
            activeModelId = readySelection?.model?.id,
            onSelect = onSelectConnectionAndModel,
            onDismiss = onDismissModelPicker,
            onManageConnections = {
                onDismissModelPicker()
                onNavigateToConnections()
            },
        )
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
    connections: List<ProviderConnectionProfile>,
    activeConnectionId: String?,
    activeModelId: String?,
    onSelect: (String, String) -> Unit,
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

                if (connections.isEmpty()) {
                    Text(
                        text = "No verified connections with discovered models are available yet.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = tokens.secondaryText,
                    )
                } else {
                    connections.forEach { profile ->
                        Text(
                            text = "${profile.displayName} · ${profile.kind.shortLabel}",
                            style = MaterialTheme.typography.titleSmall,
                            color = tokens.primaryText,
                        )
                        profile.discoveredModels.forEach { model ->
                            val selected = profile.id == activeConnectionId && model.id == activeModelId
                            Surface(
                                onClick = { onSelect(profile.id, model.id) },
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
                                    Text(
                                        text = model.id,
                                        style = MonoCodeStyle,
                                        color = if (selected) tokens.invertedFg else tokens.primaryText,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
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
