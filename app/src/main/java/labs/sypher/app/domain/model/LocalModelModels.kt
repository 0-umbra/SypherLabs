package labs.sypher.app.domain.model

import java.net.URI
import java.util.Locale

enum class LocalPromptFormat(
    val wireId: String,
    val label: String,
    val description: String,
) {
    CHAT_ML(
        wireId = "chatml",
        label = "ChatML",
        description = "<|im_start|> / <|im_end|> markers (Qwen 2.5, Qwen3)",
    ),
    GEMMA(
        wireId = "gemma",
        label = "Gemma",
        description = "<start_of_turn> / <end_of_turn> markers (Gemma 3 / 4)",
    ),
    LLAMA3(
        wireId = "llama3",
        label = "Llama 3",
        description = "<|start_header_id|> / <|eot_id|> markers (Llama 3.x)",
    ),
    RAW(
        wireId = "raw",
        label = "Raw / Bundle Default",
        description = "Plain conversation transcript for custom bundle templates",
    );

    companion object {
        fun fromWire(raw: String?): LocalPromptFormat {
            val clean = raw?.trim()?.lowercase(Locale.ROOT) ?: return CHAT_ML
            return entries.firstOrNull {
                it.wireId == clean || it.name.equals(clean, ignoreCase = true)
            } ?: CHAT_ML
        }

        fun inferFromName(modelIdOrFilename: String): LocalPromptFormat {
            val lower = modelIdOrFilename.lowercase(Locale.ROOT)
            return when {
                "gemma" in lower -> GEMMA
                "llama-3" in lower || "llama3" in lower -> LLAMA3
                else -> CHAT_ML
            }
        }
    }
}

enum class LocalRuntimeBackend(
    val wireName: String,
    val label: String,
    val description: String,
) {
    AUTO(
        wireName = "AUTO",
        label = "Auto (CPU YNNPACK/XNNPACK)",
        description = "Uses LiteRT-LM's default YNNPACK/XNNPACK CPU backend for maximum driver stability across 64-bit devices.",
    ),
    CPU(
        wireName = "CPU",
        label = "CPU (YNNPACK/XNNPACK · Recommended)",
        description = "Broadest stability on arm64-v8a and x86_64 without GPU OpenCL/OpenGL driver crashes.",
    ),
    GPU(
        wireName = "GPU",
        label = "GPU (OpenCL · CPU Fallback)",
        description = "Attempts LiteRT-LM GPU acceleration on GPU-validated bundles and falls back to CPU if initialization fails.",
    );

    companion object {
        fun fromWire(raw: String?): LocalRuntimeBackend {
            val clean = raw?.trim()?.uppercase(Locale.ROOT) ?: return AUTO
            return entries.firstOrNull { it.wireName == clean || it.name == clean } ?: AUTO
        }
    }
}

enum class LocalModelSourceType(val label: String) {
    CURATED_DOWNLOAD("Verified Catalog"),
    CUSTOM_IMPORT("Imported .litertlm"),
}

enum class LocalModelTrustState(
    val wireName: String,
    val label: String,
) {
    VERIFIED_CATALOG(
        wireName = "VERIFIED_CATALOG",
        label = "Verified Catalog",
    ),
    UNVERIFIED_CUSTOM_IMPORT(
        wireName = "UNVERIFIED_CUSTOM_IMPORT",
        label = "Unverified Custom Import",
    );

    companion object {
        fun fromWire(raw: String?, fallbackSource: LocalModelSourceType): LocalModelTrustState {
            val clean = raw?.trim()?.uppercase(Locale.ROOT)
            return entries.firstOrNull { it.wireName == clean || it.name == clean }
                ?: if (fallbackSource == LocalModelSourceType.CURATED_DOWNLOAD) {
                    VERIFIED_CATALOG
                } else {
                    UNVERIFIED_CUSTOM_IMPORT
                }
        }
    }
}

enum class LocalDownloadStatus(val label: String) {
    NOT_INSTALLED("Not Installed"),
    DOWNLOADING("Downloading"),
    VERIFYING("Verifying SHA-256"),
    INSTALLED("Installed"),
    FAILED("Failed"),
    CANCELLED("Paused"),
}

data class CuratedLocalModelSpec(
    val id: String,
    val displayName: String,
    val family: String,
    val parameterCountLabel: String,
    val quantizationLabel: String,
    val licenseLabel: String,
    val filename: String,
    val downloadUrl: String,
    val sizeBytes: Long,
    val sha256: String,
    val contextLengthTokens: Int,
    val estimatedRamMb: Int,
    val recommendedMinDeviceRamMb: Int,
    val minAvailableRamMb: Int,
    val supportsGpu: Boolean,
    val promptFormat: LocalPromptFormat,
    val summary: String,
    val upstreamRepo: String = "",
    val baseModelRepo: String = "",
    val pinnedRevision: String = "",
    val minRuntimeVersion: String = "0.18.0",
    val licenseNotice: String = "",
) {
    val requiredDeviceRamMb: Int
        get() = maxOf(recommendedMinDeviceRamMb, estimatedRamMb, DeviceHardwareProfile.MIN_LOCAL_DEVICE_RAM_MB.toInt())

    val requiredAbiSummary: String
        get() = "64-bit (${DeviceHardwareProfile.LITERTLM_SUPPORTED_ABIS.sorted().joinToString(" / ")})"

    val requiredRuntimeSummary: String
        get() = "LiteRT-LM >= $minRuntimeVersion"
}

data class CorruptedLocalModel(
    val model: LocalInstalledModel,
    val reason: String,
)

data class LocalModelContainerMetadata(
    val isLlm: Boolean,
    val isEmbedding: Boolean = false,
    val maxContextTokens: Int? = null,
    val minRuntimeVersion: String? = null,
    val supportedBackends: Set<LocalRuntimeBackend> = emptySet(),
    val supportsThinking: Boolean = false,
    val supportsFunctionCalling: Boolean = false,
)

enum class LocalEngineLifecycleState(val label: String) {
    UNLOADED("Downloaded · Idle"),
    INITIALIZING("Initializing Engine"),
    READY("Engine Loaded"),
    FAILED("Initialization Failed"),
}

data class LocalEngineStatus(
    val lifecycleState: LocalEngineLifecycleState = LocalEngineLifecycleState.UNLOADED,
    val modelId: String? = null,
    val activeBackend: LocalRuntimeBackend? = null,
    val fallbackNotice: String? = null,
    val errorMessage: String? = null,
)

sealed interface LocalModelAvailability {
    data class Ready(
        val model: LocalInstalledModel,
        val isEngineLoaded: Boolean,
        val isInitializing: Boolean = false,
        val activeBackend: LocalRuntimeBackend? = null,
        val fallbackNotice: String? = null,
    ) : LocalModelAvailability

    data class InitializationFailed(
        val model: LocalInstalledModel,
        val errorMessage: String,
    ) : LocalModelAvailability

    data class Downloading(
        val transfer: LocalModelTransferState,
    ) : LocalModelAvailability

    data class DeviceUnavailable(
        val reason: String,
        val hardwareProfile: DeviceHardwareProfile,
    ) : LocalModelAvailability

    data object NotInstalled : LocalModelAvailability
}

data class LocalInstalledModel(
    val id: String,
    val displayName: String,
    val filename: String,
    val filePath: String,
    val sizeBytes: Long,
    val sha256: String,
    val contextLengthTokens: Int,
    val estimatedRamMb: Int,
    val supportsGpu: Boolean,
    val promptFormat: LocalPromptFormat,
    val sourceType: LocalModelSourceType,
    val licenseLabel: String? = null,
    val installedAtEpochMs: Long,
    val recommendedMinDeviceRamMb: Int = DEFAULT_MIN_DEVICE_RAM_MB,
    val minAvailableRamMb: Int = DEFAULT_MIN_AVAILABLE_RAM_MB,
    val trustState: LocalModelTrustState = if (sourceType == LocalModelSourceType.CURATED_DOWNLOAD) {
        LocalModelTrustState.VERIFIED_CATALOG
    } else {
        LocalModelTrustState.UNVERIFIED_CUSTOM_IMPORT
    },
) {
    companion object {
        const val DEFAULT_MIN_DEVICE_RAM_MB = 3584
        const val DEFAULT_MIN_AVAILABLE_RAM_MB = 1200
    }
}

data class LocalModelTransferState(
    val modelId: String,
    val displayName: String,
    val status: LocalDownloadStatus,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val errorMessage: String? = null,
    val canResume: Boolean = false,
) {
    val progressFraction: Float?
        get() = if (totalBytes > 0L) {
            (bytesDownloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
        } else {
            null
        }
}

data class ModelHardwareEligibility(
    val isEligible: Boolean,
    val blockingReasons: List<String> = emptyList(),
) {
    val primaryReason: String?
        get() = blockingReasons.firstOrNull()
}

data class DeviceHardwareProfile(
    val supportedAbis: List<String> = emptyList(),
    val isAbiSupported: Boolean = false,
    val totalRamMb: Long = 0L,
    val availableRamMb: Long = 0L,
    val availableDiskBytes: Long = 0L,
    val isLowRamDevice: Boolean = false,
    val supportsGpu: Boolean = true,
    val isLowMemory: Boolean = false,
    val memoryTelemetryKnown: Boolean = true,
    val diskTelemetryKnown: Boolean = true,
    val nativeRuntimeAvailable: Boolean = true,
    val isEmulator: Boolean = false,
) {
    val isHardwareCapable: Boolean
        get() = nativeRuntimeAvailable &&
            isAbiSupported &&
            !isLowRamDevice &&
            memoryTelemetryKnown &&
            totalRamMb >= MIN_LOCAL_DEVICE_RAM_MB

    fun hardwareBlockerSummary(): String? = when {
        !nativeRuntimeAvailable ->
            "On-device LiteRT-LM native runtime library is unavailable on this device or build."
        !isAbiSupported ->
            "LiteRT-LM requires a 64-bit CPU ABI (arm64-v8a or x86_64; detected: ${
                supportedAbis.joinToString().ifEmpty { "unknown" }
            })."
        isLowRamDevice ->
            "Android reported a low-memory (Android Go / memory-pressured) device profile; on-device inference is disabled."
        !memoryTelemetryKnown ->
            "Unable to verify physical device RAM via Android ActivityManager; on-device inference is blocked for safety."
        totalRamMb < MIN_LOCAL_DEVICE_RAM_MB ->
            "On-device LiteRT-LM models require at least 4 GB-class device RAM ($MIN_LOCAL_DEVICE_RAM_MB MB minimum; detected $totalRamMb MB)."
        else -> null
    }

    /**
     * Evaluates whether a curated catalog bundle can be downloaded and safely verified on storage.
     * Deliberately independent of CPU ABI, device RAM, Android Go (`isLowRamDevice`), and native
     * runtime compatibility so users on unsupported devices may still download validated `.litertlm`
     * bundles when storage and catalog integrity checks pass.
     */
    fun evaluateDownloadEligibility(
        spec: CuratedLocalModelSpec,
        requiredStorageBytes: Long,
        allowLoopbackHttpForTesting: Boolean = false,
    ): ModelHardwareEligibility {
        val reasons = mutableListOf<String>()
        val cleanDisplayName = spec.displayName.ifBlank { spec.filename.ifBlank { "model" } }
        if (spec.id.isBlank() || spec.displayName.isBlank()) {
            reasons += "Catalog entry metadata is incomplete."
        }
        val cleanFilename = spec.filename.trim()
        if (!cleanFilename.lowercase(Locale.ROOT).endsWith(".litertlm")) {
            reasons += "Only validated .litertlm model bundles are supported for download (got \"${cleanFilename.ifBlank { "unknown" }}\")."
        }
        if (!isValidCatalogDownloadUrl(spec.downloadUrl, allowLoopbackHttpForTesting)) {
            reasons += "Download URL for $cleanDisplayName is missing or not a valid HTTPS endpoint."
        }
        if (spec.sizeBytes <= 0L) {
            reasons += "Catalog entry for $cleanDisplayName does not specify a valid download size."
        }
        val normalizedSha = spec.sha256.trim().lowercase(Locale.ROOT)
        if (!SHA256_HEX_REGEX.matches(normalizedSha)) {
            reasons += "Catalog entry for $cleanDisplayName lacks a valid SHA-256 verification digest."
        }
        if (requiredStorageBytes > 0L) {
            if (!diskTelemetryKnown || availableDiskBytes < 0L) {
                reasons += "Available internal storage could not be verified for $cleanDisplayName."
            } else if (availableDiskBytes < requiredStorageBytes) {
                reasons += "Need at least ${CuratedLocalModels.formatByteCount(requiredStorageBytes)} free storage (${
                    CuratedLocalModels.formatByteCount(availableDiskBytes)
                } available)."
            }
        }
        return ModelHardwareEligibility(
            isEligible = reasons.isEmpty(),
            blockingReasons = reasons,
        )
    }

    /**
     * Evaluates whether a user-selected `.litertlm` file can be imported and verified on storage.
     * Checks format extension and storage headroom independently of runtime execution compatibility.
     */
    fun evaluateImportEligibility(
        modelDisplayName: String,
        reportedSizeBytes: Long,
        filename: String = "custom.litertlm",
    ): ModelHardwareEligibility {
        val reasons = mutableListOf<String>()
        val cleanFilename = filename.trim()
        if (!cleanFilename.lowercase(Locale.ROOT).endsWith(".litertlm")) {
            reasons += "Only LiteRT-LM .litertlm bundles are supported for import (got \"$cleanFilename\")."
        }
        val minRequiredStorageBytes = maxOf(
            MINIMUM_IMPORT_SAFETY_DISK_BYTES,
            reportedSizeBytes.coerceAtLeast(0L) + IMPORT_SAFETY_HEADROOM_BYTES,
        )
        if (!diskTelemetryKnown || availableDiskBytes < 0L) {
            reasons += "Available internal storage could not be verified for $modelDisplayName."
        } else if (availableDiskBytes < minRequiredStorageBytes) {
            reasons += "Need at least ${CuratedLocalModels.formatByteCount(minRequiredStorageBytes)} free storage (${
                CuratedLocalModels.formatByteCount(availableDiskBytes)
            } available)."
        }
        return ModelHardwareEligibility(
            isEligible = reasons.isEmpty(),
            blockingReasons = reasons,
        )
    }

    /**
     * Evaluates whether a downloaded or imported model can safely execute on this device's hardware
     * and OS memory state. Enforces 64-bit ABI, native LiteRT-LM availability, non-Go (`!isLowRamDevice`),
     * `>= 3584 MB` device RAM floor, active OS `lowMemory`, and available RAM headroom.
     */
    fun evaluateRuntimeEligibility(
        modelDisplayName: String,
        estimatedRamMb: Int,
        recommendedMinDeviceRamMb: Int,
        minAvailableRamMb: Int,
        requestedBackend: LocalRuntimeBackend = LocalRuntimeBackend.AUTO,
    ): ModelHardwareEligibility {
        val reasons = mutableListOf<String>()
        if (!nativeRuntimeAvailable) {
            reasons += "LiteRT-LM native runtime is unavailable on this build or device."
        }
        if (!isAbiSupported) {
            reasons += "LiteRT-LM requires a 64-bit CPU ABI (arm64-v8a or x86_64; detected: ${
                supportedAbis.joinToString().ifEmpty { "unknown" }
            })."
        }
        if (isLowRamDevice) {
            reasons += "Android reported a low-memory (Android Go / memory-pressured) device profile; $modelDisplayName cannot run on this device."
        }
        val requiredTotalMb = maxOf(recommendedMinDeviceRamMb, estimatedRamMb, MIN_LOCAL_DEVICE_RAM_MB.toInt()).toLong()
        if (!memoryTelemetryKnown) {
            reasons += "Device RAM capacity could not be verified for $modelDisplayName."
        } else if (totalRamMb < requiredTotalMb) {
            reasons += "$modelDisplayName requires at least $requiredTotalMb MB device RAM (~$estimatedRamMb MB peak runtime footprint), exceeding this device's $totalRamMb MB RAM."
        }
        if (isLowMemory) {
            reasons += "Device is currently under OS low-memory pressure (`lowMemory`). Close background apps before loading $modelDisplayName."
        }
        val effectiveMinAvailMb = maxOf(
            minAvailableRamMb,
            ((estimatedRamMb * 0.50).toInt()).coerceAtLeast(MIN_RUNTIME_AVAILABLE_RAM_MB),
        )
        if (memoryTelemetryKnown && availableRamMb < effectiveMinAvailMb.toLong()) {
            reasons += "Only $availableRamMb MB RAM is currently available ($effectiveMinAvailMb MB minimum free headroom required for $modelDisplayName on ${requestedBackend.name}). Close background apps and retry."
        }
        return ModelHardwareEligibility(
            isEligible = reasons.isEmpty(),
            blockingReasons = reasons,
        )
    }

    private fun isValidCatalogDownloadUrl(url: String, allowLoopbackHttp: Boolean): Boolean {
        val clean = url.trim()
        if (clean.isEmpty()) return false
        val uri = runCatching { URI(clean) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        val host = uri.host?.lowercase(Locale.ROOT)?.trim('[', ']') ?: return false
        if (host.isEmpty()) return false
        return when (scheme) {
            "https" -> true
            "http" -> allowLoopbackHttp && (host == "localhost" || host == "127.0.0.1" || host == "::1")
            else -> false
        }
    }

    companion object {
        val LITERTLM_SUPPORTED_ABIS: Set<String> = setOf("arm64-v8a", "x86_64")
        private val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")
        const val MIN_LOCAL_DEVICE_RAM_MB = 3584L
        const val MIN_RUNTIME_AVAILABLE_RAM_MB = 512
        const val IMPORT_SAFETY_HEADROOM_BYTES = 64L * 1024L * 1024L
        const val MINIMUM_IMPORT_SAFETY_DISK_BYTES = 256L * 1024L * 1024L
    }
}

object CuratedLocalModels {

    // Pinned Hugging Face commit SHA for litert-community/Qwen3-0.6B (verified 2026-11-14)
    private const val QWEN3_0_6B_COMMIT = "8d42ab5f1db14cad987fac57aeb17d070f9e180d"

    // Pinned Hugging Face commit SHA for litert-community/Qwen2.5-1.5B-Instruct (verified 2026-11-09)
    private const val QWEN2_5_1_5B_COMMIT = "60257f9f1d00ca1f24cc5ce3b829b4139be1ca2b"

    val QWEN3_0_6B_INT4 = CuratedLocalModelSpec(
        id = "qwen3-0.6b-dynamic-wi4b32-litertlm",
        displayName = "Qwen3 0.6B (INT4)",
        family = "Qwen3",
        parameterCountLabel = "0.6B",
        quantizationLabel = "INT4 · Dynamic wi4b32",
        licenseLabel = "Apache-2.0",
        filename = "Qwen3-0.6B_dynamic_wi4b32_afp32.litertlm",
        downloadUrl = "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/$QWEN3_0_6B_COMMIT/Qwen3-0.6B_dynamic_wi4b32_afp32.litertlm",
        sizeBytes = 343_490_560L,
        sha256 = "bf1aba9ce8d963124407353c6aa4cbf72eba78db21ae133de983eac672ce83e0",
        contextLengthTokens = 4096,
        estimatedRamMb = 2123,
        recommendedMinDeviceRamMb = 3584,
        minAvailableRamMb = 1200,
        supportsGpu = true,
        promptFormat = LocalPromptFormat.CHAT_ML,
        summary = "Recommended 0.6B LiteRT-LM model (~328 MiB). Requires 64-bit ABI, LiteRT-LM >= 0.19.0 (GPU), and 4 GB+ RAM (~2.1 GiB peak CPU memory).",
        upstreamRepo = "litert-community/Qwen3-0.6B",
        baseModelRepo = "Qwen/Qwen3-0.6B",
        pinnedRevision = QWEN3_0_6B_COMMIT,
        minRuntimeVersion = "0.19.0",
        licenseNotice = "Upstream Qwen/Qwen3-0.6B and Google LiteRT community .litertlm conversion are licensed under Apache-2.0 (ungated).",
    )

    val QWEN3_0_6B_INT8 = CuratedLocalModelSpec(
        id = "qwen3-0.6b-q8-litertlm",
        displayName = "Qwen3 0.6B (INT8)",
        family = "Qwen3",
        parameterCountLabel = "0.6B",
        quantizationLabel = "INT8 · Dynamic Int8",
        licenseLabel = "Apache-2.0",
        filename = "Qwen3-0.6B.litertlm",
        downloadUrl = "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/$QWEN3_0_6B_COMMIT/Qwen3-0.6B.litertlm",
        sizeBytes = 613_722_264L,
        sha256 = "c5f39b4191926786c3e6668b62af4d6eb15248dfc7a5348252a9b406f33f2108",
        contextLengthTokens = 4096,
        estimatedRamMb = 2700,
        recommendedMinDeviceRamMb = 3584,
        minAvailableRamMb = 1500,
        supportsGpu = true,
        promptFormat = LocalPromptFormat.CHAT_ML,
        summary = "Higher-precision INT8 0.6B LiteRT-LM model (~585 MiB) for 4–6+ GB RAM 64-bit devices (~2.7 GiB peak CPU memory).",
        upstreamRepo = "litert-community/Qwen3-0.6B",
        baseModelRepo = "Qwen/Qwen3-0.6B",
        pinnedRevision = QWEN3_0_6B_COMMIT,
        minRuntimeVersion = "0.18.0",
        licenseNotice = "Upstream Qwen/Qwen3-0.6B and Google LiteRT community .litertlm conversion are licensed under Apache-2.0 (ungated).",
    )

    val QWEN2_5_1_5B = CuratedLocalModelSpec(
        id = "qwen2.5-1.5b-instruct-q8-litertlm",
        displayName = "Qwen 2.5 1.5B Instruct",
        family = "Qwen 2.5",
        parameterCountLabel = "1.5B",
        quantizationLabel = "Q8 · Dynamic Int8",
        licenseLabel = "Apache-2.0",
        filename = "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm",
        downloadUrl = "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/$QWEN2_5_1_5B_COMMIT/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm",
        sizeBytes = 1_597_922_856L,
        sha256 = "c4a9b7289365ab80fe599b844b77ad253eb3c53fb0e5d963d699146a6f01255e",
        contextLengthTokens = 4096,
        estimatedRamMb = 2216,
        recommendedMinDeviceRamMb = 3584,
        minAvailableRamMb = 1500,
        supportsGpu = true,
        promptFormat = LocalPromptFormat.CHAT_ML,
        summary = "High-capability 1.5B offline LiteRT-LM bundle (~1.49 GiB) with 4k context for 4–6+ GB RAM 64-bit devices (~2.2 GiB CPU / ~3.4 GiB GPU peak memory).",
        upstreamRepo = "litert-community/Qwen2.5-1.5B-Instruct",
        baseModelRepo = "Qwen/Qwen2.5-1.5B-Instruct",
        pinnedRevision = QWEN2_5_1_5B_COMMIT,
        minRuntimeVersion = "0.18.0",
        licenseNotice = "Upstream Qwen/Qwen2.5-1.5B-Instruct and Google LiteRT community .litertlm conversion are licensed under Apache-2.0 (ungated).",
    )

    val ALL: List<CuratedLocalModelSpec> = listOf(
        QWEN3_0_6B_INT4,
        QWEN3_0_6B_INT8,
        QWEN2_5_1_5B,
    )

    fun findById(id: String?): CuratedLocalModelSpec? =
        ALL.firstOrNull { it.id == id?.trim() }

    fun findBySha256(sha256: String?): CuratedLocalModelSpec? {
        val clean = sha256?.trim()?.lowercase(Locale.ROOT) ?: return null
        return ALL.firstOrNull { it.sha256.equals(clean, ignoreCase = true) }
    }

    fun resolveAvailability(
        hardware: DeviceHardwareProfile,
        installedModels: List<LocalInstalledModel>,
        selectedModelId: String?,
        preferredBackend: LocalRuntimeBackend,
        transferStates: Map<String, LocalModelTransferState>,
        engineStatus: LocalEngineStatus,
        corruptedModels: List<CorruptedLocalModel> = emptyList(),
    ): LocalModelAvailability {
        val activeTransfer = transferStates.values.firstOrNull {
            it.status == LocalDownloadStatus.DOWNLOADING || it.status == LocalDownloadStatus.VERIFYING
        }
        val selectedModel = selectedModelId?.let { id -> installedModels.firstOrNull { it.id == id } }
            ?: installedModels.firstOrNull()

        hardware.hardwareBlockerSummary()?.let { blocker ->
            return LocalModelAvailability.DeviceUnavailable(
                reason = blocker,
                hardwareProfile = hardware,
            )
        }

        if (activeTransfer != null && selectedModel == null) {
            return LocalModelAvailability.Downloading(activeTransfer)
        }

        if (selectedModel != null) {
            val runtimeCheck = hardware.evaluateRuntimeEligibility(
                modelDisplayName = selectedModel.displayName,
                estimatedRamMb = selectedModel.estimatedRamMb,
                recommendedMinDeviceRamMb = selectedModel.recommendedMinDeviceRamMb,
                minAvailableRamMb = selectedModel.minAvailableRamMb,
                requestedBackend = preferredBackend,
            )
            if (!runtimeCheck.isEligible) {
                return LocalModelAvailability.DeviceUnavailable(
                    reason = runtimeCheck.primaryReason
                        ?: "Device memory cannot safely run ${selectedModel.displayName}.",
                    hardwareProfile = hardware,
                )
            }
            if (engineStatus.lifecycleState == LocalEngineLifecycleState.FAILED &&
                (engineStatus.modelId == null || engineStatus.modelId == selectedModel.id)
            ) {
                return LocalModelAvailability.InitializationFailed(
                    model = selectedModel,
                    errorMessage = engineStatus.errorMessage
                        ?: "LiteRT-LM failed to initialize ${selectedModel.displayName}.",
                )
            }
            val isInitializing = engineStatus.lifecycleState == LocalEngineLifecycleState.INITIALIZING &&
                engineStatus.modelId == selectedModel.id
            val isLoaded = engineStatus.lifecycleState == LocalEngineLifecycleState.READY &&
                engineStatus.modelId == selectedModel.id
            return LocalModelAvailability.Ready(
                model = selectedModel,
                isEngineLoaded = isLoaded,
                isInitializing = isInitializing,
                activeBackend = if (isLoaded) engineStatus.activeBackend else null,
                fallbackNotice = if (isLoaded) engineStatus.fallbackNotice else null,
            )
        }

        if (activeTransfer != null) {
            return LocalModelAvailability.Downloading(activeTransfer)
        }

        corruptedModels.firstOrNull()?.let { broken ->
            return LocalModelAvailability.InitializationFailed(
                model = broken.model,
                errorMessage = broken.reason,
            )
        }

        return LocalModelAvailability.NotInstalled
    }

    fun formatByteCount(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val kib = 1024.0
        val mib = kib * 1024.0
        val gib = mib * 1024.0
        return when {
            bytes >= gib -> String.format(Locale.US, "%.2f GiB", bytes / gib)
            bytes >= mib -> String.format(Locale.US, "%.0f MiB", bytes / mib)
            bytes >= kib -> String.format(Locale.US, "%.0f KiB", bytes / kib)
            else -> "$bytes B"
        }
    }
}
