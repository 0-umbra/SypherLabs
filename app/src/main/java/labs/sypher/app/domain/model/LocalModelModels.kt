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
        description = "<|im_start|> / <|im_end|> markers (Qwen 2.5, SmolLM)",
    ),
    GEMMA(
        wireId = "gemma",
        label = "Gemma",
        description = "<start_of_turn> / <end_of_turn> markers (Gemma 2 / 3)",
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
        label = "Auto (Device-Aware)",
        description = "Uses safe XNNPACK CPU by default and enables GPU only on GPU-validated bundles on 4+ GB RAM devices with automatic CPU fallback.",
    ),
    CPU(
        wireName = "CPU",
        label = "CPU (XNNPACK · Recommended)",
        description = "Broadest hardware compatibility across ARMv7/ARM64/x86_64 and Go-edition GPUs.",
    ),
    GPU(
        wireName = "GPU",
        label = "GPU (OpenCL · CPU Fallback)",
        description = "Prefers GPU delegate acceleration and falls back to CPU if driver initialization fails.",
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
    CUSTOM_IMPORT("Imported .task"),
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
)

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

data class DeviceHardwareProfile(
    val supportedAbis: List<String> = emptyList(),
    val isAbiSupportedForMediaPipe: Boolean = false,
    val totalRamMb: Long = 0L,
    val availableRamMb: Long = 0L,
    val availableDiskBytes: Long = 0L,
    val isLowRamDevice: Boolean = false,
) {
    companion object {
        val MEDIAPIPE_SUPPORTED_ABIS: Set<String> = setOf("arm64-v8a", "armeabi-v7a", "x86_64")
    }
}

object CuratedLocalModels {

    val SMOLLM_135M = CuratedLocalModelSpec(
        id = "smollm-135m-instruct-q8",
        displayName = "SmolLM 135M Instruct",
        family = "SmolLM",
        parameterCountLabel = "135M",
        quantizationLabel = "Q8 · Dynamic Int8",
        licenseLabel = "Apache-2.0",
        filename = "SmolLM-135M-Instruct_multi-prefill-seq_q8_ekv1280.task",
        downloadUrl = "https://huggingface.co/litert-community/SmolLM-135M-Instruct/resolve/main/SmolLM-135M-Instruct_multi-prefill-seq_q8_ekv1280.task",
        sizeBytes = 166_754_726L,
        sha256 = "6987dce5ac4f71032b070cf13412a5de0e49c04d271a053fc7d9d59a0dc104e9",
        contextLengthTokens = 1280,
        estimatedRamMb = 579,
        recommendedMinDeviceRamMb = 1800,
        supportsGpu = false,
        promptFormat = LocalPromptFormat.CHAT_ML,
        summary = "Ultra-compact 135M offline model (~159 MiB). Runs reliably even on 2 GB RAM devices.",
    )

    val QWEN2_5_0_5B = CuratedLocalModelSpec(
        id = "qwen2.5-0.5b-instruct-q8",
        displayName = "Qwen 2.5 0.5B Instruct",
        family = "Qwen 2.5",
        parameterCountLabel = "0.5B",
        quantizationLabel = "Q8 · Dynamic Int8",
        licenseLabel = "Apache-2.0",
        filename = "Qwen2.5-0.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
        downloadUrl = "https://huggingface.co/litert-community/Qwen2.5-0.5B-Instruct/resolve/main/Qwen2.5-0.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
        sizeBytes = 546_660_344L,
        sha256 = "e608953f169aeb1bd7b9155fec2559825e08453fc209b84eda3a781ed0452fd2",
        contextLengthTokens = 1280,
        estimatedRamMb = 1363,
        recommendedMinDeviceRamMb = 3072,
        supportsGpu = false,
        promptFormat = LocalPromptFormat.CHAT_ML,
        summary = "Balanced 0.5B offline model (~521 MiB). Fast instruction following for 3+ GB RAM phones.",
    )

    val QWEN2_5_1_5B = CuratedLocalModelSpec(
        id = "qwen2.5-1.5b-instruct-q8",
        displayName = "Qwen 2.5 1.5B Instruct",
        family = "Qwen 2.5",
        parameterCountLabel = "1.5B",
        quantizationLabel = "Q8 · Dynamic Int8",
        licenseLabel = "Apache-2.0",
        filename = "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.task",
        downloadUrl = "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.task",
        sizeBytes = 1_598_556_720L,
        sha256 = "82968d0a6c3872cf016fdbcfc591571605f4c7fd2b0f64d2533df502cc6596b3",
        contextLengthTokens = 4096,
        estimatedRamMb = 2216,
        recommendedMinDeviceRamMb = 4096,
        supportsGpu = true,
        promptFormat = LocalPromptFormat.CHAT_ML,
        summary = "High-capability 1.5B offline model (~1.49 GiB) with 4k context window for 4+ GB RAM devices.",
    )

    val ALL: List<CuratedLocalModelSpec> = listOf(
        SMOLLM_135M,
        QWEN2_5_0_5B,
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
