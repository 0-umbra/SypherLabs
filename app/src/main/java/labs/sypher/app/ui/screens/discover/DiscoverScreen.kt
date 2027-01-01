package labs.sypher.app.ui.screens.discover

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Clear
import androidx.compose.material.icons.outlined.Explore
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import labs.sypher.app.domain.model.AvailabilityState
import labs.sypher.app.domain.model.BillingConfidence
import labs.sypher.app.domain.model.BillingTier
import labs.sypher.app.domain.model.DiscoveryCategory
import labs.sypher.app.domain.model.ModelCatalogState
import labs.sypher.app.domain.model.ModelDescriptor
import labs.sypher.app.ui.components.EmptyStatePanel
import labs.sypher.app.ui.components.OutlinedMonoButton
import labs.sypher.app.ui.components.PrimaryMonoButton
import labs.sypher.app.ui.components.SectionHeader
import labs.sypher.app.ui.components.StatusPill
import labs.sypher.app.ui.components.SypherCard
import labs.sypher.app.ui.theme.LocalSypherSpacing
import labs.sypher.app.ui.theme.LocalSypherTokens
import labs.sypher.app.ui.theme.MonoCodeStyle

@Composable
fun DiscoverScreen(
    uiState: DiscoverUiState,
    onQueryChange: (String) -> Unit,
    onCategorySelected: (DiscoveryCategory) -> Unit,
    onRefresh: () -> Unit,
    onSelectModel: (ModelDescriptor) -> Unit,
    onNavigateToConnections: () -> Unit,
    onNavigateToChat: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenAccountAccess: () -> Unit = {},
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = uiState.query,
                    onValueChange = onQueryChange,
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    placeholder = {
                        Text(
                            text = "Search discovered models...",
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

                IconButton(onClick = onRefresh) {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = "Refresh model catalogue",
                        tint = tokens.primaryText,
                    )
                }
            }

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
                            text = "Querying provider model catalogues...",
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
                            title = "No Matching Models",
                            description = catalog.reason,
                            primaryActionLabel = if (uiState.query.isNotEmpty() || uiState.selectedCategory != DiscoveryCategory.ALL) {
                                "Clear Filters"
                            } else {
                                "Refresh Models"
                            },
                            onPrimaryAction = {
                                if (uiState.query.isNotEmpty() || uiState.selectedCategory != DiscoveryCategory.ALL) {
                                    onQueryChange("")
                                    onCategorySelected(DiscoveryCategory.ALL)
                                } else {
                                    onRefresh()
                                }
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
                            title = "Connect Sypher Cloud or Verify a BYOK Provider",
                            description = "${catalog.reason}\n\nSypher Labs only displays models returned by real authenticated gateway and provider discovery calls.",
                            primaryActionLabel = "Connections",
                            onPrimaryAction = onNavigateToConnections,
                            secondaryActionLabel = "Sypher Cloud",
                            onSecondaryAction = onOpenAccountAccess,
                        )
                    }

                    if (catalog.plannedSources.isNotEmpty()) {
                        item {
                            SectionHeader(
                                title = "Catalogue Capabilities",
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
                    item {
                        SectionHeader(
                            title = "Discovered Models",
                            trailing = "${catalog.models.size} available",
                        )
                    }

                    items(
                        items = catalog.models,
                        key = { "${it.sourceConnectionId}:${it.id}" },
                    ) { model ->
                        val isActive = uiState.activeModelId == model.id &&
                            (uiState.activeConnectionId == null || uiState.activeConnectionId == model.sourceConnectionId)
                        DiscoveredModelCard(
                            model = model,
                            isActive = isActive,
                            onSelect = { onSelectModel(model) },
                            onOpenChat = {
                                onSelectModel(model)
                                onNavigateToChat()
                            },
                        )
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
                            title = "Catalogue Sync Failed",
                            description = catalog.message,
                            primaryActionLabel = "Retry",
                            onPrimaryAction = onRefresh,
                            secondaryActionLabel = "Connections",
                            onSecondaryAction = onNavigateToConnections,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DiscoveredModelCard(
    model: ModelDescriptor,
    isActive: Boolean,
    onSelect: () -> Unit,
    onOpenChat: () -> Unit,
) {
    val tokens = LocalSypherTokens.current
    SypherCard(onClick = onSelect) {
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
                    text = model.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    color = tokens.primaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = model.id,
                    style = MonoCodeStyle,
                    color = tokens.secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            StatusPill(
                text = if (isActive) "Active" else model.category.label,
                inverted = isActive,
                leadingDot = isActive,
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (model.isManagedCloud) {
                StatusPill(text = "Sypher Cloud", inverted = false, leadingDot = true)
            } else if (model.category == DiscoveryCategory.ON_DEVICE || model.sourceId == "local") {
                StatusPill(text = "On-Device · Offline", leadingDot = true)
            } else if (model.sourceConnectionName.isNotBlank()) {
                StatusPill(text = "BYOK · ${model.sourceConnectionName}", leadingDot = false)
            }
            discoverBillingPill(model)?.let { pill ->
                StatusPill(text = pill, leadingDot = false)
            }
            model.localTrustState?.let { trust ->
                StatusPill(text = trust.label, leadingDot = false)
            }
            discoverAvailabilityPill(model.availabilityState)?.let { pill ->
                StatusPill(text = pill, leadingDot = false)
            }
            model.ownedBy?.let { owner ->
                StatusPill(text = owner, leadingDot = false)
            }
            model.contextWindowTokens?.let { ctx ->
                StatusPill(text = "${ctx / 1000}k ctx", leadingDot = false)
            }
        }

        Spacer(modifier = Modifier.height(10.dp))
        HorizontalDivider(thickness = 1.dp, color = tokens.hairline)
        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (isActive) {
                PrimaryMonoButton(
                    text = "Open in Chat",
                    onClick = onOpenChat,
                    icon = Icons.Outlined.ChatBubbleOutline,
                    modifier = Modifier.weight(1f),
                )
            } else {
                OutlinedMonoButton(
                    text = "Set Active",
                    onClick = onSelect,
                    icon = Icons.Outlined.Check,
                    modifier = Modifier.weight(1f),
                )
                PrimaryMonoButton(
                    text = "Chat",
                    onClick = onOpenChat,
                    icon = Icons.Outlined.ChatBubbleOutline,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

private fun discoverBillingPill(model: ModelDescriptor): String? = when (model.billingConfidence) {
    BillingConfidence.VERIFIED_ZERO_PRICE -> "Free · $0.00"
    BillingConfidence.OPERATOR_ASSERTED_FREE -> "Free · Asserted"
    BillingConfidence.USER_AUTHORIZED_BYOP -> "Pollen BYOP"
    BillingConfidence.PAID_ALLOWED -> "Paid Allowed"
    BillingConfidence.UNKNOWN -> when (model.billingTier) {
        BillingTier.FREE -> "Free"
        BillingTier.PAID -> "Paid"
        BillingTier.MIXED -> "Mixed"
        BillingTier.BLOCKED -> "Blocked"
        BillingTier.UNKNOWN -> null
    }
}

private fun discoverAvailabilityPill(state: AvailabilityState): String? = when (state) {
    AvailabilityState.COOLDOWN -> "Cooling down"
    AvailabilityState.DAILY_EXHAUSTED -> "Daily limit"
    AvailabilityState.EXPIRED_AUTH -> "Auth Expired"
    AvailabilityState.BILLING_BLOCKED -> "Billing Blocked"
    AvailabilityState.UNCONFIGURED -> "Unconfigured"
    AvailabilityState.AVAILABLE,
    AvailabilityState.UNKNOWN,
    -> null
}
