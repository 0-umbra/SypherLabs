package labs.sypher.app.data.local

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Build
import android.os.StatFs
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.BackendType
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.LogSeverity
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.Modality
import com.google.ai.edge.litertlm.ModelInfo
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import labs.sypher.app.domain.local.LocalInferenceEngine
import labs.sypher.app.domain.local.LocalInferenceEngineEvent
import labs.sypher.app.domain.local.LocalInferenceRunRequest
import labs.sypher.app.domain.local.LocalPromptFormatter
import labs.sypher.app.domain.model.DeviceHardwareProfile
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.GatewayMessageRole
import labs.sypher.app.domain.model.LocalEngineLifecycleState
import labs.sypher.app.domain.model.LocalEngineStatus
import labs.sypher.app.domain.model.LocalInstalledModel
import labs.sypher.app.domain.model.LocalModelContainerMetadata
import labs.sypher.app.domain.model.LocalRuntimeBackend
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class UnsupportedLocalRuntimeException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * On-device inference runtime backed by Google LiteRT-LM (`litertlm-android` / `litertlm-jvm`).
 *
 * Hardened for low-RAM stability, container validation, bounded execution, and JNI thread safety:
 * - Single resident [Engine] loaded at a time, guarded by [engineMutex].
 * - Explicit 64-bit ABI (`arm64-v8a` / `x86_64`), JNI native load verification, OS `lowMemory`,
 *   total-RAM, and available-RAM preflight checks plus 32-byte `.litertlm` preamble + SHA-256 checks.
 * - `ModelInfo.from()` inspection rejects embedding bundles, enforces `minRuntimeVersion <= 0.21.0`,
 *   caps context length to container limits, and disables Qwen3 thinking preface/reasoning bloat.
 * - Automatic GPU -> CPU fallback with surfaced fallback notice when OpenCL GPU initialization fails.
 * - Bounded decode timeout + `Conversation.cancelProcess()` + callback drain on cancellation or timeout.
 * - Deferred [onTrimMemory] unloading guaranteed even if triggered during an active or cancelling turn.
 */
class LiteRtLmLocalInferenceEngine(
    private val modelsDirectory: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val hardwareProfileProvider: (() -> DeviceHardwareProfile)? = null,
    private val abiOverride: List<String>? = null,
    private val verifySha256BeforeLoad: Boolean = true,
    private val maxOutputTokensCap: Int = DEFAULT_MAX_OUTPUT_TOKENS,
    private val inferenceTimeoutMs: Long = DEFAULT_INFERENCE_TIMEOUT_MS,
) : LocalInferenceEngine {

    private var androidContext: Context? = null

    constructor(
        context: Context,
        modelsDirectory: File = File(context.applicationContext.filesDir, "local_models"),
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        abiOverride: List<String>? = null,
        verifySha256BeforeLoad: Boolean = true,
        maxOutputTokensCap: Int = DEFAULT_MAX_OUTPUT_TOKENS,
        inferenceTimeoutMs: Long = DEFAULT_INFERENCE_TIMEOUT_MS,
    ) : this(
        modelsDirectory = modelsDirectory,
        ioDispatcher = ioDispatcher,
        hardwareProfileProvider = null,
        abiOverride = abiOverride,
        verifySha256BeforeLoad = verifySha256BeforeLoad,
        maxOutputTokensCap = maxOutputTokensCap,
        inferenceTimeoutMs = inferenceTimeoutMs,
    ) {
        this.androidContext = context.applicationContext
    }

    private val engineMutex = Mutex()
    private val cleanupScope = CoroutineScope(SupervisorJob() + ioDispatcher)

    private val engineStatusFlow = MutableStateFlow(LocalEngineStatus())
    override val engineStatus: StateFlow<LocalEngineStatus> = engineStatusFlow.asStateFlow()

    @Volatile
    private var residentEngine: Engine? = null

    @Volatile
    private var residentModelId: String? = null

    @Volatile
    private var residentBackend: LocalRuntimeBackend? = null

    @Volatile
    private var residentMetadata: LocalModelContainerMetadata? = null

    @Volatile
    private var residentFallbackNotice: String? = null

    @Volatile
    private var cachedNativeRuntimeLoaded: Boolean? = null

    private val gpuFallbackModelIds = mutableSetOf<String>()
    private val pendingDeferredCloses = AtomicInteger(0)
    private val pendingTrimUnload = AtomicBoolean(false)

    override val loadedModelId: String?
        get() = residentModelId

    override fun isNativeRuntimeReady(): Boolean {
        hardwareProfileProvider?.let { return it().nativeRuntimeAvailable }
        val abis = (abiOverride ?: Build.SUPPORTED_ABIS?.toList().orEmpty())
            .filter { it.isNotBlank() }
        val abiSupported = abis.any { it in DeviceHardwareProfile.LITERTLM_SUPPORTED_ABIS }
        if (!abiSupported) {
            cachedNativeRuntimeLoaded = false
            return false
        }
        cachedNativeRuntimeLoaded?.let { return it }
        val loaded = try {
            Engine.setNativeMinLogSeverity(LogSeverity.WARNING)
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        } catch (_: Throwable) {
            false
        }
        cachedNativeRuntimeLoaded = loaded
        return loaded
    }

    override fun hardwareProfile(): DeviceHardwareProfile {
        hardwareProfileProvider?.let { return it() }

        val context = androidContext
        val abis = (abiOverride ?: Build.SUPPORTED_ABIS?.toList().orEmpty())
            .filter { it.isNotBlank() }
        val abiSupported = abis.any { it in DeviceHardwareProfile.LITERTLM_SUPPORTED_ABIS }

        var totalRamMb = 0L
        var availableRamMb = 0L
        var isLowRam = false
        var isLowMemory = false
        var memoryTelemetryKnown = false

        if (context != null) {
            runCatching {
                val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                if (activityManager != null) {
                    val info = ActivityManager.MemoryInfo()
                    activityManager.getMemoryInfo(info)
                    totalRamMb = (info.totalMem / BYTES_PER_MIB).coerceAtLeast(0L)
                    availableRamMb = (info.availMem / BYTES_PER_MIB).coerceAtLeast(0L)
                    isLowRam = activityManager.isLowRamDevice
                    isLowMemory = info.lowMemory
                    memoryTelemetryKnown = totalRamMb > 0L
                }
            }
        }

        var diskTelemetryKnown = true
        val diskBytes = runCatching {
            modelsDirectory.mkdirs()
            val stat = StatFs(modelsDirectory.absolutePath)
            stat.availableBytes
        }.getOrElse {
            diskTelemetryKnown = false
            -1L
        }

        val isEmulator = detectEmulator()
        val supportsGpu = !isEmulator && hasSystemOpenClLibrary()
        val nativeReady = if (!abiSupported) false else (cachedNativeRuntimeLoaded ?: true)

        return DeviceHardwareProfile(
            supportedAbis = abis,
            isAbiSupported = abiSupported,
            totalRamMb = totalRamMb,
            availableRamMb = availableRamMb,
            availableDiskBytes = diskBytes,
            isLowRamDevice = isLowRam,
            supportsGpu = supportsGpu,
            isLowMemory = isLowMemory,
            memoryTelemetryKnown = memoryTelemetryKnown,
            diskTelemetryKnown = diskTelemetryKnown,
            nativeRuntimeAvailable = nativeReady,
            isEmulator = isEmulator,
        )
    }

    override suspend fun inspectContainer(modelFile: File): Result<LocalModelContainerMetadata> =
        withContext(ioDispatcher) {
            val format = LocalModelIntegrity.verifyFileFormat(modelFile)
            if (format is LocalModelFormatCheck.Invalid) {
                return@withContext Result.failure(LocalModelIntegrityException(format.userMessage))
            }
            if (!isNativeRuntimeReady()) {
                return@withContext Result.failure(
                    UnsupportedLocalRuntimeException(
                        "LiteRT-LM native runtime library could not be loaded on this device.",
                    ),
                )
            }
            runCatching {
                ModelInfo.from(modelFile.absolutePath).use { info ->
                    val backends = info.supportedBackends(Modality.TEXT).mapNotNull { backendType ->
                        when (backendType) {
                            BackendType.CPU -> LocalRuntimeBackend.CPU
                            BackendType.GPU -> LocalRuntimeBackend.GPU
                            BackendType.NPU -> null
                        }
                    }.toSet()
                    val llm = info as? ModelInfo.Llm
                    LocalModelContainerMetadata(
                        isLlm = info is ModelInfo.Llm,
                        isEmbedding = info is ModelInfo.Embedding,
                        maxContextTokens = runCatching { info.maxContextTokens() }.getOrNull()?.takeIf { it > 0 },
                        minRuntimeVersion = runCatching { info.minRuntimeVersion() }.getOrNull()?.takeIf { it.isNotBlank() },
                        supportedBackends = backends,
                        supportsThinking = llm?.let { runCatching { it.supportsThinking() }.getOrDefault(false) } ?: false,
                        supportsFunctionCalling = llm?.let { runCatching { it.supportsFunctionCalling() }.getOrDefault(false) } ?: false,
                    )
                }
            }.recoverCatching { err ->
                throw UnsupportedLocalRuntimeException(
                    "Unable to inspect .litertlm container metadata: ${err.message ?: err::class.java.simpleName}",
                    err,
                )
            }
        }

    override suspend fun preloadModel(
        model: LocalInstalledModel,
        preferredBackend: LocalRuntimeBackend,
    ): Result<Unit> = withContext(ioDispatcher) {
        engineMutex.withLock {
            runCatching {
                ensureModelLoadedLocked(model, preferredBackend)
                Unit
            }.also {
                processPendingTrimIfIdleLocked()
            }
        }
    }

    override fun streamChat(request: LocalInferenceRunRequest): Flow<LocalInferenceEngineEvent> = callbackFlow {
        val model = request.model
        val preliminaryMaxCtx = model.contextLengthTokens
        val prelimCheck = LocalPromptFormatter.selectTurnsWithinBudget(
            format = model.promptFormat,
            systemDirective = request.systemDirective,
            messages = request.messages,
            maxContextTokens = preliminaryMaxCtx,
        )
        if (prelimCheck.latestUserMessage == null || prelimCheck.latestUserMessage.content.isBlank()) {
            trySend(
                LocalInferenceEngineEvent.Failed(
                    GatewayFailure.UnsupportedProvider("Cannot run on-device inference with an empty prompt."),
                ),
            )
            close()
            awaitClose {}
            return@callbackFlow
        }

        try {
            engineMutex.withLock {
                val engine = ensureModelLoadedLocked(model, request.preferredBackend)
                val effectiveContextTokens = minOf(
                    model.contextLengthTokens,
                    residentMetadata?.maxContextTokens ?: model.contextLengthTokens,
                ).coerceAtLeast(256)

                val selected = LocalPromptFormatter.selectTurnsWithinBudget(
                    format = model.promptFormat,
                    systemDirective = request.systemDirective,
                    messages = request.messages,
                    maxContextTokens = effectiveContextTokens,
                )
                val latestMessage = selected.latestUserMessage
                if (latestMessage == null || latestMessage.content.isBlank()) {
                    trySend(
                        LocalInferenceEngineEvent.Failed(
                            GatewayFailure.UnsupportedProvider("Cannot run on-device inference with an empty prompt."),
                        ),
                    )
                    close()
                    return@withLock
                }

                val initialHistoryMessages = buildList {
                    selected.initialHistory.forEach { msg ->
                        if (msg.content.isNotBlank()) {
                            when (msg.role) {
                                GatewayMessageRole.USER -> add(Message.user(msg.content))
                                GatewayMessageRole.ASSISTANT -> add(Message.model(msg.content))
                                GatewayMessageRole.SYSTEM -> Unit
                            }
                        }
                    }
                    if (latestMessage.role == GatewayMessageRole.ASSISTANT) {
                        add(Message.model(latestMessage.content))
                    }
                }

                val activeUserText = if (latestMessage.role == GatewayMessageRole.USER) {
                    latestMessage.content
                } else {
                    "Continue."
                }

                val requestedTemperature = request.temperature.toDouble().coerceIn(0.0, 2.0)
                val requestedTopK = request.topK.coerceIn(1, 200)
                val requestedTopP = request.topP.toDouble().coerceIn(0.0, 1.0)
                val requestedMaxOutput = (request.maxOutputTokens ?: maxOutputTokensCap)
                    .coerceIn(16, maxOutputTokensCap)
                    .coerceAtMost((effectiveContextTokens / 2).coerceAtLeast(64))

                val disableThinking = residentMetadata?.supportsThinking == true ||
                    model.id.contains("qwen3", ignoreCase = true) ||
                    model.displayName.contains("qwen3", ignoreCase = true)
                val thinkingConfig = if (disableThinking) ThinkingConfig(enableThinking = false) else null

                val conversationConfig = ConversationConfig(
                    systemInstruction = Contents.of(selected.effectiveSystemPrompt),
                    initialMessages = initialHistoryMessages,
                    samplerConfig = SamplerConfig(
                        topK = requestedTopK,
                        topP = requestedTopP,
                        temperature = requestedTemperature,
                    ),
                    prefillPrefaceOnInit = false,
                    maxOutputToken = requestedMaxOutput,
                    thinkingConfig = thinkingConfig,
                )

                val conversation = engine.createConversation(conversationConfig)
                val streamedBuffer = StringBuilder()
                val thoughtBuffer = StringBuilder()
                val terminalLatch = CountDownLatch(1)
                val terminalSignal = CompletableDeferred<Unit>()
                val callbackSettled = AtomicBoolean(false)
                val closeCoordinationLock = Any()
                var terminalReached = false
                var deferCloseToCallbackThread = false
                var streamStarted = false
                val terminalFinishReason = AtomicReference<String?>(null)

                val promptPreviewTokens = LocalPromptFormatter.approximateTokenCount(
                    buildString {
                        append(selected.effectiveSystemPrompt).append('\n')
                        initialHistoryMessages.forEach { append(it.toString()).append('\n') }
                        append(activeUserText)
                    },
                )

                val callback = object : MessageCallback {
                    override fun onMessage(message: Message) {
                        message.finishReason?.let { terminalFinishReason.set(it) }
                        message.channels["thought"]?.let { thoughtChunk ->
                            if (thoughtChunk.isNotEmpty()) {
                                thoughtBuffer.append(thoughtChunk)
                            }
                        }
                        val delta = message.contents.toString()
                        if (delta.isNotEmpty()) {
                            streamedBuffer.append(delta)
                            trySend(LocalInferenceEngineEvent.TokenDelta(delta))
                        }
                    }

                    override fun onDone() {
                        if (!callbackSettled.compareAndSet(false, true)) return
                        val finalClean = LocalPromptFormatter.cleanModelOutput(streamedBuffer.toString())
                        val finishReason = terminalFinishReason.get() ?: "stop"
                        if (finalClean.isBlank()) {
                            val failureMsg = if (thoughtBuffer.isNotBlank()) {
                                "On-device model exhausted its output token limit during internal reasoning without producing a final reply. Shorten the prompt or retry."
                            } else {
                                "On-device model completed without returning any response text (finishReason=$finishReason)."
                            }
                            trySend(
                                LocalInferenceEngineEvent.Failed(
                                    GatewayFailure.MalformedResponse(failureMsg),
                                ),
                            )
                        } else {
                            val approxOutput = LocalPromptFormatter.approximateTokenCount(finalClean)
                            val kvTokens = runCatching { conversation.getTokenCount() }.getOrNull()
                            val inputTok = if (kvTokens != null && kvTokens > approxOutput) {
                                (kvTokens - approxOutput).coerceAtLeast(promptPreviewTokens)
                            } else {
                                promptPreviewTokens
                            }
                            trySend(
                                LocalInferenceEngineEvent.Completed(
                                    fullText = finalClean,
                                    inputTokens = inputTok,
                                    outputTokens = approxOutput,
                                    finishReason = finishReason,
                                ),
                            )
                        }
                        var closeHere = false
                        synchronized(closeCoordinationLock) {
                            terminalReached = true
                            terminalLatch.countDown()
                            closeHere = deferCloseToCallbackThread
                        }
                        terminalSignal.complete(Unit)
                        if (closeHere) {
                            spawnDeferredConversationClose(conversation)
                        }
                        close()
                    }

                    override fun onError(throwable: Throwable) {
                        if (!callbackSettled.compareAndSet(false, true)) return
                        if (throwable !is CancellationException &&
                            throwable !is java.util.concurrent.CancellationException
                        ) {
                            trySend(LocalInferenceEngineEvent.Failed(mapThrowableToFailure(throwable)))
                        }
                        var closeHere = false
                        synchronized(closeCoordinationLock) {
                            terminalReached = true
                            terminalLatch.countDown()
                            closeHere = deferCloseToCallbackThread
                        }
                        terminalSignal.complete(Unit)
                        if (closeHere) {
                            spawnDeferredConversationClose(conversation)
                        }
                        close()
                    }
                }

                try {
                    trySend(LocalInferenceEngineEvent.Started)
                    withContext(ioDispatcher) {
                        conversation.sendMessageStream(
                            message = Message.user(activeUserText),
                            callback = callback,
                            maxOutputToken = requestedMaxOutput,
                            thinkingConfig = thinkingConfig,
                        )
                        streamStarted = true
                    }
                    val finishedInTime = withTimeoutOrNull(inferenceTimeoutMs) {
                        terminalSignal.await()
                        true
                    } ?: false

                    if (!finishedInTime) {
                        if (streamStarted && terminalLatch.count > 0L) {
                            runCatching { conversation.cancelProcess() }
                            val drained = withContext(NonCancellable + ioDispatcher) {
                                runInterruptible {
                                    terminalLatch.await(CANCEL_DRAIN_SECONDS, TimeUnit.SECONDS)
                                }
                            }
                            if (!drained) {
                                synchronized(closeCoordinationLock) {
                                    if (!terminalReached) {
                                        deferCloseToCallbackThread = true
                                        pendingDeferredCloses.incrementAndGet()
                                    }
                                }
                            }
                        }
                        if (callbackSettled.compareAndSet(false, true)) {
                            trySend(
                                LocalInferenceEngineEvent.Failed(
                                    GatewayFailure.Timeout(
                                        "On-device inference exceeded ${inferenceTimeoutMs / 1000L}s timeout and was cancelled.",
                                    ),
                                ),
                            )
                            close()
                        }
                    }
                } catch (cancel: CancellationException) {
                    if (streamStarted && terminalLatch.count > 0L) {
                        runCatching { conversation.cancelProcess() }
                        val drained = withContext(NonCancellable + ioDispatcher) {
                            runInterruptible {
                                terminalLatch.await(CANCEL_DRAIN_SECONDS, TimeUnit.SECONDS)
                            }
                        }
                        if (!drained) {
                            synchronized(closeCoordinationLock) {
                                if (!terminalReached) {
                                    deferCloseToCallbackThread = true
                                    pendingDeferredCloses.incrementAndGet()
                                }
                            }
                        }
                    }
                    throw cancel
                } finally {
                    var closeNow = false
                    synchronized(closeCoordinationLock) {
                        if (terminalReached) {
                            closeNow = !deferCloseToCallbackThread
                        } else if (!streamStarted) {
                            closeNow = !deferCloseToCallbackThread
                        } else if (!deferCloseToCallbackThread) {
                            deferCloseToCallbackThread = true
                            pendingDeferredCloses.incrementAndGet()
                        }
                    }
                    if (closeNow) {
                        closeConversationSafely(conversation)
                    }
                    processPendingTrimIfIdleLocked()
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            trySend(LocalInferenceEngineEvent.Failed(mapThrowableToFailure(error)))
            close()
        }

        awaitClose {}
    }

    override suspend fun unloadModel() {
        withContext(ioDispatcher) {
            engineMutex.withLock {
                pendingTrimUnload.set(false)
                unloadModelLocked()
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        val criticalPressure = level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        if (criticalPressure && residentEngine != null) {
            pendingTrimUnload.set(true)
            cleanupScope.launch {
                engineMutex.withLock {
                    processPendingTrimIfIdleLocked()
                }
            }
        }
    }

    private fun processPendingTrimIfIdleLocked() {
        if (pendingTrimUnload.get() && pendingDeferredCloses.get() == 0) {
            pendingTrimUnload.set(false)
            unloadModelLocked()
        }
    }

    private fun ensureModelLoadedLocked(
        model: LocalInstalledModel,
        requestedBackend: LocalRuntimeBackend,
    ): Engine {
        if (pendingDeferredCloses.get() > 0) {
            throw UnsupportedLocalRuntimeException(
                "A cancelled on-device inference stream is still finishing native cleanup. Please retry shortly.",
            )
        }

        if (!isNativeRuntimeReady()) {
            val msg = "LiteRT-LM native runtime library (`liblitertlm_jni.so`) failed to load on this device."
            engineStatusFlow.value = LocalEngineStatus(
                lifecycleState = LocalEngineLifecycleState.FAILED,
                modelId = model.id,
                errorMessage = msg,
            )
            throw UnsupportedLocalRuntimeException(msg)
        }

        val hardware = hardwareProfile()
        val runtimeEligibility = hardware.evaluateRuntimeEligibility(
            modelDisplayName = model.displayName,
            estimatedRamMb = model.estimatedRamMb,
            recommendedMinDeviceRamMb = model.recommendedMinDeviceRamMb,
            minAvailableRamMb = model.minAvailableRamMb,
            requestedBackend = requestedBackend,
        )
        if (!runtimeEligibility.isEligible) {
            val reason = runtimeEligibility.primaryReason
                ?: "Device memory or CPU ABI does not meet LiteRT-LM runtime requirements."
            engineStatusFlow.value = LocalEngineStatus(
                lifecycleState = LocalEngineLifecycleState.FAILED,
                modelId = model.id,
                errorMessage = reason,
            )
            throw UnsupportedLocalRuntimeException(reason)
        }

        LocalModelIntegrity.verifyInstalledModelOnDisk(
            model = model,
            verifySha256 = verifySha256BeforeLoad,
        ).getOrElse { err ->
            engineStatusFlow.value = LocalEngineStatus(
                lifecycleState = LocalEngineLifecycleState.FAILED,
                modelId = model.id,
                errorMessage = err.message ?: "Local model failed integrity verification.",
            )
            throw err
        }

        val modelFile = File(model.filePath)
        val containerMeta = inspectContainerBlocking(modelFile)
        if (containerMeta.isEmbedding) {
            val msg = "Embedding .litertlm bundles cannot be used for chat inference."
            engineStatusFlow.value = LocalEngineStatus(
                lifecycleState = LocalEngineLifecycleState.FAILED,
                modelId = model.id,
                errorMessage = msg,
            )
            throw UnsupportedLocalRuntimeException(msg)
        }
        val minRuntime = containerMeta.minRuntimeVersion
        if (minRuntime != null &&
            LocalModelIntegrity.compareSemver(BUNDLED_LITERTLM_VERSION, minRuntime) < 0
        ) {
            val msg = "Model \"${model.displayName}\" requires LiteRT-LM >= $minRuntime (app bundles $BUNDLED_LITERTLM_VERSION)."
            engineStatusFlow.value = LocalEngineStatus(
                lifecycleState = LocalEngineLifecycleState.FAILED,
                modelId = model.id,
                errorMessage = msg,
            )
            throw UnsupportedLocalRuntimeException(msg)
        }

        val resolvedBackend = resolveBackend(model, requestedBackend, hardware, containerMeta)
        val existing = residentEngine
        if (existing != null && residentModelId == model.id && residentBackend == resolvedBackend) {
            engineStatusFlow.value = LocalEngineStatus(
                lifecycleState = LocalEngineLifecycleState.READY,
                modelId = model.id,
                activeBackend = resolvedBackend,
                fallbackNotice = residentFallbackNotice,
            )
            return existing
        }

        unloadModelLocked()
        engineStatusFlow.value = LocalEngineStatus(
            lifecycleState = LocalEngineLifecycleState.INITIALIZING,
            modelId = model.id,
            activeBackend = resolvedBackend,
        )

        val useDiskCache = !hardware.diskTelemetryKnown ||
            hardware.availableDiskBytes >= CACHE_MIN_FREE_BYTES
        val cacheDirPath = if (useDiskCache) {
            File(
                modelsDirectory,
                ".litertlm_cache_${model.id.replace(Regex("[^a-zA-Z0-9_-]"), "_")}",
            ).apply { mkdirs() }.absolutePath
        } else {
            ":nocache"
        }

        val effectiveMaxTokens = minOf(
            model.contextLengthTokens,
            containerMeta.maxContextTokens ?: model.contextLengthTokens,
        ).coerceIn(512, 8192)

        var activeBackend = resolvedBackend
        var fallbackNotice: String? = null
        val engine = try {
            createAndInitializeEngine(modelFile, resolvedBackend, effectiveMaxTokens, cacheDirPath)
        } catch (gpuErr: Throwable) {
            if (resolvedBackend == LocalRuntimeBackend.GPU) {
                gpuFallbackModelIds += model.id
                activeBackend = LocalRuntimeBackend.CPU
                fallbackNotice = "GPU OpenCL initialization failed (${gpuErr.message ?: "driver error"}); automatically switched to CPU."
                try {
                    createAndInitializeEngine(modelFile, LocalRuntimeBackend.CPU, effectiveMaxTokens, cacheDirPath)
                } catch (cpuErr: Throwable) {
                    val mapped = mapThrowableToFailure(cpuErr).userMessage
                    engineStatusFlow.value = LocalEngineStatus(
                        lifecycleState = LocalEngineLifecycleState.FAILED,
                        modelId = model.id,
                        errorMessage = mapped,
                    )
                    throw cpuErr
                }
            } else {
                val mapped = mapThrowableToFailure(gpuErr).userMessage
                engineStatusFlow.value = LocalEngineStatus(
                    lifecycleState = LocalEngineLifecycleState.FAILED,
                    modelId = model.id,
                    errorMessage = mapped,
                )
                throw gpuErr
            }
        }

        residentEngine = engine
        residentModelId = model.id
        residentBackend = activeBackend
        residentMetadata = containerMeta
        residentFallbackNotice = fallbackNotice
        engineStatusFlow.value = LocalEngineStatus(
            lifecycleState = LocalEngineLifecycleState.READY,
            modelId = model.id,
            activeBackend = activeBackend,
            fallbackNotice = fallbackNotice,
        )
        return engine
    }

    private fun inspectContainerBlocking(modelFile: File): LocalModelContainerMetadata {
        return try {
            ModelInfo.from(modelFile.absolutePath).use { info ->
                val backends = info.supportedBackends(Modality.TEXT).mapNotNull { backendType ->
                    when (backendType) {
                        BackendType.CPU -> LocalRuntimeBackend.CPU
                        BackendType.GPU -> LocalRuntimeBackend.GPU
                        BackendType.NPU -> null
                    }
                }.toSet()
                val llm = info as? ModelInfo.Llm
                LocalModelContainerMetadata(
                    isLlm = info is ModelInfo.Llm,
                    isEmbedding = info is ModelInfo.Embedding,
                    maxContextTokens = runCatching { info.maxContextTokens() }.getOrNull()?.takeIf { it > 0 },
                    minRuntimeVersion = runCatching { info.minRuntimeVersion() }.getOrNull()?.takeIf { it.isNotBlank() },
                    supportedBackends = backends,
                    supportsThinking = llm?.let { runCatching { it.supportsThinking() }.getOrDefault(false) } ?: false,
                    supportsFunctionCalling = llm?.let { runCatching { it.supportsFunctionCalling() }.getOrDefault(false) } ?: false,
                )
            }
        } catch (err: Throwable) {
            throw UnsupportedLocalRuntimeException(
                "Invalid or corrupted .litertlm container metadata: ${err.message ?: err::class.java.simpleName}",
                err,
            )
        }
    }

    private fun createAndInitializeEngine(
        modelFile: File,
        backendChoice: LocalRuntimeBackend,
        maxNumTokens: Int,
        cacheDirPath: String,
    ): Engine {
        val nativeBackend: Backend = when (backendChoice) {
            LocalRuntimeBackend.GPU -> Backend.GPU()
            LocalRuntimeBackend.CPU,
            LocalRuntimeBackend.AUTO -> Backend.CPU()
        }
        val config = EngineConfig(
            modelPath = modelFile.absolutePath,
            backend = nativeBackend,
            maxNumTokens = maxNumTokens,
            cacheDir = cacheDirPath,
        )
        val engine = Engine(config)
        return try {
            engine.initialize()
            engine
        } catch (err: Throwable) {
            runCatching { engine.close() }
            throw err
        }
    }

    private fun unloadModelLocked() {
        if (pendingDeferredCloses.get() > 0) {
            pendingTrimUnload.set(true)
            return
        }
        val existing = residentEngine
        residentEngine = null
        residentModelId = null
        residentBackend = null
        residentMetadata = null
        residentFallbackNotice = null
        engineStatusFlow.value = LocalEngineStatus(lifecycleState = LocalEngineLifecycleState.UNLOADED)
        if (existing != null) {
            runCatching { existing.close() }
        }
    }

    private fun spawnDeferredConversationClose(conversation: Conversation) {
        Thread(
            {
                try {
                    closeConversationSafely(conversation)
                } finally {
                    val remaining = pendingDeferredCloses.decrementAndGet()
                    if (remaining == 0 && pendingTrimUnload.get()) {
                        cleanupScope.launch {
                            engineMutex.withLock {
                                processPendingTrimIfIdleLocked()
                            }
                        }
                    }
                }
            },
            "LiteRtLmConvClose",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun closeConversationSafely(conversation: Conversation) {
        if (conversation.isAlive) {
            runCatching { conversation.close() }
        }
    }

    private fun resolveBackend(
        model: LocalInstalledModel,
        requested: LocalRuntimeBackend,
        hardware: DeviceHardwareProfile,
        meta: LocalModelContainerMetadata,
    ): LocalRuntimeBackend {
        val containerAllowsGpu = meta.supportedBackends.isEmpty() || LocalRuntimeBackend.GPU in meta.supportedBackends
        return when (requested) {
            LocalRuntimeBackend.CPU -> LocalRuntimeBackend.CPU
            LocalRuntimeBackend.GPU -> {
                if (model.supportsGpu &&
                    containerAllowsGpu &&
                    hardware.supportsGpu &&
                    model.id !in gpuFallbackModelIds &&
                    !hardware.isLowRamDevice &&
                    !hardware.isLowMemory
                ) {
                    LocalRuntimeBackend.GPU
                } else {
                    LocalRuntimeBackend.CPU
                }
            }
            LocalRuntimeBackend.AUTO -> LocalRuntimeBackend.CPU
        }
    }

    private fun hasSystemOpenClLibrary(): Boolean =
        OPENCL_CANDIDATE_PATHS.any { path -> runCatching { File(path).exists() }.getOrDefault(false) }

    private fun detectEmulator(): Boolean {
        val fp = Build.FINGERPRINT.orEmpty().lowercase(Locale.ROOT)
        val hw = Build.HARDWARE.orEmpty().lowercase(Locale.ROOT)
        val prod = Build.PRODUCT.orEmpty().lowercase(Locale.ROOT)
        val model = Build.MODEL.orEmpty().lowercase(Locale.ROOT)
        return fp.contains("generic") ||
            fp.contains("emulator") ||
            hw.contains("goldfish") ||
            hw.contains("ranchu") ||
            prod.contains("sdk_gphone") ||
            model.contains("emulator") ||
            model.contains("android sdk built for")
    }

    private fun mapThrowableToFailure(error: Throwable): GatewayFailure {
        val msg = error.message?.takeIf { it.isNotBlank() } ?: error::class.java.simpleName
        return when {
            error is LocalModelIntegrityException -> GatewayFailure.SecurityBlocked(msg)
            error is UnsupportedLocalRuntimeException -> GatewayFailure.UnsupportedProvider(msg)
            msg.contains("UnsatisfiedLinkError", ignoreCase = true) ||
                (msg.contains("native", ignoreCase = true) && msg.contains("library", ignoreCase = true)) ||
                msg.contains("ABI", ignoreCase = true) ->
                GatewayFailure.UnsupportedProvider(
                    "LiteRT-LM native runtime could not load on this device architecture: $msg",
                )
            error is OutOfMemoryError ||
                msg.contains("OutOfMemory", ignoreCase = true) ||
                msg.contains("oom", ignoreCase = true) ->
                GatewayFailure.Http(
                    httpStatus = 507,
                    userMessage = "On-device model ran out of available RAM. Close background apps or switch to Qwen3 0.6B (INT4).",
                )
            else -> GatewayFailure.UnsupportedProvider("On-device LiteRT-LM execution failed: $msg")
        }
    }

    private companion object {
        const val BYTES_PER_MIB = 1024L * 1024L
        const val CACHE_MIN_FREE_BYTES = 128L * 1024L * 1024L
        const val DEFAULT_MAX_OUTPUT_TOKENS = 512
        const val DEFAULT_INFERENCE_TIMEOUT_MS = 120_000L
        const val CANCEL_DRAIN_SECONDS = 5L
        const val BUNDLED_LITERTLM_VERSION = "0.21.0"
        val OPENCL_CANDIDATE_PATHS = listOf(
            "/vendor/lib64/libOpenCL.so",
            "/system/vendor/lib64/libOpenCL.so",
            "/system/lib64/libOpenCL.so",
        )
    }
}
