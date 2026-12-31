package labs.sypher.app.ui.screens.connections

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.NetworkCheck
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.GatewayProbeResult
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderDescriptor
import labs.sypher.app.domain.model.ProviderKind
import labs.sypher.app.ui.components.EmptyStatePanel
import labs.sypher.app.ui.components.NoticeBanner
import labs.sypher.app.ui.components.OutlinedMonoButton
import labs.sypher.app.ui.components.PrimaryMonoButton
import labs.sypher.app.ui.components.SectionHeader
import labs.sypher.app.ui.components.StatusPill
import labs.sypher.app.ui.components.SypherCard
import labs.sypher.app.ui.components.SypherInsetPanel
import labs.sypher.app.ui.theme.LocalSypherSpacing
import labs.sypher.app.ui.theme.LocalSypherTokens
import labs.sypher.app.ui.theme.MonoCodeStyle

@Composable
fun ConnectionsScreen(
    uiState: ConnectionsUiState,
    onNewConnection: (ProviderKind) -> Unit,
    onEditConnection: (ProviderConnectionProfile) -> Unit,
    onDismissEditor: () -> Unit,
    onUpdateEditor: ((ConnectionEditorState) -> ConnectionEditorState) -> Unit,
    onSelectKind: (ProviderKind) -> Unit,
    onFillExampleUrl: () -> Unit,
    onSaveEditor: () -> Unit,
    onProbeConnection: (String) -> Unit,
    onRequestDelete: (ProviderConnectionProfile) -> Unit,
    onDismissDelete: () -> Unit,
    onConfirmDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalSypherTokens.current
    val spacing = LocalSypherSpacing.current

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            horizontal = spacing.screenHorizontal,
            vertical = spacing.sectionGap,
        ),
        verticalArrangement = Arrangement.spacedBy(spacing.sectionGap),
    ) {
        item {
            NoticeBanner(
                icon = Icons.Outlined.Lock,
                title = "Gateway Foundation · Zero Plaintext Secrets",
                message = uiState.vaultPosture.summary,
                actionLabel = "Add Endpoint",
                onAction = { onNewConnection(ProviderKind.OPENAI_COMPATIBLE) },
            )
        }

        if (uiState.connections.isEmpty()) {
            item {
                EmptyStatePanel(
                    icon = Icons.Outlined.Hub,
                    title = "No Provider Profiles Saved",
                    description = "Add an endpoint configuration draft to validate base URLs and gateway routing before Phase 2 live transport and Android Keystore credentials arrive.",
                    primaryActionLabel = "Add Endpoint",
                    onPrimaryAction = { onNewConnection(ProviderKind.OPENAI_COMPATIBLE) },
                )
            }

            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionHeader(
                        title = "Quick-Start Templates",
                        trailing = "Non-secret drafts",
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedMonoButton(
                            text = "OpenAI-Compatible",
                            onClick = { onNewConnection(ProviderKind.OPENAI_COMPATIBLE) },
                        )
                        OutlinedMonoButton(
                            text = "Self-Hosted LAN",
                            onClick = { onNewConnection(ProviderKind.SELF_HOSTED) },
                        )
                        OutlinedMonoButton(
                            text = "On-Device",
                            onClick = { onNewConnection(ProviderKind.LOCAL_INFERENCE) },
                        )
                    }
                }
            }
        } else {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SectionHeader(
                        title = "Endpoint Drafts",
                        trailing = "${uiState.connections.size} saved",
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(modifier = Modifier.padding(horizontal = 6.dp))
                    PrimaryMonoButton(
                        text = "Add",
                        onClick = { onNewConnection(ProviderKind.OPENAI_COMPATIBLE) },
                        icon = Icons.Outlined.Add,
                    )
                }
            }

            items(uiState.connections, key = { it.id }) { profile ->
                ConnectionProfileCard(
                    profile = profile,
                    isProbing = profile.id in uiState.probingIds,
                    probeResult = uiState.probeResults[profile.id],
                    showTechnicalDetails = uiState.showTechnicalDetails,
                    onProbe = { onProbeConnection(profile.id) },
                    onEdit = { onEditConnection(profile) },
                    onDelete = { onRequestDelete(profile) },
                )
            }
        }

        if (uiState.showTechnicalDetails) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionHeader(
                        title = "Gateway Architecture",
                        trailing = "Phase 2 Targets",
                    )
                    uiState.descriptors.forEach { descriptor ->
                        DescriptorCard(descriptor = descriptor)
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                }
            }
        }
    }

    uiState.editor?.let { editor ->
        ConnectionEditorDialog(
            editor = editor,
            onDismiss = onDismissEditor,
            onUpdate = onUpdateEditor,
            onSelectKind = onSelectKind,
            onFillExampleUrl = onFillExampleUrl,
            onSave = onSaveEditor,
        )
    }

    uiState.pendingDelete?.let { profile ->
        AlertDialog(
            onDismissRequest = onDismissDelete,
            containerColor = tokens.cardSurface,
            titleContentColor = tokens.primaryText,
            textContentColor = tokens.secondaryText,
            title = { Text("Delete Connection Draft?") },
            text = {
                Text("Remove \"${profile.displayName}\" from your workspace endpoint drafts?")
            },
            confirmButton = {
                TextButton(onClick = onConfirmDelete) {
                    Text("Delete", color = tokens.primaryText)
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissDelete) {
                    Text("Cancel", color = tokens.secondaryText)
                }
            },
        )
    }
}

@Composable
private fun ConnectionProfileCard(
    profile: ProviderConnectionProfile,
    isProbing: Boolean,
    probeResult: GatewayProbeResult?,
    showTechnicalDetails: Boolean,
    onProbe: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val tokens = LocalSypherTokens.current

    SypherCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = profile.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    color = tokens.primaryText,
                )
                Text(
                    text = profile.kind.displayName,
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.secondaryText,
                )
            }
            StatusPill(text = profile.status.label, leadingDot = true)
        }

        Spacer(modifier = Modifier.height(10.dp))

        SypherInsetPanel {
            Text(
                text = profile.baseUrl,
                style = MonoCodeStyle,
                color = tokens.primaryText,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (showTechnicalDetails) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "${profile.authScheme.displayName} · ${profile.credentialState.label}",
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.secondaryText,
                )
            }
            if (profile.notes.isNotBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = profile.notes,
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.secondaryText,
                )
            }
        }

        probeResult?.let { result ->
            Spacer(modifier = Modifier.height(10.dp))
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                color = tokens.insetSurface,
                border = BorderStroke(1.5.dp, tokens.strongBorder),
            ) {
                Column(
                    modifier = Modifier.padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    when (result) {
                        is GatewayProbeResult.ValidationFailed -> {
                            Text(
                                text = "Configuration Check Failed",
                                style = MaterialTheme.typography.titleSmall,
                                color = tokens.primaryText,
                            )
                            result.reasons.forEach { reason ->
                                Text(
                                    text = "• $reason",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = tokens.secondaryText,
                                )
                            }
                        }
                        is GatewayProbeResult.GatewayUnavailable -> {
                            Text(
                                text = result.summary,
                                style = MaterialTheme.typography.titleSmall,
                                color = tokens.primaryText,
                            )
                            Text(
                                text = result.detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = tokens.secondaryText,
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
        HorizontalDivider(thickness = 1.dp, color = tokens.hairline)
        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isProbing) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = tokens.primaryText,
                        trackColor = tokens.hairline,
                    )
                    Text(
                        text = "Checking...",
                        style = MaterialTheme.typography.labelLarge,
                        color = tokens.secondaryText,
                    )
                }
            } else {
                OutlinedMonoButton(
                    text = "Test Config",
                    onClick = onProbe,
                    icon = Icons.Outlined.NetworkCheck,
                )
            }

            Row {
                IconButton(onClick = onEdit) {
                    Icon(
                        imageVector = Icons.Outlined.Edit,
                        contentDescription = "Edit ${profile.displayName}",
                        tint = tokens.primaryText,
                    )
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        imageVector = Icons.Outlined.DeleteOutline,
                        contentDescription = "Delete ${profile.displayName}",
                        tint = tokens.secondaryText,
                    )
                }
            }
        }
    }
}

@Composable
private fun DescriptorCard(descriptor: ProviderDescriptor) {
    val tokens = LocalSypherTokens.current
    val caps = buildList {
        if (descriptor.plannedCapabilities.supportsStreaming) add("Streaming")
        if (descriptor.plannedCapabilities.supportsCancellation) add("Cancellation")
        if (descriptor.plannedCapabilities.supportsModelDiscovery) add("Model Sync")
        if (descriptor.plannedCapabilities.supportsToolCalling) add("Tools")
        if (descriptor.plannedCapabilities.supportsLocalExecution) add("Local Runtime")
    }.joinToString(" · ")

    SypherInsetPanel {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = descriptor.kind.displayName,
                style = MaterialTheme.typography.titleSmall,
                color = tokens.primaryText,
                modifier = Modifier.weight(1f),
            )
            StatusPill(
                text = if (descriptor.isOperationalInCurrentVersion) "Active" else "Foundation",
                leadingDot = false,
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = descriptor.protocolSummary,
            style = MaterialTheme.typography.bodySmall,
            color = tokens.secondaryText,
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "Planned: $caps",
            style = MonoCodeStyle,
            color = tokens.subtleText,
        )
    }
}

@Composable
private fun ConnectionEditorDialog(
    editor: ConnectionEditorState,
    onDismiss: () -> Unit,
    onUpdate: ((ConnectionEditorState) -> ConnectionEditorState) -> Unit,
    onSelectKind: (ProviderKind) -> Unit,
    onFillExampleUrl: () -> Unit,
    onSave: () -> Unit,
) {
    val tokens = LocalSypherTokens.current

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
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
                    text = if (editor.editingId == null) "New Connection Draft" else "Edit Connection Draft",
                    style = MaterialTheme.typography.titleLarge,
                    color = tokens.primaryText,
                )

                if (editor.errors.isNotEmpty()) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        color = tokens.insetSurface,
                        border = BorderStroke(1.5.dp, tokens.strongBorder),
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            editor.errors.forEach { err ->
                                Text(
                                    text = "• $err",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = tokens.primaryText,
                                )
                            }
                        }
                    }
                }

                Text(
                    text = "Gateway Type",
                    style = MaterialTheme.typography.labelLarge,
                    color = tokens.primaryText,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ProviderKind.entries.forEach { kind ->
                        val selected = editor.kind == kind
                        FilterChip(
                            selected = selected,
                            onClick = { onSelectKind(kind) },
                            label = { Text(kind.shortLabel, style = MaterialTheme.typography.labelMedium) },
                            shape = RoundedCornerShape(999.dp),
                            border = BorderStroke(1.dp, if (selected) tokens.invertedBg else tokens.hairline),
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = tokens.insetSurface,
                                labelColor = tokens.secondaryText,
                                selectedContainerColor = tokens.invertedBg,
                                selectedLabelColor = tokens.invertedFg,
                            ),
                        )
                    }
                }

                OutlinedTextField(
                    value = editor.displayName,
                    onValueChange = { value -> onUpdate { it.copy(displayName = value) } },
                    label = { Text("Display Name") },
                    placeholder = { Text("e.g., Primary Gateway") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = monoFieldColors(),
                )

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedTextField(
                        value = editor.baseUrl,
                        onValueChange = { value -> onUpdate { it.copy(baseUrl = value) } },
                        label = { Text("Base URL") },
                        placeholder = { Text(editor.kind.defaultEndpointExample) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = monoFieldColors(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(
                            onClick = onFillExampleUrl,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = "Insert example URL",
                                style = MaterialTheme.typography.labelMedium,
                                color = tokens.secondaryText,
                            )
                        }
                    }
                }

                if (editor.kind != ProviderKind.LOCAL_INFERENCE) {
                    Text(
                        text = "Authentication Scheme",
                        style = MaterialTheme.typography.labelLarge,
                        color = tokens.primaryText,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        AuthScheme.entries.forEach { scheme ->
                            val selected = editor.authScheme == scheme
                            FilterChip(
                                selected = selected,
                                onClick = { onUpdate { it.copy(authScheme = scheme) } },
                                label = { Text(scheme.displayName, style = MaterialTheme.typography.labelMedium) },
                                shape = RoundedCornerShape(999.dp),
                                border = BorderStroke(1.dp, if (selected) tokens.invertedBg else tokens.hairline),
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = tokens.insetSurface,
                                    labelColor = tokens.secondaryText,
                                    selectedContainerColor = tokens.invertedBg,
                                    selectedLabelColor = tokens.invertedFg,
                                ),
                            )
                        }
                    }
                }

                SypherInsetPanel {
                    Text(
                        text = "Credential Security (Keystore Vault)",
                        style = MaterialTheme.typography.titleSmall,
                        color = tokens.primaryText,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Sypher Labs never stores API keys in plaintext. Encrypted credential input via Android Keystore activates in Phase 2.",
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.secondaryText,
                    )
                }

                OutlinedTextField(
                    value = editor.notes,
                    onValueChange = { value -> onUpdate { it.copy(notes = value) } },
                    label = { Text("Notes (Optional, non-secret)") },
                    placeholder = { Text("Routing notes or deployment context") },
                    minLines = 2,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = monoFieldColors(),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedMonoButton(
                        text = "Cancel",
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f),
                    )
                    PrimaryMonoButton(
                        text = "Save Draft",
                        onClick = onSave,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun monoFieldColors() = LocalSypherTokens.current.let { tokens ->
    OutlinedTextFieldDefaults.colors(
        focusedBorderColor = tokens.strongBorder,
        unfocusedBorderColor = tokens.hairline,
        focusedLabelColor = tokens.primaryText,
        unfocusedLabelColor = tokens.secondaryText,
        focusedTextColor = tokens.primaryText,
        unfocusedTextColor = tokens.primaryText,
        cursorColor = tokens.primaryText,
    )
}
