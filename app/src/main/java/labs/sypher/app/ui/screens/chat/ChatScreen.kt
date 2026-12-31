package labs.sypher.app.ui.screens.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Hub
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
import androidx.compose.ui.unit.dp
import labs.sypher.app.domain.model.ChatMessage
import labs.sypher.app.domain.model.ChatProviderAvailability
import labs.sypher.app.domain.model.ChatRole
import labs.sypher.app.domain.model.PromptStarter
import labs.sypher.app.ui.components.EmptyStatePanel
import labs.sypher.app.ui.components.NoticeBanner
import labs.sypher.app.ui.components.StatusPill
import labs.sypher.app.ui.theme.LocalSypherSpacing
import labs.sypher.app.ui.theme.LocalSypherTokens

@Composable
fun ChatScreen(
    uiState: ChatUiState,
    onComposerTextChange: (String) -> Unit,
    onApplyStarter: (PromptStarter) -> Unit,
    onSendPrompt: () -> Unit,
    onClearSession: () -> Unit,
    onNavigateToConnections: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalSypherTokens.current
    val spacing = LocalSypherSpacing.current
    val listState = rememberLazyListState()

    LaunchedEffect(uiState.messages.size) {
        if (uiState.messages.isNotEmpty()) {
            listState.animateScrollToItem(uiState.messages.lastIndex)
        }
    }

    val unavailable = uiState.availability as? ChatProviderAvailability.Unavailable

    Column(
        modifier = modifier
            .fillMaxSize()
            .imePadding(),
    ) {
        // Provider status bar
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
                        .clip(RoundedCornerShape(999.dp))
                        .clickable(role = Role.Button, onClick = onNavigateToConnections),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    StatusPill(
                        text = if ((unavailable?.configuredDraftCount ?: 0) > 0) {
                            "${unavailable?.configuredDraftCount} draft(s) · Gateway inactive"
                        } else {
                            "No provider connected"
                        },
                        leadingDot = true,
                    )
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
                item {
                    EmptyStatePanel(
                        icon = Icons.Outlined.CloudOff,
                        title = unavailable?.headline ?: "Provider Unavailable",
                        description = unavailable?.explanation
                            ?: "No AI provider is connected. Connect a real provider gateway in Phase 2 to stream responses.",
                        primaryActionLabel = "Configure Connection",
                        onPrimaryAction = onNavigateToConnections,
                    )
                }

                item {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Workspace Prompt Templates",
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
            } else {
                item {
                    NoticeBanner(
                        icon = Icons.Outlined.CloudOff,
                        title = unavailable?.headline ?: "Provider Unavailable",
                        message = "Prompts sent below are preserved locally as unsent drafts. Live model inference activates in Phase 2.",
                        actionLabel = "Open Connections",
                        onAction = onNavigateToConnections,
                    )
                }

                items(uiState.messages, key = { it.id }) { message ->
                    ChatMessageBubble(
                        message = message,
                        onOpenConnections = onNavigateToConnections,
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
                        shape = RoundedCornerShape(14.dp),
                        placeholder = {
                            Text(
                                text = "Draft a prompt (no live provider connected)...",
                                style = MaterialTheme.typography.bodyMedium,
                                color = tokens.subtleText,
                            )
                        },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = tokens.strongBorder,
                            unfocusedBorderColor = tokens.hairline,
                            focusedContainerColor = tokens.cardSurface,
                            unfocusedContainerColor = tokens.cardSurface,
                            focusedTextColor = tokens.primaryText,
                            unfocusedTextColor = tokens.primaryText,
                            cursorColor = tokens.primaryText,
                        ),
                    )

                    val canSend = uiState.composerText.isNotBlank() && !uiState.isSending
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
                            contentDescription = "Test prompt dispatch",
                            tint = if (canSend) tokens.invertedFg else tokens.subtleText,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatMessageBubble(
    message: ChatMessage,
    onOpenConnections: () -> Unit,
) {
    val tokens = LocalSypherTokens.current
    val isUser = message.role == ChatRole.USER_DRAFT

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
    ) {
        Surface(
            modifier = Modifier.widthIn(max = 320.dp),
            shape = RoundedCornerShape(16.dp),
            color = if (isUser) tokens.invertedBg else tokens.cardSurface,
            border = BorderStroke(
                width = if (isUser) 1.dp else 1.5.dp,
                color = if (isUser) tokens.invertedBg else tokens.strongBorder,
            ),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = message.statusLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isUser) tokens.invertedFg.copy(alpha = 0.72f) else tokens.secondaryText,
                )
                Text(
                    text = message.content,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (isUser) tokens.invertedFg else tokens.primaryText,
                )
                if (!isUser) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(
                            onClick = onOpenConnections,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = "Configure Connection",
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
