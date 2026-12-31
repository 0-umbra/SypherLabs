package labs.sypher.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import labs.sypher.app.ui.theme.LocalSypherTokens

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SypherTopBar(
    title: String,
    subtitle: String,
    showBack: Boolean,
    showSettingsAction: Boolean,
    onBackClick: () -> Unit,
    onSettingsClick: () -> Unit,
    modifier: Modifier = Modifier,
    accountChipLabel: String? = null,
    isSignedInAccount: Boolean = false,
    onAccountClick: (() -> Unit)? = null,
) {
    val tokens = LocalSypherTokens.current
    Column(modifier = modifier) {
        TopAppBar(
            windowInsets = WindowInsets.statusBars,
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = tokens.canvas,
                titleContentColor = tokens.primaryText,
                actionIconContentColor = tokens.primaryText,
                navigationIconContentColor = tokens.primaryText,
            ),
            navigationIcon = {
                if (showBack) {
                    IconButton(onClick = onBackClick) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = "Navigate back",
                        )
                    }
                }
            },
            title = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (!showBack) {
                        SypherMark(size = 24.dp, description = null)
                    }
                    Column {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleLarge,
                            color = tokens.primaryText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = tokens.secondaryText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            },
            actions = {
                if (accountChipLabel != null && onAccountClick != null) {
                    Surface(
                        onClick = onAccountClick,
                        shape = RoundedCornerShape(999.dp),
                        color = if (isSignedInAccount) tokens.invertedBg else tokens.insetSurface,
                        border = BorderStroke(
                            1.dp,
                            if (isSignedInAccount) tokens.invertedBg else tokens.hairline,
                        ),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.AccountCircle,
                                contentDescription = "Account access",
                                tint = if (isSignedInAccount) tokens.invertedFg else tokens.primaryText,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text = accountChipLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isSignedInAccount) tokens.invertedFg else tokens.primaryText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                if (showSettingsAction) {
                    IconButton(onClick = onSettingsClick) {
                        Icon(
                            imageVector = Icons.Outlined.Settings,
                            contentDescription = "Open Settings",
                        )
                    }
                }
            },
        )
        HorizontalDivider(thickness = 1.dp, color = tokens.hairline)
    }
}
