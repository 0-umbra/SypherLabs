package labs.sypher.app.ui

import android.app.Application
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import labs.sypher.app.data.gateway.AndroidKeystoreCredentialVault
import labs.sypher.app.data.gateway.InMemoryEncryptedCredentialStore
import labs.sypher.app.data.gateway.KeyMaterialProvider
import labs.sypher.app.data.gateway.Phase2ProviderGatewayRegistry
import labs.sypher.app.data.local.LocalModelIntegrity
import labs.sypher.app.data.repository.FoundationAgentRepository
import labs.sypher.app.data.repository.FoundationConnectionRepository
import labs.sypher.app.data.repository.InMemoryAgentBlueprintStore
import labs.sypher.app.data.repository.InMemoryChatHistoryStore
import labs.sypher.app.data.repository.InMemoryConnectionProfileStore
import labs.sypher.app.data.repository.LiveModelCatalogRepository
import labs.sypher.app.data.repository.PersistentChatRepository
import labs.sypher.app.domain.gateway.CredentialVaultPosture
import labs.sypher.app.domain.local.LocalInferenceEngine
import labs.sypher.app.domain.local.LocalInferenceEngineEvent
import labs.sypher.app.domain.local.LocalInferenceRunRequest
import labs.sypher.app.domain.model.ActiveChatSelection
import labs.sypher.app.domain.model.AgentExecutionMode
import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.AvailabilityState
import labs.sypher.app.domain.model.BillingConfidence
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.BillingTier
import labs.sypher.app.domain.model.ChatMessageStatus
import labs.sypher.app.domain.model.ChatRole
import labs.sypher.app.domain.model.ChatUnavailableReason
import labs.sypher.app.domain.model.ConnectionStatus
import labs.sypher.app.domain.model.CorruptedLocalModel
import labs.sypher.app.domain.model.CredentialStorageState
import labs.sypher.app.domain.model.CuratedLocalModelSpec
import labs.sypher.app.domain.model.CuratedLocalModels
import labs.sypher.app.domain.model.DeviceHardwareProfile
import labs.sypher.app.domain.model.DiscoveryCategory
import labs.sypher.app.domain.model.LocalDownloadStatus
import labs.sypher.app.domain.model.LocalEngineLifecycleState
import labs.sypher.app.domain.model.LocalEngineStatus
import labs.sypher.app.domain.model.LocalInstalledModel
import labs.sypher.app.domain.model.LocalModelAvailability
import labs.sypher.app.domain.model.LocalModelSourceType
import labs.sypher.app.domain.model.LocalModelTransferState
import labs.sypher.app.domain.model.LocalModelTrustState
import labs.sypher.app.domain.model.LocalPromptFormat
import labs.sypher.app.domain.model.LocalRuntimeBackend
import labs.sypher.app.domain.model.ModelCatalogState
import labs.sypher.app.domain.model.ModelDescriptor
import labs.sypher.app.domain.model.OnboardingStepId
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderKind
import labs.sypher.app.domain.model.ThemeMode
import labs.sypher.app.domain.model.UserPreferences
import labs.sypher.app.domain.repository.InMemoryLocalModelRepository
import labs.sypher.app.domain.repository.PreferencesRepository
import labs.sypher.app.ui.screens.agents.AgentsScreen
import labs.sypher.app.ui.screens.agents.AgentsViewModel
import labs.sypher.app.ui.screens.chat.ChatScreen
import labs.sypher.app.ui.screens.chat.ChatUiState
import labs.sypher.app.ui.screens.chat.ChatViewModel
import labs.sypher.app.ui.screens.connections.ConnectionsScreen
import labs.sypher.app.ui.screens.connections.ConnectionsUiState
import labs.sypher.app.ui.screens.connections.ConnectionsViewModel
import labs.sypher.app.ui.screens.connections.LocalModelsUiState
import labs.sypher.app.ui.screens.dashboard.DashboardScreen
import labs.sypher.app.ui.screens.dashboard.DashboardViewModel
import labs.sypher.app.ui.screens.discover.DiscoverScreen
import labs.sypher.app.ui.screens.discover.DiscoverUiState
import labs.sypher.app.ui.screens.discover.DiscoverViewModel
import labs.sypher.app.ui.screens.settings.SettingsScreen
import labs.sypher.app.ui.screens.settings.SettingsUiState
import labs.sypher.app.ui.state.AsyncState
import labs.sypher.app.ui.theme.SypherTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

@RunWith(AndroidJUnit4::class)
@Config(
    application = Application::class,
    sdk = [35],
    qualifiers = "w412dp-h915dp-xxhdpi",
)
class Phase8LocalInferenceUiAndE2ETest {

    @get:Rule
    val composeRule = createComposeRule()

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private class InMemKeyProvider : KeyMaterialProvider {
        private val keys = mutableMapOf<String, SecretKey>()
        override fun getOrCreateKey(alias: String): SecretKey =
            keys.getOrPut(alias) { KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }

        override fun getExistingKey(alias: String): SecretKey? = keys[alias]
        override fun deleteKey(alias: String) {
            keys.remove(alias)
        }
    }

    private class InMemPrefsRepo : PreferencesRepository {
        private val state = MutableStateFlow(UserPreferences())
        override val preferences = state
        override suspend fun setThemeMode(mode: ThemeMode) {
            state.value = state.value.copy(themeMode = mode)
        }
        override suspend fun setCompactDensity(enabled: Boolean) = Unit
        override suspend fun setShowTechnicalDetails(enabled: Boolean) = Unit
        override suspend fun toggleStepCompleted(stepId: OnboardingStepId) = Unit
        override suspend fun markStepCompleted(stepId: OnboardingStepId) = Unit
        override suspend fun resetOnboarding() = Unit
        override suspend fun setActiveSelection(connectionId: String?, modelId: String?) {
            state.value = state.value.copy(activeConnectionId = connectionId, activeModelId = modelId)
        }
        override suspend fun setHasChosenAccessMode(chosen: Boolean) = Unit
        override suspend fun setCloudEndpointOverride(url: String?) = Unit
        override suspend fun setDefaultBillingMode(mode: BillingMode) = Unit
    }

    private val testPosture = CredentialVaultPosture(
        isKeystoreEnabled = true,
        summary = "Credentials are sealed with Android Keystore AES-256-GCM.",
        guarantees = emptyList(),
    )

    @Test
    fun connectionsScreen_displaysLocalCatalogDownloadsProgressPauseResumeAndInstalledActions() {
        var downloadedSpec: CuratedLocalModelSpec? = null
        var pausedId: String? = null
        var usedModelId: String? = null
        var importedClicked = false
        var selectedBackend: LocalRuntimeBackend? = null

        val installedQwen = LocalInstalledModel(
            id = CuratedLocalModels.QWEN3_0_6B_INT4.id,
            displayName = CuratedLocalModels.QWEN3_0_6B_INT4.displayName,
            filename = CuratedLocalModels.QWEN3_0_6B_INT4.filename,
            filePath = "/tmp/qwen3.litertlm",
            sizeBytes = CuratedLocalModels.QWEN3_0_6B_INT4.sizeBytes,
            sha256 = CuratedLocalModels.QWEN3_0_6B_INT4.sha256,
            contextLengthTokens = 4096,
            estimatedRamMb = 2123,
            supportsGpu = true,
            promptFormat = LocalPromptFormat.CHAT_ML,
            sourceType = LocalModelSourceType.CURATED_DOWNLOAD,
            licenseLabel = "Apache-2.0",
            installedAtEpochMs = 1L,
            trustState = LocalModelTrustState.VERIFIED_CATALOG,
        )

        val localState = LocalModelsUiState(
            isAvailable = true,
            curatedCatalog = CuratedLocalModels.ALL,
            installedModels = listOf(installedQwen),
            transferStates = mapOf(
                CuratedLocalModels.QWEN3_0_6B_INT8.id to LocalModelTransferState(
                    modelId = CuratedLocalModels.QWEN3_0_6B_INT8.id,
                    displayName = CuratedLocalModels.QWEN3_0_6B_INT8.displayName,
                    status = LocalDownloadStatus.DOWNLOADING,
                    bytesDownloaded = 150L * 1024L * 1024L,
                    totalBytes = CuratedLocalModels.QWEN3_0_6B_INT8.sizeBytes,
                ),
            ),
            hardwareProfile = DeviceHardwareProfile(
                supportedAbis = listOf("arm64-v8a"),
                isAbiSupported = true,
                totalRamMb = 6144L,
                availableRamMb = 3072L,
                availableDiskBytes = 8L * 1024L * 1024L * 1024L,
            ),
            runtimeBackend = LocalRuntimeBackend.AUTO,
        )

        composeRule.setContent {
            SypherTheme {
                ConnectionsScreen(
                    uiState = ConnectionsUiState(
                        connections = emptyList(),
                        descriptors = emptyList(),
                        vaultPosture = testPosture,
                        localModels = localState,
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
                    onDownloadLocalModel = { downloadedSpec = it },
                    onCancelLocalDownload = { id, _ -> pausedId = id },
                    onImportLocalModel = { importedClicked = true },
                    onSelectLocalRuntimeBackend = { selectedBackend = it },
                    onUseLocalModelInChat = { usedModelId = it },
                )
            }
        }

        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("On-Device Models (.litertlm)"))
        composeRule.onNodeWithText("On-Device Models (.litertlm)").assertIsDisplayed()
        composeRule.onNodeWithText("Import .litertlm").performClick()
        assertTrue(importedClicked)

        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("LiteRT-LM Runtime"))
        composeRule.onNode(hasText("CPU") and hasClickAction()).performClick()
        assertEquals(LocalRuntimeBackend.CPU, selectedBackend)

        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Use in Chat"))
        composeRule.onNodeWithText(CuratedLocalModels.QWEN3_0_6B_INT4.displayName).assertIsDisplayed()
        composeRule.onNodeWithText("Use in Chat").performClick()
        assertEquals(CuratedLocalModels.QWEN3_0_6B_INT4.id, usedModelId)

        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Pause"))
        composeRule.onNodeWithText("Pause").performClick()
        assertEquals(CuratedLocalModels.QWEN3_0_6B_INT8.id, pausedId)

        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Download"))
        composeRule.onNode(hasText("Download") and hasClickAction()).assertIsEnabled().performClick()
        assertEquals(CuratedLocalModels.QWEN2_5_1_5B.id, downloadedSpec?.id)
    }

    @Test
    fun connectionsScreen_allowsDownloadsWithWarningWhileKeepingRuntimeControlsDisabledOnGoDevices() {
        var clickedDownload: CuratedLocalModelSpec? = null
        val localState = LocalModelsUiState(
            isAvailable = true,
            curatedCatalog = listOf(CuratedLocalModels.QWEN3_0_6B_INT4),
            installedModels = emptyList(),
            hardwareProfile = DeviceHardwareProfile(
                supportedAbis = listOf("arm64-v8a"),
                isAbiSupported = true,
                totalRamMb = 2048L,
                availableRamMb = 900L,
                availableDiskBytes = 8L * 1024L * 1024L * 1024L,
                isLowRamDevice = true,
            ),
        )

        composeRule.setContent {
            SypherTheme {
                ConnectionsScreen(
                    uiState = ConnectionsUiState(
                        connections = emptyList(),
                        descriptors = emptyList(),
                        vaultPosture = testPosture,
                        localModels = localState,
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
                    onDownloadLocalModel = { clickedDownload = it },
                )
            }
        }

        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("LiteRT-LM Runtime"))
        composeRule.onNodeWithText("Unsupported Device").assertIsDisplayed()
        composeRule.onNodeWithText("Import .litertlm").assertIsEnabled()
        composeRule.onNode(hasText("AUTO") and hasClickAction()).assertIsNotEnabled()
        composeRule.onNode(hasText("CPU") and hasClickAction()).assertIsNotEnabled()
        composeRule.onNode(hasText("GPU") and hasClickAction()).assertIsNotEnabled()

        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Requirements:", substring = true))
        composeRule.onNode(hasText("Requirements:", substring = true)).assertIsDisplayed()
        composeRule.onNode(hasText("3584 MB RAM", substring = true)).assertIsDisplayed()
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Warning — Will Not Run on This Device", substring = true))
        composeRule.onNode(hasText("Warning — Will Not Run on This Device", substring = true)).assertIsDisplayed()
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Download"))
        composeRule.onNode(hasText("Download") and hasClickAction()).assertIsEnabled().performClick()
        assertEquals(CuratedLocalModels.QWEN3_0_6B_INT4.id, clickedDownload?.id)
    }

    @Test
    fun discoverScreen_exposesOnDeviceTrustAndZeroPriceBadges() {
        val verifiedLocal = ModelDescriptor(
            id = CuratedLocalModels.QWEN3_0_6B_INT4.id,
            displayName = CuratedLocalModels.QWEN3_0_6B_INT4.displayName,
            sourceConnectionId = "conn-local-1",
            sourceConnectionName = "On-Device Local AI",
            ownedBy = "Apache-2.0",
            category = DiscoveryCategory.ON_DEVICE,
            contextWindowTokens = 4096,
            sourceId = "local",
            billingTier = BillingTier.FREE,
            billingConfidence = BillingConfidence.VERIFIED_ZERO_PRICE,
            availabilityState = AvailabilityState.AVAILABLE,
            localTrustState = LocalModelTrustState.VERIFIED_CATALOG,
        )

        val unverifiedCustom = ModelDescriptor(
            id = "custom-local-1",
            displayName = "Custom Local Bundle",
            sourceConnectionId = "conn-local-1",
            sourceConnectionName = "On-Device Local AI",
            ownedBy = "Custom Import",
            category = DiscoveryCategory.ON_DEVICE,
            contextWindowTokens = 2048,
            sourceId = "local",
            billingTier = BillingTier.FREE,
            billingConfidence = BillingConfidence.OPERATOR_ASSERTED_FREE,
            availabilityState = AvailabilityState.AVAILABLE,
            localTrustState = LocalModelTrustState.UNVERIFIED_CUSTOM_IMPORT,
        )

        composeRule.setContent {
            SypherTheme {
                DiscoverScreen(
                    uiState = DiscoverUiState(
                        catalogState = ModelCatalogState.Ready(listOf(verifiedLocal, unverifiedCustom)),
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

        composeRule.onNodeWithText("Verified Catalog").assertIsDisplayed()
        composeRule.onNodeWithText("Free · $0.00").assertIsDisplayed()
        composeRule.onNodeWithText("Unverified Custom Import").assertIsDisplayed()
    }

    @Test
    fun settingsScreen_exposesOnDeviceRuntimeBackendControls() {
        var chosenBackend: LocalRuntimeBackend? = null

        composeRule.setContent {
            SypherTheme {
                SettingsScreen(
                    uiState = SettingsUiState(
                        vaultPosture = testPosture,
                        localModelCount = 1,
                        localModelsDiskBytes = CuratedLocalModels.QWEN3_0_6B_INT4.sizeBytes,
                        localRuntimeBackend = LocalRuntimeBackend.AUTO,
                        hasLocalModelRuntime = true,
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
                    onSelectLocalRuntimeBackend = { chosenBackend = it },
                )
            }
        }

        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("On-Device Runtime"))
        composeRule.onNodeWithText("On-Device Runtime").assertIsDisplayed()
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("CPU (YNNPACK/XNNPACK · Recommended)"))
        composeRule.onNodeWithText("CPU (YNNPACK/XNNPACK · Recommended)").performClick()
        assertEquals(LocalRuntimeBackend.CPU, chosenBackend)
    }

    @Test
    fun endToEndLocalModelInstallActivatesDiscoverAndStreamsChatResponse() = runBlocking {
        val bytes = ByteArray(4096) { 5 }.also {
            val prefix = LocalModelIntegrity.buildValidHeaderPrefix()
            System.arraycopy(prefix, 0, it, 0, prefix.size)
        }
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(Locale.ROOT, it) }
        val modelFile = File(tempFolder.root, "qwen3_e2e.litertlm").apply {
            writeBytes(bytes)
        }
        val installed = LocalInstalledModel(
            id = "custom-qwen3-e2e",
            displayName = "Qwen3 E2E",
            filename = "qwen3_e2e.litertlm",
            filePath = modelFile.absolutePath,
            sizeBytes = bytes.size.toLong(),
            sha256 = sha,
            contextLengthTokens = 4096,
            estimatedRamMb = 2123,
            supportsGpu = false,
            promptFormat = LocalPromptFormat.CHAT_ML,
            sourceType = LocalModelSourceType.CUSTOM_IMPORT,
            licenseLabel = "Custom .litertlm (Unverified)",
            installedAtEpochMs = 1L,
            trustState = LocalModelTrustState.UNVERIFIED_CUSTOM_IMPORT,
        )

        val localRepo = InMemoryLocalModelRepository(initialModels = listOf(installed))
        val fakeEngine = object : LocalInferenceEngine {
            override val loadedModelId: String? = null
            override fun hardwareProfile() = localRepo.hardwareProfile()
            override suspend fun preloadModel(model: LocalInstalledModel, preferredBackend: LocalRuntimeBackend) =
                Result.success(Unit)
            override fun streamChat(request: LocalInferenceRunRequest): Flow<LocalInferenceEngineEvent> = flow {
                emit(LocalInferenceEngineEvent.Started)
                emit(LocalInferenceEngineEvent.TokenDelta("Offline "))
                emit(LocalInferenceEngineEvent.TokenDelta("reply."))
                emit(LocalInferenceEngineEvent.Completed(fullText = "Offline reply.", inputTokens = 12, outputTokens = 2))
            }
            override suspend fun unloadModel() = Unit
        }

        val vault = AndroidKeystoreCredentialVault(InMemKeyProvider(), InMemoryEncryptedCredentialStore())
        val prefs = InMemPrefsRepo()
        val registry = Phase2ProviderGatewayRegistry(
            credentialVault = vault,
            localModelRepository = localRepo,
            localInferenceEngine = fakeEngine,
        )
        val connRepo = FoundationConnectionRepository(
            store = InMemoryConnectionProfileStore(),
            gatewayRegistry = registry,
            credentialVault = vault,
        )
        val catalogRepo = LiveModelCatalogRepository(connectionRepository = connRepo)
        val chatRepo = PersistentChatRepository(
            historyStore = InMemoryChatHistoryStore(),
            connectionRepository = connRepo,
            preferencesRepository = prefs,
            gatewayRegistry = registry,
        )

        val connectionsVm = ConnectionsViewModel(
            connectionRepository = connRepo,
            gatewayRegistry = registry,
            credentialVault = vault,
            preferencesRepository = prefs,
            localModelRepository = localRepo,
        )
        val discoverVm = DiscoverViewModel(catalogRepo, prefs)
        val chatVm = ChatViewModel(chatRepo, connRepo, prefs)

        var readyCallbackInvoked = false
        val collectJob = launch(start = CoroutineStart.UNDISPATCHED) {
            chatVm.uiState.collect {}
        }
        try {
            connectionsVm.useInstalledLocalModelInChat(installed.id) {
                readyCallbackInvoked = true
            }

            val readyCatalog = withTimeout(10_000) {
                discoverVm.uiState.first { state ->
                    val ready = state.catalogState as? ModelCatalogState.Ready
                    ready != null && ready.models.any { it.id == installed.id }
                }.catalogState as ModelCatalogState.Ready
            }

            assertTrue(readyCallbackInvoked)
            assertEquals(DiscoveryCategory.ON_DEVICE, readyCatalog.models.single().category)
            assertEquals(LocalModelTrustState.UNVERIFIED_CUSTOM_IMPORT, readyCatalog.models.single().localTrustState)

            chatVm.onComposerTextChange("Run offline test")
            chatVm.sendPrompt()

            val completedState = withTimeout(10_000) {
                chatVm.uiState.first { state ->
                    state.messages.any { it.role == ChatRole.ASSISTANT && it.status == ChatMessageStatus.COMPLETED }
                }
            }
            val assistantMsg = completedState.messages.last()
            assertEquals("Offline reply.", assistantMsg.content)
            assertEquals(installed.id, assistantMsg.modelId)
        } finally {
            collectJob.cancel()
        }
    }

    @Test
    fun phase14_connectionsShowsCorruptedBundleRecoveryAndEngineUnload() {
        var deletedBrokenId: String? = null
        var unloaded = false

        val broken = LocalInstalledModel(
            id = "broken-model-1",
            displayName = "Damaged Qwen3",
            filename = "damaged.litertlm",
            filePath = "/tmp/damaged.litertlm",
            sizeBytes = 1024L,
            sha256 = "0".repeat(64),
            contextLengthTokens = 4096,
            estimatedRamMb = 2123,
            supportsGpu = false,
            promptFormat = LocalPromptFormat.CHAT_ML,
            sourceType = LocalModelSourceType.CUSTOM_IMPORT,
            installedAtEpochMs = 1L,
        )

        val localState = LocalModelsUiState(
            isAvailable = true,
            curatedCatalog = emptyList(),
            installedModels = emptyList(),
            corruptedModels = listOf(CorruptedLocalModel(broken, "Missing on disk")),
            hardwareProfile = DeviceHardwareProfile(
                supportedAbis = listOf("arm64-v8a"),
                isAbiSupported = true,
                totalRamMb = 6144L,
                availableRamMb = 3072L,
                availableDiskBytes = 8L * 1024L * 1024L * 1024L,
            ),
            engineStatus = LocalEngineStatus(
                lifecycleState = LocalEngineLifecycleState.READY,
                modelId = "other",
                activeBackend = LocalRuntimeBackend.CPU,
            ),
        )

        composeRule.setContent {
            SypherTheme {
                ConnectionsScreen(
                    uiState = ConnectionsUiState(
                        connections = emptyList(),
                        descriptors = emptyList(),
                        vaultPosture = testPosture,
                        localModels = localState,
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
                    onDeleteLocalModel = { deletedBrokenId = it },
                    onUnloadLocalModel = { unloaded = true },
                )
            }
        }

        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Unload Engine"))
        composeRule.onNodeWithText("Unload Engine").performClick()
        assertTrue(unloaded)

        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Remove Damaged Bundle"))
        composeRule.onNodeWithText("Missing on disk").assertIsDisplayed()
        composeRule.onNodeWithText("Remove Damaged Bundle").performClick()
        assertEquals("broken-model-1", deletedBrokenId)
    }

    @Test
    fun phase14_chatScreenShowsLocalDownloadingInitFailedAndLoadedUnloadControls() {
        var warmupClicked = false
        var unloadClicked = false
        var connectionsClicked = false
        val installed = LocalInstalledModel(
            id = CuratedLocalModels.QWEN3_0_6B_INT4.id,
            displayName = CuratedLocalModels.QWEN3_0_6B_INT4.displayName,
            filename = CuratedLocalModels.QWEN3_0_6B_INT4.filename,
            filePath = "/tmp/qwen3.litertlm",
            sizeBytes = CuratedLocalModels.QWEN3_0_6B_INT4.sizeBytes,
            sha256 = CuratedLocalModels.QWEN3_0_6B_INT4.sha256,
            contextLengthTokens = 4096,
            estimatedRamMb = 2123,
            supportsGpu = true,
            promptFormat = LocalPromptFormat.CHAT_ML,
            sourceType = LocalModelSourceType.CURATED_DOWNLOAD,
            installedAtEpochMs = 1L,
        )
        val localConn = ProviderConnectionProfile(
            id = "conn-local-p14",
            displayName = "On-Device Local AI",
            kind = ProviderKind.LOCAL_INFERENCE,
            baseUrl = "local://litert-lm",
            authScheme = AuthScheme.NONE_LOCAL,
            credentialState = CredentialStorageState.NOT_REQUIRED,
            status = ConnectionStatus.VERIFIED,
            notes = "",
            createdAtEpochMs = 1L,
        )
        val localDesc = ModelDescriptor(
            id = installed.id,
            displayName = installed.displayName,
            sourceConnectionId = localConn.id,
            sourceConnectionName = localConn.displayName,
            category = DiscoveryCategory.ON_DEVICE,
        )

        val stateFlow = MutableStateFlow(
            ChatUiState(
                activeSelection = ActiveChatSelection.Unavailable(
                    headline = "Local Engine Init Failed",
                    explanation = "Could not open native LiteRT-LM model.",
                    configuredDraftCount = 1,
                    verifiedCount = 0,
                    reason = ChatUnavailableReason.LOCAL_INIT_FAILED,
                ),
            ),
        )

        composeRule.setContent {
            SypherTheme {
                val state = stateFlow.collectAsState().value
                ChatScreen(
                    uiState = state,
                    onComposerTextChange = {},
                    onApplyStarter = {},
                    onSendPrompt = {},
                    onCancelResponse = {},
                    onRetryLastTurn = {},
                    onClearSession = {},
                    onOpenModelPicker = {},
                    onDismissModelPicker = {},
                    onSelectConnectionAndModel = { _, _ -> },
                    onNavigateToConnections = { connectionsClicked = true },
                    onWarmupLocalModel = { warmupClicked = true },
                    onUnloadLocalModel = { unloadClicked = true },
                )
            }
        }

        composeRule.onNodeWithText("Retry Local Engine").performClick()
        assertTrue(warmupClicked)

        stateFlow.value = ChatUiState(
            activeSelection = ActiveChatSelection.Unavailable(
                headline = "Local Model Bundle Corrupted",
                explanation = "SHA-256 verification failed.",
                configuredDraftCount = 1,
                verifiedCount = 0,
                reason = ChatUnavailableReason.LOCAL_CORRUPTED,
            ),
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Retry Local Engine").assertDoesNotExist()
        composeRule.onNodeWithText("Open Connections").performClick()
        assertTrue(connectionsClicked)

        stateFlow.value = ChatUiState(
            activeSelection = ActiveChatSelection.Ready(localConn, localDesc),
            verifiedConnections = listOf(localConn.copy(discoveredModels = listOf(localDesc))),
            localAvailability = LocalModelAvailability.Ready(
                model = installed,
                isEngineLoaded = true,
                isInitializing = false,
                activeBackend = LocalRuntimeBackend.CPU,
            ),
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithText("On-Device Ready · Engine Loaded (CPU)").assertIsDisplayed()
        composeRule.onNodeWithText("Unload").performClick()
        assertTrue(unloadClicked)
    }

    @Test
    fun phase14_settingsScreenExposesEngineLifecycleAndUnloadButton() {
        var unloaded = false
        composeRule.setContent {
            SypherTheme {
                SettingsScreen(
                    uiState = SettingsUiState(
                        vaultPosture = testPosture,
                        localModelCount = 1,
                        localCorruptedCount = 1,
                        localModelsDiskBytes = CuratedLocalModels.QWEN3_0_6B_INT4.sizeBytes,
                        localRuntimeBackend = LocalRuntimeBackend.CPU,
                        localEngineStatus = LocalEngineStatus(
                            lifecycleState = LocalEngineLifecycleState.READY,
                            modelId = CuratedLocalModels.QWEN3_0_6B_INT4.id,
                            activeBackend = LocalRuntimeBackend.CPU,
                        ),
                        hasLocalModelRuntime = true,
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
                    onUnloadLocalModel = { unloaded = true },
                )
            }
        }

        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Unload Engine"))
        composeRule.onNodeWithText("Loaded (CPU)").assertIsDisplayed()
        composeRule.onNodeWithText("Unload Engine").performClick()
        assertTrue(unloaded)
    }

    @Test
    fun phase15_connectionsViewModelRefreshesHardwareTelemetryWhenRepositoryNotifies() = runBlocking {
        val dynamicHw = MutableStateFlow(
            DeviceHardwareProfile(
                supportedAbis = listOf("arm64-v8a"),
                isAbiSupported = true,
                totalRamMb = 4096L,
                availableRamMb = 700L,
                availableDiskBytes = 8L * 1024L * 1024L * 1024L,
                isLowRamDevice = false,
                isLowMemory = true,
            ),
        )
        val installedState = MutableSharedFlow<List<LocalInstalledModel>>(replay = 1).apply {
            tryEmit(emptyList())
        }
        val dynamicRepo = object : labs.sypher.app.domain.repository.LocalModelRepository {
            override val curatedCatalog = CuratedLocalModels.ALL
            override val installedModels = installedState
            override val transferStates = MutableStateFlow<Map<String, LocalModelTransferState>>(emptyMap())
            override val runtimeBackend = MutableStateFlow(LocalRuntimeBackend.AUTO)
            override fun hardwareProfile(): DeviceHardwareProfile = dynamicHw.value
            override fun refreshHardwareStatus() {
                installedState.tryEmit(emptyList())
            }
            override fun startDownload(spec: CuratedLocalModelSpec) = Unit
            override fun cancelDownload(modelId: String, discardPartial: Boolean) = Unit
            override suspend fun cancelDownloadAndAwait(modelId: String, discardPartial: Boolean) = Unit
            override suspend fun importLocalModelFile(
                uri: android.net.Uri,
                displayNameOverride: String?,
                promptFormat: LocalPromptFormat?,
            ) = Result.failure<LocalInstalledModel>(UnsupportedOperationException())
            override suspend fun deleteInstalledModel(modelId: String) = Unit
            override suspend fun setRuntimeBackend(backend: LocalRuntimeBackend) = Unit
            override suspend fun clearAll() = Unit
        }
        val vault = AndroidKeystoreCredentialVault(InMemKeyProvider(), InMemoryEncryptedCredentialStore())
        val registry = Phase2ProviderGatewayRegistry(credentialVault = vault, localModelRepository = dynamicRepo)
        val connRepo = FoundationConnectionRepository(
            store = InMemoryConnectionProfileStore(),
            gatewayRegistry = registry,
            credentialVault = vault,
        )
        val vm = ConnectionsViewModel(
            connectionRepository = connRepo,
            gatewayRegistry = registry,
            credentialVault = vault,
            preferencesRepository = InMemPrefsRepo(),
            localModelRepository = dynamicRepo,
        )

        val collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiState.collect {} }
        try {
            val initial = withTimeout(5_000) {
                vm.uiState.first { it.localModels.isAvailable }
            }
            assertTrue(initial.localModels.hardwareProfile.isLowMemory)
            assertEquals(700L, initial.localModels.hardwareProfile.availableRamMb)

            dynamicHw.value = dynamicHw.value.copy(availableRamMb = 2600L, isLowMemory = false)
            dynamicRepo.refreshHardwareStatus()

            val updated = withTimeout(5_000) {
                vm.uiState.first {
                    !it.localModels.hardwareProfile.isLowMemory &&
                        it.localModels.hardwareProfile.availableRamMb == 2600L
                }
            }
            assertEquals(2600L, updated.localModels.hardwareProfile.availableRamMb)
        } finally {
            collectJob.cancel()
        }
    }

    @Test
    fun phase17_connectionsShowsDownloadedCannotRunBlocksUseInChatAndBlocksInsufficientStorage() {
        val installed = LocalInstalledModel(
            id = CuratedLocalModels.QWEN3_0_6B_INT4.id,
            displayName = CuratedLocalModels.QWEN3_0_6B_INT4.displayName,
            filename = CuratedLocalModels.QWEN3_0_6B_INT4.filename,
            filePath = "/tmp/qwen3.litertlm",
            sizeBytes = CuratedLocalModels.QWEN3_0_6B_INT4.sizeBytes,
            sha256 = CuratedLocalModels.QWEN3_0_6B_INT4.sha256,
            contextLengthTokens = 4096,
            estimatedRamMb = 2123,
            supportsGpu = true,
            promptFormat = LocalPromptFormat.CHAT_ML,
            sourceType = LocalModelSourceType.CURATED_DOWNLOAD,
            licenseLabel = "Apache-2.0",
            installedAtEpochMs = 1L,
        )

        val stateFlow = MutableStateFlow(
            ConnectionsUiState(
                connections = emptyList(),
                descriptors = emptyList(),
                vaultPosture = testPosture,
                localModels = LocalModelsUiState(
                    isAvailable = true,
                    curatedCatalog = listOf(CuratedLocalModels.QWEN3_0_6B_INT4),
                    installedModels = listOf(installed),
                    hardwareProfile = DeviceHardwareProfile(
                        supportedAbis = listOf("arm64-v8a"),
                        isAbiSupported = true,
                        totalRamMb = 2048L,
                        availableRamMb = 800L,
                        availableDiskBytes = 4L * 1024L * 1024L * 1024L,
                        isLowRamDevice = true,
                    ),
                ),
            ),
        )

        composeRule.setContent {
            SypherTheme {
                val state = stateFlow.collectAsState().value
                ConnectionsScreen(
                    uiState = state,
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
                )
            }
        }

        // Post-download on unsupported Go device: marked downloaded/installed, execution disabled
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Downloaded · Cannot Run"))
        composeRule.onNodeWithText("Downloaded · Cannot Run").assertIsDisplayed()
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Use in Chat"))
        composeRule.onNode(hasText("Downloaded & SHA-256 verified", substring = true)).assertIsDisplayed()
        composeRule.onNodeWithText("Use in Chat").assertIsNotEnabled()
        composeRule.onNodeWithText("Preload").assertDoesNotExist()
        composeRule.onNodeWithText("Remove").assertIsEnabled()

        // Insufficient storage (< sizeBytes + safety margin) blocks Download & Import cleanly
        stateFlow.value = stateFlow.value.copy(
            localModels = stateFlow.value.localModels.copy(
                installedModels = emptyList(),
                hardwareProfile = DeviceHardwareProfile(
                    supportedAbis = listOf("arm64-v8a"),
                    isAbiSupported = true,
                    totalRamMb = 6144L,
                    availableRamMb = 3072L,
                    availableDiskBytes = 50L * 1024L * 1024L,
                    isLowRamDevice = false,
                ),
            ),
        )
        composeRule.waitForIdle()
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Import .litertlm"))
        composeRule.onNodeWithText("Import .litertlm").assertIsNotEnabled()
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Storage Blocked"))
        composeRule.onNodeWithText("Storage Blocked").assertIsDisplayed()
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Need at least", substring = true))
        composeRule.onNode(hasText("Need at least", substring = true)).assertIsDisplayed()
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Download"))
        composeRule.onNodeWithText("Download").assertIsNotEnabled()
    }

    @Test
    fun phase17_agentsScreenSeparatesBlueprintDraftingFromExecutionAndDashboardStaysHonest() = runBlocking {
        // 1. Agents drafting/duplicating works independently of local device capability while execution stays blocked
        val agentRepo = FoundationAgentRepository(InMemoryAgentBlueprintStore())
        val agentsVm = AgentsViewModel(agentRepo)
        val collectAgent = launch(start = CoroutineStart.UNDISPATCHED) { agentsVm.uiState.collect {} }
        val savedAgentsUiState = try {
            agentsVm.openNewBlueprint()
            agentsVm.updateEditor {
                it.copy(
                    name = "Storage Auditor",
                    roleSummary = "Reviews local bundle metadata.",
                    systemDirective = "Verify hashes before loading.",
                    executionMode = AgentExecutionMode.WORKFLOW_PIPELINE,
                )
            }
            agentsVm.saveEditor()
            val savedState = withTimeout(5_000) {
                agentsVm.uiState.first { it.editor == null && it.blueprints.size == 1 }
            }
            val bp = savedState.blueprints.single()
            agentsVm.duplicateBlueprint(bp.id)
            val duplicated = withTimeout(5_000) {
                agentsVm.uiState.first { it.blueprints.size == 2 }
            }
            assertEquals(2, duplicated.blueprints.size)

            agentsVm.requestExecutionInfo(bp)
            val blocked = withTimeout(5_000) {
                agentsVm.uiState.first { it.executionBlockedAgent != null }
            }
            assertNotNull(blocked.executionBlockedAgent)
            savedState
        } finally {
            collectAgent.cancel()
        }

        // 2. AgentsScreen UI shows saved blueprint and blocks Run Check cleanly
        val agentsUiFlow = MutableStateFlow(savedAgentsUiState)
        composeRule.setContent {
            SypherTheme {
                val state = agentsUiFlow.collectAsState().value
                AgentsScreen(
                    uiState = state,
                    onNewBlueprint = {},
                    onEditBlueprint = {},
                    onDismissEditor = {},
                    onUpdateEditor = {},
                    onSaveEditor = {},
                    onDuplicateBlueprint = {},
                    onRequestExecutionInfo = { bp -> agentsUiFlow.value = agentsUiFlow.value.copy(executionBlockedAgent = bp) },
                    onDismissExecutionInfo = { agentsUiFlow.value = agentsUiFlow.value.copy(executionBlockedAgent = null) },
                    onRequestDelete = {},
                    onDismissDelete = {},
                    onConfirmDelete = {},
                    onNavigateToConnections = {},
                )
            }
        }
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Storage Auditor"))
        composeRule.onNodeWithText("Storage Auditor").assertIsDisplayed()
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Run Check"))
        composeRule.onNodeWithText("Run Check").performClick()
        composeRule.onNodeWithText("Execution Planned for Future Release").assertIsDisplayed()
        composeRule.onNodeWithText("Close").performClick()
        composeRule.onNodeWithText("Execution Planned for Future Release").assertDoesNotExist()

        // 3. DashboardViewModel stays honest when a downloaded model cannot run on Go hardware
        val goInstalled = LocalInstalledModel(
            id = CuratedLocalModels.QWEN3_0_6B_INT4.id,
            displayName = CuratedLocalModels.QWEN3_0_6B_INT4.displayName,
            filename = CuratedLocalModels.QWEN3_0_6B_INT4.filename,
            filePath = "/tmp/go.litertlm",
            sizeBytes = CuratedLocalModels.QWEN3_0_6B_INT4.sizeBytes,
            sha256 = CuratedLocalModels.QWEN3_0_6B_INT4.sha256,
            contextLengthTokens = 4096,
            estimatedRamMb = 2123,
            supportsGpu = true,
            promptFormat = LocalPromptFormat.CHAT_ML,
            sourceType = LocalModelSourceType.CURATED_DOWNLOAD,
            installedAtEpochMs = 1L,
        )
        val goLocalRepo = InMemoryLocalModelRepository(
            initialModels = listOf(goInstalled),
            initialHardware = DeviceHardwareProfile(
                supportedAbis = listOf("arm64-v8a"),
                isAbiSupported = true,
                totalRamMb = 2048L,
                availableRamMb = 800L,
                availableDiskBytes = 8L * 1024L * 1024L * 1024L,
                isLowRamDevice = true,
            ),
        )
        val vault = AndroidKeystoreCredentialVault(InMemKeyProvider(), InMemoryEncryptedCredentialStore())
        val registry = Phase2ProviderGatewayRegistry(credentialVault = vault, localModelRepository = goLocalRepo)
        val connRepo = FoundationConnectionRepository(InMemoryConnectionProfileStore(), registry, vault)
        val dashVm = DashboardViewModel(
            preferencesRepository = InMemPrefsRepo(),
            connectionRepository = connRepo,
            agentRepository = agentRepo,
            localModelRepository = goLocalRepo,
        )
        val dashState = withTimeout(5_000) {
            dashVm.uiState.first { it is AsyncState.Ready } as AsyncState.Ready
        }
        assertEquals(1, dashState.data.localModelCount)
        assertEquals(0, dashState.data.runnableLocalModelCount)
        assertEquals("Idle", dashState.data.readiness.gatewayStatusLabel)
        assertNull(dashState.data.activeModelLabel)
        assertTrue(dashState.data.localAvailability is LocalModelAvailability.DeviceUnavailable)

        // 4. ConnectionsViewModel refuses useInstalledLocalModelInChat when hardware is incompatible
        val connVm = ConnectionsViewModel(
            connectionRepository = connRepo,
            gatewayRegistry = registry,
            credentialVault = vault,
            preferencesRepository = InMemPrefsRepo(),
            localModelRepository = goLocalRepo,
        )
        val collectConn = launch(start = CoroutineStart.UNDISPATCHED) { connVm.uiState.collect {} }
        try {
            var chatOpened = false
            connVm.useInstalledLocalModelInChat(goInstalled.id) { chatOpened = true }
            val noticed = withTimeout(5_000) {
                connVm.uiState.first { !it.statusNotice.isNullOrBlank() }
            }
            assertFalse(chatOpened)
            assertTrue(noticed.statusNotice?.contains("low-memory", ignoreCase = true) == true)
        } finally {
            collectConn.cancel()
        }
    }

    @Test
    fun phase17_dashboardScreenSeparatesDownloadedFromRunnableModels() = runBlocking {
        val goInstalled = LocalInstalledModel(
            id = CuratedLocalModels.QWEN3_0_6B_INT4.id,
            displayName = CuratedLocalModels.QWEN3_0_6B_INT4.displayName,
            filename = CuratedLocalModels.QWEN3_0_6B_INT4.filename,
            filePath = "/tmp/go.litertlm",
            sizeBytes = CuratedLocalModels.QWEN3_0_6B_INT4.sizeBytes,
            sha256 = CuratedLocalModels.QWEN3_0_6B_INT4.sha256,
            contextLengthTokens = 4096,
            estimatedRamMb = 2123,
            supportsGpu = true,
            promptFormat = LocalPromptFormat.CHAT_ML,
            sourceType = LocalModelSourceType.CURATED_DOWNLOAD,
            installedAtEpochMs = 1L,
        )
        val goLocalRepo = InMemoryLocalModelRepository(
            initialModels = listOf(goInstalled),
            initialHardware = DeviceHardwareProfile(
                supportedAbis = listOf("arm64-v8a"),
                isAbiSupported = true,
                totalRamMb = 2048L,
                availableRamMb = 800L,
                availableDiskBytes = 8L * 1024L * 1024L * 1024L,
                isLowRamDevice = true,
            ),
        )
        val agentRepo = FoundationAgentRepository(InMemoryAgentBlueprintStore())
        val vault = AndroidKeystoreCredentialVault(InMemKeyProvider(), InMemoryEncryptedCredentialStore())
        val registry = Phase2ProviderGatewayRegistry(credentialVault = vault, localModelRepository = goLocalRepo)
        val connRepo = FoundationConnectionRepository(InMemoryConnectionProfileStore(), registry, vault)
        val dashVm = DashboardViewModel(
            preferencesRepository = InMemPrefsRepo(),
            connectionRepository = connRepo,
            agentRepository = agentRepo,
            localModelRepository = goLocalRepo,
        )
        val readyUiState = withTimeout(5_000) {
            dashVm.uiState.first { it is AsyncState.Ready }
        }

        composeRule.setContent {
            SypherTheme {
                DashboardScreen(
                    uiState = readyUiState,
                    onNavigate = {},
                    onToggleStep = {},
                    onMarkStepCompleted = {},
                    onResetOnboarding = {},
                )
            }
        }

        composeRule.onNode(hasText("on-device .litertlm model", substring = true)).assertIsDisplayed()
        composeRule.onNode(hasText("execution cannot run on this device", substring = true)).assertIsDisplayed()
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("1 stored · blocked"))
        composeRule.onNodeWithText("1 stored · blocked").assertIsDisplayed()
    }

    @Test
    fun phase17_settingsScreenShowsDownloadedBundlesAndBlockedExecutionOnUnsupportedHardware() {
        composeRule.setContent {
            SypherTheme {
                SettingsScreen(
                    uiState = SettingsUiState(
                        vaultPosture = testPosture,
                        localModelCount = 1,
                        localModelsDiskBytes = CuratedLocalModels.QWEN3_0_6B_INT4.sizeBytes,
                        localRuntimeBackend = LocalRuntimeBackend.AUTO,
                        localHardwareCapable = false,
                        hasLocalModelRuntime = true,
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

        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Downloaded Bundles"))
        composeRule.onNodeWithText("Downloaded Bundles").assertIsDisplayed()
        composeRule.onNode(hasText("Unsupported Device (Blocked)", substring = true)).assertIsDisplayed()
    }
}
