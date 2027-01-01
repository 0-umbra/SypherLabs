package labs.sypher.app.ui

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import labs.sypher.app.data.oauth.OAuthAuthorizationState
import labs.sypher.app.domain.gateway.CredentialVaultPosture
import labs.sypher.app.domain.model.ActiveChatSelection
import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.AvailabilityState
import labs.sypher.app.domain.model.BillingConfidence
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.BillingTier
import labs.sypher.app.domain.model.ChatMessage
import labs.sypher.app.domain.model.ChatMessageStatus
import labs.sypher.app.domain.model.ChatRole
import labs.sypher.app.domain.model.ConnectionStatus
import labs.sypher.app.domain.model.CredentialStorageState
import labs.sypher.app.domain.model.DiscoveryCategory
import labs.sypher.app.domain.model.FreeProviderPreset
import labs.sypher.app.domain.model.FreeProviderPresetId
import labs.sypher.app.domain.model.ModelCatalogState
import labs.sypher.app.domain.model.ModelDescriptor
import labs.sypher.app.domain.model.OAuthConnectionMetadata
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderKind
import labs.sypher.app.domain.model.UserPreferences
import labs.sypher.app.ui.screens.chat.ChatScreen
import labs.sypher.app.ui.screens.chat.ChatUiState
import labs.sypher.app.ui.screens.connections.ConnectionsScreen
import labs.sypher.app.ui.screens.connections.ConnectionsUiState
import labs.sypher.app.ui.screens.discover.DiscoverScreen
import labs.sypher.app.ui.screens.discover.DiscoverUiState
import labs.sypher.app.ui.screens.settings.SettingsScreen
import labs.sypher.app.ui.screens.settings.SettingsUiState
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
class Phase7BFreePresetsAndOAuthUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val testPosture = CredentialVaultPosture(
        isKeystoreEnabled = true,
        summary = "Credentials are encrypted with Android Keystore AES-256-GCM before storage.",
        guarantees = emptyList(),
    )

    @Test
    fun connectionsScreen_exposesFreePresetsAndPollinationsOAuthFlow() {
        var selectedPreset: FreeProviderPreset? = null
        var oauthLaunched = false

        composeRule.setContent {
            SypherTheme {
                ConnectionsScreen(
                    uiState = ConnectionsUiState(
                        connections = emptyList(),
                        descriptors = emptyList(),
                        vaultPosture = testPosture,
                    ),
                    onNewConnection = {},
                    onEditConnection = {},
                    onDismissEditor = {},
                    onUpdateEditor = {},
                    onSelectKind = {},
                    onFillExampleUrl = {},
                    onSaveEditor = {},
                    onProbeConnection = {},
                    onSetActiveConnection = {},
                    onClearStoredCredential = {},
                    onRequestDelete = {},
                    onDismissDelete = {},
                    onConfirmDelete = {},
                    onDismissNotice = {},
                    onSelectFreePreset = { selectedPreset = it },
                    onStartPollinationsOAuth = { oauthLaunched = true },
                )
            }
        }

        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Free & OAuth Presets"))
        composeRule.onNodeWithText("Free & OAuth Presets").assertIsDisplayed()
        composeRule.onNodeWithText("OpenRouter Free").performScrollTo().performClick()
        assertEquals(FreeProviderPresetId.OPENROUTER_FREE, selectedPreset?.id)

        composeRule.onNodeWithText("Pollinations OAuth").performScrollTo().performClick()
        assertTrue(oauthLaunched)
    }

    @Test
    fun connectionsScreen_displaysExpiredOAuthReauthorizeAndPendingDeviceBanner() {
        var reauthorizedProfile: ProviderConnectionProfile? = null
        var openedVerificationUrl: String? = null
        var cancelledOAuth = false

        val expiredProfile = ProviderConnectionProfile(
            id = "conn-poll",
            displayName = "Pollinations (OAuth BYOP)",
            kind = ProviderKind.OPENAI_COMPATIBLE,
            baseUrl = "https://gen.pollinations.ai/v1",
            authScheme = AuthScheme.OAUTH_PKCE_KEYSTORE,
            credentialAlias = "keystore:conn-poll",
            credentialState = CredentialStorageState.KEYSTORE_SEALED,
            status = ConnectionStatus.VERIFIED,
            notes = "",
            createdAtEpochMs = 1L,
            presetId = FreeProviderPresetId.POLLINATIONS_BYOP.wireId,
            billingMode = BillingMode.ALLOW_PAID,
            billingTier = BillingTier.UNKNOWN,
            billingConfidence = BillingConfidence.USER_AUTHORIZED_BYOP,
            oauthMetadata = OAuthConnectionMetadata(
                providerId = "pollinations",
                username = "pollen_user",
                issuedAtEpochMs = 1L,
                expiresAtEpochMs = 2L,
                supportsRefresh = false,
            ),
        )

        composeRule.setContent {
            SypherTheme {
                ConnectionsScreen(
                    uiState = ConnectionsUiState(
                        connections = listOf(expiredProfile),
                        descriptors = emptyList(),
                        vaultPosture = testPosture,
                        oauthState = OAuthAuthorizationState.AwaitingDeviceApproval(
                            userCode = "WXYZ-1234",
                            verificationUri = "https://enter.pollinations.ai/device",
                            verificationUriComplete = "https://enter.pollinations.ai/device?user_code=WXYZ-1234",
                            displayName = "Pollinations (OAuth BYOP)",
                            pollIntervalSeconds = 10L,
                            expiresAtEpochMs = 999_999L,
                        ),
                    ),
                    onNewConnection = {},
                    onEditConnection = {},
                    onDismissEditor = {},
                    onUpdateEditor = {},
                    onSelectKind = {},
                    onFillExampleUrl = {},
                    onSaveEditor = {},
                    onProbeConnection = {},
                    onSetActiveConnection = {},
                    onClearStoredCredential = {},
                    onRequestDelete = {},
                    onDismissDelete = {},
                    onConfirmDelete = {},
                    onDismissNotice = {},
                    onStartPollinationsOAuth = { reauthorizedProfile = it },
                    onOpenVerificationUrl = { openedVerificationUrl = it },
                    onCancelOAuth = { cancelledOAuth = true },
                )
            }
        }

        composeRule.onNodeWithText("Pollinations OAuth Pending").assertIsDisplayed()
        composeRule.onNodeWithText("Code: WXYZ-1234").assertIsDisplayed()
        composeRule.onNodeWithText("Pollen BYOP · Paid Balance").assertIsDisplayed()
        composeRule.onNodeWithText("Auth Expired").assertIsDisplayed()
        composeRule.onNodeWithText("Open Browser").performClick()
        assertEquals(
            "https://enter.pollinations.ai/device?user_code=WXYZ-1234",
            openedVerificationUrl,
        )
        composeRule.onNodeWithText("Re-authorize OAuth").performScrollTo().performClick()
        assertEquals("conn-poll", reauthorizedProfile?.id)

        composeRule.onNodeWithText("Cancel").performClick()
        assertTrue(cancelledOAuth)
    }

    @Test
    fun discoverScreen_showsTruthfulBillingConfidenceAndAvailabilityBadges() {
        val openRouterFree = ModelDescriptor(
            id = "meta-llama/llama-3.3-70b-instruct:free",
            displayName = "Llama 3.3 70B Free",
            sourceConnectionId = ModelDescriptor.SYPHER_CLOUD_CONNECTION_ID,
            sourceConnectionName = "Sypher Cloud",
            category = DiscoveryCategory.SYPHER_CLOUD,
            isManagedCloud = true,
            billingTier = BillingTier.FREE,
            billingConfidence = BillingConfidence.VERIFIED_ZERO_PRICE,
            availabilityState = AvailabilityState.AVAILABLE,
        )
        val groqCooling = ModelDescriptor(
            id = "llama-3.3-70b-versatile",
            displayName = "Llama 3.3 70B (Groq)",
            sourceConnectionId = "conn-groq",
            sourceConnectionName = "Groq Free",
            category = DiscoveryCategory.CLOUD,
            billingTier = BillingTier.FREE,
            billingConfidence = BillingConfidence.OPERATOR_ASSERTED_FREE,
            availabilityState = AvailabilityState.COOLDOWN,
        )
        val pollByop = ModelDescriptor(
            id = "openai",
            displayName = "OpenAI (Pollinations)",
            sourceConnectionId = "conn-poll",
            sourceConnectionName = "Pollinations",
            category = DiscoveryCategory.CLOUD,
            billingTier = BillingTier.UNKNOWN,
            billingConfidence = BillingConfidence.USER_AUTHORIZED_BYOP,
            availabilityState = AvailabilityState.AVAILABLE,
        )

        composeRule.setContent {
            SypherTheme {
                DiscoverScreen(
                    uiState = DiscoverUiState(
                        catalogState = ModelCatalogState.Ready(listOf(openRouterFree, groqCooling, pollByop)),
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

        composeRule.onNodeWithText("Free · $0.00").assertIsDisplayed()
        composeRule.onNodeWithText("Free · Asserted").assertIsDisplayed()
        composeRule.onNodeWithText("Pollen BYOP").assertIsDisplayed()
        composeRule.onNodeWithText("Cooling down").assertIsDisplayed()
    }

    @Test
    fun chatScreen_showsRoutingSourceAndFallbackMetadataOnAssistantTurn() {
        val cloudModel = ModelDescriptor(
            id = "llama-3.3-70b-versatile",
            displayName = "Llama 3.3 70B",
            sourceConnectionId = ModelDescriptor.SYPHER_CLOUD_CONNECTION_ID,
            sourceConnectionName = "Sypher Cloud",
            category = DiscoveryCategory.SYPHER_CLOUD,
            isManagedCloud = true,
        )

        composeRule.setContent {
            SypherTheme {
                ChatScreen(
                    uiState = ChatUiState(
                        activeSelection = ActiveChatSelection.CloudReady(cloudModel, "Guest · Temporary"),
                        messages = listOf(
                            ChatMessage(
                                id = "a-1",
                                role = ChatRole.ASSISTANT,
                                content = "Routed response",
                                status = ChatMessageStatus.COMPLETED,
                                statusLabel = "llama-3.3-70b-versatile · Completed (fallback)",
                                timestampEpochMs = 2L,
                                modelId = "llama-3.3-70b-versatile",
                                sourceId = "groq-free",
                                billingTier = BillingTier.FREE,
                                fallbackUsed = true,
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

        composeRule.onNodeWithText("src:groq-free · free · fallback").assertIsDisplayed()
    }

    @Test
    fun settingsScreen_togglesFreeOnlyBillingGuard() {
        var updatedMode: BillingMode? = null

        composeRule.setContent {
            SypherTheme {
                SettingsScreen(
                    uiState = SettingsUiState(
                        preferences = UserPreferences(defaultBillingMode = BillingMode.FREE_ONLY),
                        vaultPosture = testPosture,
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
                    onSelectDefaultBillingMode = { updatedMode = it },
                )
            }
        }

        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Free-Only Billing Guard"))
        composeRule.onNodeWithText("Free-Only Billing Guard").assertIsDisplayed().performClick()
        assertEquals(BillingMode.ALLOW_PAID, updatedMode)
    }
}
