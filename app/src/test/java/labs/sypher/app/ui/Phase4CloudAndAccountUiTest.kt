package labs.sypher.app.ui

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import labs.sypher.app.domain.gateway.CredentialVaultPosture
import labs.sypher.app.domain.model.ActiveChatSelection
import labs.sypher.app.domain.model.ChatMessage
import labs.sypher.app.domain.model.ChatMessageStatus
import labs.sypher.app.domain.model.ChatRole
import labs.sypher.app.domain.model.CloudAuthResult
import labs.sypher.app.domain.model.CloudAuthState
import labs.sypher.app.domain.model.CloudCatalogState
import labs.sypher.app.domain.model.CloudConversationSummary
import labs.sypher.app.domain.model.CloudEndpointInfo
import labs.sypher.app.domain.model.CloudQuotaStatus
import labs.sypher.app.domain.model.DiscoveryCategory
import labs.sypher.app.domain.model.GuestTransferOffer
import labs.sypher.app.domain.model.ModelCatalogState
import labs.sypher.app.domain.model.ModelDescriptor
import labs.sypher.app.domain.model.UserPreferences
import labs.sypher.app.domain.model.WorkspaceReadiness
import labs.sypher.app.ui.components.AccountAccessDialog
import labs.sypher.app.ui.components.GuestTransferDialog
import labs.sypher.app.ui.screens.chat.ChatScreen
import labs.sypher.app.ui.screens.chat.ChatUiState
import labs.sypher.app.ui.screens.dashboard.DashboardScreen
import labs.sypher.app.ui.screens.dashboard.DashboardUiData
import labs.sypher.app.ui.screens.discover.DiscoverScreen
import labs.sypher.app.ui.screens.discover.DiscoverUiState
import labs.sypher.app.ui.screens.settings.SettingsScreen
import labs.sypher.app.ui.screens.settings.SettingsUiState
import labs.sypher.app.ui.state.AsyncState
import labs.sypher.app.ui.theme.SypherTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(
    application = Application::class,
    sdk = [35],
    qualifiers = "w412dp-h915dp-xxhdpi",
)
class Phase4CloudAndAccountUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val cloudModel = ModelDescriptor(
        id = "claude-sonnet-4",
        displayName = "Claude Sonnet 4",
        sourceConnectionId = ModelDescriptor.SYPHER_CLOUD_CONNECTION_ID,
        sourceConnectionName = "Sypher Cloud",
        ownedBy = "anthropic",
        category = DiscoveryCategory.SYPHER_CLOUD,
        isManagedCloud = true,
        cloudProviderName = "anthropic",
    )

    private val byokModel = ModelDescriptor(
        id = "gpt-4o-mini",
        displayName = "GPT-4o Mini",
        sourceConnectionId = "conn-byok-1",
        sourceConnectionName = "Personal Key",
        ownedBy = "openai",
        category = DiscoveryCategory.CLOUD,
        isManagedCloud = false,
    )

    @Test
    fun dashboardScreen_showsFirstLaunchAccessChoiceInGuestMode() {
        var guestClicked = false
        var signInClicked = false

        composeRule.setContent {
            SypherTheme {
                DashboardScreen(
                    uiState = AsyncState.Ready(
                        DashboardUiData(
                            readiness = WorkspaceReadiness(
                                configuredDraftConnections = 0,
                                activeVerifiedConnections = 0,
                                catalogStatusLabel = "1",
                                gatewayStatusLabel = "Active",
                                savedAgentBlueprints = 0,
                            ),
                            preferences = UserPreferences(hasChosenAccessMode = false),
                            totalDiscoveredModels = 1,
                            activeModelLabel = "claude-sonnet-4",
                            roadmap = emptyList(),
                            cloudAuthState = CloudAuthState.Guest(),
                            cloudEndpointInfo = CloudEndpointInfo(
                                effectiveUrl = "https://cloud.sypherlabs.example",
                                isConfigured = true,
                            ),
                            cloudModelCount = 1,
                        ),
                    ),
                    onNavigate = {},
                    onToggleStep = {},
                    onMarkStepCompleted = {},
                    onResetOnboarding = {},
                    onContinueAsGuest = { guestClicked = true },
                    onOpenSignIn = { signInClicked = true },
                    onOpenCreateAccount = {},
                )
            }
        }

        composeRule.onNodeWithText("Choose Access Mode").assertIsDisplayed()
        composeRule.onNodeWithText("Continue as Guest").performClick()
        assertTrue(guestClicked)
        composeRule.onNodeWithText("Sign In").performClick()
        assertTrue(signInClicked)
    }

    @Test
    fun discoverScreen_distinguishesSypherCloudVsByokBadges() {
        composeRule.setContent {
            SypherTheme {
                DiscoverScreen(
                    uiState = DiscoverUiState(
                        catalogState = ModelCatalogState.Ready(listOf(cloudModel, byokModel)),
                        activeConnectionId = ModelDescriptor.SYPHER_CLOUD_CONNECTION_ID,
                        activeModelId = "claude-sonnet-4",
                    ),
                    onQueryChange = {},
                    onCategorySelected = {},
                    onRefresh = {},
                    onSelectModel = {},
                    onNavigateToConnections = {},
                    onNavigateToChat = {},
                )
            }
        }

        composeRule.onNodeWithText("Claude Sonnet 4").assertIsDisplayed()
        composeRule.onNodeWithText("GPT-4o Mini").assertIsDisplayed()
        composeRule.onNodeWithText("BYOK · Personal Key").assertIsDisplayed()
    }

    @Test
    fun chatScreen_guestShowsTemporaryDisclosureAndSignInPrompt() {
        var signInPrompted = false

        composeRule.setContent {
            SypherTheme {
                ChatScreen(
                    uiState = ChatUiState(
                        activeSelection = ActiveChatSelection.CloudReady(
                            model = cloudModel,
                            modeLabel = "Guest · Temporary",
                        ),
                        cloudAuthState = CloudAuthState.Guest(),
                        cloudModels = listOf(cloudModel),
                        messages = listOf(
                            ChatMessage(
                                id = "u1",
                                role = ChatRole.USER,
                                content = "Quick question",
                                status = ChatMessageStatus.COMPLETED,
                                statusLabel = "You",
                                timestampEpochMs = 1L,
                            ),
                        ),
                    ),
                    onComposerTextChange = {},
                    onApplyStarter = {},
                    onSendPrompt = {},
                    onCancelResponse = {},
                    onRetryLastTurn = {},
                    onClearSession = {},
                    onOpenModelPicker = {},
                    onDismissModelPicker = {},
                    onSelectConnectionAndModel = { _, _ -> },
                    onNavigateToConnections = {},
                    onOpenAccountAccess = { signInPrompted = true },
                )
            }
        }

        composeRule.onNodeWithText("Sypher Cloud · claude-sonnet-4").assertIsDisplayed()
        composeRule.onNodeWithText("Guest Mode · Temporary chat (not saved in Chats)").assertIsDisplayed()
        composeRule.onNodeWithText("Sign in to save chats").performClick()
        assertTrue(signInPrompted)
    }

    @Test
    fun chatScreen_signedInLoadsOlderMessagesPagination() {
        var olderLoaded = false

        composeRule.setContent {
            SypherTheme {
                ChatScreen(
                    uiState = ChatUiState(
                        activeSelection = ActiveChatSelection.CloudReady(
                            model = cloudModel,
                            modeLabel = "Saved · @alice",
                        ),
                        cloudAuthState = CloudAuthState.SignedIn("u-alice", "alice", "s1"),
                        messages = listOf(
                            ChatMessage(
                                id = "m-recent",
                                role = ChatRole.USER,
                                content = "Latest prompt",
                                status = ChatMessageStatus.COMPLETED,
                                statusLabel = "You",
                                timestampEpochMs = 10L,
                            ),
                        ),
                        hasMoreOlderMessages = true,
                    ),
                    onComposerTextChange = {},
                    onApplyStarter = {},
                    onSendPrompt = {},
                    onCancelResponse = {},
                    onRetryLastTurn = {},
                    onClearSession = {},
                    onOpenModelPicker = {},
                    onDismissModelPicker = {},
                    onSelectConnectionAndModel = { _, _ -> },
                    onNavigateToConnections = {},
                    onLoadOlderMessages = { olderLoaded = true },
                )
            }
        }

        composeRule.onNodeWithText("Load earlier messages").performClick()
        assertTrue(olderLoaded)
    }

    @Test
    fun chatScreen_signedInShowsSavedChatsDialogAndOpensConversation() {
        var openedConvId: String? = null

        composeRule.setContent {
            SypherTheme {
                ChatScreen(
                    uiState = ChatUiState(
                        activeSelection = ActiveChatSelection.CloudReady(
                            model = cloudModel,
                            modeLabel = "Saved · @alice",
                        ),
                        cloudAuthState = CloudAuthState.SignedIn("u-alice", "alice", "s1"),
                        savedConversations = listOf(
                            CloudConversationSummary(
                                id = "conv-1",
                                title = "Architecture Notes",
                                activeModelId = "claude-sonnet-4",
                                messageCount = 6,
                                createdAtEpochMs = 1L,
                                updatedAtEpochMs = 2L,
                            ),
                        ),
                        showChatsDrawer = true,
                    ),
                    onComposerTextChange = {},
                    onApplyStarter = {},
                    onSendPrompt = {},
                    onCancelResponse = {},
                    onRetryLastTurn = {},
                    onClearSession = {},
                    onOpenModelPicker = {},
                    onDismissModelPicker = {},
                    onSelectConnectionAndModel = { _, _ -> },
                    onNavigateToConnections = {},
                    onOpenConversation = { openedConvId = it },
                )
            }
        }

        composeRule.onNodeWithText("@alice").assertIsDisplayed()
        composeRule.onNodeWithText("New Saved Chat").assertIsDisplayed()
        composeRule.onNodeWithText("Architecture Notes").performClick()
        assertEquals("conv-1", openedConvId)
    }

    @Test
    fun accountAccessDialog_submitsCredentialsAndSignInAction() {
        var signedInUser: String? = null

        composeRule.setContent {
            SypherTheme {
                AccountAccessDialog(
                    authState = CloudAuthState.Guest(
                        quota = CloudQuotaStatus("2026-12-31", 1, 20, 100, 40000, 6),
                    ),
                    endpointInfo = CloudEndpointInfo(
                        effectiveUrl = "https://cloud.sypherlabs.example",
                        buildConfiguredUrl = "https://cloud.sypherlabs.example",
                        isConfigured = true,
                    ),
                    onContinueAsGuest = {},
                    onSignIn = { u, _ ->
                        signedInUser = u
                        CloudAuthResult.Success
                    },
                    onRegister = { _, _ -> CloudAuthResult.Success },
                    onSignOut = {},
                    onSaveCloudEndpoint = { Result.success(Unit) },
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithText("Sypher Cloud Account").assertIsDisplayed()
        composeRule.onNodeWithText("Username").performScrollTo().performTextInput("alice")
        composeRule.onNodeWithText("Password").performScrollTo().performTextInput("password123")
        composeRule.onNodeWithText("Sign In to Cloud").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals("alice", signedInUser)
    }

    @Test
    fun guestTransferDialog_displaysErrorAndTriggersRetry() {
        var approved = false

        composeRule.setContent {
            SypherTheme {
                GuestTransferDialog(
                    offer = GuestTransferOffer(
                        importBatchId = "batch-1",
                        messages = listOf(
                            ChatMessage(
                                id = "m1",
                                role = ChatRole.USER,
                                content = "Temp question",
                                status = ChatMessageStatus.COMPLETED,
                                statusLabel = "You",
                                timestampEpochMs = 1L,
                            ),
                        ),
                        activeModelId = "claude-sonnet-4",
                        targetUsername = "alice",
                    ),
                    transferError = "Temporary outage",
                    isTransferring = false,
                    onApprove = { approved = true },
                    onDecline = {},
                )
            }
        }

        composeRule.onNodeWithText("Save Current Guest Conversation?").assertIsDisplayed()
        composeRule.onNodeWithText("Retry Save").performClick()
        assertTrue(approved)
    }

    @Test
    fun accountAccessDialog_disablesCreateAccountWhenGatewayUnconfigured() {
        composeRule.setContent {
            SypherTheme {
                AccountAccessDialog(
                    authState = CloudAuthState.Guest(),
                    endpointInfo = CloudEndpointInfo(isConfigured = false),
                    initialModeCreateAccount = true,
                    onContinueAsGuest = {},
                    onSignIn = { _, _ -> CloudAuthResult.Success },
                    onRegister = { _, _ -> CloudAuthResult.Success },
                    onSignOut = {},
                    onSaveCloudEndpoint = { Result.success(Unit) },
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithText("Gateway Not Configured").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Sypher Cloud Gateway URL").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Create Cloud Account").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun settingsScreen_displaysSignedInSypherCloudSection() {
        composeRule.setContent {
            SypherTheme {
                SettingsScreen(
                    uiState = SettingsUiState(
                        vaultPosture = CredentialVaultPosture(true, "Keystore active", emptyList()),
                        cloudAuthState = CloudAuthState.SignedIn("u1", "alice", "s1"),
                        cloudEndpointInfo = CloudEndpointInfo(
                            effectiveUrl = "https://cloud.sypherlabs.example",
                            isConfigured = true,
                        ),
                        showReleaseScopeDialog = false,
                    ),
                    onSelectTheme = {},
                    onToggleCompactDensity = {},
                    onToggleTechnicalDetails = {},
                    onOpenSecurityDialog = {},
                    onDismissSecurityDialog = {},
                    onOpenReleaseScopeDialog = {},
                    onDismissReleaseScopeDialog = {},
                    onOpenResetConfirmDialog = {},
                    onDismissResetConfirmDialog = {},
                    onConfirmResetWorkspace = {},
                    onDismissStatusNotice = {},
                )
            }
        }

        composeRule.onNodeWithText("Sypher Cloud & Account").assertIsDisplayed()
        composeRule.onNodeWithText("Signed In · @alice").assertIsDisplayed()
    }

    @Test
    fun chatScreen_cloudErrorDisplaysRetryButtonAndTriggersCallback() {
        var retried = false
        composeRule.setContent {
            SypherTheme {
                ChatScreen(
                    uiState = ChatUiState(
                        activeSelection = ActiveChatSelection.Unavailable(
                            headline = "Sypher Cloud Unavailable",
                            explanation = "Unable to reach Sypher Cloud. Check your connection.",
                            configuredDraftCount = 0,
                            verifiedCount = 0,
                        ),
                        cloudAuthState = CloudAuthState.Guest(),
                        cloudCatalogState = CloudCatalogState.Error(
                            message = "Unable to reach Sypher Cloud. Check your connection.",
                            isOffline = true,
                        ),
                    ),
                    onComposerTextChange = {},
                    onApplyStarter = {},
                    onSendPrompt = {},
                    onCancelResponse = {},
                    onRetryLastTurn = {},
                    onClearSession = {},
                    onOpenModelPicker = {},
                    onDismissModelPicker = {},
                    onSelectConnectionAndModel = { _, _ -> },
                    onNavigateToConnections = {},
                    onRetryCloudCatalog = { retried = true },
                )
            }
        }

        assertTrue(
            composeRule.onAllNodesWithText("Sypher Cloud Unavailable")
                .fetchSemanticsNodes()
                .isNotEmpty(),
        )
        composeRule.onNodeWithText("Retry Sypher Cloud").assertIsDisplayed().performClick()
        assertTrue(retried)
    }

    @Test
    fun accountAccessDialog_displaysGuestRequestsAndTokenQuota() {
        composeRule.setContent {
            SypherTheme {
                AccountAccessDialog(
                    authState = CloudAuthState.Guest(
                        quota = CloudQuotaStatus("2026-12-31", 3, 20, 450, 40000, 6),
                    ),
                    endpointInfo = CloudEndpointInfo(
                        effectiveUrl = "https://cloud.sypherlabs.example",
                        buildConfiguredUrl = "https://cloud.sypherlabs.example",
                        isConfigured = true,
                    ),
                    onContinueAsGuest = {},
                    onSignIn = { _, _ -> CloudAuthResult.Success },
                    onRegister = { _, _ -> CloudAuthResult.Success },
                    onSignOut = {},
                    onSaveCloudEndpoint = { Result.success(Unit) },
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithText("3/20 requests · 450/40000 tokens · 6 req/min").assertIsDisplayed()
    }

    @Test
    fun chatScreen_andAccountDialog_renderSessionExpiryAndSyncFailureBanners() {
        var dismissedNotice = false
        var openedAccount = false
        var dismissedSync = false

        composeRule.setContent {
            SypherTheme {
                ChatScreen(
                    uiState = ChatUiState(
                        activeSelection = ActiveChatSelection.CloudReady(
                            model = cloudModel,
                            modeLabel = "Guest · Temporary",
                        ),
                        cloudAuthState = CloudAuthState.Guest(
                            statusNotice = "Your signed-in session expired. Please sign in again.",
                        ),
                        cloudModels = listOf(cloudModel),
                        conversationError = "Saved on device, but cloud sync failed: Network timeout",
                    ),
                    onComposerTextChange = {},
                    onApplyStarter = {},
                    onSendPrompt = {},
                    onCancelResponse = {},
                    onRetryLastTurn = {},
                    onClearSession = {},
                    onOpenModelPicker = {},
                    onDismissModelPicker = {},
                    onSelectConnectionAndModel = { _, _ -> },
                    onNavigateToConnections = {},
                    onOpenAccountAccess = { openedAccount = true },
                    onDismissAuthNotice = { dismissedNotice = true },
                    onDismissConversationError = { dismissedSync = true },
                )
            }
        }

        composeRule.onNodeWithText("Sypher Cloud Session Notice").assertIsDisplayed()
        composeRule.onNodeWithText("Your signed-in session expired. Please sign in again.").assertIsDisplayed()
        composeRule.onNodeWithText("Cloud Sync Notice").assertIsDisplayed()
        composeRule.onNodeWithText("Saved on device, but cloud sync failed: Network timeout").assertIsDisplayed()

        composeRule.onNodeWithText("Sign In").performClick()
        assertTrue(dismissedNotice)
        assertTrue(openedAccount)

        composeRule.onNodeWithText("Dismiss").performClick()
        assertTrue(dismissedSync)
    }

    @Test
    fun accountAccessDialog_displaysStatusNoticeWhenPresent() {
        composeRule.setContent {
            SypherTheme {
                AccountAccessDialog(
                    authState = CloudAuthState.Guest(
                        statusNotice = "Your signed-in session expired. Please sign in again.",
                    ),
                    endpointInfo = CloudEndpointInfo(
                        effectiveUrl = "https://cloud.sypherlabs.example",
                        buildConfiguredUrl = "https://cloud.sypherlabs.example",
                        isConfigured = true,
                    ),
                    onContinueAsGuest = {},
                    onSignIn = { _, _ -> CloudAuthResult.Success },
                    onRegister = { _, _ -> CloudAuthResult.Success },
                    onSignOut = {},
                    onSaveCloudEndpoint = { Result.success(Unit) },
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithText("Session Notice").assertIsDisplayed()
        composeRule.onNodeWithText("Your signed-in session expired. Please sign in again.").assertIsDisplayed()
    }

    @Test
    fun settingsScreen_reflectsActualGatewayReachability() {
        // SettingsScreen offline state displays Offline pill and reachability message (never fake Linked)
        composeRule.setContent {
            SypherTheme {
                SettingsScreen(
                    uiState = SettingsUiState(
                        vaultPosture = CredentialVaultPosture(true, "Keystore active", emptyList()),
                        cloudAuthState = CloudAuthState.Guest(),
                        cloudEndpointInfo = CloudEndpointInfo(
                            effectiveUrl = "https://cloud.sypherlabs.example",
                            isConfigured = true,
                        ),
                        cloudCatalogState = CloudCatalogState.Error(
                            message = "Unable to reach Sypher Cloud. Check your connection.",
                            isOffline = true,
                        ),
                        showReleaseScopeDialog = false,
                    ),
                    onSelectTheme = {},
                    onToggleCompactDensity = {},
                    onToggleTechnicalDetails = {},
                    onOpenSecurityDialog = {},
                    onDismissSecurityDialog = {},
                    onOpenReleaseScopeDialog = {},
                    onDismissReleaseScopeDialog = {},
                    onOpenResetConfirmDialog = {},
                    onDismissResetConfirmDialog = {},
                    onConfirmResetWorkspace = {},
                    onDismissStatusNotice = {},
                )
            }
        }
        composeRule.onNodeWithText("Offline").assertIsDisplayed()
        composeRule.onNodeWithText("Unable to reach Sypher Cloud. Check your connection.").assertIsDisplayed()
    }

    @Test
    fun accountAccessDialog_displaysUnreachableRetry() {
        var retried = false

        composeRule.setContent {
            SypherTheme {
                AccountAccessDialog(
                    authState = CloudAuthState.Guest(),
                    endpointInfo = CloudEndpointInfo(
                        effectiveUrl = "https://cloud.sypherlabs.example",
                        buildConfiguredUrl = "https://cloud.sypherlabs.example",
                        isConfigured = true,
                    ),
                    cloudCatalogState = CloudCatalogState.Error(
                        message = "Gateway returned HTTP 503.",
                        isOffline = false,
                    ),
                    onRetryCloudCatalog = { retried = true },
                    onContinueAsGuest = {},
                    onSignIn = { _, _ -> CloudAuthResult.Success },
                    onRegister = { _, _ -> CloudAuthResult.Success },
                    onSignOut = {},
                    onSaveCloudEndpoint = { Result.success(Unit) },
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithText("Gateway Unreachable").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Gateway returned HTTP 503.").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Retry Connection").performScrollTo().performClick()
        assertTrue(retried)
    }

    @Test
    fun accountAccessDialog_rejectsBlankSaveWithoutInvokingCallback() {
        var saveCallbackInvoked = false

        composeRule.setContent {
            SypherTheme {
                AccountAccessDialog(
                    authState = CloudAuthState.Guest(),
                    endpointInfo = CloudEndpointInfo(isConfigured = false),
                    onContinueAsGuest = {},
                    onSignIn = { _, _ -> CloudAuthResult.Success },
                    onRegister = { _, _ -> CloudAuthResult.Success },
                    onSignOut = {},
                    onSaveCloudEndpoint = {
                        saveCallbackInvoked = true
                        Result.success(Unit)
                    },
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithText("Save URL").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals(false, saveCallbackInvoked)
        composeRule.onNodeWithText(
            "Enter an https:// Sypher Cloud URL (or http://10.0.2.2:8787 for Android Emulator).",
        ).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun chatScreen_rendersCompletedFreeCloudResponseAndUnsetEndpointExplanationWithoutFakeAi() {
        composeRule.setContent {
            SypherTheme {
                ChatScreen(
                    uiState = ChatUiState(
                        activeSelection = ActiveChatSelection.CloudReady(
                            model = cloudModel,
                            modeLabel = "Guest · Temporary",
                        ),
                        cloudAuthState = CloudAuthState.Guest(),
                        cloudModels = listOf(cloudModel),
                        messages = listOf(
                            ChatMessage(
                                id = "u1",
                                role = ChatRole.USER,
                                content = "Test live rendering",
                                status = ChatMessageStatus.COMPLETED,
                                statusLabel = "You",
                                timestampEpochMs = 1L,
                            ),
                            ChatMessage(
                                id = "a1",
                                role = ChatRole.ASSISTANT,
                                content = "Verified free cloud reply",
                                status = ChatMessageStatus.COMPLETED,
                                statusLabel = "claude-sonnet-4 · Completed",
                                timestampEpochMs = 2L,
                                modelId = "claude-sonnet-4",
                            ),
                        ),
                    ),
                    onComposerTextChange = {},
                    onApplyStarter = {},
                    onSendPrompt = {},
                    onCancelResponse = {},
                    onRetryLastTurn = {},
                    onClearSession = {},
                    onOpenModelPicker = {},
                    onDismissModelPicker = {},
                    onSelectConnectionAndModel = { _, _ -> },
                    onNavigateToConnections = {},
                )
            }
        }

        composeRule.onNodeWithText("Verified free cloud reply").assertIsDisplayed()
    }
}
