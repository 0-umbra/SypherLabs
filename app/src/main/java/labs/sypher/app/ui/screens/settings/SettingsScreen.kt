package labs.sypher.app.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.CloudAuthState
import labs.sypher.app.domain.model.CloudCatalogState
import labs.sypher.app.domain.model.CuratedLocalModels
import labs.sypher.app.domain.model.LocalEngineLifecycleState
import labs.sypher.app.domain.model.LocalRuntimeBackend
import labs.sypher.app.domain.model.ThemeMode
import labs.sypher.app.ui.components.NoticeBanner
import labs.sypher.app.ui.components.OutlinedMonoButton
import labs.sypher.app.ui.components.SectionHeader
import labs.sypher.app.ui.components.StatusPill
import labs.sypher.app.ui.components.SypherCard
import labs.sypher.app.ui.theme.LocalSypherSpacing
import labs.sypher.app.ui.theme.LocalSypherTokens
import labs.sypher.app.ui.theme.MonoCodeStyle

@Composable
fun SettingsScreen(
    uiState: SettingsUiState,
    onSelectTheme: (ThemeMode) -> Unit,
    onToggleCompactDensity: (Boolean) -> Unit,
    onToggleTechnicalDetails: (Boolean) -> Unit,
    onOpenSecurityDialog: () -> Unit,
    onDismissSecurityDialog: () -> Unit,
    onOpenReleaseScopeDialog: () -> Unit,
    onDismissReleaseScopeDialog: () -> Unit,
    onOpenResetConfirmDialog: () -> Unit,
    onDismissResetConfirmDialog: () -> Unit,
    onConfirmResetWorkspace: () -> Unit,
    onDismissStatusNotice: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenAccountAccess: () -> Unit = {},
    onSelectDefaultBillingMode: (BillingMode) -> Unit = {},
    onSelectLocalRuntimeBackend: (LocalRuntimeBackend) -> Unit = {},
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
                    title = "Workspace Updated",
                    message = notice,
                    actionLabel = "Dismiss",
                    onAction = onDismissStatusNotice,
                )
            }
        }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionHeader(
                    title = "Sypher Cloud & Account",
                    trailing = when (val auth = uiState.cloudAuthState) {
                        is CloudAuthState.SignedIn -> "@${auth.username}"
                        is CloudAuthState.Guest -> "Guest"
                    },
                )
                SypherCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = when (val auth = uiState.cloudAuthState) {
                                    is CloudAuthState.SignedIn -> "Signed In · @${auth.username}"
                                    is CloudAuthState.Guest -> "Guest Mode (Temporary Sessions)"
                                },
                                style = MaterialTheme.typography.titleSmall,
                                color = tokens.primaryText,
                            )
                            Text(
                                text = uiState.cloudEndpointInfo.effectiveUrl
                                    ?: "No Sypher Cloud gateway URL configured yet.",
                                style = MonoCodeStyle,
                                color = tokens.secondaryText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (uiState.cloudEndpointInfo.isConfigured) {
                                val reachabilitySummary = when (val catalog = uiState.cloudCatalogState) {
                                    is CloudCatalogState.Loading -> "Checking gateway reachability..."
                                    is CloudCatalogState.Ready -> "Reachable · ${catalog.models.size} model(s) ready"
                                    is CloudCatalogState.Empty -> catalog.reason
                                    is CloudCatalogState.Error -> catalog.message
                                    CloudCatalogState.Unconfigured -> "Gateway configured · not yet probed"
                                }
                                Text(
                                    text = reachabilitySummary,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = tokens.secondaryText,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        val (pillText, pillInverted) = when {
                            !uiState.cloudEndpointInfo.isConfigured -> "Unset" to false
                            uiState.cloudCatalogState is CloudCatalogState.Ready -> "Reachable" to true
                            uiState.cloudCatalogState is CloudCatalogState.Loading -> "Checking" to false
                            uiState.cloudCatalogState is CloudCatalogState.Empty -> "No Models" to false
                            uiState.cloudCatalogState is CloudCatalogState.Error ->
                                (if (uiState.cloudCatalogState.isOffline) "Offline" else "Unreachable") to false
                            else -> "Unverified" to (uiState.cloudAuthState is CloudAuthState.SignedIn)
                        }
                        StatusPill(
                            text = pillText,
                            inverted = pillInverted,
                            leadingDot = false,
                        )
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    OutlinedMonoButton(
                        text = if (uiState.cloudAuthState is CloudAuthState.SignedIn) {
                            "Manage Account & Sign Out"
                        } else {
                            "Sign In / Configure Sypher Cloud"
                        },
                        onClick = onOpenAccountAccess,
                        icon = Icons.Outlined.AccountCircle,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        if (uiState.hasLocalModelRuntime) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionHeader(
                        title = "On-Device Runtime",
                        trailing = "${uiState.localModelCount} .litertlm",
                    )
                    SypherCard {
                        InfoRow(
                            label = if (uiState.localHardwareCapable) "Installed Bundles" else "Downloaded Bundles",
                            value = "${uiState.localModelCount} (${CuratedLocalModels.formatByteCount(uiState.localModelsDiskBytes)})",
                            mono = true,
                        )
                        if (!uiState.localHardwareCapable) {
                            Spacer(modifier = Modifier.height(6.dp))
                            InfoRow(
                                label = "Execution Support",
                                value = "Unsupported Device (Blocked)",
                                mono = true,
                            )
                        }
                        if (uiState.localCorruptedCount > 0) {
                            Spacer(modifier = Modifier.height(6.dp))
                            InfoRow(
                                label = "Corrupted / Missing",
                                value = "${uiState.localCorruptedCount} (remove in Connections)",
                                mono = true,
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        val lifecycleLabel = when (uiState.localEngineStatus.lifecycleState) {
                            LocalEngineLifecycleState.UNLOADED -> "Unloaded"
                            LocalEngineLifecycleState.INITIALIZING -> "Initializing..."
                            LocalEngineLifecycleState.READY ->
                                "Loaded (${uiState.localEngineStatus.activeBackend?.name ?: "CPU"})"
                            LocalEngineLifecycleState.FAILED -> "Init Failed"
                        }
                        InfoRow(
                            label = "Engine Lifecycle",
                            value = lifecycleLabel,
                            mono = true,
                        )
                        if (uiState.localEngineStatus.lifecycleState == LocalEngineLifecycleState.READY) {
                            Spacer(modifier = Modifier.height(10.dp))
                            OutlinedMonoButton(
                                text = "Unload Engine",
                                onClick = onUnloadLocalModel,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 10.dp),
                            thickness = 1.dp,
                            color = tokens.hairline,
                        )
                        Text(
                            text = "Execution Accelerator",
                            style = MaterialTheme.typography.titleSmall,
                            color = tokens.primaryText,
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        LocalRuntimeBackend.entries.forEachIndexed { idx, backend ->
                            val selected = uiState.localRuntimeBackend == backend
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .selectable(
                                        selected = selected,
                                        role = Role.RadioButton,
                                        onClick = { onSelectLocalRuntimeBackend(backend) },
                                    )
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(20.dp)
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(if (selected) tokens.invertedBg else tokens.insetSurface)
                                        .border(
                                            width = 1.dp,
                                            color = if (selected) tokens.invertedBg else tokens.hairline,
                                            shape = RoundedCornerShape(999.dp),
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (selected) {
                                        Icon(
                                            imageVector = Icons.Outlined.Check,
                                            contentDescription = null,
                                            tint = tokens.invertedFg,
                                            modifier = Modifier.size(12.dp),
                                        )
                                    }
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = backend.label,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = tokens.primaryText,
                                    )
                                    Text(
                                        text = backend.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = tokens.secondaryText,
                                    )
                                }
                            }
                            if (idx < LocalRuntimeBackend.entries.lastIndex) {
                                HorizontalDivider(thickness = 1.dp, color = tokens.hairline)
                            }
                        }
                    }
                }
            }
        }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionHeader(
                    title = "Appearance",
                    trailing = "Monochrome",
                )

                SypherCard {
                    Text(
                        text = "Theme Mode",
                        style = MaterialTheme.typography.titleSmall,
                        color = tokens.primaryText,
                    )
                    Spacer(modifier = Modifier.height(10.dp))

                    ThemeMode.entries.forEachIndexed { index, mode ->
                        val selected = uiState.preferences.themeMode == mode
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .selectable(
                                    selected = selected,
                                    role = Role.RadioButton,
                                    onClick = { onSelectTheme(mode) },
                                )
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(22.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(if (selected) tokens.invertedBg else tokens.insetSurface)
                                    .border(
                                        width = 1.dp,
                                        color = if (selected) tokens.invertedBg else tokens.hairline,
                                        shape = RoundedCornerShape(999.dp),
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (selected) {
                                    Icon(
                                        imageVector = Icons.Outlined.Check,
                                        contentDescription = null,
                                        tint = tokens.invertedFg,
                                        modifier = Modifier.size(14.dp),
                                    )
                                }
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = mode.label,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = tokens.primaryText,
                                )
                                Text(
                                    text = mode.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = tokens.secondaryText,
                                )
                            }
                        }
                        if (index < ThemeMode.entries.lastIndex) {
                            HorizontalDivider(thickness = 1.dp, color = tokens.hairline)
                        }
                    }

                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 10.dp),
                        thickness = 1.dp,
                        color = tokens.hairline,
                    )

                    SettingsSwitchRow(
                        title = "Compact Workspace Density",
                        description = "Tighten card padding and vertical spacing across screens.",
                        checked = uiState.preferences.compactDensity,
                        onCheckedChange = onToggleCompactDensity,
                    )

                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 10.dp),
                        thickness = 1.dp,
                        color = tokens.hairline,
                    )

                    SettingsSwitchRow(
                        title = "Show Technical Gateway Details",
                        description = "Display protocol specifications, auth schemes, and roadmap details.",
                        checked = uiState.preferences.showTechnicalDetails,
                        onCheckedChange = onToggleTechnicalDetails,
                    )

                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 10.dp),
                        thickness = 1.dp,
                        color = tokens.hairline,
                    )

                    SettingsSwitchRow(
                        title = "Free-Only Billing Guard",
                        description = "Restrict default BYOK presets and cloud selection to verified free routes (excludes Pollinations BYOP and paid endpoints).",
                        checked = uiState.preferences.defaultBillingMode == BillingMode.FREE_ONLY,
                        onCheckedChange = { freeOnly ->
                            onSelectDefaultBillingMode(
                                if (freeOnly) BillingMode.FREE_ONLY else BillingMode.ALLOW_PAID,
                            )
                        },
                    )
                }
            }
        }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionHeader(
                    title = "Security & Storage",
                    trailing = "Keystore AES-256",
                )
                SypherCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Credential Vault Posture",
                                style = MaterialTheme.typography.titleSmall,
                                color = tokens.primaryText,
                            )
                            Text(
                                text = "Android Keystore seals both BYOK API keys and Sypher Cloud session tokens.",
                                style = MaterialTheme.typography.bodySmall,
                                color = tokens.secondaryText,
                            )
                        }
                        StatusPill(
                            text = if (uiState.vaultPosture.isKeystoreEnabled) "Active" else "Pending",
                            leadingDot = false,
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedMonoButton(
                            text = "Security Policy",
                            onClick = onOpenSecurityDialog,
                            icon = Icons.Outlined.Lock,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedMonoButton(
                            text = "Reset Drafts",
                            onClick = onOpenResetConfirmDialog,
                            icon = Icons.Outlined.DeleteSweep,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionHeader(
                    title = "Application",
                    trailing = "v${uiState.appVersionName}",
                )
                SypherCard {
                    InfoRow(label = "Application", value = "Sypher Labs")
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), thickness = 1.dp, color = tokens.hairline)
                    InfoRow(label = "Descriptor", value = "Intelligence Workspace")
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), thickness = 1.dp, color = tokens.hairline)
                    InfoRow(label = "Package ID", value = uiState.applicationId, mono = true)
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), thickness = 1.dp, color = tokens.hairline)
                    InfoRow(
                        label = "Version",
                        value = "${uiState.appVersionName} (build ${uiState.appVersionCode})",
                        mono = true,
                    )
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), thickness = 1.dp, color = tokens.hairline)
                    InfoRow(
                        label = "Saved Workspace Items",
                        value = "${uiState.verifiedConnectionCount}/${uiState.connectionDraftCount} BYOK · ${uiState.agentBlueprintCount} agents",
                    )

                    Spacer(modifier = Modifier.height(12.dp))
                    OutlinedMonoButton(
                        text = "View v${uiState.appVersionName} Release Scope",
                        onClick = onOpenReleaseScopeDialog,
                        icon = Icons.Outlined.Info,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }

    if (uiState.showSecurityDialog) {
        AlertDialog(
            onDismissRequest = onDismissSecurityDialog,
            containerColor = tokens.cardSurface,
            titleContentColor = tokens.primaryText,
            textContentColor = tokens.secondaryText,
            title = { Text("Credential Vault & Security") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(uiState.vaultPosture.summary)
                    uiState.vaultPosture.guarantees.forEach { guarantee ->
                        Text("• $guarantee", style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = onDismissSecurityDialog) {
                    Text("Close", color = tokens.primaryText)
                }
            },
        )
    }

    if (uiState.showReleaseScopeDialog) {
        AlertDialog(
            onDismissRequest = onDismissReleaseScopeDialog,
            containerColor = tokens.cardSurface,
            titleContentColor = tokens.primaryText,
            textContentColor = tokens.secondaryText,
            title = { Text("Sypher Labs v${uiState.appVersionName} · On-Device & Cloud") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Sypher Labs provides private on-device local AI execution via Google LiteRT-LM " +
                            "(.litertlm catalog downloads with SHA-256 verification, 32-byte container checks, and custom .litertlm import), " +
                            "Sypher Cloud managed sessions (Guest and Signed-In cross-device sync), and native BYOK " +
                            "Claude, Gemini, and OpenAI-compatible gateways with Keystore AES-256 sealing.",
                    )
                    Text(
                        "Curated On-Device Models & Upstream Attributions: Qwen3-0.6B (litert-community/Qwen3-0.6B, base Qwen/Qwen3-0.6B, Apache-2.0) " +
                            "and Qwen2.5-1.5B-Instruct (litert-community/Qwen2.5-1.5B-Instruct, base Qwen/Qwen2.5-1.5B-Instruct, Apache-2.0), " +
                            "powered by Google LiteRT-LM (Apache-2.0).",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = onDismissReleaseScopeDialog) {
                    Text("Understood", color = tokens.primaryText)
                }
            },
        )
    }

    if (uiState.showResetConfirmDialog) {
        AlertDialog(
            onDismissRequest = onDismissResetConfirmDialog,
            containerColor = tokens.cardSurface,
            titleContentColor = tokens.primaryText,
            textContentColor = tokens.secondaryText,
            title = { Text("Reset Local Workspace Data?") },
            text = {
                Text(
                    "This signs out of Sypher Cloud, clears local saved chat caches, BYOK connections, " +
                        "Keystore credentials, agent blueprints, local chat history, and checklist progress. " +
                        "Your theme preference will be kept.",
                )
            },
            confirmButton = {
                TextButton(onClick = onConfirmResetWorkspace) {
                    Text("Reset", color = tokens.primaryText)
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissResetConfirmDialog) {
                    Text("Cancel", color = tokens.secondaryText)
                }
            },
        )
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val tokens = LocalSypherTokens.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(
                value = checked,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = tokens.primaryText,
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = tokens.secondaryText,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = tokens.invertedFg,
                checkedTrackColor = tokens.invertedBg,
                checkedBorderColor = tokens.invertedBg,
                uncheckedThumbColor = tokens.secondaryText,
                uncheckedTrackColor = tokens.insetSurface,
                uncheckedBorderColor = tokens.hairline,
            ),
        )
    }
}

@Composable
private fun InfoRow(
    label: String,
    value: String,
    mono: Boolean = false,
) {
    val tokens = LocalSypherTokens.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = tokens.secondaryText,
        )
        Text(
            text = value,
            style = if (mono) MonoCodeStyle else MaterialTheme.typography.titleSmall,
            color = tokens.primaryText,
        )
    }
}
