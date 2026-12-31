package labs.sypher.app.ui.screens.agents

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import labs.sypher.app.domain.model.AgentBlueprint
import labs.sypher.app.domain.model.AgentExecutionMode
import labs.sypher.app.domain.model.ReasoningPreset
import labs.sypher.app.ui.components.EmptyStatePanel
import labs.sypher.app.ui.components.NoticeBanner
import labs.sypher.app.ui.components.OutlinedMonoButton
import labs.sypher.app.ui.components.PrimaryMonoButton
import labs.sypher.app.ui.components.SectionHeader
import labs.sypher.app.ui.components.StatusPill
import labs.sypher.app.ui.components.SypherCard
import labs.sypher.app.ui.theme.LocalSypherSpacing
import labs.sypher.app.ui.theme.LocalSypherTokens

@Composable
fun AgentsScreen(
    uiState: AgentsUiState,
    onNewBlueprint: () -> Unit,
    onEditBlueprint: (AgentBlueprint) -> Unit,
    onDismissEditor: () -> Unit,
    onUpdateEditor: ((AgentEditorState) -> AgentEditorState) -> Unit,
    onSaveEditor: () -> Unit,
    onDuplicateBlueprint: (String) -> Unit,
    onRequestExecutionInfo: (AgentBlueprint) -> Unit,
    onDismissExecutionInfo: () -> Unit,
    onRequestDelete: (AgentBlueprint) -> Unit,
    onDismissDelete: () -> Unit,
    onConfirmDelete: () -> Unit,
    onNavigateToConnections: () -> Unit,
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
                icon = Icons.Outlined.SmartToy,
                title = "Agent Blueprint Mode",
                message = "Author reusable system directives, execution modes, and reasoning presets now. Autonomous agent execution and tool pipelines arrive in a future release.",
                actionLabel = "Connections",
                onAction = onNavigateToConnections,
            )
        }

        if (uiState.blueprints.isEmpty()) {
            item {
                EmptyStatePanel(
                    icon = Icons.Outlined.SmartToy,
                    title = "No Agent Blueprints Yet",
                    description = "Design structured agent specifications for single-turn assistants, multi-step workflows, or tool-assisted execution.",
                    primaryActionLabel = "New Blueprint",
                    onPrimaryAction = onNewBlueprint,
                )
            }
        } else {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SectionHeader(
                        title = "Saved Blueprints",
                        trailing = "${uiState.blueprints.size} total",
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(modifier = Modifier.padding(horizontal = 6.dp))
                    PrimaryMonoButton(
                        text = "New",
                        onClick = onNewBlueprint,
                        icon = Icons.Outlined.Add,
                    )
                }
            }

            items(uiState.blueprints, key = { it.id }) { blueprint ->
                AgentBlueprintCard(
                    blueprint = blueprint,
                    onRun = { onRequestExecutionInfo(blueprint) },
                    onEdit = { onEditBlueprint(blueprint) },
                    onDuplicate = { onDuplicateBlueprint(blueprint.id) },
                    onDelete = { onRequestDelete(blueprint) },
                )
            }
        }
    }

    uiState.editor?.let { editor ->
        AgentEditorDialog(
            editor = editor,
            onDismiss = onDismissEditor,
            onUpdate = onUpdateEditor,
            onSave = onSaveEditor,
        )
    }

    uiState.executionBlockedAgent?.let { agent ->
        AlertDialog(
            onDismissRequest = onDismissExecutionInfo,
            containerColor = tokens.cardSurface,
            titleContentColor = tokens.primaryText,
            textContentColor = tokens.secondaryText,
            title = { Text("Execution Planned for Future Release") },
            text = {
                Text(
                    "\"${agent.name}\" is saved as a local blueprint (${agent.executionMode.displayName}). " +
                        "Autonomous multi-step agent execution and tool invocation arrive in a future release. You can test prompts live in Chat using Sypher Cloud or any verified BYOK connection.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDismissExecutionInfo()
                        onNavigateToConnections()
                    },
                ) {
                    Text("Open Connections", color = tokens.primaryText)
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissExecutionInfo) {
                    Text("Close", color = tokens.secondaryText)
                }
            },
        )
    }

    uiState.pendingDeleteAgent?.let { agent ->
        AlertDialog(
            onDismissRequest = onDismissDelete,
            containerColor = tokens.cardSurface,
            titleContentColor = tokens.primaryText,
            textContentColor = tokens.secondaryText,
            title = { Text("Delete Blueprint?") },
            text = {
                Text("Remove \"${agent.name}\" from your local workspace blueprints?")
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
private fun AgentBlueprintCard(
    blueprint: AgentBlueprint,
    onRun: () -> Unit,
    onEdit: () -> Unit,
    onDuplicate: () -> Unit,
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
                    text = blueprint.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = tokens.primaryText,
                )
                Text(
                    text = blueprint.roleSummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.secondaryText,
                )
            }
            StatusPill(text = "Draft", leadingDot = true)
        }

        Spacer(modifier = Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StatusPill(text = blueprint.executionMode.displayName, leadingDot = false)
            StatusPill(text = blueprint.reasoningPreset.displayName, leadingDot = false)
        }

        Spacer(modifier = Modifier.height(10.dp))

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp),
            color = tokens.insetSurface,
            border = BorderStroke(1.dp, tokens.hairline),
        ) {
            Text(
                text = blueprint.systemDirective,
                style = MaterialTheme.typography.bodySmall,
                color = tokens.secondaryText,
                modifier = Modifier.padding(10.dp),
            )
        }

        Spacer(modifier = Modifier.height(12.dp))
        HorizontalDivider(thickness = 1.dp, color = tokens.hairline)
        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedMonoButton(
                text = "Run Check",
                onClick = onRun,
                icon = Icons.Outlined.PlayArrow,
            )
            Row {
                IconButton(onClick = onEdit) {
                    Icon(
                        imageVector = Icons.Outlined.Edit,
                        contentDescription = "Edit ${blueprint.name}",
                        tint = tokens.primaryText,
                    )
                }
                IconButton(onClick = onDuplicate) {
                    Icon(
                        imageVector = Icons.Outlined.ContentCopy,
                        contentDescription = "Duplicate ${blueprint.name}",
                        tint = tokens.primaryText,
                    )
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        imageVector = Icons.Outlined.DeleteOutline,
                        contentDescription = "Delete ${blueprint.name}",
                        tint = tokens.secondaryText,
                    )
                }
            }
        }
    }
}

@Composable
private fun AgentEditorDialog(
    editor: AgentEditorState,
    onDismiss: () -> Unit,
    onUpdate: ((AgentEditorState) -> AgentEditorState) -> Unit,
    onSave: () -> Unit,
) {
    val tokens = LocalSypherTokens.current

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
                    text = if (editor.editingId == null) "New Agent Blueprint" else "Edit Agent Blueprint",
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

                OutlinedTextField(
                    value = editor.name,
                    onValueChange = { value -> onUpdate { it.copy(name = value) } },
                    label = { Text("Blueprint Name") },
                    placeholder = { Text("e.g., Code Reviewer") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = monoFieldColors(),
                )

                OutlinedTextField(
                    value = editor.roleSummary,
                    onValueChange = { value -> onUpdate { it.copy(roleSummary = value) } },
                    label = { Text("Role Summary") },
                    placeholder = { Text("Concise description of scope") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = monoFieldColors(),
                )

                OutlinedTextField(
                    value = editor.systemDirective,
                    onValueChange = { value -> onUpdate { it.copy(systemDirective = value) } },
                    label = { Text("System Directive") },
                    placeholder = { Text("Define constraints, verification rules, and output structure...") },
                    minLines = 3,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = monoFieldColors(),
                )

                Text(
                    text = "Execution Mode",
                    style = MaterialTheme.typography.labelLarge,
                    color = tokens.primaryText,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AgentExecutionMode.entries.forEach { mode ->
                        val selected = editor.executionMode == mode
                        FilterChip(
                            selected = selected,
                            onClick = { onUpdate { it.copy(executionMode = mode) } },
                            label = { Text(mode.displayName, style = MaterialTheme.typography.labelMedium) },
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

                Text(
                    text = "Reasoning Preset",
                    style = MaterialTheme.typography.labelLarge,
                    color = tokens.primaryText,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ReasoningPreset.entries.forEach { preset ->
                        val selected = editor.reasoningPreset == preset
                        FilterChip(
                            selected = selected,
                            onClick = { onUpdate { it.copy(reasoningPreset = preset) } },
                            label = { Text(preset.displayName, style = MaterialTheme.typography.labelMedium) },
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
