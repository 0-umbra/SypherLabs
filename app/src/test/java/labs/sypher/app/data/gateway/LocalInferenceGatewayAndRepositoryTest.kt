package labs.sypher.app.data.gateway

import android.app.Application
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import labs.sypher.app.data.local.DataStoreLocalModelStore
import labs.sypher.app.data.local.DefaultLocalModelRepository
import labs.sypher.app.data.local.InMemoryLocalModelStore
import labs.sypher.app.data.local.LiteRtLmLocalInferenceEngine
import labs.sypher.app.data.local.LocalModelDownloader
import labs.sypher.app.data.local.LocalModelFormatCheck
import labs.sypher.app.data.local.LocalModelIntegrity
import labs.sypher.app.data.local.PromotionStage
import labs.sypher.app.data.local.SimulatedProcessTerminationError
import labs.sypher.app.data.repository.DataStoreConnectionProfileStore
import labs.sypher.app.data.repository.FoundationConnectionRepository
import labs.sypher.app.data.repository.InMemoryChatHistoryStore
import labs.sypher.app.data.repository.InMemoryConnectionProfileStore
import labs.sypher.app.data.repository.PersistentChatRepository
import labs.sypher.app.domain.local.LocalInferenceEngine
import labs.sypher.app.domain.local.LocalInferenceEngineEvent
import labs.sypher.app.domain.local.LocalInferenceRunRequest
import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.BillingConfidence
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.BillingTier
import labs.sypher.app.domain.model.ChatMessageStatus
import labs.sypher.app.domain.model.ChatRole
import labs.sypher.app.domain.model.CuratedLocalModels
import labs.sypher.app.domain.model.DeviceHardwareProfile
import labs.sypher.app.domain.model.DiscoveryCategory
import labs.sypher.app.domain.model.GatewayCapabilities
import labs.sypher.app.domain.model.GatewayChatMessage
import labs.sypher.app.domain.model.GatewayChatRequest
import labs.sypher.app.domain.model.GatewayChatResponse
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.GatewayMessageRole
import labs.sypher.app.domain.model.GatewayProbeResult
import labs.sypher.app.domain.model.GatewayStreamEvent
import labs.sypher.app.domain.model.LocalDownloadStatus
import labs.sypher.app.domain.model.LocalEngineLifecycleState
import labs.sypher.app.domain.model.LocalEngineStatus
import labs.sypher.app.domain.model.LocalInstalledModel
import labs.sypher.app.domain.model.LocalModelContainerMetadata
import labs.sypher.app.domain.model.LocalModelSourceType
import labs.sypher.app.domain.model.LocalModelTrustState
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
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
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
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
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
            isAbiSupported = true,
            totalRamMb = 6144L,
            availableRamMb = 3072L,
            availableDiskBytes = 8L * 1024L * 1024L * 1024L,
            isLowRamDevice = false,
        ),
        private val streamedDeltas: List<String> = listOf("Hello ", "world ", "from ", "local"),
        private val completedText: String = "Hello world from local 🚀",
        private val nativeReady: Boolean = true,
        private val containerInspectOverride: ((File) -> Result<LocalModelContainerMetadata>)? = null,
    ) : LocalInferenceEngine {
        var lastRequest: LocalInferenceRunRequest? = null
        override var loadedModelId: String? = null
        private val _status = kotlinx.coroutines.flow.MutableStateFlow(LocalEngineStatus())
        override val engineStatus: kotlinx.coroutines.flow.StateFlow<LocalEngineStatus> = _status
        override fun hardwareProfile(): DeviceHardwareProfile = hw
        override fun isNativeRuntimeReady(): Boolean = nativeReady
        override suspend fun inspectContainer(modelFile: File): Result<LocalModelContainerMetadata> =
            containerInspectOverride?.invoke(modelFile) ?: super.inspectContainer(modelFile)

        override suspend fun preloadModel(model: LocalInstalledModel, preferredBackend: LocalRuntimeBackend): Result<Unit> {
            loadedModelId = model.id
            _status.value = LocalEngineStatus(
                lifecycleState = LocalEngineLifecycleState.READY,
                modelId = model.id,
                activeBackend = if (preferredBackend == LocalRuntimeBackend.AUTO) LocalRuntimeBackend.CPU else preferredBackend,
            )
            return Result.success(Unit)
        }

        override fun streamChat(request: LocalInferenceRunRequest): Flow<LocalInferenceEngineEvent> = flow {
            lastRequest = request
            loadedModelId = request.model.id
            _status.value = LocalEngineStatus(
                lifecycleState = LocalEngineLifecycleState.READY,
                modelId = request.model.id,
                activeBackend = if (request.preferredBackend == LocalRuntimeBackend.AUTO) LocalRuntimeBackend.CPU else request.preferredBackend,
            )
            emit(LocalInferenceEngineEvent.Started)
            streamedDeltas.forEach { emit(LocalInferenceEngineEvent.TokenDelta(it)) }
            emit(LocalInferenceEngineEvent.Completed(fullText = completedText, inputTokens = 28, outputTokens = 6))
        }

        override suspend fun unloadModel() {
            loadedModelId = null
            _status.value = LocalEngineStatus()
        }
    }

    private val localDescriptor = ProviderDescriptor(
        kind = ProviderKind.LOCAL_INFERENCE,
        protocolSummary = "On-device LiteRT-LM",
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

    private fun writeValidLiteRtLm(file: File, size: Int = 4096): Pair<Long, String> {
        val bytes = ByteArray(size) { ((it * 5 + 3) % 251).toByte() }.also {
            val prefix = LocalModelIntegrity.buildValidHeaderPrefix()
            System.arraycopy(prefix, 0, it, 0, minOf(prefix.size, it.size))
        }
        file.writeBytes(bytes)
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(Locale.ROOT, it) }
        return bytes.size.toLong() to sha
    }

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
    fun `local gateway probes verified distinguishes trust state and persists through DataStoreConnectionProfileStore`() = runBlocking {
        val modelFile = File(tempFolder.root, "custom-qwen.litertlm")
        val (sizeBytes, shaHex) = writeValidLiteRtLm(modelFile)
        val installed = LocalInstalledModel(
            id = "custom-qwen3-test",
            displayName = "Custom Qwen3",
            filename = "custom-qwen.litertlm",
            filePath = modelFile.absolutePath,
            sizeBytes = sizeBytes,
            sha256 = shaHex,
            contextLengthTokens = 4096,
            estimatedRamMb = 2123,
            supportsGpu = false,
            promptFormat = LocalPromptFormat.CHAT_ML,
            sourceType = LocalModelSourceType.CUSTOM_IMPORT,
            licenseLabel = "Custom .litertlm (Unverified)",
            installedAtEpochMs = 100L,
            trustState = LocalModelTrustState.UNVERIFIED_CUSTOM_IMPORT,
        )

        val localRepo = InMemoryLocalModelRepository(
            initialModels = listOf(installed),
            initialBackend = LocalRuntimeBackend.CPU,
        )
        val fakeEngine = FakeLocalInferenceEngine(
            streamedDeltas = listOf("Hello ", "\uFFFD"),
            completedText = "Hello 🚀",
        )

        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ds: DataStore<Preferences> = PreferenceDataStoreFactory.create(
                scope = dsScope,
                produceFile = { tempFolder.newFile("conn_trust.preferences_pb") },
            )
            val vault = AndroidKeystoreCredentialVault(FakeKeyProvider(), InMemoryEncryptedCredentialStore())
            val registry = Phase2ProviderGatewayRegistry(
                credentialVault = vault,
                localModelRepository = localRepo,
                localInferenceEngine = fakeEngine,
            )
            val connectionStore = DataStoreConnectionProfileStore(ds)
            val connectionRepo = FoundationConnectionRepository(
                store = connectionStore,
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
            assertEquals(BillingConfidence.OPERATOR_ASSERTED_FREE, modelDesc.billingConfidence)
            assertEquals(LocalModelTrustState.UNVERIFIED_CUSTOM_IMPORT, modelDesc.localTrustState)

            // Verify PersistedModelRecord round-trips localTrustState faithfully
            val persisted = connectionRepo.connections.first().single().discoveredModels.single()
            assertEquals(LocalModelTrustState.UNVERIFIED_CUSTOM_IMPORT, persisted.localTrustState)

            val prefs = InMemPrefs(
                UserPreferences(
                    activeConnectionId = saved.profile.id,
                    activeModelId = installed.id,
                ),
            )
            val chatRepo = PersistentChatRepository(
                historyStore = InMemoryChatHistoryStore(),
                connectionRepository = connectionRepo,
                preferencesRepository = prefs,
                gatewayRegistry = registry,
            )
            chatRepo.sendMessage("Say hi")
            val finalMessages = chatRepo.messages.first { msgs ->
                msgs.any { it.role == ChatRole.ASSISTANT && it.status == ChatMessageStatus.COMPLETED }
            }
            val assistantMsg = finalMessages.last()
            assertEquals("Hello 🚀", assistantMsg.content)
            assertEquals(28, assistantMsg.inputTokens)
            assertEquals(6, assistantMsg.outputTokens)
            assertEquals(LocalRuntimeBackend.CPU, fakeEngine.lastRequest?.preferredBackend)
        } finally {
            dsScope.cancel()
        }
    }

    @Test
    fun `local gateway blocks 32-bit abi low ram tampered sha256 and non-free models in free_only`() = runBlocking {
        val localRepo = InMemoryLocalModelRepository()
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

        // 32-bit armeabi-v7a must be rejected for LiteRT-LM (64-bit only)
        val abi32Engine = FakeLocalInferenceEngine(
            hw = DeviceHardwareProfile(
                supportedAbis = listOf("armeabi-v7a"),
                isAbiSupported = false,
                totalRamMb = 4096L,
                availableRamMb = 2048L,
            ),
        )
        val abiProbe = LocalInferenceGateway(localDescriptor, localRepo, abi32Engine).probeConnection(profile)
        assertTrue(abiProbe is GatewayProbeResult.Failed)
        assertTrue((abiProbe as GatewayProbeResult.Failed).failure is GatewayFailure.UnsupportedProvider)

        // isLowRamDevice must be rejected
        val lowRamEngine = FakeLocalInferenceEngine(
            hw = DeviceHardwareProfile(
                supportedAbis = listOf("arm64-v8a"),
                isAbiSupported = true,
                totalRamMb = 4096L,
                availableRamMb = 2048L,
                isLowRamDevice = true,
            ),
        )
        val lowRamProbe = LocalInferenceGateway(localDescriptor, localRepo, lowRamEngine).probeConnection(profile)
        assertTrue(lowRamProbe is GatewayProbeResult.Failed)
        assertTrue((lowRamProbe as GatewayProbeResult.Failed).failure is GatewayFailure.UnsupportedProvider)

        // Tampered model SHA-256 must fail streamCompletion before calling inferenceEngine
        val modelFile = File(tempFolder.root, "tampered.litertlm")
        val (sizeBytes, _) = writeValidLiteRtLm(modelFile)
        val tamperedModel = LocalInstalledModel(
            id = "tampered-1",
            displayName = "Tampered",
            filename = "tampered.litertlm",
            filePath = modelFile.absolutePath,
            sizeBytes = sizeBytes,
            sha256 = "f".repeat(64),
            contextLengthTokens = 4096,
            estimatedRamMb = 2123,
            supportsGpu = false,
            promptFormat = LocalPromptFormat.CHAT_ML,
            sourceType = LocalModelSourceType.CUSTOM_IMPORT,
            installedAtEpochMs = 1L,
        )
        val tamperedRepo = InMemoryLocalModelRepository(initialModels = listOf(tamperedModel))
        val healthyEngine = FakeLocalInferenceEngine()
        val gateway = LocalInferenceGateway(localDescriptor, tamperedRepo, healthyEngine)
        val tamperedProfile = profile.copy(
            discoveredModels = listOf(
                ModelDescriptor(
                    id = tamperedModel.id,
                    displayName = tamperedModel.displayName,
                    sourceConnectionId = profile.id,
                    category = DiscoveryCategory.ON_DEVICE,
                    billingTier = BillingTier.FREE,
                    billingConfidence = BillingConfidence.OPERATOR_ASSERTED_FREE,
                    localTrustState = LocalModelTrustState.UNVERIFIED_CUSTOM_IMPORT,
                ),
            ),
        )
        val tamperedStream = gateway.streamCompletion(
            tamperedProfile,
            GatewayChatRequest("r1", tamperedModel.id, listOf(GatewayChatMessage(GatewayMessageRole.USER, "hi"))),
        ).toList().single() as GatewayStreamEvent.Failed
        assertTrue(tamperedStream.failure is GatewayFailure.SecurityBlocked)
        assertTrue(tamperedStream.failure.userMessage.contains("SHA-256"))

        // Spoofed paid model blocked by FREE_ONLY policy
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
        val blocked = gateway.streamCompletion(
            spoofedProfile,
            GatewayChatRequest("r2", "spoof-paid", listOf(GatewayChatMessage(GatewayMessageRole.USER, "hi"))),
        ).toList().single() as GatewayStreamEvent.Failed
        assertTrue(blocked.failure is GatewayFailure.Http)
        assertEquals(403, (blocked.failure as GatewayFailure.Http).httpStatus)
    }

    @Test
    fun `litertlm engine rejects unsupported abi low available ram and non-LITERTLM files without native jni crash`() = runBlocking {
        val validFile = File(tempFolder.root, "test.litertlm")
        val (sizeBytes, shaHex) = writeValidLiteRtLm(validFile)
        val validModel = LocalInstalledModel(
            id = "test-model",
            displayName = "Test Qwen3",
            filename = "test.litertlm",
            filePath = validFile.absolutePath,
            sizeBytes = sizeBytes,
            sha256 = shaHex,
            contextLengthTokens = 4096,
            estimatedRamMb = 2123,
            recommendedMinDeviceRamMb = 3584,
            minAvailableRamMb = 1200,
            supportsGpu = false,
            promptFormat = LocalPromptFormat.CHAT_ML,
            sourceType = LocalModelSourceType.CUSTOM_IMPORT,
            installedAtEpochMs = 1L,
        )

        val engine32 = LiteRtLmLocalInferenceEngine(
            modelsDirectory = tempFolder.root,
            hardwareProfileProvider = {
                DeviceHardwareProfile(
                    supportedAbis = listOf("armeabi-v7a"),
                    isAbiSupported = false,
                    totalRamMb = 6144L,
                    availableRamMb = 3000L,
                )
            },
        )
        val abiEvents = engine32.streamChat(
            LocalInferenceRunRequest(validModel, listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hello"))),
        ).toList()
        assertEquals(1, abiEvents.size)
        assertTrue((abiEvents.single() as LocalInferenceEngineEvent.Failed).failure is GatewayFailure.UnsupportedProvider)

        val lowAvailEngine = LiteRtLmLocalInferenceEngine(
            modelsDirectory = tempFolder.root,
            hardwareProfileProvider = {
                DeviceHardwareProfile(
                    supportedAbis = listOf("arm64-v8a"),
                    isAbiSupported = true,
                    totalRamMb = 4096L,
                    availableRamMb = 600L, // below 1200 MB headroom
                )
            },
        )
        val availEvents = lowAvailEngine.streamChat(
            LocalInferenceRunRequest(validModel, listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hello"))),
        ).toList()
        assertEquals(1, availEvents.size)
        assertTrue((availEvents.single() as LocalInferenceEngineEvent.Failed).failure is GatewayFailure.UnsupportedProvider)

        // Legacy ZIP/.task header disguised as .litertlm rejected before native Engine
        val fakeZip = File(tempFolder.root, "disguised.litertlm").apply {
            writeBytes(ByteArray(2048).apply {
                this[0] = 'P'.code.toByte()
                this[1] = 'K'.code.toByte()
            })
        }
        val fakeZipSha = MessageDigest.getInstance("SHA-256").digest(fakeZip.readBytes())
            .joinToString("") { "%02x".format(Locale.ROOT, it) }
        val zipModel = validModel.copy(filePath = fakeZip.absolutePath, sizeBytes = fakeZip.length(), sha256 = fakeZipSha)
        val eligibleEngine = LiteRtLmLocalInferenceEngine(
            modelsDirectory = tempFolder.root,
            hardwareProfileProvider = {
                DeviceHardwareProfile(
                    supportedAbis = listOf("arm64-v8a"),
                    isAbiSupported = true,
                    totalRamMb = 6144L,
                    availableRamMb = 3000L,
                )
            },
        )
        val zipEvents = eligibleEngine.streamChat(
            LocalInferenceRunRequest(zipModel, listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hello"))),
        ).toList()
        assertTrue(zipEvents.single() is LocalInferenceEngineEvent.Failed)
    }

    @Test
    fun `default local model repository enforces hardware gating validates LITERTLM imports and awaits cancel cleanup`() = runBlocking {
        val store = InMemoryLocalModelStore()
        val modelsDir = File(tempFolder.root, "imported_models").apply { mkdirs() }

        // Insufficient storage blocks curated downloads cleanly without network calls
        val lowDiskRepo = DefaultLocalModelRepository(
            context = appContext,
            store = store,
            downloader = LocalModelDownloader(),
            inferenceEngine = FakeLocalInferenceEngine(
                hw = DeviceHardwareProfile(
                    supportedAbis = listOf("arm64-v8a"),
                    isAbiSupported = true,
                    totalRamMb = 6144L,
                    availableRamMb = 3072L,
                    availableDiskBytes = 100L * 1024L * 1024L,
                ),
            ),
            modelsDir = modelsDir,
            repositoryScope = repoScope,
        )
        lowDiskRepo.startDownload(CuratedLocalModels.QWEN3_0_6B_INT4)
        val blockedTransfer = lowDiskRepo.transferStates.value[CuratedLocalModels.QWEN3_0_6B_INT4.id]
        assertEquals(LocalDownloadStatus.FAILED, blockedTransfer?.status)
        assertTrue(blockedTransfer?.errorMessage?.contains("storage", ignoreCase = true) == true)

        // Eligible 6 GB repository validates custom .litertlm import rigorously
        val repo = DefaultLocalModelRepository(
            context = appContext,
            store = store,
            downloader = LocalModelDownloader(),
            inferenceEngine = FakeLocalInferenceEngine(),
            modelsDir = modelsDir,
            repositoryScope = repoScope,
        )

        // Reject .task extension
        val taskFile = File(tempFolder.root, "legacy.task").apply { writeBytes(ByteArray(2048) { 9 }) }
        assertTrue(repo.importLocalModelFile(Uri.fromFile(taskFile)).isFailure)

        // Reject ZIP magic disguised as .litertlm
        val disguisedZip = File(tempFolder.root, "disguised.litertlm").apply {
            writeBytes(ByteArray(2048).apply {
                this[0] = 'P'.code.toByte()
                this[1] = 'K'.code.toByte()
            })
        }
        val zipImport = repo.importLocalModelFile(Uri.fromFile(disguisedZip))
        assertTrue(zipImport.isFailure)
        assertTrue(zipImport.exceptionOrNull()?.message?.contains(".task") == true)

        // Reject HTML pretending to be .litertlm
        val htmlModel = File(tempFolder.root, "fake_error.litertlm").apply {
            writeText("<html><body>404 Not Found</body></html>" + " ".repeat(2048))
        }
        assertTrue(repo.importLocalModelFile(Uri.fromFile(htmlModel)).isFailure)

        // Accept valid LITERTLM file with UNVERIFIED_CUSTOM_IMPORT trust state
        val validModel = File(tempFolder.root, "gemma-3-1b.litertlm")
        writeValidLiteRtLm(validModel)
        val okResult = repo.importLocalModelFile(Uri.fromFile(validModel))
        assertTrue("Import failed: ${okResult.exceptionOrNull()}", okResult.isSuccess)
        val imported = okResult.getOrThrow()
        assertEquals(LocalPromptFormat.GEMMA, imported.promptFormat)
        assertEquals(LocalModelSourceType.CUSTOM_IMPORT, imported.sourceType)
        assertEquals(LocalModelTrustState.UNVERIFIED_CUSTOM_IMPORT, imported.trustState)
        assertTrue(LocalModelIntegrity.hasValidLiteRtLmHeader(File(imported.filePath)))
        assertEquals(1, repo.installedModels.first().size)

        repo.deleteInstalledModel(imported.id)
        assertFalse(File(imported.filePath).exists())
        assertTrue(repo.installedModels.first().isEmpty())

        // Verify cancelDownloadAndAwait joins active job before deleting .part file
        val slowBytes = ByteArray(4 * 1024 * 1024) { 1 }.also { buf ->
            val prefix = LocalModelIntegrity.buildValidHeaderPrefix()
            System.arraycopy(prefix, 0, buf, 0, prefix.size)
        }
        val slowServer = MockWebServer().apply {
            start()
            enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(Buffer().write(slowBytes))
                    .throttleBody(16 * 1024, 50, TimeUnit.MILLISECONDS),
            )
        }
        try {
            val spec = CuratedLocalModels.QWEN3_0_6B_INT4.copy(
                downloadUrl = slowServer.url("/slow.litertlm").toString(),
                sizeBytes = 4L * 1024L * 1024L,
            )
            val dlRepo = DefaultLocalModelRepository(
                context = appContext,
                store = InMemoryLocalModelStore(),
                downloader = LocalModelDownloader(
                    baseClient = OkHttpClient(),
                    allowLoopbackHttpForTesting = true,
                    diskSpaceProvider = { 8L * 1024L * 1024L * 1024L },
                ),
                inferenceEngine = FakeLocalInferenceEngine(),
                modelsDir = modelsDir,
                repositoryScope = repoScope,
            )
            dlRepo.startDownload(spec)
            delay(120)
            dlRepo.cancelDownloadAndAwait(spec.id, discardPartial = true)
            assertFalse(File(modelsDir, "${spec.filename}.part").exists())
            assertFalse(dlRepo.transferStates.value.containsKey(spec.id))
        } finally {
            slowServer.shutdown()
        }
    }

    @Test
    fun `Phase 9 empty local completion fails closed in gateway sendCompletion and PersistentChatRepository`() = runBlocking {
        val modelFile = File(tempFolder.root, "empty_test.litertlm")
        val (size, sha) = writeValidLiteRtLm(modelFile)
        val installed = LocalInstalledModel(
            id = "empty-local",
            displayName = "Empty Local Model",
            filename = modelFile.name,
            filePath = modelFile.absolutePath,
            sizeBytes = size,
            sha256 = sha,
            contextLengthTokens = 2048,
            estimatedRamMb = 2048,
            supportsGpu = false,
            promptFormat = LocalPromptFormat.CHAT_ML,
            sourceType = LocalModelSourceType.CUSTOM_IMPORT,
            licenseLabel = "Custom .litertlm (Unverified)",
            installedAtEpochMs = 1L,
            trustState = LocalModelTrustState.UNVERIFIED_CUSTOM_IMPORT,
        )
        val localRepo = InMemoryLocalModelRepository(
            initialModels = listOf(installed),
            initialBackend = LocalRuntimeBackend.CPU,
        )
        val emptyEngine = FakeLocalInferenceEngine(
            streamedDeltas = emptyList(),
            completedText = "",
        )
        val gateway = LocalInferenceGateway(localDescriptor, localRepo, emptyEngine)
        val profile = ProviderConnectionProfile(
            id = "local-empty",
            displayName = "On-Device Local",
            kind = ProviderKind.LOCAL_INFERENCE,
            baseUrl = "local://on-device",
            authScheme = AuthScheme.NONE_LOCAL,
            credentialState = labs.sypher.app.domain.model.CredentialStorageState.NOT_REQUIRED,
            status = labs.sypher.app.domain.model.ConnectionStatus.VERIFIED,
            notes = "",
            createdAtEpochMs = 1L,
            billingMode = BillingMode.FREE_ONLY,
        )

        val probeResult = gateway.probeConnection(profile) as GatewayProbeResult.Verified
        val probedProfile = profile.copy(discoveredModels = probeResult.models)
        val directResp = gateway.sendCompletion(
            probedProfile,
            GatewayChatRequest(
                requestId = "req-empty-local",
                modelId = installed.id,
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hello")),
            ),
        )
        assertTrue("Expected Failed, got $directResp", directResp is GatewayChatResponse.Failed)
        assertTrue(
            "Expected MalformedResponse, got ${(directResp as GatewayChatResponse.Failed).failure}",
            directResp.failure is GatewayFailure.MalformedResponse,
        )

        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ds: DataStore<Preferences> = PreferenceDataStoreFactory.create(
                scope = dsScope,
                produceFile = { tempFolder.newFile("conn_empty.preferences_pb") },
            )
            val vault = AndroidKeystoreCredentialVault(FakeKeyProvider(), InMemoryEncryptedCredentialStore())
            val registry = Phase2ProviderGatewayRegistry(
                credentialVault = vault,
                localModelRepository = localRepo,
                localInferenceEngine = emptyEngine,
            )
            val connectionRepo = FoundationConnectionRepository(
                store = DataStoreConnectionProfileStore(ds),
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
            connectionRepo.probeConnection(saved.profile.id)

            val prefs = InMemPrefs(
                UserPreferences(
                    activeConnectionId = saved.profile.id,
                    activeModelId = installed.id,
                ),
            )
            val chatRepo = PersistentChatRepository(
                historyStore = InMemoryChatHistoryStore(),
                connectionRepository = connectionRepo,
                preferencesRepository = prefs,
                gatewayRegistry = registry,
            )
            chatRepo.sendMessage("Hi local")
            val msgs = chatRepo.messages.first { list ->
                list.any { it.status == ChatMessageStatus.FAILED }
            }
            val failed = msgs.last()
            assertEquals(ChatRole.ERROR, failed.role)
            assertTrue(failed.retryable)
            assertTrue(failed.statusLabel.contains("Bad Response"))
            assertTrue(failed.content.contains("without returning any response text"))
        } finally {
            dsScope.cancel()
        }
    }

    @Test
    fun `Phase 14 repository cleans stale staging artifacts detects corrupted models rejects incompatible imports and guards rapid restart`() = runBlocking {
        val modelsDir = File(tempFolder.root, "repo_hygiene_models").apply { mkdirs() }
        // Create stale orphan .part + stale .bak alongside a VERIFIED installed model + one valid catalog resumable .part
        val orphanImportPart = File(modelsDir, "custom-abandoned.litertlm.part").apply { writeBytes(ByteArray(128) { 1 }) }
        val healthyFile = File(modelsDir, "healthy-custom.litertlm")
        val (healthySize, healthySha) = writeValidLiteRtLm(healthyFile)
        val staleBak = File(modelsDir, "healthy-custom.litertlm.bak").apply { writeBytes(ByteArray(128) { 2 }) }
        val unrelatedUserBak = File(modelsDir, "user-notes.bak").apply { writeText("preserve user notes") }
        val invalidCatalogPart = File(modelsDir, "${CuratedLocalModels.QWEN3_0_6B_INT8.filename}.part").apply {
            writeText("<html>invalid</html>")
        }
        val validCatalogPart = File(modelsDir, "${CuratedLocalModels.QWEN3_0_6B_INT4.filename}.part").apply {
            val bytes = ByteArray(1024) { 7 }
            val prefix = LocalModelIntegrity.buildValidHeaderPrefix()
            System.arraycopy(prefix, 0, bytes, 0, prefix.size)
            writeBytes(bytes)
        }

        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val ds: DataStore<Preferences> = PreferenceDataStoreFactory.create(
            scope = dsScope,
            produceFile = { tempFolder.newFile("phase14_repo_hygiene.preferences_pb") },
        )
        val store = DataStoreLocalModelStore(ds, verifyFilesExistOnDisk = true)
        store.upsertInstalledModel(
            LocalInstalledModel(
                id = "healthy-custom-id",
                displayName = "Healthy Custom Model",
                filename = healthyFile.name,
                filePath = healthyFile.absolutePath,
                sizeBytes = healthySize,
                sha256 = healthySha,
                contextLengthTokens = 4096,
                estimatedRamMb = 2000,
                supportsGpu = false,
                promptFormat = LocalPromptFormat.CHAT_ML,
                sourceType = LocalModelSourceType.CUSTOM_IMPORT,
                installedAtEpochMs = 1L,
            ),
        )
        // Pre-seed a broken persisted model record whose file disappeared
        store.upsertInstalledModel(
            LocalInstalledModel(
                id = "missing-broken-id",
                displayName = "Broken Persisted Model",
                filename = "gone.litertlm",
                filePath = File(modelsDir, "gone.litertlm").absolutePath,
                sizeBytes = 4096L,
                sha256 = "a".repeat(64),
                contextLengthTokens = 4096,
                estimatedRamMb = 2000,
                supportsGpu = false,
                promptFormat = LocalPromptFormat.CHAT_ML,
                sourceType = LocalModelSourceType.CUSTOM_IMPORT,
                installedAtEpochMs = 1L,
            ),
        )

        val repo = DefaultLocalModelRepository(
            context = appContext,
            store = store,
            downloader = LocalModelDownloader(),
            inferenceEngine = FakeLocalInferenceEngine(),
            modelsDir = modelsDir,
            repositoryScope = repoScope,
        )

        try {
            repo.awaitStartupRecovery()
            assertFalse("Orphaned custom-*.part must be deleted on startup", orphanImportPart.exists())
            assertFalse("Stale *.bak next to verified destination must be deleted on startup", staleBak.exists())
            assertTrue("Verified destination must remain intact", healthyFile.isFile)
            assertTrue("Unrelated user .bak must never be deleted", unrelatedUserBak.isFile)
            assertFalse("Corrupted catalog .part must be deleted on startup", invalidCatalogPart.exists())
            assertTrue("Valid catalog .part must be preserved as resumable", validCatalogPart.exists())
            val restored = repo.transferStates.value[CuratedLocalModels.QWEN3_0_6B_INT4.id]
            assertEquals(LocalDownloadStatus.CANCELLED, restored?.status)
            assertTrue(restored?.canResume == true)

            // Verify corrupted record is surfaced & deletable even without backing file
            assertEquals(1, repo.corruptedModels.first().size)
            repo.deleteInstalledModel("missing-broken-id")
            assertTrue(repo.corruptedModels.first().isEmpty())
            assertEquals(1, repo.installedModels.first().size)
        } finally {
            dsScope.cancel()
        }

        // Verify container metadata inspection blocks embedding models and newer minRuntimeVersion
        val validFile = File(tempFolder.root, "embedding_model.litertlm")
        writeValidLiteRtLm(validFile)
        val embeddingEngine = FakeLocalInferenceEngine(
            containerInspectOverride = {
                Result.success(
                    LocalModelContainerMetadata(
                        isLlm = false,
                        isEmbedding = true,
                        maxContextTokens = 512,
                        minRuntimeVersion = "0.18.0",
                    ),
                )
            },
        )
        val embeddingRepo = DefaultLocalModelRepository(
            context = appContext,
            store = InMemoryLocalModelStore(),
            downloader = LocalModelDownloader(),
            inferenceEngine = embeddingEngine,
            modelsDir = modelsDir,
            repositoryScope = repoScope,
        )
        val embedImport = embeddingRepo.importLocalModelFile(Uri.fromFile(validFile))
        assertTrue(embedImport.isFailure)
        assertTrue(embedImport.exceptionOrNull()?.message?.contains("embedding", ignoreCase = true) == true)

        val futureVersionEngine = FakeLocalInferenceEngine(
            containerInspectOverride = {
                Result.success(
                    LocalModelContainerMetadata(
                        isLlm = true,
                        maxContextTokens = 4096,
                        minRuntimeVersion = "0.99.0",
                    ),
                )
            },
        )
        val futureRepo = DefaultLocalModelRepository(
            context = appContext,
            store = InMemoryLocalModelStore(),
            downloader = LocalModelDownloader(),
            inferenceEngine = futureVersionEngine,
            modelsDir = modelsDir,
            repositoryScope = repoScope,
        )
        val futureImport = futureRepo.importLocalModelFile(Uri.fromFile(validFile))
        assertTrue(futureImport.isFailure)
        assertTrue(futureImport.exceptionOrNull()?.message?.contains("0.99.0") == true)

        // Rapid start -> cancel -> restart generation guard keeps restarted download intact
        val fastBytes = ByteArray(1024 * 1024) { 3 }.also { buf ->
            val prefix = LocalModelIntegrity.buildValidHeaderPrefix()
            System.arraycopy(prefix, 0, buf, 0, prefix.size)
        }
        val restartSha = MessageDigest.getInstance("SHA-256").digest(fastBytes)
            .joinToString("") { "%02x".format(Locale.ROOT, it) }
        val restartServer = MockWebServer().apply {
            start()
            enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(Buffer().write(fastBytes))
                    .throttleBody(32 * 1024, 50, TimeUnit.MILLISECONDS),
            )
            enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(Buffer().write(fastBytes)),
            )
        }
        try {
            val spec = CuratedLocalModels.QWEN3_0_6B_INT4.copy(
                id = "restart-guard-test",
                filename = "restart_guard.litertlm",
                downloadUrl = restartServer.url("/restart.litertlm").toString(),
                sizeBytes = fastBytes.size.toLong(),
                sha256 = restartSha,
            )
            val dlStore = InMemoryLocalModelStore()
            val dlRepo = DefaultLocalModelRepository(
                context = appContext,
                store = dlStore,
                downloader = LocalModelDownloader(
                    baseClient = OkHttpClient(),
                    allowLoopbackHttpForTesting = true,
                    diskSpaceProvider = { 8L * 1024L * 1024L * 1024L },
                ),
                inferenceEngine = FakeLocalInferenceEngine(),
                modelsDir = modelsDir,
                repositoryScope = repoScope,
            )
            dlRepo.startDownload(spec)
            delay(60)
            dlRepo.cancelDownloadAndAwait(spec.id, discardPartial = true)
            dlRepo.startDownload(spec)
            val done = kotlinx.coroutines.withTimeout(10_000) {
                dlRepo.installedModels.first { list -> list.any { it.id == spec.id } }
            }
            assertEquals(1, done.size)
            assertEquals(LocalDownloadStatus.INSTALLED, dlRepo.transferStates.value[spec.id]?.status)
        } finally {
            restartServer.shutdown()
        }
    }

    @Test
    fun `Phase 14 local gateway checks native readiness unknown RAM telemetry blank streaming output and path safety`() = runBlocking {
        val modelFile = File(tempFolder.root, "native_gate.litertlm")
        val (size, sha) = writeValidLiteRtLm(modelFile)
        val installed = LocalInstalledModel(
            id = "native-gate-model",
            displayName = "Native Gate Model",
            filename = modelFile.name,
            filePath = modelFile.absolutePath,
            sizeBytes = size,
            sha256 = sha,
            contextLengthTokens = 4096,
            estimatedRamMb = 2123,
            supportsGpu = true,
            promptFormat = LocalPromptFormat.CHAT_ML,
            sourceType = LocalModelSourceType.CUSTOM_IMPORT,
            installedAtEpochMs = 1L,
        )
        val profile = ProviderConnectionProfile(
            id = "local-gate",
            displayName = "On-Device Local",
            kind = ProviderKind.LOCAL_INFERENCE,
            baseUrl = "local://on-device",
            authScheme = AuthScheme.NONE_LOCAL,
            credentialState = labs.sypher.app.domain.model.CredentialStorageState.NOT_REQUIRED,
            status = labs.sypher.app.domain.model.ConnectionStatus.VERIFIED,
            notes = "",
            createdAtEpochMs = 1L,
            billingMode = BillingMode.FREE_ONLY,
            discoveredModels = listOf(
                ModelDescriptor(
                    id = installed.id,
                    displayName = installed.displayName,
                    sourceConnectionId = "local-gate",
                    category = DiscoveryCategory.ON_DEVICE,
                    billingTier = BillingTier.FREE,
                    billingConfidence = BillingConfidence.OPERATOR_ASSERTED_FREE,
                    localTrustState = LocalModelTrustState.UNVERIFIED_CUSTOM_IMPORT,
                ),
            ),
        )

        // Native runtime unavailable must fail probeConnection
        val notReadyRepo = InMemoryLocalModelRepository(initialModels = listOf(installed))
        val notReadyEngine = FakeLocalInferenceEngine(nativeReady = false)
        val notReadyProbe = LocalInferenceGateway(localDescriptor, notReadyRepo, notReadyEngine).probeConnection(profile)
        assertTrue(notReadyProbe is GatewayProbeResult.Failed)
        assertTrue((notReadyProbe as GatewayProbeResult.Failed).failure is GatewayFailure.UnsupportedProvider)

        // Unknown RAM telemetry must fail hardware eligibility cleanly
        val unknownRamEngine = FakeLocalInferenceEngine(
            hw = DeviceHardwareProfile(
                supportedAbis = listOf("arm64-v8a"),
                isAbiSupported = true,
                totalRamMb = 0L,
                availableRamMb = 0L,
                memoryTelemetryKnown = false,
            ),
        )
        val unknownRamProbe = LocalInferenceGateway(localDescriptor, notReadyRepo, unknownRamEngine).probeConnection(profile)
        assertTrue(unknownRamProbe is GatewayProbeResult.Failed)

        // Blank streaming response must fail closed in streamCompletion with MalformedResponse
        val blankStreamEngine = FakeLocalInferenceEngine(
            streamedDeltas = listOf("   ", "\n"),
            completedText = "   ",
        )
        val blankEvents = LocalInferenceGateway(localDescriptor, notReadyRepo, blankStreamEngine)
            .streamCompletion(
                profile,
                GatewayChatRequest("r-blank", installed.id, listOf(GatewayChatMessage(GatewayMessageRole.USER, "hi"))),
            )
            .toList()
        assertTrue("Expected Failed event on blank stream, got $blankEvents", blankEvents.last() is GatewayStreamEvent.Failed)
        assertTrue((blankEvents.last() as GatewayStreamEvent.Failed).failure is GatewayFailure.MalformedResponse)

        // Path confinement helper blocks directory traversal
        val managedDir = File(tempFolder.root, "safe_models").apply { mkdirs() }
        val outsideFile = File(tempFolder.root, "outside.litertlm").apply { writeBytes(ByteArray(32)) }
        val insideFile = File(managedDir, "inside.litertlm").apply { writeBytes(ByteArray(32)) }
        assertFalse(LocalModelIntegrity.isSafeManagedFilePath(outsideFile, managedDir))
        assertTrue(LocalModelIntegrity.isSafeManagedFilePath(insideFile, managedDir))
    }

    private fun writeCustomLiteRtLmBytes(file: File, seed: Int, size: Int = 4096): Pair<ByteArray, String> {
        val bytes = ByteArray(size) { idx -> ((idx * seed + 13) % 251).toByte() }.also {
            val prefix = LocalModelIntegrity.buildValidHeaderPrefix()
            System.arraycopy(prefix, 0, it, 0, minOf(prefix.size, it.size))
        }
        file.writeBytes(bytes)
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(Locale.ROOT, it) }
        return bytes to sha
    }

    private fun createCustomInstalledRecord(
        id: String,
        file: File,
        size: Long,
        sha: String,
    ) = LocalInstalledModel(
        id = id,
        displayName = "Model $id",
        filename = file.name,
        filePath = file.absolutePath,
        sizeBytes = size,
        sha256 = sha,
        contextLengthTokens = 4096,
        estimatedRamMb = 2123,
        supportsGpu = false,
        promptFormat = LocalPromptFormat.CHAT_ML,
        sourceType = LocalModelSourceType.CUSTOM_IMPORT,
        licenseLabel = "Custom .litertlm (Unverified)",
        installedAtEpochMs = 10L,
        trustState = LocalModelTrustState.UNVERIFIED_CUSTOM_IMPORT,
    )

    @Test
    fun `Phase 14 repository crash recovery handles all promotion stages corrupt pairs and preserves unrelated user files`() = runBlocking {
        val downloader = LocalModelDownloader()

        // Helper creating unrelated user files in each modelsDir to prove Rule 7
        fun seedUnrelatedFiles(dir: File): List<Pair<File, String>> {
            val entries = listOf(
                File(dir, "notes.txt") to "user notes must stay",
                File(dir, "user-important.bak") to "user backup not a model",
                File(dir, "notes.txt.bak") to "notes backup",
                File(dir, "custom-user-readme.txt") to "custom prefix unrelated",
                File(dir, "sideloaded-unmanaged.litertlm") to "unmanaged model bytes",
                File(dir, "sideloaded-unmanaged.litertlm.bak") to "unmanaged model bak",
            )
            entries.forEach { (file, content) -> file.writeText(content) }
            return entries
        }

        fun assertUnrelatedFilesIntact(entries: List<Pair<File, String>>) {
            entries.forEach { (file, expectedContent) ->
                assertTrue("Unrelated file ${file.name} must remain on disk", file.isFile)
                assertEquals(expectedContent, file.readText())
            }
        }

        // 1. Crash BEFORE original-to-backup rename -> original model stays intact and installed
        run {
            val dir = File(tempFolder.root, "stage1_before_bak").apply { mkdirs() }
            val unrelated = seedUnrelatedFiles(dir)
            val dest = File(dir, "custom_stage1.litertlm")
            val part = File(dir, "custom_stage1.litertlm.part")
            val bak = File(dir, "custom_stage1.litertlm.bak")
            val (v1Bytes, v1Sha) = writeCustomLiteRtLmBytes(dest, seed = 3)
            val (v2Bytes, v2Sha) = writeCustomLiteRtLmBytes(part, seed = 5, size = 4608)
            val v1Model = createCustomInstalledRecord("stage1", dest, v1Bytes.size.toLong(), v1Sha)

            val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val ds: DataStore<Preferences> = PreferenceDataStoreFactory.create(
                    scope = dsScope,
                    produceFile = { tempFolder.newFile("stage1.preferences_pb") },
                )
                val store = DataStoreLocalModelStore(ds, verifyFilesExistOnDisk = true, verifySha256OnLoad = false)
                store.upsertInstalledModel(v1Model)

                var killed = false
                try {
                    downloader.promotePartFile(
                        partFile = part,
                        destinationFile = dest,
                        expectedSizeBytes = v2Bytes.size.toLong(),
                        expectedSha256 = v2Sha,
                        previousModel = v1Model,
                    ) { stage ->
                        if (stage == PromotionStage.BEFORE_BACKUP_RENAME) {
                            throw SimulatedProcessTerminationError()
                        }
                    }
                } catch (_: SimulatedProcessTerminationError) {
                    killed = true
                }
                assertTrue(killed)
                assertFalse(bak.exists())

                val repo = DefaultLocalModelRepository(
                    context = appContext,
                    store = store,
                    downloader = downloader,
                    inferenceEngine = FakeLocalInferenceEngine(),
                    modelsDir = dir,
                    repositoryScope = repoScope,
                )
                repo.awaitStartupRecovery()

                assertTrue(dest.readBytes().contentEquals(v1Bytes))
                assertFalse(bak.exists())
                assertEquals(listOf("stage1"), repo.installedModels.first().map { it.id })
                assertTrue(repo.corruptedModels.first().isEmpty())
                assertUnrelatedFilesIntact(unrelated)
            } finally {
                dsScope.cancel()
            }
        }

        // 2. Crash AFTER original-to-backup rename (destination missing, valid .bak present) -> verified .bak restored
        run {
            val dir = File(tempFolder.root, "stage2_after_bak").apply { mkdirs() }
            val unrelated = seedUnrelatedFiles(dir)
            val dest = File(dir, "custom_stage2.litertlm")
            val part = File(dir, "custom_stage2.litertlm.part")
            val bak = File(dir, "custom_stage2.litertlm.bak")
            val (v1Bytes, v1Sha) = writeCustomLiteRtLmBytes(dest, seed = 7)
            val (v2Bytes, v2Sha) = writeCustomLiteRtLmBytes(part, seed = 11, size = 4608)
            val v1Model = createCustomInstalledRecord("stage2", dest, v1Bytes.size.toLong(), v1Sha)

            val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val ds: DataStore<Preferences> = PreferenceDataStoreFactory.create(
                    scope = dsScope,
                    produceFile = { tempFolder.newFile("stage2.preferences_pb") },
                )
                val store = DataStoreLocalModelStore(ds, verifyFilesExistOnDisk = true, verifySha256OnLoad = false)
                store.upsertInstalledModel(v1Model)

                var killed = false
                try {
                    downloader.promotePartFile(
                        partFile = part,
                        destinationFile = dest,
                        expectedSizeBytes = v2Bytes.size.toLong(),
                        expectedSha256 = v2Sha,
                        previousModel = v1Model,
                    ) { stage ->
                        if (stage == PromotionStage.AFTER_BACKUP_RENAME) {
                            throw SimulatedProcessTerminationError()
                        }
                    }
                } catch (_: SimulatedProcessTerminationError) {
                    killed = true
                }
                assertTrue(killed)
                assertFalse("Destination must be missing right after original->bak rename crash", dest.exists())
                assertTrue("Backup must hold the only surviving v1 copy", bak.isFile)

                val repo = DefaultLocalModelRepository(
                    context = appContext,
                    store = store,
                    downloader = downloader,
                    inferenceEngine = FakeLocalInferenceEngine(),
                    modelsDir = dir,
                    repositoryScope = repoScope,
                )
                repo.awaitStartupRecovery()

                assertTrue("Verified backup must be restored to destination", dest.isFile)
                assertTrue(dest.readBytes().contentEquals(v1Bytes))
                assertFalse("Restored backup file must no longer linger as .bak", bak.exists())
                assertEquals(listOf("stage2"), repo.installedModels.first().map { it.id })
                assertTrue(repo.corruptedModels.first().isEmpty())
                assertUnrelatedFilesIntact(unrelated)
            } finally {
                dsScope.cancel()
            }
        }

        // 3. Crash AFTER new destination promotion (both valid new dest and stale .bak exist) -> stale .bak cleaned safely
        run {
            val dir = File(tempFolder.root, "stage3_after_promote").apply { mkdirs() }
            val unrelated = seedUnrelatedFiles(dir)
            val dest = File(dir, "custom_stage3.litertlm")
            val part = File(dir, "custom_stage3.litertlm.part")
            val bak = File(dir, "custom_stage3.litertlm.bak")
            val (v1Bytes, v1Sha) = writeCustomLiteRtLmBytes(dest, seed = 13)
            val (v2Bytes, v2Sha) = writeCustomLiteRtLmBytes(part, seed = 17, size = 4608)
            val v1Model = createCustomInstalledRecord("stage3", dest, v1Bytes.size.toLong(), v1Sha)
            val v2Model = createCustomInstalledRecord("stage3", dest, v2Bytes.size.toLong(), v2Sha)

            val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val ds: DataStore<Preferences> = PreferenceDataStoreFactory.create(
                    scope = dsScope,
                    produceFile = { tempFolder.newFile("stage3.preferences_pb") },
                )
                val store = DataStoreLocalModelStore(ds, verifyFilesExistOnDisk = true, verifySha256OnLoad = false)
                store.upsertInstalledModel(v2Model)

                var killed = false
                try {
                    downloader.promotePartFile(
                        partFile = part,
                        destinationFile = dest,
                        expectedSizeBytes = v2Bytes.size.toLong(),
                        expectedSha256 = v2Sha,
                        previousModel = v1Model,
                    ) { stage ->
                        if (stage == PromotionStage.AFTER_DESTINATION_PROMOTION) {
                            throw SimulatedProcessTerminationError()
                        }
                    }
                } catch (_: SimulatedProcessTerminationError) {
                    killed = true
                }
                assertTrue(killed)
                assertTrue(dest.isFile)
                assertTrue("Stale .bak still present before cleanup", bak.isFile)

                val repo = DefaultLocalModelRepository(
                    context = appContext,
                    store = store,
                    downloader = downloader,
                    inferenceEngine = FakeLocalInferenceEngine(),
                    modelsDir = dir,
                    repositoryScope = repoScope,
                )
                repo.awaitStartupRecovery()

                assertTrue(dest.readBytes().contentEquals(v2Bytes))
                assertFalse("Stale .bak must be deleted once promoted destination is verified", bak.exists())
                assertEquals(listOf("stage3"), repo.installedModels.first().map { it.id })
                assertTrue(repo.corruptedModels.first().isEmpty())
                assertUnrelatedFilesIntact(unrelated)
            } finally {
                dsScope.cancel()
            }
        }

        // 4. Crash DURING rollback (after failed promotion, before .bak->dest restore) -> startup completes rollback
        run {
            val dir = File(tempFolder.root, "stage4_during_rollback").apply { mkdirs() }
            val unrelated = seedUnrelatedFiles(dir)
            val dest = File(dir, "custom_stage4.litertlm")
            val part = File(dir, "custom_stage4.litertlm.part")
            val bak = File(dir, "custom_stage4.litertlm.bak")
            val (v1Bytes, v1Sha) = writeCustomLiteRtLmBytes(dest, seed = 19)
            val (v2Bytes, v2Sha) = writeCustomLiteRtLmBytes(part, seed = 23, size = 4608)
            val v1Model = createCustomInstalledRecord("stage4", dest, v1Bytes.size.toLong(), v1Sha)

            val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val ds: DataStore<Preferences> = PreferenceDataStoreFactory.create(
                    scope = dsScope,
                    produceFile = { tempFolder.newFile("stage4.preferences_pb") },
                )
                val store = DataStoreLocalModelStore(ds, verifyFilesExistOnDisk = true, verifySha256OnLoad = false)
                store.upsertInstalledModel(v1Model)

                var killedDuringRollback = false
                try {
                    downloader.promotePartFile(
                        partFile = part,
                        destinationFile = dest,
                        expectedSizeBytes = v2Bytes.size.toLong(),
                        expectedSha256 = v2Sha,
                        previousModel = v1Model,
                    ) { stage ->
                        when (stage) {
                            PromotionStage.AFTER_BACKUP_RENAME ->
                                throw java.io.IOException("Simulated disk error during promotion")
                            PromotionStage.DURING_ROLLBACK_BEFORE_RESTORE ->
                                throw SimulatedProcessTerminationError()
                            else -> Unit
                        }
                    }
                } catch (_: SimulatedProcessTerminationError) {
                    killedDuringRollback = true
                }
                assertTrue(killedDuringRollback)
                assertFalse(dest.exists())
                assertTrue(bak.isFile)

                val repo = DefaultLocalModelRepository(
                    context = appContext,
                    store = store,
                    downloader = downloader,
                    inferenceEngine = FakeLocalInferenceEngine(),
                    modelsDir = dir,
                    repositoryScope = repoScope,
                )
                repo.awaitStartupRecovery()

                assertTrue("Startup must finish interrupted rollback from valid .bak", dest.readBytes().contentEquals(v1Bytes))
                assertFalse(bak.exists())
                assertEquals(listOf("stage4"), repo.installedModels.first().map { it.id })
                assertTrue(repo.corruptedModels.first().isEmpty())
                assertUnrelatedFilesIntact(unrelated)
            } finally {
                dsScope.cancel()
            }
        }

        // 5. Corrupt destination (silent SHA-256 bit flip even with valid 32B header & size) + valid backup -> prefers verified backup
        run {
            val dir = File(tempFolder.root, "stage5_corrupt_dest_valid_bak").apply { mkdirs() }
            val unrelated = seedUnrelatedFiles(dir)
            val dest = File(dir, "custom_stage5.litertlm")
            val bak = File(dir, "custom_stage5.litertlm.bak")
            val (v1Bytes, v1Sha) = writeCustomLiteRtLmBytes(bak, seed = 29)
            val corruptDestBytes = v1Bytes.copyOf().apply { this[size - 1] = (this[size - 1].toInt() xor 0xFF).toByte() }
            dest.writeBytes(corruptDestBytes)
            val v1Model = createCustomInstalledRecord("stage5", dest, v1Bytes.size.toLong(), v1Sha)

            val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val ds: DataStore<Preferences> = PreferenceDataStoreFactory.create(
                    scope = dsScope,
                    produceFile = { tempFolder.newFile("stage5.preferences_pb") },
                )
                // Production setting: verifySha256OnLoad = false; recovery MUST still run SHA-256 when .bak exists
                val store = DataStoreLocalModelStore(ds, verifyFilesExistOnDisk = true, verifySha256OnLoad = false)
                store.upsertInstalledModel(v1Model)

                val repo = DefaultLocalModelRepository(
                    context = appContext,
                    store = store,
                    downloader = downloader,
                    inferenceEngine = FakeLocalInferenceEngine(),
                    modelsDir = dir,
                    repositoryScope = repoScope,
                )
                repo.awaitStartupRecovery()

                assertTrue("Corrupt destination must be replaced with verified backup", dest.readBytes().contentEquals(v1Bytes))
                assertFalse(bak.exists())
                assertEquals(listOf("stage5"), repo.installedModels.first().map { it.id })
                assertTrue(repo.corruptedModels.first().isEmpty())
                assertUnrelatedFilesIntact(unrelated)
            } finally {
                dsScope.cancel()
            }
        }

        // 6. Missing destination with corrupt backup -> never restores corrupt backup, preserves diagnostics & surfaces corruption
        run {
            val dir = File(tempFolder.root, "stage6_missing_dest_corrupt_bak").apply { mkdirs() }
            val unrelated = seedUnrelatedFiles(dir)
            val dest = File(dir, "custom_stage6.litertlm")
            val bak = File(dir, "custom_stage6.litertlm.bak")
            val (validBytes, validSha) = writeCustomLiteRtLmBytes(File(tempFolder.root, "stage6_ref.litertlm"), seed = 31)
            // Write corrupt .bak with flipped payload byte (fails SHA-256)
            bak.writeBytes(validBytes.copyOf().apply { this[128] = (this[128].toInt() xor 0x7F).toByte() })
            val model = createCustomInstalledRecord("stage6", dest, validBytes.size.toLong(), validSha)

            val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val ds: DataStore<Preferences> = PreferenceDataStoreFactory.create(
                    scope = dsScope,
                    produceFile = { tempFolder.newFile("stage6.preferences_pb") },
                )
                val store = DataStoreLocalModelStore(ds, verifyFilesExistOnDisk = true, verifySha256OnLoad = false)
                store.upsertInstalledModel(model)

                val repo = DefaultLocalModelRepository(
                    context = appContext,
                    store = store,
                    downloader = downloader,
                    inferenceEngine = FakeLocalInferenceEngine(),
                    modelsDir = dir,
                    repositoryScope = repoScope,
                )
                repo.awaitStartupRecovery()

                assertFalse("Corrupt .bak must NEVER be restored to destination", dest.exists())
                assertTrue("Corrupt .bak diagnostic artifact preserved until explicit cleanup", bak.isFile)
                assertTrue("Model must NOT appear in installedModels", repo.installedModels.first().isEmpty())

                val surfaced = repo.corruptedModels.first()
                assertEquals(1, surfaced.size)
                assertEquals("stage6", surfaced.single().model.id)
                assertTrue(surfaced.single().reason.contains("SHA-256", ignoreCase = true))

                val diags = repo.recoveryDiagnostics.value
                assertEquals(1, diags.size)
                assertEquals("stage6", diags.single().modelId)
                assertTrue(diags.single().summary.contains("missing", ignoreCase = true))

                // User explicit removal cleans up corrupt .bak + diagnostics without touching unrelated files
                repo.deleteInstalledModel("stage6")
                assertFalse(bak.exists())
                assertTrue(repo.corruptedModels.first().isEmpty())
                assertTrue(repo.recoveryDiagnostics.value.isEmpty())
                assertUnrelatedFilesIntact(unrelated)
            } finally {
                dsScope.cancel()
            }
        }
    }

    @Test
    fun `Phase 15 refreshHardwareStatus forces installedModels flow re-emission on foreground return`() = runBlocking {
        val dir = File(tempFolder.root, "phase15_hw_refresh").apply { mkdirs() }
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ds: DataStore<Preferences> = PreferenceDataStoreFactory.create(
                scope = dsScope,
                produceFile = { tempFolder.newFile("phase15_hw_refresh.preferences_pb") },
            )
            val store = DataStoreLocalModelStore(ds, verifyFilesExistOnDisk = true, verifySha256OnLoad = false)
            val engine = FakeLocalInferenceEngine()
            val repo = DefaultLocalModelRepository(
                context = appContext,
                store = store,
                downloader = LocalModelDownloader(),
                inferenceEngine = engine,
                modelsDir = dir,
                repositoryScope = repoScope,
            )
            repo.awaitStartupRecovery()

            val emissions = mutableListOf<List<LocalInstalledModel>>()
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                repo.installedModels.collect { emissions.add(it) }
            }
            try {
                withTimeout(5_000) {
                    while (emissions.isEmpty()) {
                        delay(20)
                    }
                }
                val baselineCount = emissions.size
                assertTrue(baselineCount >= 1)
                repo.refreshHardwareStatus()
                withTimeout(5_000) {
                    while (emissions.size <= baselineCount) {
                        delay(20)
                    }
                }
                assertTrue("Expected refreshHardwareStatus() to trigger flow re-emission", emissions.size > baselineCount)
            } finally {
                job.cancel()
            }
        } finally {
            dsScope.cancel()
        }
    }

    @Test
    fun `Phase 17 unsupported Go device downloads verified model persists across restart blocks runtime and blocks low disk`(): Unit = runBlocking {
        val dir = File(tempFolder.root, "phase17_go_download").apply { mkdirs() }
        val curatedPrefsFile = tempFolder.newFile("phase17_go_curated.preferences_pb")
        val importPrefsFile = tempFolder.newFile("phase17_go_import.preferences_pb")
        val payload = ByteArray(16 * 1024) { idx -> ((idx * 11 + 5) % 251).toByte() }.also { buf ->
            val prefix = LocalModelIntegrity.buildValidHeaderPrefix()
            System.arraycopy(prefix, 0, buf, 0, prefix.size)
        }
        val expectedSha = MessageDigest.getInstance("SHA-256").digest(payload)
            .joinToString("") { "%02x".format(Locale.ROOT, it) }

        val motoE13Profile = DeviceHardwareProfile(
            supportedAbis = listOf("arm64-v8a"),
            isAbiSupported = true,
            totalRamMb = 2048L,
            availableRamMb = 820L,
            availableDiskBytes = 8L * 1024L * 1024L * 1024L,
            isLowRamDevice = true,
        )

        val server = MockWebServer().apply {
            start()
            enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/octet-stream")
                    .setBody(Buffer().write(payload)),
            )
            // Corrupt SHA-256 payload for second test spec
            enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/octet-stream")
                    .setBody(Buffer().write(payload.copyOf().apply { this[200] = (this[200].toInt() xor 0x55).toByte() })),
            )
        }
        try {
            val validSpec = CuratedLocalModels.QWEN3_0_6B_INT4.copy(
                downloadUrl = server.url("/qwen3_go.litertlm").toString(),
                sizeBytes = payload.size.toLong(),
                sha256 = expectedSha,
            )
            val corruptSpec = CuratedLocalModels.QWEN3_0_6B_INT8.copy(
                downloadUrl = server.url("/qwen3_corrupt.litertlm").toString(),
                sizeBytes = payload.size.toLong(),
                sha256 = expectedSha,
            )

            // 1. Download succeeds on unsupported Moto E13 (isLowRamDevice = true, 2048 MB) when storage suffices
            val dsScope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val importSource = File(tempFolder.root, "go-custom-import.litertlm")
            val (importBytes, importSha) = writeValidLiteRtLm(importSource)
            try {
                // Note: verifyFilesExistOnDisk=false avoids static CuratedLocalModels size check on the 16 KiB test fixture,
                // while real DataStore + disk promotion + SHA-256 download verification all run end-to-end below.
                val ds1: DataStore<Preferences> = PreferenceDataStoreFactory.create(
                    scope = dsScope1,
                    produceFile = { curatedPrefsFile },
                )
                val store1 = DataStoreLocalModelStore(ds1, verifyFilesExistOnDisk = false, verifySha256OnLoad = false)
                val goEngine = FakeLocalInferenceEngine(hw = motoE13Profile)
                val goRepo1 = DefaultLocalModelRepository(
                    context = appContext,
                    store = store1,
                    downloader = LocalModelDownloader(
                        baseClient = OkHttpClient(),
                        allowLoopbackHttpForTesting = true,
                        diskSpaceProvider = { 8L * 1024L * 1024L * 1024L },
                    ),
                    inferenceEngine = goEngine,
                    modelsDir = dir,
                    repositoryScope = repoScope,
                )
                goRepo1.awaitStartupRecovery()

                goRepo1.startDownload(validSpec)
                val installed = withTimeout(10_000) {
                    goRepo1.installedModels.first { list -> list.any { it.id == validSpec.id } }
                }.single { it.id == validSpec.id }
                assertEquals(LocalDownloadStatus.INSTALLED, goRepo1.transferStates.value[validSpec.id]?.status)
                assertEquals(expectedSha, installed.sha256)
                assertTrue(File(installed.filePath).isFile)
                assertEquals(
                    LocalModelFormatCheck.ValidLiteRtLm,
                    LocalModelIntegrity.verifyFileFormat(File(installed.filePath)),
                )

                // 2. Runtime execution remains strictly blocked on Moto E13
                assertFalse(
                    motoE13Profile.evaluateRuntimeEligibility(
                        modelDisplayName = installed.displayName,
                        estimatedRamMb = installed.estimatedRamMb,
                        recommendedMinDeviceRamMb = installed.recommendedMinDeviceRamMb,
                        minAvailableRamMb = installed.minAvailableRamMb,
                    ).isEligible,
                )
                val probe = LocalInferenceGateway(localDescriptor, goRepo1, goEngine).probeConnection(
                    ProviderConnectionProfile(
                        id = "local-go-probe",
                        displayName = "Local",
                        kind = ProviderKind.LOCAL_INFERENCE,
                        baseUrl = "local://on-device",
                        authScheme = AuthScheme.NONE_LOCAL,
                        credentialState = labs.sypher.app.domain.model.CredentialStorageState.NOT_REQUIRED,
                        status = labs.sypher.app.domain.model.ConnectionStatus.DRAFT_UNVERIFIED,
                        notes = "",
                        createdAtEpochMs = 1L,
                        billingMode = BillingMode.FREE_ONLY,
                    ),
                )
                assertTrue(probe is GatewayProbeResult.Failed)
                assertTrue((probe as GatewayProbeResult.Failed).failure is GatewayFailure.UnsupportedProvider)
                assertTrue(goRepo1.warmupModel(installed.id).isFailure)

                val realEngine = LiteRtLmLocalInferenceEngine(
                    modelsDirectory = dir,
                    hardwareProfileProvider = { motoE13Profile },
                )
                val events = realEngine.streamChat(
                    LocalInferenceRunRequest(installed, listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hi"))),
                ).toList()
                assertTrue(events.single() is LocalInferenceEngineEvent.Failed)

                // 3. Corrupt SHA-256 download is rejected cleanly even when storage suffices
                goRepo1.startDownload(corruptSpec)
                val corruptTransfer = withTimeout(10_000) {
                    goRepo1.transferStates.first {
                        it[corruptSpec.id]?.status == LocalDownloadStatus.FAILED
                    }[corruptSpec.id]!!
                }
                assertTrue(corruptTransfer.errorMessage?.contains("SHA-256") == true)
                assertFalse(File(dir, corruptSpec.filename).exists())
                assertFalse(File(dir, "${corruptSpec.filename}.part").exists())
                assertTrue(goRepo1.installedModels.first().none { it.id == corruptSpec.id })

                // 4. Insufficient storage blocks download without hitting network
                val requestsBefore = server.requestCount
                val lowDiskEngine = FakeLocalInferenceEngine(
                    hw = motoE13Profile.copy(availableDiskBytes = 10L * 1024L * 1024L),
                )
                val lowDiskRepo = DefaultLocalModelRepository(
                    context = appContext,
                    store = InMemoryLocalModelStore(),
                    downloader = LocalModelDownloader(allowLoopbackHttpForTesting = true),
                    inferenceEngine = lowDiskEngine,
                    modelsDir = dir,
                    repositoryScope = repoScope,
                )
                lowDiskRepo.startDownload(validSpec.copy(id = "low-disk-spec"))
                val lowDiskState = lowDiskRepo.transferStates.value["low-disk-spec"]
                assertEquals(LocalDownloadStatus.FAILED, lowDiskState?.status)
                assertTrue(lowDiskState?.errorMessage?.contains("storage", ignoreCase = true) == true)
                assertEquals(requestsBefore, server.requestCount)
            } finally {
                dsScope1.cancel()
            }

            // 5. Downloaded model remains visible after app restart (new DataStore + Repository)
            val dsScope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val ds2: DataStore<Preferences> = PreferenceDataStoreFactory.create(
                    scope = dsScope2,
                    produceFile = { curatedPrefsFile },
                )
                val store2 = DataStoreLocalModelStore(ds2, verifyFilesExistOnDisk = false, verifySha256OnLoad = false)
                val goRepo2 = DefaultLocalModelRepository(
                    context = appContext,
                    store = store2,
                    downloader = LocalModelDownloader(allowLoopbackHttpForTesting = true),
                    inferenceEngine = FakeLocalInferenceEngine(hw = motoE13Profile),
                    modelsDir = dir,
                    repositoryScope = repoScope,
                )
                goRepo2.awaitStartupRecovery()
                val persistedAfterRestart = withTimeout(5_000) {
                    goRepo2.installedModels.first { it.isNotEmpty() }
                }
                assertEquals(1, persistedAfterRestart.size)
                assertEquals(validSpec.id, persistedAfterRestart.single().id)
            } finally {
                dsScope2.cancel()
            }

            // 6. Custom .litertlm import on Go device survives restart with full disk + SHA-256 verification
            val importDir = File(tempFolder.root, "phase17_go_import_dir").apply { mkdirs() }
            val dsImportScope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val importedId = try {
                val dsImport1: DataStore<Preferences> = PreferenceDataStoreFactory.create(
                    scope = dsImportScope1,
                    produceFile = { importPrefsFile },
                )
                val importStore1 = DataStoreLocalModelStore(
                    dsImport1,
                    verifyFilesExistOnDisk = true,
                    verifySha256OnLoad = true,
                )
                val goImportRepo1 = DefaultLocalModelRepository(
                    context = appContext,
                    store = importStore1,
                    downloader = LocalModelDownloader(),
                    inferenceEngine = FakeLocalInferenceEngine(hw = motoE13Profile),
                    modelsDir = importDir,
                    repositoryScope = repoScope,
                    diskSpaceProvider = { 8L * 1024L * 1024L * 1024L },
                )
                goImportRepo1.awaitStartupRecovery()
                val importRes = goImportRepo1.importLocalModelFile(Uri.fromFile(importSource))
                assertTrue("Expected Go .litertlm import to succeed: ${importRes.exceptionOrNull()}", importRes.isSuccess)
                val imported = importRes.getOrThrow()
                assertEquals(importBytes, imported.sizeBytes)
                assertEquals(importSha, imported.sha256)
                imported.id
            } finally {
                dsImportScope1.cancel()
            }

            val dsImportScope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val dsImport2: DataStore<Preferences> = PreferenceDataStoreFactory.create(
                    scope = dsImportScope2,
                    produceFile = { importPrefsFile },
                )
                val importStore2 = DataStoreLocalModelStore(
                    dsImport2,
                    verifyFilesExistOnDisk = true,
                    verifySha256OnLoad = true,
                )
                val goImportRepo2 = DefaultLocalModelRepository(
                    context = appContext,
                    store = importStore2,
                    downloader = LocalModelDownloader(),
                    inferenceEngine = FakeLocalInferenceEngine(hw = motoE13Profile),
                    modelsDir = importDir,
                    repositoryScope = repoScope,
                    diskSpaceProvider = { 8L * 1024L * 1024L * 1024L },
                )
                goImportRepo2.awaitStartupRecovery()
                val importedAfterRestart = withTimeout(5_000) {
                    goImportRepo2.installedModels.first { it.isNotEmpty() }
                }
                assertEquals(importedId, importedAfterRestart.single().id)
            } finally {
                dsImportScope2.cancel()
            }
        } finally {
            server.shutdown()
        }
    }
}
