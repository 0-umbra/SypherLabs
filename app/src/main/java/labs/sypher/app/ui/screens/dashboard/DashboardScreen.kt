package labs.sypher.app.ui.screens.dashboard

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Explore
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import labs.sypher.app.BuildConfig
import labs.sypher.app.domain.model.OnboardingStepId
import labs.sypher.app.ui.components.OutlinedMonoButton
import labs.sypher.app.ui.components.PrimaryMonoButton
import labs.sypher.app.ui.components.SectionHeader
import labs.sypher.app.ui.components.StatusPill
import labs.sypher.app.ui.components.SypherCard
import labs.sypher.app.ui.components.SypherInsetPanel
import labs.sypher.app.ui.components.SypherMark
import labs.sypher.app.ui.navigation.SypherDestination
import labs.sypher.app.ui.state.AsyncState
import labs.sypher.app.ui.theme.LocalSypherSpacing
import labs.sypher.app.ui.theme.LocalSypherTokens
import labs.sypher.app.ui.theme.MonoCodeStyle

@Composable
fun DashboardScreen(
    uiState: AsyncState<DashboardUiData>,
    onNavigate: (SypherDestination) -> Unit,
    onToggleStep: (OnboardingStepId) -> Unit,
    onMarkStepCompleted: (OnboardingStepId) -> Unit,
    onResetOnboarding: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalSypherTokens.current
    val spacing = LocalSypherSpacing.current

    when (uiState) {
        AsyncState.Loading -> {
            Box(
                modifier = modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    color = tokens.primaryText,
                    trackColor = tokens.hairline,
                    strokeWidth = 2.dp,
                )
            }
        }
        is AsyncState.Error -> {
            Box(
                modifier = modifier
                    .fillMaxSize()
                    .padding(spacing.screenHorizontal),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = uiState.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.primaryText,
                )
            }
        }
        is AsyncState.Ready -> {
            val data = uiState.data
            LazyColumn(
                modifier = modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    horizontal = spacing.screenHorizontal,
                    vertical = spacing.sectionGap,
                ),
                verticalArrangement = Arrangement.spacedBy(spacing.sectionGap),
            ) {
                item {
                    WorkspaceOverviewCard(
                        data = data,
                        onOpenConnections = {
                            onMarkStepCompleted(OnboardingStepId.CONFIGURE_CONNECTION)
                            onNavigate(SypherDestination.Connections)
                        },
                        onOpenChat = {
                            onMarkStepCompleted(OnboardingStepId.INSPECT_WORKSPACE_MODULES)
                            onNavigate(SypherDestination.Chat)
                        },
                    )
                }

                item {
                    ReadinessMetricsRow(data = data)
                }

                item {
                    GettingStartedSection(
                        completedSteps = data.preferences.completedSteps,
                        onToggleStep = onToggleStep,
                        onActivateStep = { step, destination ->
                            onMarkStepCompleted(step)
                            onNavigate(destination)
                        },
                        onReset = onResetOnboarding,
                    )
                }

                item {
                    WorkspaceModulesSection(
                        data = data,
                        onNavigate = onNavigate,
                    )
                }

                if (data.preferences.showTechnicalDetails) {
                    item {
                        PlannedEcosystemSection(data = data)
                    }
                }
            }
        }
    }
}

@Composable
private fun WorkspaceOverviewCard(
    data: DashboardUiData,
    onOpenConnections: () -> Unit,
    onOpenChat: () -> Unit,
) {
    val tokens = LocalSypherTokens.current
    val totalConnections = data.readiness.configuredDraftConnections
    val verifiedConnections = data.readiness.activeVerifiedConnections

    SypherCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SypherMark(
                    size = 30.dp,
                    description = "Sypher Labs geometric emblem",
                )
                Column {
                    Text(
                        text = "Sypher Labs",
                        style = MaterialTheme.typography.titleLarge,
                        color = tokens.primaryText,
                    )
                    Text(
                        text = "Intelligence Workspace",
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.secondaryText,
                    )
                }
            }
            StatusPill(
                text = "v${BuildConfig.VERSION_NAME}",
                inverted = true,
                leadingDot = false,
            )
        }

        Spacer(modifier = Modifier.height(14.dp))

        Text(
            text = when {
                verifiedConnections > 0 && data.activeModelLabel != null ->
                    "$verifiedConnections verified connection${if (verifiedConnections == 1) "" else "s"} ready with ${data.totalDiscoveredModels} discovered model${if (data.totalDiscoveredModels == 1) "" else "s"}. Active model: ${data.activeModelLabel}."
                totalConnections == 0 ->
                    "Connect Anthropic Claude, Google Gemini, or an OpenAI-compatible provider in Connections, seal your API key in Android Keystore, and run Test Connection to enable streaming chat."
                else ->
                    "$totalConnections connection${if (totalConnections == 1) "" else "s"} saved. Run Test Connection in Connections to verify endpoint authentication and discover models."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = tokens.secondaryText,
        )

        Spacer(modifier = Modifier.height(16.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            PrimaryMonoButton(
                text = if (verifiedConnections == 0) "Connections" else "Open Chat",
                onClick = if (verifiedConnections == 0) onOpenConnections else onOpenChat,
                icon = if (verifiedConnections == 0) Icons.Outlined.Hub else Icons.Outlined.ChatBubbleOutline,
                modifier = Modifier.weight(1f),
            )
            OutlinedMonoButton(
                text = if (verifiedConnections == 0) "Open Chat" else "Connections",
                onClick = if (verifiedConnections == 0) onOpenChat else onOpenConnections,
                icon = if (verifiedConnections == 0) Icons.Outlined.ChatBubbleOutline else Icons.Outlined.Hub,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun ReadinessMetricsRow(data: DashboardUiData) {
    val readiness = data.readiness

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        MetricCell(
            label = "VERIFIED",
            value = "${readiness.activeVerifiedConnections}",
            caption = "${readiness.configuredDraftConnections} saved",
            modifier = Modifier.weight(1f),
        )
        MetricCell(
            label = "MODELS",
            value = readiness.catalogStatusLabel,
            caption = if (readiness.activeVerifiedConnections > 0) "Discovered" else "Verify endpoint",
            modifier = Modifier.weight(1f),
        )
        MetricCell(
            label = "AGENTS",
            value = "${readiness.savedAgentBlueprints}",
            caption = "Blueprints",
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun MetricCell(
    label: String,
    value: String,
    caption: String,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalSypherTokens.current
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = tokens.cardSurface,
        border = BorderStroke(1.dp, tokens.hairline),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = tokens.subtleText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = value,
                style = MaterialTheme.typography.titleLarge,
                color = tokens.primaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = caption,
                style = MaterialTheme.typography.bodySmall,
                color = tokens.secondaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private data class GettingStartedItem(
    val id: OnboardingStepId,
    val title: String,
    val description: String,
    val destination: SypherDestination,
)

@Composable
private fun GettingStartedSection(
    completedSteps: Set<OnboardingStepId>,
    onToggleStep: (OnboardingStepId) -> Unit,
    onActivateStep: (OnboardingStepId, SypherDestination) -> Unit,
    onReset: () -> Unit,
) {
    val tokens = LocalSypherTokens.current
    val items = listOf(
        GettingStartedItem(
            id = OnboardingStepId.CONFIGURE_CONNECTION,
            title = "Add & verify an AI provider connection",
            description = "Seal credentials in Android Keystore for Claude, Gemini, or OpenAI-compatible endpoints and run Test Connection.",
            destination = SypherDestination.Connections,
        ),
        GettingStartedItem(
            id = OnboardingStepId.REVIEW_GATEWAY,
            title = "Select a discovered model in Discover",
            description = "Browse models returned from live provider endpoints and mark an active model.",
            destination = SypherDestination.Discover,
        ),
        GettingStartedItem(
            id = OnboardingStepId.INSPECT_WORKSPACE_MODULES,
            title = "Start a streaming Chat session or Agent draft",
            description = "Run multi-turn streaming completions with cancellation and persistent history.",
            destination = SypherDestination.Chat,
        ),
        GettingStartedItem(
            id = OnboardingStepId.REVIEW_SETTINGS,
            title = "Set theme & security preferences",
            description = "Switch monochrome surfaces and inspect Keystore posture.",
            destination = SypherDestination.Settings,
        ),
    )

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionHeader(
            title = "Getting Started",
            trailing = "${completedSteps.size}/${items.size} done",
        )

        SypherCard {
            items.forEachIndexed { index, step ->
                val isDone = step.id in completedSteps
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(
                            role = Role.Button,
                            onClick = { onActivateStep(step.id, step.destination) },
                        )
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .toggleable(
                                value = isDone,
                                role = Role.Checkbox,
                                onValueChange = { onToggleStep(step.id) },
                            )
                            .semantics {
                                contentDescription = if (isDone) {
                                    "Mark ${step.title} incomplete"
                                } else {
                                    "Mark ${step.title} complete"
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (isDone) tokens.invertedBg else tokens.insetSurface)
                                .border(
                                    width = 1.dp,
                                    color = if (isDone) tokens.invertedBg else tokens.hairline,
                                    shape = RoundedCornerShape(6.dp),
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (isDone) {
                                Icon(
                                    imageVector = Icons.Outlined.Check,
                                    contentDescription = null,
                                    tint = tokens.invertedFg,
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                        }
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = step.title,
                            style = MaterialTheme.typography.titleSmall,
                            color = tokens.primaryText,
                        )
                        Text(
                            text = step.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = tokens.secondaryText,
                        )
                    }

                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.ArrowForward,
                        contentDescription = null,
                        tint = tokens.subtleText,
                        modifier = Modifier.size(16.dp),
                    )
                }
                if (index < items.lastIndex) {
                    HorizontalDivider(thickness = 1.dp, color = tokens.hairline)
                }
            }

            if (completedSteps.isNotEmpty()) {
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onReset) {
                        Text(
                            text = "Reset checklist",
                            style = MaterialTheme.typography.labelLarge,
                            color = tokens.secondaryText,
                        )
                    }
                }
            }
        }
    }
}

private data class ModuleShortcut(
    val destination: SypherDestination,
    val title: String,
    val subtitle: String,
    val status: String,
    val icon: ImageVector,
)

@Composable
private fun WorkspaceModulesSection(
    data: DashboardUiData,
    onNavigate: (SypherDestination) -> Unit,
) {
    val modules = listOf(
        ModuleShortcut(
            destination = SypherDestination.Discover,
            title = "Discover",
            subtitle = "Live model catalogue across verified provider endpoints.",
            status = if (data.totalDiscoveredModels > 0) "${data.totalDiscoveredModels} Models" else "Unlinked",
            icon = Icons.Outlined.Explore,
        ),
        ModuleShortcut(
            destination = SypherDestination.Chat,
            title = "Chat",
            subtitle = "Multi-turn SSE streaming chat with cancellation and persistence.",
            status = data.activeModelLabel ?: if (data.readiness.activeVerifiedConnections > 0) "Ready" else "No Provider",
            icon = Icons.Outlined.ChatBubbleOutline,
        ),
        ModuleShortcut(
            destination = SypherDestination.Agents,
            title = "Agents",
            subtitle = "Author reusable directives and workflow blueprints.",
            status = "${data.readiness.savedAgentBlueprints} Drafts",
            icon = Icons.Outlined.SmartToy,
        ),
        ModuleShortcut(
            destination = SypherDestination.Connections,
            title = "Connections",
            subtitle = "Keystore-secured Claude, Gemini, and OpenAI-compatible gateway profiles.",
            status = "${data.readiness.activeVerifiedConnections}/${data.readiness.configuredDraftConnections} Verified",
            icon = Icons.Outlined.Hub,
        ),
        ModuleShortcut(
            destination = SypherDestination.Settings,
            title = "Settings",
            subtitle = "Monochrome theme, workspace density, and security posture.",
            status = data.preferences.themeMode.label,
            icon = Icons.Outlined.Settings,
        ),
    )

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionHeader(
            title = "Workspace Modules",
            trailing = "${modules.size} screens",
        )

        modules.forEach { item ->
            val tokens = LocalSypherTokens.current
            SypherCard(onClick = { onNavigate(item.destination) }) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(tokens.insetSurface)
                            .border(1.dp, tokens.hairline, RoundedCornerShape(10.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = item.icon,
                            contentDescription = null,
                            tint = tokens.primaryText,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = item.title,
                            style = MaterialTheme.typography.titleMedium,
                            color = tokens.primaryText,
                        )
                        Text(
                            text = item.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = tokens.secondaryText,
                        )
                    }
                    StatusPill(
                        text = item.status,
                        leadingDot = false,
                    )
                }
            }
        }
    }
}

@Composable
private fun PlannedEcosystemSection(data: DashboardUiData) {
    val tokens = LocalSypherTokens.current
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionHeader(
            title = "Architecture Roadmap",
            trailing = "Honest Scope",
        )
        SypherInsetPanel {
            data.roadmap.forEachIndexed { index, milestone ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "${milestone.phase} · ${milestone.title}",
                            style = MaterialTheme.typography.titleSmall,
                            color = tokens.primaryText,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = milestone.statusLabel,
                            style = MonoCodeStyle,
                            color = tokens.secondaryText,
                        )
                    }
                    Text(
                        text = milestone.summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.secondaryText,
                    )
                }
                if (index < data.roadmap.lastIndex) {
                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 10.dp),
                        thickness = 1.dp,
                        color = tokens.hairline,
                    )
                }
            }
        }
    }
}
