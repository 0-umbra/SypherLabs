package labs.sypher.app.ui.screens.discover

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Clear
import androidx.compose.material.icons.outlined.Explore
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import labs.sypher.app.domain.model.DiscoveryCategory
import labs.sypher.app.domain.model.ModelCatalogState
import labs.sypher.app.ui.components.EmptyStatePanel
import labs.sypher.app.ui.components.SectionHeader
import labs.sypher.app.ui.components.StatusPill
import labs.sypher.app.ui.components.SypherCard
import labs.sypher.app.ui.theme.LocalSypherSpacing
import labs.sypher.app.ui.theme.LocalSypherTokens

@Composable
fun DiscoverScreen(
    uiState: DiscoverUiState,
    onQueryChange: (String) -> Unit,
    onCategorySelected: (DiscoveryCategory) -> Unit,
    onRefresh: () -> Unit,
    onNavigateToConnections: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalSypherTokens.current
    val spacing = LocalSypherSpacing.current

    Column(
        modifier = modifier.fillMaxSize(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = spacing.screenHorizontal, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedTextField(
                value = uiState.query,
                onValueChange = onQueryChange,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                placeholder = {
                    Text(
                        text = "Filter planned catalogue sources...",
                        style = MaterialTheme.typography.bodyMedium,
                        color = tokens.subtleText,
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Outlined.Search,
                        contentDescription = null,
                        tint = tokens.secondaryText,
                    )
                },
                trailingIcon = {
                    if (uiState.query.isNotEmpty()) {
                        IconButton(onClick = { onQueryChange("") }) {
                            Icon(
                                imageVector = Icons.Outlined.Clear,
                                contentDescription = "Clear search query",
                                tint = tokens.secondaryText,
                            )
                        }
                    }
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

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DiscoveryCategory.entries.forEach { category ->
                    val selected = uiState.selectedCategory == category
                    FilterChip(
                        selected = selected,
                        onClick = { onCategorySelected(category) },
                        label = {
                            Text(
                                text = category.label,
                                style = MaterialTheme.typography.labelMedium,
                            )
                        },
                        shape = RoundedCornerShape(999.dp),
                        border = BorderStroke(
                            width = 1.dp,
                            color = if (selected) tokens.invertedBg else tokens.hairline,
                        ),
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = tokens.cardSurface,
                            labelColor = tokens.secondaryText,
                            selectedContainerColor = tokens.invertedBg,
                            selectedLabelColor = tokens.invertedFg,
                        ),
                    )
                }
            }
        }

        when (val catalog = uiState.catalogState) {
            ModelCatalogState.Loading -> {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator(
                            color = tokens.primaryText,
                            trackColor = tokens.hairline,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(28.dp),
                        )
                        Text(
                            text = "Checking catalogue integration status...",
                            style = MaterialTheme.typography.bodySmall,
                            color = tokens.secondaryText,
                        )
                    }
                }
            }

            is ModelCatalogState.Empty -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        horizontal = spacing.screenHorizontal,
                        vertical = 8.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(spacing.itemGap),
                ) {
                    item {
                        EmptyStatePanel(
                            icon = Icons.Outlined.Search,
                            title = "No Matching Catalogue Entries",
                            description = catalog.reason,
                            primaryActionLabel = "Clear Filter",
                            onPrimaryAction = {
                                onQueryChange("")
                                onCategorySelected(DiscoveryCategory.ALL)
                            },
                            secondaryActionLabel = "Connections",
                            onSecondaryAction = onNavigateToConnections,
                        )
                    }
                }
            }

            is ModelCatalogState.Unconfigured -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        horizontal = spacing.screenHorizontal,
                        vertical = 8.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(spacing.itemGap),
                ) {
                    item {
                        EmptyStatePanel(
                            icon = Icons.Outlined.Explore,
                            title = "Model Catalogue Coming Next",
                            description = "${catalog.reason}\n\nSypher Labs does not list fabricated model cards before real provider endpoints are wired.",
                            primaryActionLabel = "Connections",
                            onPrimaryAction = onNavigateToConnections,
                            secondaryActionLabel = "Recheck Sync",
                            onSecondaryAction = onRefresh,
                        )
                    }

                    if (catalog.plannedSources.isNotEmpty()) {
                        item {
                            SectionHeader(
                                title = "Planned Catalogue Sources",
                                trailing = "${catalog.plannedSources.size} adapters",
                                modifier = Modifier.padding(top = 8.dp),
                            )
                        }

                        items(
                            items = catalog.plannedSources,
                            key = { it.id },
                        ) { source ->
                            SypherCard {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = source.title,
                                        style = MaterialTheme.typography.titleMedium,
                                        color = tokens.primaryText,
                                        modifier = Modifier.weight(1f),
                                    )
                                    StatusPill(
                                        text = source.readinessLabel,
                                        leadingDot = false,
                                    )
                                }
                                Text(
                                    text = source.mechanism,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = tokens.secondaryText,
                                    modifier = Modifier.padding(top = 6.dp),
                                )
                            }
                        }
                    }
                }
            }

            is ModelCatalogState.Ready -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        horizontal = spacing.screenHorizontal,
                        vertical = 8.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(spacing.itemGap),
                ) {
                    items(catalog.models, key = { it.id }) { model ->
                        SypherCard {
                            Text(
                                text = model.displayName,
                                style = MaterialTheme.typography.titleMedium,
                                color = tokens.primaryText,
                            )
                        }
                    }
                }
            }

            is ModelCatalogState.Error -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        horizontal = spacing.screenHorizontal,
                        vertical = 8.dp,
                    ),
                ) {
                    item {
                        EmptyStatePanel(
                            icon = Icons.Outlined.Refresh,
                            title = "Catalogue Check Failed",
                            description = catalog.message,
                            primaryActionLabel = "Retry",
                            onPrimaryAction = onRefresh,
                        )
                    }
                }
            }
        }
    }
}
