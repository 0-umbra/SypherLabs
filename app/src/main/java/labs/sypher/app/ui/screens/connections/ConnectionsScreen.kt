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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.KeyOff
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.NetworkCheck
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.WarningAmber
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.ConnectionStatus
import labs.sypher.app.domain.model.CredentialStorageState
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
    onSetActiveConnection: (ProviderConnectionProfile) -> Unit,
    onClearStoredCredential: (String) -> Unit,
    onRequestDelete: (ProviderConnectionProfile) -> Unit,
    onDismissDelete: () -> Unit,
    onConfirmDelete: () -> Unit,
    onDismissNotice: () -> Unit,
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
        uiState.statusNotice?.let { notice ->
            item {
                NoticeBanner(
                    icon = Icons.Outlined.Info,
                    title = "Connection Notice",
                    message = notice,
                    actionLabel = "Dismiss",
                    onAction = onDismissNotice,
                )
            }
        }

        item {
            NoticeBanner(
                icon = Icons.Outlined.Lock,
                title = "Keystore Vault · Multi-Provider Gateway",
                message = uiState.vaultPosture.summary,
                actionLabel = "Add Endpoint",
                onAction = { onNewConnection(ProviderKind.OPENAI_COMPATIBLE) },
            )
        }

        if (uiState.connections.isEmpty()) {
            item {
                EmptyStatePanel(
                    icon = Icons.Outlined.Hub,
                    title = "No Provider Connections Yet",
                    description = "Configure Anthropic Claude, Google Gemini, or an OpenAI-compatible endpoint, seal your API key inside Android Keystore, and run Test Connection to verify and discover models.",
                    primaryActionLabel = "Add Connection",
                    onPrimaryAction = { onNewConnection(ProviderKind.OPENAI_COMPATIBLE) },
                )
            }

            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionHeader(
                        title = "Quick-Start Templates",
                        trailing = "Native & OpenAI",
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedMonoButton(
                            text = "Anthropic Claude",
                            onClick = { onNewConnection(ProviderKind.ANTHROPIC_CLAUDE) },
                        )
                        OutlinedMonoButton(
                            text = "Google Gemini",
                            onClick = { onNewConnection(ProviderKind.GOOGLE_GEMINI) },
                        )
                        OutlinedMonoButton(
                            text = "OpenAI-Compatible",
                            onClick = { onNewConnection(ProviderKind.OPENAI_COMPATIBLE) },
                        )
                        OutlinedMonoButton(
                            text = "Self-Hosted Loopback",
                            onClick = { onNewConnection(ProviderKind.SELF_HOSTED) },
                        )
                        OutlinedMonoButton(
                            text = "Custom Base URL",
                            onClick = { onNewConnection(ProviderKind.CUSTOM_BASE_URL) },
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
                        title = "Configured Endpoints",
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
                val isActive = profile.isVerified &&
                    (uiState.activeConnectionId == profile.id ||
                        (uiState.activeConnectionId == null && uiState.connections.firstOrNull { it.isVerified }?.id == profile.id))
                ConnectionProfileCard(
                    profile = profile,
                    isActive = isActive,
                    isProbing = profile.id in uiState.probingIds,
                    probeResult = uiState.probeResults[profile.id],
                    showTechnicalDetails = uiState.showTechnicalDetails,
                    onProbe = { onProbeConnection(profile.id) },
                    onSetActive = { onSetActiveConnection(profile) },
                    onClearCredential = { onClearStoredCredential(profile.id) },
                    onEdit = { onEditConnection(profile) },
                    onDelete = { onRequestDelete(profile) },
                )
            }
        }

        if (uiState.showTechnicalDetails) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionHeader(
                        title = "Gateway Adapters",
                        trailing = "Honest Scope",
                    )
                    uiState.descriptors.forEach { descriptor ->
                        DescriptorCard(descriptor = descriptor)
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
            title = { Text("Delete Connection?") },
            text = {
                Text("Remove \"${profile.displayName}\" and revoke its Keystore credential if stored?")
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
    isActive: Boolean,
    isProbing: Boolean,
    probeResult: GatewayProbeResult?,
    showTechnicalDetails: Boolean,
    onProbe: () -> Unit,
    onSetActive: () -> Unit,
    onClearCredential: () -> Unit,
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
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (isActive) {
                    StatusPill(text = "Active", inverted = true, leadingDot = true)
                }
                StatusPill(
                    text = profile.status.label,
                    inverted = profile.status == ConnectionStatus.VERIFIED && !isActive,
                    leadingDot = true,
                )
            }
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
                val authDetail = buildString {
                    append(profile.authScheme.displayName)
                    if (profile.authScheme == AuthScheme.CUSTOM_HEADER_KEYSTORE && !profile.customHeaderName.isNullOrBlank()) {
                        append(" (")
                        append(profile.customHeaderName)
                        append(")")
                    }
                    append(" · ")
                    append(profile.credentialState.label)
                }
                Text(
                    text = authDetail,
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.secondaryText,
                )
            }
            if (profile.usesCleartextHttp) {
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.WarningAmber,
                        contentDescription = null,
                        tint = tokens.primaryText,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = "Uses unencrypted HTTP on loopback. Prefer HTTPS outside trusted local servers.",
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.primaryText,
                    )
                }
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

        val probeSummaryBox: Pair<String, String>? = when (probeResult) {
            is GatewayProbeResult.Verified -> "Probe Verified" to probeResult.detail
            is GatewayProbeResult.Failed -> "Probe Failed" to probeResult.failure.userMessage
            is GatewayProbeResult.ValidationFailed -> "Validation Failed" to probeResult.reasons.joinToString("\n• ", prefix = "• ")
            is GatewayProbeResult.GatewayUnavailable -> probeResult.summary to probeResult.detail
            null -> profile.lastProbeInfo?.let { info ->
                (if (info.succeeded) "Last Check Passed" else "Last Check Failed") to info.summary
            }
        }

        probeSummaryBox?.let { (headline, detail) ->
            Spacer(modifier = Modifier.height(10.dp))
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                color = tokens.insetSurface,
                border = BorderStroke(
                    width = if (profile.status == ConnectionStatus.PROBE_FAILED) 1.5.dp else 1.dp,
                    color = if (profile.status == ConnectionStatus.PROBE_FAILED) tokens.strongBorder else tokens.hairline,
                ),
            ) {
                Column(
                    modifier = Modifier.padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = headline,
                        style = MaterialTheme.typography.titleSmall,
                        color = tokens.primaryText,
                    )
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.secondaryText,
                    )
                }
            }
        }

        if (profile.isVerified && profile.discoveredModels.isNotEmpty()) {
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "Discovered Models (${profile.discoveredModels.size})",
                style = MaterialTheme.typography.labelLarge,
                color = tokens.primaryText,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                profile.discoveredModels.take(8).forEach { model ->
                    StatusPill(
                        text = model.id,
                        leadingDot = false,
                    )
                }
                if (profile.discoveredModels.size > 8) {
                    StatusPill(
                        text = "+${profile.discoveredModels.size - 8} more",
                        leadingDot = false,
                    )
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
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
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
                            text = "Testing...",
                            style = MaterialTheme.typography.labelLarge,
                            color = tokens.secondaryText,
                        )
                    }
                } else {
                    OutlinedMonoButton(
                        text = "Test Connection",
                        onClick = onProbe,
                        icon = Icons.Outlined.NetworkCheck,
                    )
                }

                if (profile.isVerified && !isActive) {
                    OutlinedMonoButton(
                        text = "Set Active",
                        onClick = onSetActive,
                        icon = Icons.Outlined.CheckCircle,
                    )
                }
            }

            Row {
                if (profile.credentialState == CredentialStorageState.KEYSTORE_SEALED) {
                    IconButton(onClick = onClearCredential) {
                        Icon(
                            imageVector = Icons.Outlined.KeyOff,
                            contentDescription = "Revoke stored key for ${profile.displayName}",
                            tint = tokens.secondaryText,
                        )
                    }
                }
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
                text = if (descriptor.isOperationalInCurrentVersion) "Active" else "Phase 4",
                inverted = descriptor.isOperationalInCurrentVersion,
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
            text = "Capabilities: $caps",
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
    var showSecretInput by rememberSaveable(editor.editingId) { mutableStateOf(false) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .imePadding(),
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
                    text = if (editor.editingId == null) "New Provider Connection" else "Edit Provider Connection",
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
                    placeholder = {
                        Text(
                            when (editor.kind) {
                                ProviderKind.ANTHROPIC_CLAUDE -> "e.g., Anthropic Claude"
                                ProviderKind.GOOGLE_GEMINI -> "e.g., Google Gemini"
                                else -> "e.g., Primary Gateway"
                            },
                        )
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = monoFieldColors(),
                )

                if (editor.kind == ProviderKind.ANTHROPIC_CLAUDE || editor.kind == ProviderKind.GOOGLE_GEMINI) {
                    SypherInsetPanel {
                        Text(
                            text = when (editor.kind) {
                                ProviderKind.ANTHROPIC_CLAUDE ->
                                    "Native Anthropic Messages API: sends anthropic-version (${labs.sypher.app.data.gateway.AnthropicClaudeGateway.ANTHROPIC_VERSION}) and Keystore-sealed x-api-key credentials."
                                ProviderKind.GOOGLE_GEMINI ->
                                    "Native Gemini API: sends Keystore-sealed credentials via x-goog-api-key header (never placed in URL query strings)."
                                else -> ""
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = tokens.secondaryText,
                        )
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedTextField(
                        value = editor.baseUrl,
                        onValueChange = { value -> onUpdate { it.copy(baseUrl = value) } },
                        label = { Text("Base URL") },
                        placeholder = { Text(editor.kind.defaultEndpointExample) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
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

                if (editor.baseUrl.trim().startsWith("http://", ignoreCase = true)) {
                    SypherInsetPanel {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.WarningAmber,
                                contentDescription = null,
                                tint = tokens.primaryText,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = "Unencrypted HTTP: Android network security policy permits cleartext HTTP only for localhost, 127.0.0.1, or 10.0.2.2. Use HTTPS everywhere else.",
                                style = MaterialTheme.typography.bodySmall,
                                color = tokens.primaryText,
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
                    val availableAuthSchemes = when (editor.kind) {
                        ProviderKind.ANTHROPIC_CLAUDE,
                        ProviderKind.GOOGLE_GEMINI,
                        ProviderKind.CLOUD_API,
                        -> listOf(AuthScheme.BEARER_KEYSTORE, AuthScheme.CUSTOM_HEADER_KEYSTORE)
                        else -> AuthScheme.entries
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        availableAuthSchemes.forEach { scheme ->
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

                    if (editor.authScheme == AuthScheme.CUSTOM_HEADER_KEYSTORE) {
                        OutlinedTextField(
                            value = editor.customHeaderName,
                            onValueChange = { value -> onUpdate { it.copy(customHeaderName = value) } },
                            label = { Text("API Key Header Name") },
                            placeholder = {
                                Text(
                                    if (editor.kind == ProviderKind.GOOGLE_GEMINI) {
                                        "e.g., x-goog-api-key"
                                    } else {
                                        "e.g., x-api-key"
                                    },
                                )
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = monoFieldColors(),
                        )
                    }

                    if (editor.authScheme != AuthScheme.NONE_LOCAL) {
                        OutlinedTextField(
                            value = editor.apiKeyInput,
                            onValueChange = { value ->
                                onUpdate {
                                    it.copy(
                                        apiKeyInput = value,
                                        clearStoredCredential = false,
                                    )
                                }
                            },
                            label = {
                                Text(
                                    if (editor.hasExistingSealedKey && !editor.clearStoredCredential) {
                                        "API Key (Sealed · Leave blank to keep)"
                                    } else {
                                        "API Key (Sealed in Android Keystore)"
                                    },
                                )
                            },
                            placeholder = {
                                Text(
                                    when (editor.kind) {
                                        ProviderKind.ANTHROPIC_CLAUDE -> "sk-ant-..."
                                        ProviderKind.GOOGLE_GEMINI -> "AIza..."
                                        else -> "sk-..."
                                    },
                                )
                            },
                            singleLine = true,
                            enabled = !editor.clearStoredCredential,
                            visualTransformation = if (showSecretInput) {
                                VisualTransformation.None
                            } else {
                                PasswordVisualTransformation()
                            },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            trailingIcon = {
                                IconButton(onClick = { showSecretInput = !showSecretInput }) {
                                    Icon(
                                        imageVector = if (showSecretInput) {
                                            Icons.Outlined.VisibilityOff
                                        } else {
                                            Icons.Outlined.Visibility
                                        },
                                        contentDescription = if (showSecretInput) "Hide API key" else "Show API key",
                                        tint = tokens.secondaryText,
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = monoFieldColors(),
                        )

                        if (editor.hasExistingSealedKey) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = if (editor.clearStoredCredential) {
                                        "Stored Keystore credential will be revoked on save."
                                    } else {
                                        "Existing key sealed in Android Keystore (never re-displayed)."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = tokens.secondaryText,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(
                                    onClick = {
                                        onUpdate {
                                            it.copy(
                                                clearStoredCredential = !it.clearStoredCredential,
                                                apiKeyInput = "",
                                            )
                                        }
                                    },
                                ) {
                                    Text(
                                        text = if (editor.clearStoredCredential) "Keep Key" else "Revoke Key",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = tokens.primaryText,
                                    )
                                }
                            }
                        }
                    }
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
                        text = "Save",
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
