package labs.sypher.app.data.gateway

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import labs.sypher.app.data.local.DefaultLocalModelRepository
import labs.sypher.app.data.local.InMemoryLocalModelStore
import labs.sypher.app.data.local.LocalModelDownloader
import labs.sypher.app.data.local.MediaPipeLocalInferenceEngine
import labs.sypher.app.data.repository.FoundationConnectionRepository
import labs.sypher.app.data.repository.InMemoryChatHistoryStore
import labs.sypher.app.data.repository.InMemoryConnectionProfileStore
import labs.sypher.app.data.repository.PersistentChatRepository
import labs.sypher.app.domain.local.LocalInferenceEngine
import labs.sypher.app.domain.local.LocalInferenceEngineEvent
import labs.sypher.app.domain.local.LocalInferenceRunRequest
import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.AvailabilityState
import labs.sypher.app.domain.model.BillingConfidence
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.BillingTier
import labs.sypher.app.domain.model.ChatMessageStatus
import labs.sypher.app.domain.model.DeviceHardwareProfile
import labs.sypher.app.domain.model.DiscoveryCategory
import labs.sypher.app.domain.model.GatewayCapabilities
import labs.sypher.app.domain.model.GatewayChatMessage
import labs.sypher.app.domain.model.GatewayChatRequest
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.GatewayMessageRole
import labs.sypher.app.domain.model.GatewayProbeResult
import labs.sypher.app.domain.model.GatewayStreamEvent
import labs.sypher.app.domain.model.LocalInstalledModel
import labs.sypher.app.domain.model.LocalModelSourceType
import labs.sypher.app.domain.model.LocalPromptFormat
import labs.sypher.app.domain.model.LocalRuntimeBackend
import labs.sypher.app.domain.model.ModelDescriptor
import labs.sypher.app.domain.model.ProviderConnectionDraft
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderDescriptor
import labs.sypher.app.domain.model.ProviderKind
import labs.sypher.app.domain.model.ThemeMode
import labs.sypher.app.domain.model.UserPreferences
import labs.sypher.app.domain.repository.ConnectionMutationResult
import labs.sypher.app.domain.repository.InMemoryLocalModelRepository
import labs.sypher.app.domain.repository.PreferencesRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class LocalInferenceGatewayAndRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var appContext: Application
    private lateinit var repoScope: CoroutineScope

    private class FakeKeyProvider : KeyMaterialProvider {
        private val keys = mutableMapOf<String, SecretKey>()
        override fun getOrCreateKey(alias: String): SecretKey =
            keys.getOrPut(alias) { KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }

        override fun getExistingKey(alias: String): SecretKey? = keys[alias]
        override fun deleteKey(alias: String) {
            keys.remove(alias)
        }
    }

    private class InMemPrefs(initial: UserPreferences = UserPreferences()) : PreferencesRepository {
        private val flow = kotlinx.coroutines.flow.MutableStateFlow(initial)
        override val preferences = flow
        override suspend fun setThemeMode(mode: ThemeMode) = Unit
        override suspend fun setCompactDensity(enabled: Boolean) = Unit
        override suspend fun setShowTechnicalDetails(enabled: Boolean) = Unit
        override suspend fun toggleStepCompleted(stepId: labs.sypher.app.domain.model.OnboardingStepId) = Unit
        override suspend fun markStepCompleted(stepId: labs.sypher.app.domain.model.OnboardingStepId) = Unit
        override suspend fun resetOnboarding() = Unit
        override suspend fun setActiveSelection(connectionId: String?, modelId: String?) {
            flow.value = flow.value.copy(activeConnectionId = connectionId, activeModelId = modelId)
        }
        override suspend fun setHasChosenAccessMode(chosen: Boolean) = Unit
        override suspend fun setCloudEndpointOverride(url: String?) = Unit
        override suspend fun setDefaultBillingMode(mode: BillingMode) = Unit
    }

    private class FakeLocalInferenceEngine(
        private var hw: DeviceHardwareProfile = DeviceHardwareProfile(
            supportedAbis = listOf("arm64-v8a"),
            isAbiSupportedForMediaPipe = true,
            totalRamMb = 4096L,
            availableRamMb = 2048L,
            availableDiskBytes = 4L * 1024L * 1024L * 1024L,
        ),
        private val streamedDeltas: List<String> = listOf("Hello ", "world ", "from ", "local"),
        private val completedText: String = "Hello world from local 🚀",
    ) : LocalInferenceEngine {
        var lastRequest: LocalInferenceRunRequest? = null
        override var loadedModelId: String? = null
        override fun hardwareProfile(): DeviceHardwareProfile = hw
        override suspend fun preloadModel(model: LocalInstalledModel, preferredBackend: LocalRuntimeBackend): Result<Unit> =
            Result.success(Unit).also { loadedModelId = model.id }

        override fun streamChat(request: LocalInferenceRunRequest): Flow<LocalInferenceEngineEvent> = flow {
            lastRequest = request
            loadedModelId = request.model.id
            emit(LocalInferenceEngineEvent.Started)
            streamedDeltas.forEach { emit(LocalInferenceEngineEvent.TokenDelta(it)) }
            emit(LocalInferenceEngineEvent.Completed(fullText = completedText, inputTokens = 28, outputTokens = 6))
        }

        override suspend fun unloadModel() {
            loadedModelId = null
        }
    }

    private val localDescriptor = ProviderDescriptor(
        kind = ProviderKind.LOCAL_INFERENCE,
        protocolSummary = "On-device MediaPipe",
        requiresTlsForRemote = false,
        plannedCapabilities = GatewayCapabilities(
            supportsStreaming = true,
            supportsCancellation = true,
            supportsModelDiscovery = true,
            supportsToolCalling = false,
            supportsLocalExecution = true,
        ),
        isOperationalInCurrentVersion = true,
    )

    @Before
    fun setUp() {
        appContext = ApplicationProvider.getApplicationContext()
        repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        repoScope.cancel()
    }

    @Test
    fun `local gateway probes verified discovers on-device models and reconciles final utf8 text in chat`() = runBlocking {
        val modelFile = File(tempFolder.root, "smollm.task").apply { writeBytes(ByteArray(4096) { 3 }) }
        val installed = LocalInstalledModel(
            id = "smollm-135m-instruct-q8",
            displayName = "SmolLM 135M Instruct",
            filename = "smollm.task",
            filePath = modelFile.absolutePath,
            sizeBytes = 4096L,
            sha256 = "a".repeat(64),
            contextLengthTokens = 1280,
            estimatedRamMb = 579,
            supportsGpu = false,
            promptFormat = LocalPromptFormat.CHAT_ML,
            sourceType = LocalModelSourceType.CURATED_DOWNLOAD,
            licenseLabel = "Apache-2.0",
            installedAtEpochMs = 100L,
        )

        val localRepo = InMemoryLocalModelRepository(
            initialModels = listOf(installed),
            initialBackend = LocalRuntimeBackend.CPU,
        )
        val fakeEngine = FakeLocalInferenceEngine(
            // Simulate split UTF-8 byte-BPE deltas where finalText cleans up trailing emoji
            streamedDeltas = listOf("Hello ", "\uFFFD"),
            completedText = "Hello 🚀",
        )

        val vault = AndroidKeystoreCredentialVault(FakeKeyProvider(), InMemoryEncryptedCredentialStore())
        val registry = Phase2ProviderGatewayRegistry(
            credentialVault = vault,
            localModelRepository = localRepo,
            localInferenceEngine = fakeEngine,
        )
        val connectionRepo = FoundationConnectionRepository(
            store = InMemoryConnectionProfileStore(),
            gatewayRegistry = registry,
            credentialVault = vault,
        )
        val saved = connectionRepo.saveConnection(
            draft = ProviderConnectionDraft(
                displayName = "On-Device Local",
                kind = ProviderKind.LOCAL_INFERENCE,
                baseUrl = "local://on-device",
                authScheme = AuthScheme.NONE_LOCAL,
                billingMode = BillingMode.FREE_ONLY,
            ),
        ) as ConnectionMutationResult.Saved

        val probe = connectionRepo.probeConnection(saved.profile.id)
        assertTrue("Expected Verified probe, got $probe", probe is GatewayProbeResult.Verified)
        val verifiedProbe = probe as GatewayProbeResult.Verified
        assertEquals(1, verifiedProbe.models.size)
        val modelDesc = verifiedProbe.models.single()
        assertEquals(DiscoveryCategory.ON_DEVICE, modelDesc.category)
        assertEquals(BillingTier.FREE, modelDesc.billingTier)
        assertEquals(BillingConfidence.VERIFIED_ZERO_PRICE, modelDesc.billingConfidence)
        assertEquals("local", modelDesc.sourceId)
        assertFalse(modelDesc.isManagedCloud)

        val prefs = InMemPrefs(
            UserPreferences(
                activeConnectionId = saved.profile.id,
                activeModelId = installed.id,
            ),
        )
        val chatStore = InMemoryChatHistoryStore()
        val chatRepo = PersistentChatRepository(
            historyStore = chatStore,
            connectionRepository = connectionRepo,
            preferencesRepository = prefs,
            gatewayRegistry = registry,
        )
        chatRepo.sendMessage("Say hi")
        val finalMessages = chatRepo.messages.first { msgs ->
            msgs.any { it.role == labs.sypher.app.domain.model.ChatRole.ASSISTANT && it.status == ChatMessageStatus.COMPLETED }
        }
        val assistantMsg = finalMessages.last()
        assertEquals("Hello 🚀", assistantMsg.content)
        assertEquals(28, assistantMsg.inputTokens)
        assertEquals(6, assistantMsg.outputTokens)
        assertEquals(LocalRuntimeBackend.CPU, fakeEngine.lastRequest?.preferredBackend)
    }

    @Test
    fun `local gateway blocks unsupported abi empty catalog and non-free models in free_only`() = runBlocking {
        val localRepo = InMemoryLocalModelRepository()
        val unsupportedAbiEngine = FakeLocalInferenceEngine(
            hw = DeviceHardwareProfile(
                supportedAbis = listOf("armeabi"),
                isAbiSupportedForMediaPipe = false,
                totalRamMb = 2048L,
            ),
        )
        val abiGateway = LocalInferenceGateway(localDescriptor, localRepo, unsupportedAbiEngine)
        val profile = ProviderConnectionProfile(
            id = "local-1",
            displayName = "Local",
            kind = ProviderKind.LOCAL_INFERENCE,
            baseUrl = "local://on-device",
            authScheme = AuthScheme.NONE_LOCAL,
            credentialState = labs.sypher.app.domain.model.CredentialStorageState.NOT_REQUIRED,
            status = labs.sypher.app.domain.model.ConnectionStatus.DRAFT_UNVERIFIED,
            notes = "",
            createdAtEpochMs = 1L,
            billingMode = BillingMode.FREE_ONLY,
        )

        val abiProbe = abiGateway.probeConnection(profile)
        assertTrue(abiProbe is GatewayProbeResult.Failed)
        assertTrue((abiProbe as GatewayProbeResult.Failed).failure is GatewayFailure.UnsupportedProvider)

        val supportedEngine = FakeLocalInferenceEngine()
        val emptyGateway = LocalInferenceGateway(localDescriptor, localRepo, supportedEngine)
        val emptyProbe = emptyGateway.probeConnection(profile)
        assertTrue(emptyProbe is GatewayProbeResult.Failed)
        assertTrue((emptyProbe as GatewayProbeResult.Failed).failure is GatewayFailure.UnsupportedProvider)

        // Spoofed/paid model blocked by FREE_ONLY policy
        val spoofedProfile = profile.copy(
            discoveredModels = listOf(
                ModelDescriptor(
                    id = "spoof-paid",
                    displayName = "Spoof Paid",
                    sourceConnectionId = profile.id,
                    category = DiscoveryCategory.ON_DEVICE,
                    billingTier = BillingTier.PAID,
                    billingConfidence = BillingConfidence.PAID_ALLOWED,
                ),
            ),
        )
        val blocked = emptyGateway.streamCompletion(
            spoofedProfile,
            GatewayChatRequest("r1", "spoof-paid", listOf(GatewayChatMessage(GatewayMessageRole.USER, "hi"))),
        ).toList().single() as GatewayStreamEvent.Failed
        assertTrue(blocked.failure is GatewayFailure.Http)
        assertEquals(403, (blocked.failure as GatewayFailure.Http).httpStatus)
    }

    @Test
    fun `mediapipe engine safely checks abi and missing files on jvm without native jni crash`() = runBlocking {
        val engine = MediaPipeLocalInferenceEngine(
            context = appContext,
            modelsDirectory = tempFolder.root,
            abiOverride = listOf("armeabi"),
        )
        val fakeModel = LocalInstalledModel(
            id = "test-model",
            displayName = "Test",
            filename = "missing.task",
            filePath = File(tempFolder.root, "missing.task").absolutePath,
            sizeBytes = 4096L,
            sha256 = "b".repeat(64),
            contextLengthTokens = 1280,
            estimatedRamMb = 500,
            supportsGpu = false,
            promptFormat = LocalPromptFormat.CHAT_ML,
            sourceType = LocalModelSourceType.CUSTOM_IMPORT,
            installedAtEpochMs = 1L,
        )

        val events = engine.streamChat(
            LocalInferenceRunRequest(
                model = fakeModel,
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hello")),
            ),
        ).toList()
        assertEquals(1, events.size)
        assertTrue(events.single() is LocalInferenceEngineEvent.Failed)
        val fail = (events.single() as LocalInferenceEngineEvent.Failed).failure
        assertTrue(fail is GatewayFailure.UnsupportedProvider)

        val supportedAbiEngine = MediaPipeLocalInferenceEngine(
            context = appContext,
            modelsDirectory = tempFolder.root,
            abiOverride = listOf("arm64-v8a"),
        )
        val missingEvents = supportedAbiEngine.streamChat(
            LocalInferenceRunRequest(
                model = fakeModel,
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hello")),
            ),
        ).toList()
        assertTrue(missingEvents.single() is LocalInferenceEngineEvent.Failed)
    }

    @Test
    fun `default local model repository imports custom task files validates extensions and deletes cleanly`() = runBlocking {
        val store = InMemoryLocalModelStore()
        val modelsDir = File(tempFolder.root, "imported_models").apply { mkdirs() }
        val repo = DefaultLocalModelRepository(
            context = appContext,
            store = store,
            downloader = LocalModelDownloader(),
            inferenceEngine = FakeLocalInferenceEngine(),
            modelsDir = modelsDir,
            repositoryScope = repoScope,
        )

        // Reject non-.task extension
        val gguf = File(tempFolder.root, "llama.gguf").apply { writeBytes(ByteArray(2048) { 9 }) }
        val badExtResult = repo.importLocalTaskFile(Uri.fromFile(gguf))
        assertTrue(badExtResult.isFailure)

        // Reject HTML pretending to be .task
        val htmlTask = File(tempFolder.root, "fake_error.task").apply {
            writeText("<html><body>404 Not Found</body></html>" + " ".repeat(2048))
        }
        val htmlResult = repo.importLocalTaskFile(Uri.fromFile(htmlTask))
        assertTrue(htmlResult.isFailure)

        // Accept valid binary .task with inferred Gemma template & context length
        val validTask = File(tempFolder.root, "gemma-2b-it_ekv2048.task").apply {
            writeBytes(ByteArray(4096) { (it % 127).toByte() })
        }
        val okResult = repo.importLocalTaskFile(Uri.fromFile(validTask))
        assertTrue(okResult.isSuccess)
        val imported = okResult.getOrThrow()
        assertEquals(LocalPromptFormat.GEMMA, imported.promptFormat)
        assertEquals(2048, imported.contextLengthTokens)
        assertEquals(LocalModelSourceType.CUSTOM_IMPORT, imported.sourceType)
        assertTrue(File(imported.filePath).isFile)
        assertEquals(1, repo.installedModels.first().size)

        repo.deleteInstalledModel(imported.id)
        assertFalse(File(imported.filePath).exists())
        assertTrue(repo.installedModels.first().isEmpty())
    }
}
