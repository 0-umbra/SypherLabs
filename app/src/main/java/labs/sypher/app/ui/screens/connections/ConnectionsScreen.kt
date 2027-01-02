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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.KeyOff
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.NetworkCheck
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.VpnKey
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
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
import labs.sypher.app.data.local.LocalModelDownloader
import labs.sypher.app.data.oauth.OAuthAuthorizationState
import labs.sypher.app.domain.gateway.FreeBillingPolicy
import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.AvailabilityState
import labs.sypher.app.domain.model.BillingConfidence
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.BillingTier
import labs.sypher.app.domain.model.ConnectionStatus
import labs.sypher.app.domain.model.CorruptedLocalModel
import labs.sypher.app.domain.model.CredentialStorageState
import labs.sypher.app.domain.model.CuratedLocalModelSpec
import labs.sypher.app.domain.model.CuratedLocalModels
import labs.sypher.app.domain.model.DeviceHardwareProfile
import labs.sypher.app.domain.model.FreeProviderPreset
import labs.sypher.app.domain.model.GatewayProbeResult
import labs.sypher.app.domain.model.LocalDownloadStatus
import labs.sypher.app.domain.model.LocalEngineLifecycleState
import labs.sypher.app.domain.model.LocalEngineStatus
import labs.sypher.app.domain.model.LocalInstalledModel
import labs.sypher.app.domain.model.LocalModelSourceType
import labs.sypher.app.domain.model.LocalModelTransferState
import labs.sypher.app.domain.model.LocalModelTrustState
import labs.sypher.app.domain.model.LocalRuntimeBackend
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
    onSelectFreePreset: (FreeProviderPreset) -> Unit = {},
    onStartPollinationsOAuth: (ProviderConnectionProfile?) -> Unit = {},
    onOpenVerificationUrl: (String) -> Unit = {},
    onCancelOAuth: () -> Unit = {},
    onDismissOAuthNotice: () -> Unit = {},
    onDownloadLocalModel: (CuratedLocalModelSpec) -> Unit = {},
    onCancelLocalDownload: (String, Boolean) -> Unit = { _, _ -> },
    onImportLocalModel: () -> Unit = {},
    onDeleteLocalModel: (String) -> Unit = {},
    onSelectLocalRuntimeBackend: (LocalRuntimeBackend) -> Unit = {},
    onUseLocalModelInChat: (String) -> Unit = {},
    onWarmupLocalModel: (String?) -> Unit = {},
    onUnloadLocalModel: () -> Unit = {},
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

        when (val oauth = uiState.oauthState) {
            OAuthAuthorizationState.Idle -> Unit
            OAuthAuthorizationState.RequestingCode -> {
                item {
                    NoticeBanner(
                        icon = Icons.Outlined.VpnKey,
                        title = "Starting Pollinations Device Flow",
                        message = "Requesting a single-use authorization code from enter.pollinations.ai...",
                        actionLabel = "Cancel",
                        onAction = onCancelOAuth,
                    )
                }
            }
            is OAuthAuthorizationState.AwaitingDeviceApproval -> {
                item {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        color = tokens.insetSurface,
                        border = BorderStroke(1.5.dp, tokens.strongBorder),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.VpnKey,
                                    contentDescription = null,
                                    tint = tokens.primaryText,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = "Pollinations OAuth Pending",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = tokens.primaryText,
                                    modifier = Modifier.weight(1f),
                                )
                                StatusPill(text = "Code: ${oauth.userCode}", inverted = true, leadingDot = false)
                            }
                            Text(
                                text = "Approve \"${oauth.displayName}\" at ${oauth.verificationUri} in your browser using code ${oauth.userCode}. Sypher Labs is polling automatically.",
                                style = MaterialTheme.typography.bodySmall,
                                color = tokens.secondaryText,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                PrimaryMonoButton(
                                    text = "Open Browser",
                                    onClick = { onOpenVerificationUrl(oauth.verificationUriComplete) },
                                    modifier = Modifier.weight(1f),
                                )
                                OutlinedMonoButton(
                                    text = "Cancel",
                                    onClick = onCancelOAuth,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }
            is OAuthAuthorizationState.Exchanging -> {
                item {
                    NoticeBanner(
                        icon = Icons.Outlined.VpnKey,
                        title = "Completing Pollinations OAuth",
                        message = "Verifying token expiry, billing posture, and eligible models...",
                    )
                }
            }
            is OAuthAuthorizationState.Succeeded -> {
                item {
                    NoticeBanner(
                        icon = Icons.Outlined.CheckCircle,
                        title = "Pollinations Connected",
                        message = "Authorized \"${oauth.profile.displayName}\" via RFC 8628 Device Flow (${oauth.profile.discoveredModels.size} models; billing: Allow Paid).",
                        actionLabel = "Dismiss",
                        onAction = onDismissOAuthNotice,
                    )
                }
            }
            is OAuthAuthorizationState.Failed -> {
                item {
                    NoticeBanner(
                        icon = Icons.Outlined.WarningAmber,
                        title = "Pollinations OAuth Failed",
                        message = oauth.message,
                        actionLabel = "Dismiss",
                        onAction = onDismissOAuthNotice,
                        strongBorder = true,
                    )
                }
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
                        OutlinedMonoButton(
                            text = "On-Device (.litertlm)",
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
                val isActive = profile.isVerified && !profile.isAuthExpired() &&
                    (uiState.activeConnectionId == profile.id ||
                        (uiState.activeConnectionId == null && uiState.connections.firstOrNull { it.isVerified && !it.isAuthExpired() }?.id == profile.id))
                ConnectionProfileCard(
                    profile = profile,
                    isActive = isActive,
                    isProbing = profile.id in uiState.probingIds,
                    probeResult = uiState.probeResults[profile.id],
                    showTechnicalDetails = uiState.showTechnicalDetails,
                    onProbe = { onProbeConnection(profile.id) },
                    onSetActive = { onSetActiveConnection(profile) },
                    onReauthorizeOAuth = { onStartPollinationsOAuth(profile) },
                    onClearCredential = { onClearStoredCredential(profile.id) },
                    onEdit = { onEditConnection(profile) },
                    onDelete = { onRequestDelete(profile) },
                )
            }
        }

        if (uiState.freePresets.isNotEmpty()) {
            item {
                FreePresetsRow(
                    presets = uiState.freePresets,
                    onSelectPreset = { preset ->
                        if (preset.usesOAuthPkce) {
                            onStartPollinationsOAuth(null)
                        } else {
                            onSelectFreePreset(preset)
                        }
                    },
                )
            }
        }

        if (uiState.localModels.isAvailable) {
            onDeviceModelsItems(
                state = uiState.localModels,
                onDownloadModel = onDownloadLocalModel,
                onCancelDownload = onCancelLocalDownload,
                onImportModel = onImportLocalModel,
                onDeleteModel = onDeleteLocalModel,
                onSelectBackend = onSelectLocalRuntimeBackend,
                onUseInChat = onUseLocalModelInChat,
                onWarmupModel = onWarmupLocalModel,
                onUnloadModel = onUnloadLocalModel,
            )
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
            onStartPollinationsOAuth = { onStartPollinationsOAuth(null) },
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
    onReauthorizeOAuth: () -> Unit,
    onClearCredential: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val tokens = LocalSypherTokens.current
    val authExpired = profile.isAuthExpired()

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
                if (authExpired) {
                    StatusPill(text = "Auth Expired", inverted = false, leadingDot = true)
                } else {
                    StatusPill(
                        text = profile.status.label,
                        inverted = profile.status == ConnectionStatus.VERIFIED && !isActive,
                        leadingDot = true,
                    )
                }
            }
        }

        val billingPill = connectionBillingPillLabel(profile)
        if (billingPill != null) {
            Spacer(modifier = Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                StatusPill(text = billingPill, leadingDot = false)
                profile.oauthMetadata?.username?.let { handle ->
                    StatusPill(text = "@$handle", leadingDot = false)
                }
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

                if (profile.isVerified &&
                    !isActive &&
                    !authExpired &&
                    profile.availabilityState != AvailabilityState.BILLING_BLOCKED &&
                    FreeBillingPolicy.assertProbeAllowed(profile) == null
                ) {
                    OutlinedMonoButton(
                        text = "Set Active",
                        onClick = onSetActive,
                        icon = Icons.Outlined.CheckCircle,
                    )
                }

                if (profile.authScheme == AuthScheme.OAUTH_PKCE_KEYSTORE) {
                    OutlinedMonoButton(
                        text = if (authExpired) "Re-authorize OAuth" else "Renew OAuth",
                        onClick = onReauthorizeOAuth,
                        icon = Icons.Outlined.VpnKey,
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

private fun LazyListScope.onDeviceModelsItems(
    state: LocalModelsUiState,
    onDownloadModel: (CuratedLocalModelSpec) -> Unit,
    onCancelDownload: (String, Boolean) -> Unit,
    onImportModel: () -> Unit,
    onDeleteModel: (String) -> Unit,
    onSelectBackend: (LocalRuntimeBackend) -> Unit,
    onUseInChat: (String) -> Unit,
    onWarmupModel: (String?) -> Unit = {},
    onUnloadModel: () -> Unit = {},
) {
    val hw = state.hardwareProfile
    val installedById = state.installedModels.associateBy { it.id }
    val customModels = state.installedModels.filter { it.sourceType == LocalModelSourceType.CUSTOM_IMPORT }
    val runnableCount = state.installedModels.count { model ->
        hw.evaluateRuntimeEligibility(
            modelDisplayName = model.displayName,
            estimatedRamMb = model.estimatedRamMb,
            recommendedMinDeviceRamMb = model.recommendedMinDeviceRamMb,
            minAvailableRamMb = model.minAvailableRamMb,
            requestedBackend = state.runtimeBackend,
        ).isEligible
    }
    val importEligibility = hw.evaluateImportEligibility(
        modelDisplayName = "Custom .litertlm",
        reportedSizeBytes = 0L,
        filename = "custom.litertlm",
    )

    item(key = "local-runtime-header") {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SectionHeader(
                title = "On-Device Models (.litertlm)",
                trailing = when {
                    state.installedModels.isEmpty() -> "0 downloaded"
                    runnableCount < state.installedModels.size ->
                        "$runnableCount runnable · ${state.installedModels.size} downloaded"
                    else -> "${state.installedModels.size} ready"
                },
                modifier = Modifier.weight(1f),
            )
            Spacer(modifier = Modifier.padding(horizontal = 6.dp))
            OutlinedMonoButton(
                text = "Import .litertlm",
                onClick = onImportModel,
                enabled = importEligibility.isEligible,
                icon = Icons.Outlined.FolderOpen,
            )
        }
    }

    item(key = "local-runtime-hardware") {
        val tokens = LocalSypherTokens.current
        val runtimeSupported = hw.isHardwareCapable
        val hwBlocker = hw.hardwareBlockerSummary()
        SypherCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Memory,
                        contentDescription = null,
                        tint = tokens.primaryText,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "LiteRT-LM Runtime",
                        style = MaterialTheme.typography.titleSmall,
                        color = tokens.primaryText,
                    )
                }
                StatusPill(
                    text = when {
                        !runtimeSupported -> "Unsupported Device"
                        state.engineStatus.lifecycleState == LocalEngineLifecycleState.READY ->
                            "Loaded (${state.engineStatus.activeBackend?.name ?: "CPU"})"
                        state.engineStatus.lifecycleState == LocalEngineLifecycleState.INITIALIZING ->
                            "Initializing"
                        state.engineStatus.lifecycleState == LocalEngineLifecycleState.FAILED ->
                            "Init Failed"
                        else -> "Offline Ready"
                    },
                    inverted = state.engineStatus.lifecycleState == LocalEngineLifecycleState.READY,
                    leadingDot = state.engineStatus.lifecycleState == LocalEngineLifecycleState.READY,
                )
            }

            Spacer(modifier = Modifier.height(6.dp))
            val hwSummary = buildString {
                append("ABI: ")
                append(hw.supportedAbis.firstOrNull() ?: "unknown")
                if (hw.memoryTelemetryKnown && hw.totalRamMb > 0L) {
                    append(" · ")
                    append(hw.totalRamMb)
                    append(" MB RAM (")
                    append(hw.availableRamMb)
                    append(" MB free)")
                }
                if (hw.diskTelemetryKnown && hw.availableDiskBytes >= 0L) {
                    append(" · ")
                    append(CuratedLocalModels.formatByteCount(hw.availableDiskBytes))
                    append(" free")
                }
                append(" · ")
                append(if (hw.supportsGpu) "OpenCL GPU" else "CPU only")
            }
            Text(
                text = hwSummary,
                style = MonoCodeStyle,
                color = tokens.secondaryText,
            )

            if (hwBlocker != null) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "$hwBlocker Verified .litertlm downloads and imports remain available for storage, while on-device execution stays disabled. Sypher Cloud and BYOK connections remain available below.",
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.primaryText,
                )
            } else if (hw.isLowMemory) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "OS reported critical memory pressure right now; close background apps before loading a local model.",
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.primaryText,
                )
            }

            val engineStatus = state.engineStatus
            if (engineStatus.lifecycleState == LocalEngineLifecycleState.FAILED &&
                !engineStatus.errorMessage.isNullOrBlank()
            ) {
                Spacer(modifier = Modifier.height(8.dp))
                SypherInsetPanel {
                    Text(
                        text = engineStatus.errorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.primaryText,
                    )
                }
            } else if (!engineStatus.fallbackNotice.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                SypherInsetPanel {
                    Text(
                        text = engineStatus.fallbackNotice,
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.secondaryText,
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LocalRuntimeBackend.entries.forEach { backend ->
                    val selected = state.runtimeBackend == backend
                    FilterChip(
                        selected = selected,
                        enabled = runtimeSupported,
                        onClick = { onSelectBackend(backend) },
                        label = { Text(backend.name, style = MaterialTheme.typography.labelMedium) },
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
                if (engineStatus.lifecycleState == LocalEngineLifecycleState.READY) {
                    OutlinedMonoButton(
                        text = "Unload Engine",
                        onClick = onUnloadModel,
                    )
                }
            }
        }
    }

    if (state.corruptedModels.isNotEmpty()) {
        items(
            items = state.corruptedModels,
            key = { "local-corrupt-${it.model.id}" },
        ) { broken ->
            CorruptedLocalModelCard(
                corrupted = broken,
                onDelete = { onDeleteModel(broken.model.id) },
            )
        }
    }

    items(
        items = state.curatedCatalog,
        key = { "local-curated-${it.id}" },
    ) { spec ->
        CuratedLocalModelCard(
            spec = spec,
            installed = installedById[spec.id],
            transfer = state.transferStates[spec.id],
            hardware = hw,
            preferredBackend = state.runtimeBackend,
            engineStatus = state.engineStatus,
            onDownload = { onDownloadModel(spec) },
            onPause = { onCancelDownload(spec.id, false) },
            onDiscardPartial = { onCancelDownload(spec.id, true) },
            onDelete = { onDeleteModel(spec.id) },
            onUseInChat = { onUseInChat(spec.id) },
            onWarmup = { onWarmupModel(spec.id) },
        )
    }

    items(
        items = customModels,
        key = { "local-custom-${it.id}" },
    ) { custom ->
        CustomLocalModelCard(
            model = custom,
            hardware = hw,
            preferredBackend = state.runtimeBackend,
            engineStatus = state.engineStatus,
            onDelete = { onDeleteModel(custom.id) },
            onUseInChat = { onUseInChat(custom.id) },
            onWarmup = { onWarmupModel(custom.id) },
        )
    }
}

@Composable
private fun CorruptedLocalModelCard(
    corrupted: CorruptedLocalModel,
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
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = corrupted.model.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    color = tokens.primaryText,
                )
                Text(
                    text = corrupted.model.filename,
                    style = MonoCodeStyle,
                    color = tokens.secondaryText,
                )
            }
            StatusPill(text = "Corrupted / Missing", leadingDot = false)
        }
        Spacer(modifier = Modifier.height(6.dp))
        SypherInsetPanel {
            Text(
                text = corrupted.reason,
                style = MaterialTheme.typography.bodySmall,
                color = tokens.primaryText,
            )
        }
        Spacer(modifier = Modifier.height(10.dp))
        OutlinedMonoButton(
            text = "Remove Damaged Bundle",
            onClick = onDelete,
            icon = Icons.Outlined.DeleteOutline,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun CuratedLocalModelCard(
    spec: CuratedLocalModelSpec,
    installed: LocalInstalledModel?,
    transfer: LocalModelTransferState?,
    hardware: DeviceHardwareProfile,
    preferredBackend: LocalRuntimeBackend,
    engineStatus: LocalEngineStatus,
    onDownload: () -> Unit,
    onPause: () -> Unit,
    onDiscardPartial: () -> Unit,
    onDelete: () -> Unit,
    onUseInChat: () -> Unit,
    onWarmup: () -> Unit,
) {
    val tokens = LocalSypherTokens.current
    val remainingStorageBytes = (
        spec.sizeBytes - (transfer?.bytesDownloaded?.takeIf { transfer.canResume } ?: 0L)
        ).coerceAtLeast(0L) + LocalModelDownloader.DISK_SAFETY_MARGIN_BYTES
    val downloadEligibility = hardware.evaluateDownloadEligibility(
        spec = spec,
        requiredStorageBytes = remainingStorageBytes,
    )
    val targetRuntimeEligibility = hardware.evaluateRuntimeEligibility(
        modelDisplayName = spec.displayName,
        estimatedRamMb = spec.estimatedRamMb,
        recommendedMinDeviceRamMb = spec.recommendedMinDeviceRamMb,
        minAvailableRamMb = spec.minAvailableRamMb,
        requestedBackend = preferredBackend,
    )
    val runtimeEligibility = installed?.let {
        hardware.evaluateRuntimeEligibility(
            modelDisplayName = it.displayName,
            estimatedRamMb = it.estimatedRamMb,
            recommendedMinDeviceRamMb = it.recommendedMinDeviceRamMb,
            minAvailableRamMb = it.minAvailableRamMb,
            requestedBackend = preferredBackend,
        )
    }
    val isThisLoaded = installed != null &&
        engineStatus.lifecycleState == LocalEngineLifecycleState.READY &&
        engineStatus.modelId == installed.id
    val isThisInitializing = installed != null &&
        engineStatus.lifecycleState == LocalEngineLifecycleState.INITIALIZING &&
        engineStatus.modelId == installed.id
    val isThisFailed = installed != null &&
        engineStatus.lifecycleState == LocalEngineLifecycleState.FAILED &&
        engineStatus.modelId == installed.id

    SypherCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = spec.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    color = tokens.primaryText,
                )
                Text(
                    text = "${spec.parameterCountLabel} · ${spec.quantizationLabel} · ${spec.licenseLabel}",
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.secondaryText,
                )
            }
            StatusPill(
                text = when {
                    installed != null && runtimeEligibility?.isEligible == false -> "Downloaded · Cannot Run"
                    isThisFailed -> "Init Failed"
                    isThisInitializing -> "Initializing"
                    isThisLoaded -> "Loaded (${engineStatus.activeBackend?.name ?: "CPU"})"
                    installed != null -> "Ready offline"
                    transfer?.status == LocalDownloadStatus.VERIFYING -> "Verifying"
                    transfer?.status == LocalDownloadStatus.DOWNLOADING -> "Downloading"
                    transfer?.status == LocalDownloadStatus.CANCELLED -> "Paused"
                    transfer?.status == LocalDownloadStatus.FAILED ->
                        if (!downloadEligibility.isEligible) "Storage Blocked" else "Failed · Retry"
                    !downloadEligibility.isEligible -> "Storage Blocked"
                    else -> CuratedLocalModels.formatByteCount(spec.sizeBytes)
                },
                inverted = installed != null && runtimeEligibility?.isEligible != false && !isThisFailed,
                leadingDot = installed != null && runtimeEligibility?.isEligible != false && !isThisFailed,
            )
        }

        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = spec.summary,
            style = MaterialTheme.typography.bodySmall,
            color = tokens.secondaryText,
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "Requirements: ${CuratedLocalModels.formatByteCount(spec.sizeBytes)} download · >= ${spec.requiredDeviceRamMb} MB RAM (~${spec.estimatedRamMb} MB peak) · ${spec.requiredAbiSummary} · ${spec.requiredRuntimeSummary}",
            style = MonoCodeStyle,
            color = tokens.secondaryText,
        )
        if (spec.upstreamRepo.isNotBlank() && spec.pinnedRevision.isNotBlank()) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Source: ${spec.upstreamRepo} @ ${spec.pinnedRevision.take(10)} (${spec.baseModelRepo.ifBlank { spec.licenseLabel }})",
                style = MonoCodeStyle,
                color = tokens.subtleText,
            )
        }

        Spacer(modifier = Modifier.height(8.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            StatusPill(text = LocalModelTrustState.VERIFIED_CATALOG.label, leadingDot = false)
            StatusPill(text = CuratedLocalModels.formatByteCount(spec.sizeBytes), leadingDot = false)
            StatusPill(text = "${spec.contextLengthTokens} ctx", leadingDot = false)
            StatusPill(text = "~${spec.estimatedRamMb} MB peak RAM", leadingDot = false)
            StatusPill(text = if (spec.supportsGpu) "CPU / GPU" else "CPU", leadingDot = false)
        }

        if (installed != null && runtimeEligibility != null && !runtimeEligibility.isEligible) {
            Spacer(modifier = Modifier.height(8.dp))
            SypherInsetPanel {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.WarningAmber,
                        contentDescription = null,
                        tint = tokens.primaryText,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = "Downloaded & SHA-256 verified (${CuratedLocalModels.formatByteCount(installed.sizeBytes)}), but cannot run on this device: ${runtimeEligibility.primaryReason}",
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.primaryText,
                    )
                }
            }
        } else if (isThisFailed && !engineStatus.errorMessage.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(8.dp))
            SypherInsetPanel {
                Text(
                    text = engineStatus.errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.primaryText,
                )
            }
        } else if (installed == null && !downloadEligibility.isEligible) {
            Spacer(modifier = Modifier.height(8.dp))
            SypherInsetPanel {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.WarningAmber,
                        contentDescription = null,
                        tint = tokens.primaryText,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = downloadEligibility.primaryReason
                            ?: "Download requirements are not satisfied for ${spec.displayName}.",
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.primaryText,
                    )
                }
            }
        } else if (installed == null && !targetRuntimeEligibility.isEligible) {
            Spacer(modifier = Modifier.height(8.dp))
            SypherInsetPanel {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.WarningAmber,
                        contentDescription = null,
                        tint = tokens.primaryText,
                        modifier = Modifier.size(15.dp),
                    )
                    val headline = if (!hardware.isHardwareCapable) {
                        "Warning — Will Not Run on This Device"
                    } else {
                        "Notice — May Not Run Until Memory Is Freed"
                    }
                    Text(
                        text = "$headline: ${targetRuntimeEligibility.primaryReason} You can still download and verify this .litertlm file now; local execution will remain blocked.",
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.primaryText,
                    )
                }
            }
        }

        if (installed == null && transfer != null &&
            (transfer.status == LocalDownloadStatus.DOWNLOADING ||
                transfer.status == LocalDownloadStatus.VERIFYING ||
                transfer.status == LocalDownloadStatus.CANCELLED ||
                transfer.status == LocalDownloadStatus.FAILED)
        ) {
            Spacer(modifier = Modifier.height(10.dp))
            if (transfer.status == LocalDownloadStatus.DOWNLOADING) {
                val fraction = transfer.progressFraction
                if (fraction != null) {
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier.fillMaxWidth(),
                        color = tokens.primaryText,
                        trackColor = tokens.hairline,
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = tokens.primaryText,
                        trackColor = tokens.hairline,
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "${CuratedLocalModels.formatByteCount(transfer.bytesDownloaded)} / ${CuratedLocalModels.formatByteCount(transfer.totalBytes)}",
                    style = MonoCodeStyle,
                    color = tokens.secondaryText,
                )
            } else if (transfer.status == LocalDownloadStatus.VERIFYING) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = tokens.primaryText,
                    trackColor = tokens.hairline,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Verifying SHA-256 digest...",
                    style = MonoCodeStyle,
                    color = tokens.secondaryText,
                )
            } else if (transfer.status == LocalDownloadStatus.FAILED && !transfer.errorMessage.isNullOrBlank()) {
                SypherInsetPanel {
                    Text(
                        text = transfer.errorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.primaryText,
                    )
                }
            } else if (transfer.status == LocalDownloadStatus.CANCELLED && transfer.canResume) {
                Text(
                    text = "Paused at ${CuratedLocalModels.formatByteCount(transfer.bytesDownloaded)} / ${CuratedLocalModels.formatByteCount(transfer.totalBytes)}",
                    style = MonoCodeStyle,
                    color = tokens.secondaryText,
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when {
                installed != null -> {
                    PrimaryMonoButton(
                        text = "Use in Chat",
                        onClick = onUseInChat,
                        enabled = runtimeEligibility?.isEligible != false,
                        icon = Icons.Outlined.ChatBubbleOutline,
                        modifier = Modifier.weight(1f),
                    )
                    if (runtimeEligibility?.isEligible != false && !isThisLoaded && !isThisInitializing) {
                        OutlinedMonoButton(
                            text = if (isThisFailed) "Retry Init" else "Preload",
                            onClick = onWarmup,
                        )
                    }
                    OutlinedMonoButton(
                        text = "Remove",
                        onClick = onDelete,
                        icon = Icons.Outlined.DeleteOutline,
                    )
                }
                transfer?.status == LocalDownloadStatus.DOWNLOADING ||
                    transfer?.status == LocalDownloadStatus.VERIFYING -> {
                    OutlinedMonoButton(
                        text = "Pause",
                        onClick = onPause,
                        icon = Icons.Outlined.Pause,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedMonoButton(
                        text = "Discard",
                        onClick = onDiscardPartial,
                        icon = Icons.Outlined.Close,
                    )
                }
                transfer?.canResume == true -> {
                    PrimaryMonoButton(
                        text = "Resume",
                        onClick = onDownload,
                        enabled = downloadEligibility.isEligible,
                        icon = Icons.Outlined.PlayArrow,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedMonoButton(
                        text = "Discard",
                        onClick = onDiscardPartial,
                        icon = Icons.Outlined.Close,
                    )
                }
                else -> {
                    PrimaryMonoButton(
                        text = if (transfer?.status == LocalDownloadStatus.FAILED) "Retry Download" else "Download",
                        onClick = onDownload,
                        enabled = downloadEligibility.isEligible,
                        icon = Icons.Outlined.Download,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
private fun CustomLocalModelCard(
    model: LocalInstalledModel,
    hardware: DeviceHardwareProfile,
    preferredBackend: LocalRuntimeBackend,
    engineStatus: LocalEngineStatus,
    onDelete: () -> Unit,
    onUseInChat: () -> Unit,
    onWarmup: () -> Unit,
) {
    val tokens = LocalSypherTokens.current
    val runtimeEligibility = hardware.evaluateRuntimeEligibility(
        modelDisplayName = model.displayName,
        estimatedRamMb = model.estimatedRamMb,
        recommendedMinDeviceRamMb = model.recommendedMinDeviceRamMb,
        minAvailableRamMb = model.minAvailableRamMb,
        requestedBackend = preferredBackend,
    )
    val isThisLoaded = engineStatus.lifecycleState == LocalEngineLifecycleState.READY &&
        engineStatus.modelId == model.id
    val isThisFailed = engineStatus.lifecycleState == LocalEngineLifecycleState.FAILED &&
        engineStatus.modelId == model.id
    SypherCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = model.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    color = tokens.primaryText,
                )
                Text(
                    text = "${model.filename} · ${CuratedLocalModels.formatByteCount(model.sizeBytes)} · ${model.promptFormat.label}",
                    style = MonoCodeStyle,
                    color = tokens.secondaryText,
                )
            }
            StatusPill(
                text = when {
                    !runtimeEligibility.isEligible -> "Imported · Cannot Run"
                    isThisFailed -> "Init Failed"
                    isThisLoaded -> "Loaded (${engineStatus.activeBackend?.name ?: "CPU"})"
                    else -> "Ready offline"
                },
                inverted = runtimeEligibility.isEligible && !isThisFailed,
                leadingDot = runtimeEligibility.isEligible && !isThisFailed,
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            StatusPill(text = model.trustState.label, leadingDot = false)
            StatusPill(text = "SHA-256 Checked", leadingDot = false)
            StatusPill(text = "${model.contextLengthTokens} ctx", leadingDot = false)
        }
        if (!runtimeEligibility.isEligible) {
            Spacer(modifier = Modifier.height(8.dp))
            SypherInsetPanel {
                Text(
                    text = "Imported & SHA-256 verified (${CuratedLocalModels.formatByteCount(model.sizeBytes)}), but cannot run on this device: ${runtimeEligibility.primaryReason}",
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.primaryText,
                )
            }
        } else if (isThisFailed && !engineStatus.errorMessage.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(8.dp))
            SypherInsetPanel {
                Text(
                    text = engineStatus.errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.primaryText,
                )
            }
        }
        Spacer(modifier = Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PrimaryMonoButton(
                text = "Use in Chat",
                onClick = onUseInChat,
                enabled = runtimeEligibility.isEligible,
                icon = Icons.Outlined.ChatBubbleOutline,
                modifier = Modifier.weight(1f),
            )
            if (runtimeEligibility.isEligible && !isThisLoaded) {
                OutlinedMonoButton(
                    text = if (isThisFailed) "Retry Init" else "Preload",
                    onClick = onWarmup,
                )
            }
            OutlinedMonoButton(
                text = "Remove",
                onClick = onDelete,
                icon = Icons.Outlined.DeleteOutline,
            )
        }
    }
}

@Composable
private fun FreePresetsRow(
    presets: List<FreeProviderPreset>,
    onSelectPreset: (FreeProviderPreset) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionHeader(
            title = "Free & OAuth Presets",
            trailing = "Free & BYOP",
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            presets.forEach { preset ->
                OutlinedMonoButton(
                    text = preset.shortLabel,
                    onClick = { onSelectPreset(preset) },
                    icon = if (preset.usesOAuthPkce) Icons.Outlined.VpnKey else null,
                )
            }
        }
    }
}

private fun connectionBillingPillLabel(profile: ProviderConnectionProfile): String? {
    if (profile.authScheme == AuthScheme.OAUTH_PKCE_KEYSTORE) {
        return when {
            profile.billingMode == BillingMode.FREE_ONLY -> "Blocked in Free-Only"
            profile.oauthMetadata?.questPollenOnly == true -> "Pollen BYOP · Quest Flagged"
            else -> "Pollen BYOP · Paid Balance"
        }
    }
    return when (profile.billingMode) {
        BillingMode.FREE_ONLY -> when {
            FreeBillingPolicy.assertProbeAllowed(profile) != null -> "Blocked in Free-Only"
            profile.billingConfidence == BillingConfidence.VERIFIED_ZERO_PRICE -> "Free Only · Verified $0"
            profile.billingConfidence == BillingConfidence.OPERATOR_ASSERTED_FREE -> "Free Only · Asserted"
            profile.billingConfidence == BillingConfidence.USER_AUTHORIZED_BYOP -> "Pollen BYOP"
            else -> "Free Only"
        }
        BillingMode.ALLOW_PAID -> if (profile.billingTier == BillingTier.PAID) "Paid Provider" else "Paid Allowed"
        BillingMode.UNKNOWN -> null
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
                text = if (descriptor.isOperationalInCurrentVersion) "Active" else "Planned",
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
    onStartPollinationsOAuth: () -> Unit,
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
                        ProviderKind.OPENAI_COMPATIBLE -> if (editor.authScheme == AuthScheme.OAUTH_PKCE_KEYSTORE || editor.presetId == "pollinations-byop") {
                            listOf(AuthScheme.OAUTH_PKCE_KEYSTORE, AuthScheme.BEARER_KEYSTORE, AuthScheme.CUSTOM_HEADER_KEYSTORE)
                        } else {
                            listOf(AuthScheme.BEARER_KEYSTORE, AuthScheme.CUSTOM_HEADER_KEYSTORE, AuthScheme.OAUTH_PKCE_KEYSTORE)
                        }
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

                    if (editor.authScheme == AuthScheme.OAUTH_PKCE_KEYSTORE) {
                        SypherInsetPanel {
                            Text(
                                text = "Pollinations Device Flow (RFC 8628): authorizes via enter.pollinations.ai in your browser and seals an opaque sk_... key inside Android Keystore (no refresh tokens). Pollinations cannot enforce Quest-only spending during sign-in and budget is a pre-request estimate — requires Allow Paid.",
                                style = MaterialTheme.typography.bodySmall,
                                color = tokens.secondaryText,
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            OutlinedTextField(
                                value = editor.oauthClientIdInput,
                                onValueChange = { value -> onUpdate { it.copy(oauthClientIdInput = value) } },
                                label = { Text("Pollinations App Key (Optional · Keyless Default)") },
                                placeholder = { Text("Leave blank for keyless Device Flow (or pk_...)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(12.dp),
                                colors = monoFieldColors(),
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            PrimaryMonoButton(
                                text = if (editor.hasExistingSealedKey) "Re-authorize via Pollinations" else "Authorize via Pollinations",
                                onClick = onStartPollinationsOAuth,
                                icon = Icons.Outlined.VpnKey,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }

                    Text(
                        text = "Billing Policy",
                        style = MaterialTheme.typography.labelLarge,
                        color = tokens.primaryText,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf(
                            BillingMode.FREE_ONLY to "Free Only",
                            BillingMode.ALLOW_PAID to "Allow Paid",
                        ).forEach { (mode, label) ->
                            val selected = editor.billingMode == mode
                            FilterChip(
                                selected = selected,
                                onClick = { onUpdate { it.copy(billingMode = mode) } },
                                label = { Text(label, style = MaterialTheme.typography.labelMedium) },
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

                    if (editor.authScheme != AuthScheme.NONE_LOCAL && editor.authScheme != AuthScheme.OAUTH_PKCE_KEYSTORE) {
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
