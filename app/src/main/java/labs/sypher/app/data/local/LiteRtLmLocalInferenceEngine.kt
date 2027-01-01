package labs.sypher.app.data.local

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Build
import android.os.StatFs
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import labs.sypher.app.domain.local.LocalInferenceEngine
import labs.sypher.app.domain.local.LocalInferenceEngineEvent
import labs.sypher.app.domain.local.LocalInferenceRunRequest
import labs.sypher.app.domain.local.LocalPromptFormatter
import labs.sypher.app.domain.model.DeviceHardwareProfile
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.GatewayMessageRole
import labs.sypher.app.domain.model.LocalInstalledModel
import labs.sypher.app.domain.model.LocalRuntimeBackend
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class UnsupportedLocalRuntimeException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * On-device inference runtime backed by Google LiteRT-LM (`litertlm-android` / `litertlm-jvm`).
 *
 * Designed for low-RAM stability and native JNI thread safety:
 * - Single resident [Engine] loaded at a time, guarded by [engineMutex].
 * - Context-free primary constructor so JVM native runtime smoke tests exercise the real engine
 *   directly without Robolectric sandbox classloader JNI conflicts.
 * - Explicit 64-bit ABI (`arm64-v8a` / `x86_64`), low-RAM, total-RAM, and available-RAM preflight
 *   checks plus binary `"LITERTLM"` header and SHA-256 verification prior to native initialization.
 * - `Conversation.cancelProcess()` + bounded callback drain on stream cancellation so
 *   `Conversation.close()` never frees native handles concurrently with a running decode thread.
 * - Non-blocking background [Engine] unload on [onTrimMemory].
 */
class LiteRtLmLocalInferenceEngine(
    private val modelsDirectory: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val hardwareProfileProvider: (() -> DeviceHardwareProfile)? = null,
    private val abiOverride: List<String>? = null,
    private val verifySha256BeforeLoad: Boolean = true,
    private val maxOutputTokensCap: Int = DEFAULT_MAX_OUTPUT_TOKENS,
) : LocalInferenceEngine {

    private var androidContext: Context? = null

    constructor(
        context: Context,
        modelsDirectory: File = File(context.applicationContext.filesDir, "local_models"),
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        abiOverride: List<String>? = null,
        verifySha256BeforeLoad: Boolean = true,
        maxOutputTokensCap: Int = DEFAULT_MAX_OUTPUT_TOKENS,
    ) : this(
        modelsDirectory = modelsDirectory,
        ioDispatcher = ioDispatcher,
        hardwareProfileProvider = null,
        abiOverride = abiOverride,
        verifySha256BeforeLoad = verifySha256BeforeLoad,
        maxOutputTokensCap = maxOutputTokensCap,
    ) {
        this.androidContext = context.applicationContext
    }

    private val engineMutex = Mutex()
    private val cleanupScope = CoroutineScope(SupervisorJob() + ioDispatcher)

    @Volatile
    private var residentEngine: Engine? = null

    @Volatile
    private var residentModelId: String? = null

    @Volatile
    private var residentBackend: LocalRuntimeBackend? = null

    private val gpuFallbackModelIds = mutableSetOf<String>()
    private val pendingDeferredCloses = AtomicInteger(0)

    override val loadedModelId: String?
        get() = residentModelId

    override fun hardwareProfile(): DeviceHardwareProfile {
        hardwareProfileProvider?.let { return it() }

        val context = androidContext
        val abis = (abiOverride ?: Build.SUPPORTED_ABIS?.toList().orEmpty())
            .filter { it.isNotBlank() }
        val abiSupported = abis.any { it in DeviceHardwareProfile.LITERTLM_SUPPORTED_ABIS }

        var totalRamMb = 0L
        var availableRamMb = 0L
        var isLowRam = false
        if (context != null) {
            runCatching {
                val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                if (activityManager != null) {
                    val info = ActivityManager.MemoryInfo()
                    activityManager.getMemoryInfo(info)
                    totalRamMb = (info.totalMem / BYTES_PER_MIB).coerceAtLeast(0L)
                    availableRamMb = (info.availMem / BYTES_PER_MIB).coerceAtLeast(0L)
                    isLowRam = activityManager.isLowRamDevice
                }
            }
        }
        if (totalRamMb == 0L) {
            val runtimeMaxMb = Runtime.getRuntime().maxMemory() / BYTES_PER_MIB
            if (runtimeMaxMb > 0L) {
                totalRamMb = runtimeMaxMb
            }
        }

        val diskBytes = runCatching {
            modelsDirectory.mkdirs()
            val stat = StatFs(modelsDirectory.absolutePath)
            stat.availableBytes
        }.getOrDefault(0L)

        return DeviceHardwareProfile(
            supportedAbis = abis,
            isAbiSupported = abiSupported,
            totalRamMb = totalRamMb,
            availableRamMb = availableRamMb,
            availableDiskBytes = diskBytes,
            isLowRamDevice = isLowRam,
        )
    }

    override suspend fun preloadModel(
        model: LocalInstalledModel,
        preferredBackend: LocalRuntimeBackend,
    ): Result<Unit> = withContext(ioDispatcher) {
        engineMutex.withLock {
            runCatching {
                ensureModelLoadedLocked(model, preferredBackend)
                Unit
            }
        }
    }

    override fun streamChat(request: LocalInferenceRunRequest): Flow<LocalInferenceEngineEvent> = callbackFlow {
        val model = request.model
        val selected = LocalPromptFormatter.selectTurnsWithinBudget(
            format = model.promptFormat,
            systemDirective = request.systemDirective,
            messages = request.messages,
            maxContextTokens = model.contextLengthTokens,
        )
        val latestMessage = selected.latestUserMessage
        if (latestMessage == null || latestMessage.content.isBlank()) {
            trySend(
                LocalInferenceEngineEvent.Failed(
                    GatewayFailure.InvalidConfiguration("Cannot run on-device inference with an empty prompt."),
                ),
            )
            close()
            awaitClose {}
            return@callbackFlow
        }

        try {
            engineMutex.withLock {
                val engine = ensureModelLoadedLocked(model, request.preferredBackend)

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
                    .coerceIn(32, maxOutputTokensCap)
                    .coerceAtMost((model.contextLengthTokens / 2).coerceAtLeast(64))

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
                )

                val conversation = engine.createConversation(conversationConfig)
                val streamedBuffer = StringBuilder()
                val terminalLatch = CountDownLatch(1)
                val terminalSignal = CompletableDeferred<Unit>()
                val callbackSettled = AtomicBoolean(false)
                val closeCoordinationLock = Any()
                var terminalReached = false
                var deferCloseToCallbackThread = false
                var streamStarted = false

                val promptPreviewTokens = LocalPromptFormatter.approximateTokenCount(
                    buildString {
                        append(selected.effectiveSystemPrompt).append('\n')
                        initialHistoryMessages.forEach { append(it.toString()).append('\n') }
                        append(activeUserText)
                    },
                )

                val callback = object : MessageCallback {
                    override fun onMessage(message: Message) {
                        val delta = message.contents.toString()
                        if (delta.isNotEmpty()) {
                            streamedBuffer.append(delta)
                            trySend(LocalInferenceEngineEvent.TokenDelta(delta))
                        }
                    }

                    override fun onDone() {
                        if (!callbackSettled.compareAndSet(false, true)) return
                        val finalClean = LocalPromptFormatter.cleanModelOutput(streamedBuffer.toString())
                        val approxOutput = LocalPromptFormatter.approximateTokenCount(finalClean)
                        trySend(
                            LocalInferenceEngineEvent.Completed(
                                fullText = finalClean,
                                inputTokens = promptPreviewTokens,
                                outputTokens = approxOutput,
                            ),
                        )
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
                        )
                        streamStarted = true
                    }
                    terminalSignal.await()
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
                unloadModelLocked()
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        val criticalPressure = level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        if (criticalPressure && residentEngine != null) {
            cleanupScope.launch {
                unloadModel()
            }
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

        val hardware = hardwareProfile()
        val runtimeEligibility = hardware.evaluateRuntimeEligibility(
            modelDisplayName = model.displayName,
            estimatedRamMb = model.estimatedRamMb,
            recommendedMinDeviceRamMb = model.recommendedMinDeviceRamMb,
            minAvailableRamMb = model.minAvailableRamMb,
        )
        if (!runtimeEligibility.isEligible) {
            throw UnsupportedLocalRuntimeException(
                runtimeEligibility.primaryReason
                    ?: "Device memory or CPU ABI does not meet LiteRT-LM runtime requirements.",
            )
        }

        LocalModelIntegrity.verifyInstalledModelOnDisk(
            model = model,
            verifySha256 = verifySha256BeforeLoad,
        ).getOrElse { err ->
            throw IllegalStateException(
                err.message ?: "Local model \"${model.filename}\" failed integrity verification.",
                err,
            )
        }

        val resolvedBackend = resolveBackend(model, requestedBackend, hardware)
        val existing = residentEngine
        if (existing != null && residentModelId == model.id && residentBackend == resolvedBackend) {
            return existing
        }

        unloadModelLocked()

        val cacheDir = File(modelsDirectory, ".litertlm_cache_${model.id.replace(Regex("[^a-zA-Z0-9_-]"), "_")}")
        cacheDir.mkdirs()

        val engine = try {
            createAndInitializeEngine(model, resolvedBackend, cacheDir)
        } catch (gpuErr: Throwable) {
            if (resolvedBackend == LocalRuntimeBackend.GPU) {
                gpuFallbackModelIds += model.id
                createAndInitializeEngine(model, LocalRuntimeBackend.CPU, cacheDir).also { fallbackEngine ->
                    residentEngine = fallbackEngine
                    residentModelId = model.id
                    residentBackend = LocalRuntimeBackend.CPU
                }
            } else {
                throw gpuErr
            }
        }

        if (residentEngine == null) {
            residentEngine = engine
            residentModelId = model.id
            residentBackend = resolvedBackend
        }
        return residentEngine ?: engine
    }

    private fun createAndInitializeEngine(
        model: LocalInstalledModel,
        backendChoice: LocalRuntimeBackend,
        cacheDir: File,
    ): Engine {
        val nativeBackend: Backend = when (backendChoice) {
            LocalRuntimeBackend.GPU -> Backend.GPU()
            LocalRuntimeBackend.CPU,
            LocalRuntimeBackend.AUTO -> Backend.CPU()
        }
        val config = EngineConfig(
            modelPath = File(model.filePath).absolutePath,
            backend = nativeBackend,
            maxNumTokens = model.contextLengthTokens.coerceIn(512, 8192),
            cacheDir = cacheDir.absolutePath,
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
            return
        }
        val existing = residentEngine
        residentEngine = null
        residentModelId = null
        residentBackend = null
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
                    pendingDeferredCloses.decrementAndGet()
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
    ): LocalRuntimeBackend = when (requested) {
        LocalRuntimeBackend.CPU -> LocalRuntimeBackend.CPU
        LocalRuntimeBackend.GPU -> {
            if (model.supportsGpu &&
                model.id !in gpuFallbackModelIds &&
                !hardware.isLowRamDevice
            ) {
                LocalRuntimeBackend.GPU
            } else {
                LocalRuntimeBackend.CPU
            }
        }
        LocalRuntimeBackend.AUTO -> LocalRuntimeBackend.CPU
    }

    private fun mapThrowableToFailure(error: Throwable): GatewayFailure {
        val msg = error.message?.takeIf { it.isNotBlank() } ?: error::class.java.simpleName
        return when {
            error is UnsupportedLocalRuntimeException -> GatewayFailure.UnsupportedProvider(msg)
            msg.contains("UnsatisfiedLinkError", ignoreCase = true) ||
                msg.contains("native", ignoreCase = true) && msg.contains("library", ignoreCase = true) ||
                msg.contains("ABI", ignoreCase = true) ->
                GatewayFailure.UnsupportedProvider(
                    "LiteRT-LM native runtime could not load on this device architecture: $msg",
                )
            error is OutOfMemoryError ||
                msg.contains("OutOfMemory", ignoreCase = true) ||
                msg.contains("oom", ignoreCase = true) ->
                GatewayFailure.InvalidConfiguration(
                    "On-device model ran out of available RAM. Close background apps or switch to Qwen3 0.6B (INT4).",
                )
            else -> GatewayFailure.Unknown("On-device LiteRT-LM execution failed: $msg")
        }
    }

    private companion object {
        const val BYTES_PER_MIB = 1024L * 1024L
        const val DEFAULT_MAX_OUTPUT_TOKENS = 512
        const val CANCEL_DRAIN_SECONDS = 5L
    }
}
