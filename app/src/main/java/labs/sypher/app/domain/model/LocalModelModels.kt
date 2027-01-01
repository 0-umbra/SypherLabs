package labs.sypher.app.domain.model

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
)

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
) {
    fun evaluateDownloadEligibility(
        modelDisplayName: String,
        estimatedRamMb: Int,
        recommendedMinDeviceRamMb: Int,
        requiredStorageBytes: Long,
    ): ModelHardwareEligibility {
        val reasons = mutableListOf<String>()
        if (!isAbiSupported) {
            reasons += "LiteRT-LM requires a 64-bit CPU ABI (arm64-v8a or x86_64; detected: ${
                supportedAbis.joinToString().ifEmpty { "unknown" }
            })."
        }
        if (isLowRamDevice) {
            reasons += "Android reported a low-memory (Android Go / memory-pressured) device profile; $modelDisplayName is blocked to prevent out-of-memory termination."
        }
        val requiredTotalMb = maxOf(recommendedMinDeviceRamMb, estimatedRamMb).toLong()
        if (totalRamMb in 1L until requiredTotalMb) {
            reasons += "$modelDisplayName requires at least $requiredTotalMb MB device RAM (~$estimatedRamMb MB runtime footprint), exceeding this device's $totalRamMb MB RAM."
        }
        if (requiredStorageBytes > 0L && availableDiskBytes > 0L && availableDiskBytes < requiredStorageBytes) {
            reasons += "Need at least ${CuratedLocalModels.formatByteCount(requiredStorageBytes)} free storage (${
                CuratedLocalModels.formatByteCount(availableDiskBytes)
            } available)."
        }
        return ModelHardwareEligibility(
            isEligible = reasons.isEmpty(),
            blockingReasons = reasons,
        )
    }

    fun evaluateRuntimeEligibility(
        modelDisplayName: String,
        estimatedRamMb: Int,
        recommendedMinDeviceRamMb: Int,
        minAvailableRamMb: Int,
    ): ModelHardwareEligibility {
        val base = evaluateDownloadEligibility(
            modelDisplayName = modelDisplayName,
            estimatedRamMb = estimatedRamMb,
            recommendedMinDeviceRamMb = recommendedMinDeviceRamMb,
            requiredStorageBytes = 0L,
        )
        val reasons = base.blockingReasons.toMutableList()
        if (minAvailableRamMb > 0 && availableRamMb in 1L until minAvailableRamMb.toLong()) {
            reasons += "Only $availableRamMb MB RAM is currently available ($minAvailableRamMb MB minimum free headroom required for $modelDisplayName). Close background apps and retry."
        }
        return ModelHardwareEligibility(
            isEligible = reasons.isEmpty(),
            blockingReasons = reasons,
        )
    }

    companion object {
        val LITERTLM_SUPPORTED_ABIS: Set<String> = setOf("arm64-v8a", "x86_64")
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
        summary = "Recommended 0.6B LiteRT-LM model (~328 MiB). Requires 64-bit ABI and 4 GB+ RAM devices (~2.1 GiB peak CPU memory).",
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
        summary = "High-capability 1.5B offline LiteRT-LM bundle (~1.49 GiB) with 4k context for 4–6+ GB RAM 64-bit devices.",
    )

    val ALL: List<CuratedLocalModelSpec> = listOf(
        QWEN3_0_6B_INT4,
        QWEN3_0_6B_INT8,
        QWEN2_5_1_5B,
    )

    fun findById(id: String?): CuratedLocalModelSpec? =
        ALL.firstOrNull { it.id == id?.trim() }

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
