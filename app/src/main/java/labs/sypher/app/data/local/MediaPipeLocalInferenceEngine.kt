package labs.sypher.app.data.local

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Build
import android.os.StatFs
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import labs.sypher.app.domain.local.LocalInferenceEngine
import labs.sypher.app.domain.local.LocalInferenceEngineEvent
import labs.sypher.app.domain.local.LocalInferenceRunRequest
import labs.sypher.app.domain.local.LocalPromptFormatter
import labs.sypher.app.domain.model.DeviceHardwareProfile
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.LocalInstalledModel
import labs.sypher.app.domain.model.LocalRuntimeBackend
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * Production on-device LLM inference runtime powered by MediaPipe Tasks GenAI (`LlmInference` /
 * `LlmInferenceSession`).
 *
 * Runtime safety guarantees:
 * - Inspects `Build.SUPPORTED_ABIS` and available memory before referencing native JNI classes.
 * - Keeps at most ONE `LlmInference` model instance loaded at a time behind a global [Mutex].
 * - Uses fresh per-turn `LlmInferenceSession` with random seed and explicit token-budget trimming
 *   so KV caches never wedge across turns or multi-turn resets.
 * - Falls back automatically from GPU to CPU if OpenCL driver initialization throws.
 * - Calls `cancelGenerateResponseAsync()` and drains the native `ListenableFuture` before closing
 *   sessions or releasing the mutex so native C++ threads never outlive a model unload.
 */
@Suppress("DEPRECATION")
class MediaPipeLocalInferenceEngine(
    context: Context,
    private val modelsDirectory: File = File(context.filesDir, "local_models"),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val abiOverride: List<String>? = null,
) : LocalInferenceEngine {

    private val appContext = context.applicationContext
    private val engineMutex = Mutex()
    private val gpuFallbackModelIds = mutableSetOf<String>()

    @Volatile
    private var residentInference: LlmInference? = null

    @Volatile
    private var residentModelId: String? = null

    @Volatile
    private var residentBackend: LlmInference.Backend? = null

    override val loadedModelId: String?
        get() = residentModelId

    override fun hardwareProfile(): DeviceHardwareProfile {
        val abis = (abiOverride ?: Build.SUPPORTED_ABIS?.toList().orEmpty()).filter { it.isNotBlank() }
        val abiSupported = abis.any { it in DeviceHardwareProfile.MEDIAPIPE_SUPPORTED_ABIS }

        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        val hasMemInfo = if (am != null) {
            runCatching { am.getMemoryInfo(memInfo) }.isSuccess
        } else {
            false
        }
        val totalRamMb = if (hasMemInfo && memInfo.totalMem > 0L) {
            memInfo.totalMem / (1024L * 1024L)
        } else {
            0L
        }
        val availRamMb = if (hasMemInfo && memInfo.availMem > 0L) {
            memInfo.availMem / (1024L * 1024L)
        } else {
            0L
        }
        val isLowRam = (am?.isLowRamDevice == true) || (hasMemInfo && memInfo.lowMemory)

        val availDisk = runCatching {
            val target = if (modelsDirectory.exists()) modelsDirectory else appContext.filesDir
            StatFs(target.absolutePath).availableBytes
        }.getOrDefault(0L)

        return DeviceHardwareProfile(
            supportedAbis = abis,
            isAbiSupportedForMediaPipe = abiSupported,
            totalRamMb = totalRamMb,
            availableRamMb = availRamMb,
            availableDiskBytes = availDisk,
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
        engineMutex.withLock {
            var session: LlmInferenceSession? = null
            val finished = AtomicBoolean(false)
            try {
                val engine = ensureModelLoadedLocked(request.model, request.preferredBackend)

                val sessionOptions = LlmInferenceSession.LlmInferenceSessionOptions.builder()
                    .setTopK(request.topK.coerceIn(1, MAX_TOP_K))
                    .setTopP(request.topP.coerceIn(0.05f, 1.0f))
                    .setTemperature(request.temperature.coerceIn(0.0f, 2.0f))
                    .setRandomSeed(Random.nextInt())
                    .build()

                session = LlmInferenceSession.createFromOptions(engine, sessionOptions)
                val activeSession = session

                val prompt = LocalPromptFormatter.formatWithinBudget(
                    format = request.model.promptFormat,
                    systemDirective = request.systemDirective,
                    messages = request.messages,
                    maxContextTokens = request.model.contextLengthTokens,
                    tokenCounter = { candidate ->
                        runCatching { activeSession.sizeInTokens(candidate) }
                            .getOrElse { LocalPromptFormatter.approximateTokenCount(candidate) }
                    },
                )

                val inputTokens = runCatching { activeSession.sizeInTokens(prompt) }.getOrNull()
                activeSession.addQueryChunk(prompt)
                trySend(LocalInferenceEngineEvent.Started)

                val partialBuffer = StringBuilder()
                val future = activeSession.generateResponseAsync { partialResult, _ ->
                    if (!partialResult.isNullOrEmpty()) {
                        synchronized(partialBuffer) {
                            partialBuffer.append(partialResult)
                        }
                        trySend(LocalInferenceEngineEvent.TokenDelta(partialResult))
                    }
                }

                future.addListener(
                    {
                        finished.set(true)
                        try {
                            val wholeRaw = future.get().orEmpty()
                            val cleanWhole = LocalPromptFormatter.cleanModelOutput(wholeRaw)
                            val streamedClean = synchronized(partialBuffer) {
                                LocalPromptFormatter.cleanModelOutput(partialBuffer.toString())
                            }
                            val effectiveFinal = cleanWhole.ifEmpty { streamedClean }
                            if (streamedClean.isEmpty() && effectiveFinal.isNotEmpty()) {
                                trySend(LocalInferenceEngineEvent.TokenDelta(effectiveFinal))
                            }
                            val outputTokens = if (effectiveFinal.isNotEmpty()) {
                                runCatching { activeSession.sizeInTokens(effectiveFinal) }
                                    .getOrElse { LocalPromptFormatter.approximateTokenCount(effectiveFinal) }
                            } else {
                                0
                            }
                            trySend(
                                LocalInferenceEngineEvent.Completed(
                                    fullText = effectiveFinal,
                                    inputTokens = inputTokens,
                                    outputTokens = outputTokens,
                                ),
                            )
                            close()
                        } catch (t: Throwable) {
                            val cancelled = t is CancellationException || t.cause is CancellationException
                            if (!cancelled) {
                                trySend(
                                    LocalInferenceEngineEvent.Failed(
                                        mapNativeThrowableToFailure(t),
                                    ),
                                )
                            }
                            close()
                        }
                    },
                    Executor(Runnable::run),
                )

                awaitClose {
                    if (!finished.get()) {
                        runCatching { activeSession.cancelGenerateResponseAsync() }
                        runCatching { future.get(CANCEL_DRAIN_SECONDS, TimeUnit.SECONDS) }
                    }
                    runCatching { activeSession.close() }
                }
            } catch (t: Throwable) {
                runCatching { session?.close() }
                if (t !is CancellationException) {
                    trySend(LocalInferenceEngineEvent.Failed(mapNativeThrowableToFailure(t)))
                }
                close()
            }
        }
    }.flowOn(ioDispatcher)

    override suspend fun unloadModel() {
        withContext(ioDispatcher) {
            engineMutex.withLock {
                closeResidentLocked()
            }
        }
    }

    fun onTrimMemory(level: Int) {
        val criticalPressure = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE
        if (criticalPressure) {
            if (engineMutex.tryLock()) {
                try {
                    closeResidentLocked()
                } finally {
                    engineMutex.unlock()
                }
            }
        }
    }

    private fun ensureModelLoadedLocked(
        model: LocalInstalledModel,
        preferredBackend: LocalRuntimeBackend,
    ): LlmInference {
        val hw = hardwareProfile()
        if (!hw.isAbiSupportedForMediaPipe) {
            throw UnsupportedLocalRuntimeException(
                "On-device MediaPipe inference requires arm64-v8a, armeabi-v7a, or x86_64 CPU ABI (found: ${hw.supportedAbis.joinToString().ifEmpty { "unknown" }}).",
            )
        }

        val modelFile = File(model.filePath)
        if (!modelFile.isFile || modelFile.length() <= 1024L) {
            throw UnsupportedLocalRuntimeException(
                "Local model file \"${model.filename}\" is missing or empty. Re-download or re-import it in Connections.",
            )
        }

        if (hw.totalRamMb > 0L && model.estimatedRamMb > hw.totalRamMb) {
            throw UnsupportedLocalRuntimeException(
                "${model.displayName} requires ~${model.estimatedRamMb} MB RAM, exceeding this device's ${hw.totalRamMb} MB memory. Choose a smaller model like SmolLM 135M.",
            )
        }

        val targetBackend = resolveTargetBackend(model, preferredBackend, hw)
        val current = residentInference
        if (current != null && residentModelId == model.id && residentBackend == targetBackend) {
            return current
        }

        closeResidentLocked()

        return try {
            createInferenceInstance(modelFile, model.contextLengthTokens, targetBackend).also {
                residentInference = it
                residentModelId = model.id
                residentBackend = targetBackend
            }
        } catch (primaryError: Throwable) {
            if (targetBackend == LlmInference.Backend.GPU) {
                gpuFallbackModelIds += model.id
                createInferenceInstance(modelFile, model.contextLengthTokens, LlmInference.Backend.CPU).also {
                    residentInference = it
                    residentModelId = model.id
                    residentBackend = LlmInference.Backend.CPU
                }
            } else {
                throw primaryError
            }
        }
    }

    private fun createInferenceInstance(
        modelFile: File,
        maxTokens: Int,
        backend: LlmInference.Backend,
    ): LlmInference {
        val options = LlmInference.LlmInferenceOptions.builder()
            .setModelPath(modelFile.absolutePath)
            .setMaxTokens(maxTokens.coerceIn(256, 8192))
            .setMaxTopK(MAX_TOP_K)
            .setPreferredBackend(backend)
            .build()
        return LlmInference.createFromOptions(appContext, options)
    }

    private fun resolveTargetBackend(
        model: LocalInstalledModel,
        preferredBackend: LocalRuntimeBackend,
        hw: DeviceHardwareProfile,
    ): LlmInference.Backend = when (preferredBackend) {
        LocalRuntimeBackend.CPU -> LlmInference.Backend.CPU
        LocalRuntimeBackend.GPU -> if (model.id in gpuFallbackModelIds) {
            LlmInference.Backend.CPU
        } else {
            LlmInference.Backend.GPU
        }
        LocalRuntimeBackend.AUTO -> if (
            model.supportsGpu &&
            model.id !in gpuFallbackModelIds &&
            (hw.totalRamMb == 0L || hw.totalRamMb >= 4096L) &&
            !hw.isLowRamDevice
        ) {
            LlmInference.Backend.GPU
        } else {
            LlmInference.Backend.CPU
        }
    }

    private fun closeResidentLocked() {
        runCatching { residentInference?.close() }
        residentInference = null
        residentModelId = null
        residentBackend = null
    }

    private fun mapNativeThrowableToFailure(t: Throwable): GatewayFailure {
        val unwrapped = t.cause ?: t
        return when (unwrapped) {
            is UnsupportedLocalRuntimeException -> GatewayFailure.UnsupportedProvider(
                unwrapped.message ?: "On-device inference runtime is unavailable on this device.",
            )
            is UnsatisfiedLinkError,
            is NoClassDefFoundError,
            is ExceptionInInitializerError,
            -> GatewayFailure.UnsupportedProvider(
                "MediaPipe native runtime library could not be loaded on this device (${unwrapped::class.java.simpleName}).",
            )
            is OutOfMemoryError -> GatewayFailure.Http(
                httpStatus = 507,
                userMessage = "Device ran out of memory loading this on-device model. Close background apps or switch to SmolLM 135M.",
            )
            else -> GatewayFailure.Network(
                "On-device inference error: ${unwrapped.message ?: unwrapped::class.java.simpleName}",
            )
        }
    }

    private class UnsupportedLocalRuntimeException(message: String) : IllegalStateException(message)

    companion object {
        private const val MAX_TOP_K = 64
        private const val CANCEL_DRAIN_SECONDS = 10L
    }
}
