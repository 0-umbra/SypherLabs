package labs.sypher.app.ui

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import labs.sypher.app.domain.gateway.CredentialVaultPosture
import labs.sypher.app.domain.model.ActiveChatSelection
import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.ChatMessage
import labs.sypher.app.domain.model.ChatMessageStatus
import labs.sypher.app.domain.model.ChatRole
import labs.sypher.app.domain.model.ConnectionStatus
import labs.sypher.app.domain.model.CredentialStorageState
import labs.sypher.app.domain.model.LastProbeInfo
import labs.sypher.app.domain.model.ModelDescriptor
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderKind
import labs.sypher.app.ui.screens.chat.ChatScreen
import labs.sypher.app.ui.screens.chat.ChatUiState
import labs.sypher.app.ui.screens.connections.ConnectionEditorState
import labs.sypher.app.ui.screens.connections.ConnectionsScreen
import labs.sypher.app.ui.screens.connections.ConnectionsUiState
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
class Phase2UiSmokeTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val testPosture = CredentialVaultPosture(
        isKeystoreEnabled = true,
        summary = "Credentials are encrypted with Android Keystore AES-256-GCM before storage.",
        guarantees = emptyList(),
    )

    private val verifiedProfile = ProviderConnectionProfile(
        id = "conn-1",
        displayName = "Sypher Gateway",
        kind = ProviderKind.OPENAI_COMPATIBLE,
        baseUrl = "https://api.example.com/v1",
        authScheme = AuthScheme.CUSTOM_HEADER_KEYSTORE,
        customHeaderName = "x-api-key",
        credentialAlias = "keystore:conn-1",
        credentialState = CredentialStorageState.KEYSTORE_SEALED,
        status = ConnectionStatus.VERIFIED,
        notes = "",
        createdAtEpochMs = 1L,
        lastProbeInfo = LastProbeInfo(
            probedAtEpochMs = 2L,
            succeeded = true,
            latencyMs = 35L,
            discoveredModelCount = 1,
            summary = "Verified (35 ms) · 1 model discovered",
        ),
        discoveredModels = listOf(
            ModelDescriptor(
                id = "gpt-4o-mini",
                displayName = "gpt-4o-mini",
                sourceConnectionId = "conn-1",
                sourceConnectionName = "Sypher Gateway",
            ),
        ),
    )

    private val readyModel = verifiedProfile.discoveredModels.single()

    @Test
    fun connectionsScreen_displaysVerifiedProfileAndTriggersTestConnection() {
        var probedId: String? = null

        composeRule.setContent {
            SypherTheme {
                ConnectionsScreen(
                    uiState = ConnectionsUiState(
                        connections = listOf(verifiedProfile),
                        descriptors = emptyList(),
                        vaultPosture = testPosture,
                        activeConnectionId = "conn-1",
                    ),
                    onNewConnection = {},
                    onEditConnection = {},
                    onDismissEditor = {},
                    onUpdateEditor = {},
                    onSelectKind = {},
                    onFillExampleUrl = {},
                    onSaveEditor = {},
                    onProbeConnection = { probedId = it },
                    onSetActiveConnection = {},
                    onClearStoredCredential = {},
                    onRequestDelete = {},
                    onDismissDelete = {},
                    onConfirmDelete = {},
                    onDismissNotice = {},
                )
            }
        }

        composeRule.onNodeWithText("Sypher Gateway").assertIsDisplayed()
        composeRule.onNodeWithText("Verified").assertIsDisplayed()
        composeRule.onNodeWithText("Test Connection").performClick()

        assertEquals("conn-1", probedId)
    }

    @Test
    fun connectionsEditor_supportsCustomHeaderAndMaskedApiKeyEntry() {
        var editorSaved = false
        var latestEditor = ConnectionEditorState(
            kind = ProviderKind.OPENAI_COMPATIBLE,
            authScheme = AuthScheme.CUSTOM_HEADER_KEYSTORE,
        )

        composeRule.setContent {
            SypherTheme {
                ConnectionsScreen(
                    uiState = ConnectionsUiState(
                        connections = emptyList(),
                        descriptors = emptyList(),
                        vaultPosture = testPosture,
                        editor = latestEditor,
                    ),
                    onNewConnection = {},
                    onEditConnection = {},
                    onDismissEditor = {},
                    onUpdateEditor = { transform -> latestEditor = transform(latestEditor) },
                    onSelectKind = {},
                    onFillExampleUrl = {},
                    onSaveEditor = { editorSaved = true },
                    onProbeConnection = {},
                    onSetActiveConnection = {},
                    onClearStoredCredential = {},
                    onRequestDelete = {},
                    onDismissDelete = {},
                    onConfirmDelete = {},
                    onDismissNotice = {},
                )
            }
        }

        composeRule.onNodeWithText("New Provider Connection").assertIsDisplayed()
        composeRule.onNodeWithText("API Key Header Name").performTextInput("x-sypher-auth")
        composeRule.onNodeWithText("Save").performClick()

        assertEquals("x-sypher-auth", latestEditor.customHeaderName)
        assertTrue(editorSaved)
    }

    @Test
    fun chatScreen_streamingShowsCancelActionAndInvokesCallback() {
        var cancelCalled = false

        composeRule.setContent {
            SypherTheme {
                ChatScreen(
                    uiState = ChatUiState(
                        activeSelection = ActiveChatSelection.Ready(verifiedProfile, readyModel),
                        verifiedConnections = listOf(verifiedProfile),
                        messages = listOf(
                            ChatMessage(
                                id = "u-1",
                                role = ChatRole.USER,
                                content = "Summarize audit",
                                status = ChatMessageStatus.COMPLETED,
                                statusLabel = "You",
                                timestampEpochMs = 1L,
                            ),
                            ChatMessage(
                                id = "a-1",
                                role = ChatRole.ASSISTANT,
                                content = "Checking",
                                status = ChatMessageStatus.STREAMING,
                                statusLabel = "gpt-4o-mini · Streaming...",
                                timestampEpochMs = 2L,
                            ),
                        ),
                        isStreaming = true,
                    ),
                    onComposerTextChange = {},
                    onApplyStarter = {},
                    onSendPrompt = {},
                    onCancelResponse = { cancelCalled = true },
                    onRetryLastTurn = {},
                    onClearSession = {},
                    onOpenModelPicker = {},
                    onDismissModelPicker = {},
                    onSelectConnectionAndModel = { _, _ -> },
                    onNavigateToConnections = {},
                )
            }
        }

        composeRule.onNodeWithText("Sypher Gateway · gpt-4o-mini").assertIsDisplayed()
        composeRule.onNodeWithText("Checking").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Cancel streaming response").performClick()
        assertTrue(cancelCalled)
    }

    @Test
    fun chatScreen_failedTurnShowsRetryAction() {
        var retryCalled = false

        composeRule.setContent {
            SypherTheme {
                ChatScreen(
                    uiState = ChatUiState(
                        activeSelection = ActiveChatSelection.Ready(verifiedProfile, readyModel),
                        verifiedConnections = listOf(verifiedProfile),
                        messages = listOf(
                            ChatMessage(
                                id = "u-1",
                                role = ChatRole.USER,
                                content = "Summarize audit",
                                status = ChatMessageStatus.COMPLETED,
                                statusLabel = "You",
                                timestampEpochMs = 1L,
                            ),
                            ChatMessage(
                                id = "a-1",
                                role = ChatRole.ERROR,
                                content = "Rate limit reached (HTTP 429).",
                                status = ChatMessageStatus.FAILED,
                                statusLabel = "gpt-4o-mini · Rate Limited",
                                timestampEpochMs = 2L,
                                retryable = true,
                            ),
                        ),
                        isStreaming = false,
                    ),
                    onComposerTextChange = {},
                    onApplyStarter = {},
                    onSendPrompt = {},
                    onCancelResponse = {},
                    onRetryLastTurn = { retryCalled = true },
                    onClearSession = {},
                    onOpenModelPicker = {},
                    onDismissModelPicker = {},
                    onSelectConnectionAndModel = { _, _ -> },
                    onNavigateToConnections = {},
                )
            }
        }

        composeRule.onNodeWithText("Rate limit reached (HTTP 429).").assertIsDisplayed()
        composeRule.onNodeWithText("Retry").performClick()
        assertTrue(retryCalled)
    }

    @Test
    fun chatScreen_unverifiedProviderDisablesSendButton() {
        composeRule.setContent {
            SypherTheme {
                ChatScreen(
                    uiState = ChatUiState(
                        activeSelection = ActiveChatSelection.Unavailable(
                            headline = "No Verified Provider",
                            explanation = "Verify a connection first.",
                            configuredDraftCount = 1,
                            verifiedCount = 0,
                        ),
                        composerText = "Test prompt",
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

        composeRule.onNodeWithContentDescription("Send prompt").assertIsNotEnabled()
    }

    @Test
    fun connectionsEmptyState_exposesClaudeAndGeminiQuickStartTemplates() {
        var selectedKind: ProviderKind? = null

        composeRule.setContent {
            SypherTheme {
                ConnectionsScreen(
                    uiState = ConnectionsUiState(
                        connections = emptyList(),
                        descriptors = emptyList(),
                        vaultPosture = testPosture,
                    ),
                    onNewConnection = { selectedKind = it },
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
                )
            }
        }

        composeRule.onNodeWithText("Anthropic Claude").assertIsDisplayed().performClick()
        assertEquals(ProviderKind.ANTHROPIC_CLAUDE, selectedKind)

        composeRule.onNodeWithText("Google Gemini").assertIsDisplayed().performClick()
        assertEquals(ProviderKind.GOOGLE_GEMINI, selectedKind)
    }

    @Test
    fun chatScreen_displaysUsageMetadataOnCompletedAssistantMessage() {
        composeRule.setContent {
            SypherTheme {
                ChatScreen(
                    uiState = ChatUiState(
                        activeSelection = ActiveChatSelection.Ready(verifiedProfile, readyModel),
                        verifiedConnections = listOf(verifiedProfile),
                        messages = listOf(
                            ChatMessage(
                                id = "a-usage",
                                role = ChatRole.ASSISTANT,
                                content = "Verified telemetry reply.",
                                status = ChatMessageStatus.COMPLETED,
                                statusLabel = "claude-sonnet-4 · Completed",
                                timestampEpochMs = 2L,
                                inputTokens = 120,
                                outputTokens = 45,
                                totalTokens = 165,
                            ),
                        ),
                        isStreaming = false,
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

        composeRule.onNodeWithText("Verified telemetry reply.").assertIsDisplayed()
        composeRule.onNodeWithText("120 in · 45 out · 165 tok").assertIsDisplayed()
    }
}
