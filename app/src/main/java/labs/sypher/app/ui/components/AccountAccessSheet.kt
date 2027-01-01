package labs.sypher.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch
import labs.sypher.app.domain.model.CloudAuthResult
import labs.sypher.app.domain.model.CloudAuthState
import labs.sypher.app.domain.model.CloudCatalogState
import labs.sypher.app.domain.model.CloudEndpointInfo
import labs.sypher.app.domain.model.GuestTransferOffer
import labs.sypher.app.ui.theme.LocalSypherTokens
import labs.sypher.app.ui.theme.MonoCodeStyle

@Composable
fun AccountAccessDialog(
    authState: CloudAuthState,
    endpointInfo: CloudEndpointInfo,
    initialModeCreateAccount: Boolean = false,
    onContinueAsGuest: suspend () -> Unit,
    onSignIn: suspend (String, String) -> CloudAuthResult,
    onRegister: suspend (String, String) -> CloudAuthResult,
    onSignOut: suspend () -> Unit,
    onSaveCloudEndpoint: suspend (String?) -> Result<Unit>,
    onDismiss: () -> Unit,
    cloudCatalogState: CloudCatalogState = CloudCatalogState.Unconfigured,
    onRetryCloudCatalog: () -> Unit = {},
) {
    val tokens = LocalSypherTokens.current
    val scope = rememberCoroutineScope()

    var createMode by rememberSaveable(initialModeCreateAccount) { mutableStateOf(initialModeCreateAccount) }
    var username by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var showPassword by rememberSaveable { mutableStateOf(false) }
    var authError by remember { mutableStateOf<String?>(null) }
    var isBusy by remember { mutableStateOf(false) }

    var showEndpointSection by rememberSaveable { mutableStateOf(!endpointInfo.isConfigured) }
    var endpointInput by rememberSaveable(endpointInfo.effectiveUrl) {
        mutableStateOf(endpointInfo.overrideUrl ?: endpointInfo.effectiveUrl.orEmpty())
    }
    var endpointStatus by remember { mutableStateOf<String?>(null) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp),
            shape = RoundedCornerShape(18.dp),
            color = tokens.cardSurface,
            border = androidx.compose.foundation.BorderStroke(1.dp, tokens.hairline),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.AccountCircle,
                            contentDescription = null,
                            tint = tokens.primaryText,
                        )
                        Text(
                            text = "Sypher Cloud Account",
                            style = MaterialTheme.typography.titleMedium,
                            color = tokens.primaryText,
                        )
                    }
                    StatusPill(
                        text = when (authState) {
                            is CloudAuthState.SignedIn -> "@${authState.username}"
                            is CloudAuthState.Guest -> "Guest"
                        },
                        inverted = authState is CloudAuthState.SignedIn,
                        leadingDot = false,
                    )
                }

                authState.statusNotice?.let { notice ->
                    SypherInsetPanel {
                        Text(
                            text = "Session Notice",
                            style = MaterialTheme.typography.labelMedium,
                            color = tokens.primaryText,
                        )
                        Text(
                            text = notice,
                            style = MaterialTheme.typography.bodySmall,
                            color = tokens.secondaryText,
                        )
                    }
                }

                when (authState) {
                    is CloudAuthState.SignedIn -> {
                        Text(
                            text = "Signed in as @${authState.username}. Conversations created in Sypher Cloud are saved to your account and synced across devices.",
                            style = MaterialTheme.typography.bodySmall,
                            color = tokens.secondaryText,
                        )
                        authState.quota?.let { quota ->
                            SypherInsetPanel {
                                Text(
                                    text = "Daily Quota (${quota.dayUtc.ifBlank { "Today" }})",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = tokens.primaryText,
                                )
                                Text(
                                    text = "${quota.requestsUsedToday}/${quota.requestsLimitToday} requests · ${quota.tokensUsedToday}/${quota.tokensLimitToday} tokens · ${quota.rpmLimit} req/min",
                                    style = MonoCodeStyle,
                                    color = tokens.secondaryText,
                                )
                            }
                        }

                        OutlinedMonoButton(
                            text = "Sign Out",
                            onClick = {
                                if (!isBusy) {
                                    isBusy = true
                                    scope.launch {
                                        onSignOut()
                                        isBusy = false
                                        onDismiss()
                                    }
                                }
                            },
                            icon = Icons.AutoMirrored.Outlined.Logout,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    is CloudAuthState.Guest -> {
                        Text(
                            text = "You can chat right away in Guest Mode with temporary sessions, or sign in / create an account to persist conversations across sessions and devices.",
                            style = MaterialTheme.typography.bodySmall,
                            color = tokens.secondaryText,
                        )

                        authState.quota?.let { quota ->
                            SypherInsetPanel {
                                Text(
                                    text = "Guest Quota (${quota.dayUtc.ifBlank { "Today" }})",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = tokens.primaryText,
                                )
                                Text(
                                    text = "${quota.requestsUsedToday}/${quota.requestsLimitToday} requests · ${quota.tokensUsedToday}/${quota.tokensLimitToday} tokens · ${quota.rpmLimit} req/min",
                                    style = MonoCodeStyle,
                                    color = tokens.secondaryText,
                                )
                            }
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = !createMode,
                                onClick = {
                                    createMode = false
                                    authError = null
                                },
                                label = { Text("Sign In") },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = tokens.invertedBg,
                                    selectedLabelColor = tokens.invertedFg,
                                    containerColor = tokens.insetSurface,
                                    labelColor = tokens.secondaryText,
                                ),
                            )
                            FilterChip(
                                selected = createMode,
                                onClick = {
                                    createMode = true
                                    authError = null
                                },
                                label = { Text("Create Account") },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = tokens.invertedBg,
                                    selectedLabelColor = tokens.invertedFg,
                                    containerColor = tokens.insetSurface,
                                    labelColor = tokens.secondaryText,
                                ),
                            )
                        }

                        val fieldColors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = tokens.primaryText,
                            unfocusedBorderColor = tokens.hairline,
                            focusedTextColor = tokens.primaryText,
                            unfocusedTextColor = tokens.primaryText,
                            focusedLabelColor = tokens.primaryText,
                            unfocusedLabelColor = tokens.secondaryText,
                            cursorColor = tokens.primaryText,
                        )

                        OutlinedTextField(
                            value = username,
                            onValueChange = {
                                username = it
                                authError = null
                            },
                            label = { Text("Username") },
                            placeholder = { Text("e.g. alex_dev") },
                            singleLine = true,
                            colors = fieldColors,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        OutlinedTextField(
                            value = password,
                            onValueChange = {
                                password = it
                                authError = null
                            },
                            label = { Text("Password") },
                            placeholder = { Text("Minimum 8 characters") },
                            singleLine = true,
                            visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            trailingIcon = {
                                IconButton(onClick = { showPassword = !showPassword }) {
                                    Icon(
                                        imageVector = if (showPassword) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                        contentDescription = if (showPassword) "Hide password" else "Show password",
                                        tint = tokens.secondaryText,
                                    )
                                }
                            },
                            colors = fieldColors,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        authError?.let { err ->
                            Text(
                                text = err,
                                style = MaterialTheme.typography.bodySmall,
                                color = tokens.primaryText,
                            )
                        }

                        PrimaryMonoButton(
                            text = if (isBusy) {
                                "Working..."
                            } else if (createMode) {
                                "Create Cloud Account"
                            } else {
                                "Sign In to Cloud"
                            },
                            enabled = !isBusy && endpointInfo.isConfigured,
                            onClick = {
                                isBusy = true
                                authError = null
                                scope.launch {
                                    val result = if (createMode) {
                                        onRegister(username, password)
                                    } else {
                                        onSignIn(username, password)
                                    }
                                    isBusy = false
                                    when (result) {
                                        CloudAuthResult.Success -> onDismiss()
                                        is CloudAuthResult.Failure -> authError = result.message
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )

                        OutlinedMonoButton(
                            text = "Continue as Guest",
                            enabled = !isBusy,
                            onClick = {
                                isBusy = true
                                scope.launch {
                                    onContinueAsGuest()
                                    isBusy = false
                                    onDismiss()
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                HorizontalDivider(thickness = 1.dp, color = tokens.hairline)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Cloud,
                            contentDescription = null,
                            tint = tokens.secondaryText,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = when {
                                !endpointInfo.isConfigured -> "Gateway Not Configured"
                                cloudCatalogState is CloudCatalogState.Loading -> "Connecting to Gateway..."
                                cloudCatalogState is CloudCatalogState.Ready ->
                                    "Gateway Reachable · ${cloudCatalogState.models.size} model(s)"
                                cloudCatalogState is CloudCatalogState.Empty -> "Gateway Reachable · 0 Models"
                                cloudCatalogState is CloudCatalogState.Error ->
                                    if (cloudCatalogState.isOffline) "Gateway Offline" else "Gateway Unreachable"
                                else -> "Gateway Configured"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = tokens.primaryText,
                        )
                    }
                    TextButton(onClick = { showEndpointSection = !showEndpointSection }) {
                        Text(
                            text = if (showEndpointSection) "Hide URL" else "Configure URL",
                            style = MaterialTheme.typography.labelMedium,
                            color = tokens.secondaryText,
                        )
                    }
                }

                if (endpointInfo.isConfigured && cloudCatalogState is CloudCatalogState.Error) {
                    SypherInsetPanel {
                        Text(
                            text = cloudCatalogState.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = tokens.secondaryText,
                        )
                        TextButton(
                            onClick = onRetryCloudCatalog,
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
                        ) {
                            Text(
                                text = "Retry Connection",
                                style = MaterialTheme.typography.labelMedium,
                                color = tokens.primaryText,
                            )
                        }
                    }
                } else if (endpointInfo.isConfigured && cloudCatalogState is CloudCatalogState.Empty) {
                    Text(
                        text = cloudCatalogState.reason,
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.secondaryText,
                    )
                }

                if (showEndpointSection) {
                    Text(
                        text = if (endpointInfo.buildConfiguredUrl == null) {
                            "This build has no default SYPHER_CLOUD_BASE_URL. Enter your deployed HTTPS Sypher Cloud URL (or http://10.0.2.2:8787 for Android Emulator local backend), or use BYOK Connections."
                        } else {
                            "Build gateway: ${endpointInfo.buildConfiguredUrl}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.secondaryText,
                    )

                    OutlinedTextField(
                        value = endpointInput,
                        onValueChange = {
                            endpointInput = it
                            endpointStatus = null
                        },
                        label = { Text("Sypher Cloud Gateway URL") },
                        placeholder = { Text("https://cloud.example.com") },
                        singleLine = true,
                        textStyle = MonoCodeStyle,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = tokens.primaryText,
                            unfocusedBorderColor = tokens.hairline,
                            focusedTextColor = tokens.primaryText,
                            unfocusedTextColor = tokens.primaryText,
                            focusedLabelColor = tokens.primaryText,
                            unfocusedLabelColor = tokens.secondaryText,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    endpointStatus?.let { status ->
                        Text(
                            text = status,
                            style = MaterialTheme.typography.bodySmall,
                            color = tokens.primaryText,
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedMonoButton(
                            text = "Save URL",
                            onClick = {
                                scope.launch {
                                    val cleanInput = endpointInput.trim()
                                    if (cleanInput.isEmpty()) {
                                        if (endpointInfo.overrideUrl != null) {
                                            onSaveCloudEndpoint(null)
                                            endpointInput = endpointInfo.buildConfiguredUrl.orEmpty()
                                            endpointStatus = if (endpointInfo.buildConfiguredUrl != null) {
                                                "Cleared custom URL; using build gateway."
                                            } else {
                                                "Cleared custom Sypher Cloud URL."
                                            }
                                        } else {
                                            endpointStatus =
                                                "Enter an https:// Sypher Cloud URL (or http://10.0.2.2:8787 for Android Emulator)."
                                        }
                                    } else {
                                        val res = onSaveCloudEndpoint(cleanInput)
                                        endpointStatus = res.fold(
                                            onSuccess = {
                                                endpointInput = cleanInput.trimEnd('/')
                                                "Sypher Cloud URL saved."
                                            },
                                            onFailure = { it.message ?: "Invalid Sypher Cloud URL." },
                                        )
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                        if (endpointInfo.overrideUrl != null) {
                            OutlinedMonoButton(
                                text = "Reset",
                                onClick = {
                                    scope.launch {
                                        onSaveCloudEndpoint(null)
                                        endpointInput = endpointInfo.buildConfiguredUrl.orEmpty()
                                        endpointStatus = "Reset to build default."
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(2.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("Close", color = tokens.secondaryText)
                    }
                }
            }
        }
    }
}

@Composable
fun GuestTransferDialog(
    offer: GuestTransferOffer,
    transferError: String?,
    isTransferring: Boolean,
    onApprove: () -> Unit,
    onDecline: () -> Unit,
) {
    val tokens = LocalSypherTokens.current

    AlertDialog(
        onDismissRequest = { if (!isTransferring) onDecline() },
        containerColor = tokens.cardSurface,
        titleContentColor = tokens.primaryText,
        textContentColor = tokens.secondaryText,
        title = { Text("Save Current Guest Conversation?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "You signed in as @${offer.targetUsername}. Would you like to save your ${offer.messages.size} temporary guest message(s) into your account history?",
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (transferError != null) {
                    Text(
                        text = "Transfer failed: $transferError. Your guest messages are still intact — you can retry or discard them.",
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.primaryText,
                    )
                }
                if (isTransferring) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = tokens.primaryText,
                        )
                        Text("Saving conversation...", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !isTransferring,
                onClick = onApprove,
            ) {
                Text(
                    text = if (transferError != null) "Retry Save" else "Save to Account",
                    color = tokens.primaryText,
                )
            }
        },
        dismissButton = {
            TextButton(
                enabled = !isTransferring,
                onClick = onDecline,
            ) {
                Text("Discard Guest Chat", color = tokens.secondaryText)
            }
        },
    )
}
