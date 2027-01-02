package labs.sypher.app.data.local

import labs.sypher.app.domain.model.CuratedLocalModels
import labs.sypher.app.domain.model.LocalInstalledModel
import labs.sypher.app.domain.model.LocalModelSourceType
import labs.sypher.app.domain.model.LocalModelTrustState
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

sealed interface LocalModelFormatCheck {
    data object ValidLiteRtLm : LocalModelFormatCheck

    data class Invalid(val userMessage: String) : LocalModelFormatCheck
}

class LocalModelIntegrityException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * Validates LiteRT-LM `.litertlm` 32-byte container preambles, cryptographic SHA-256 digests,
 * canonical directory confinement, and semver runtime compatibility before any file is trusted,
 * advertised by catalog/probe, or passed to native JNI `Engine`.
 *
 * Binary layout follows `google-ai-edge/LiteRT-LM` (`schema/core/litertlm_header.h` & `litertlm_read.cc`):
 * - Bytes `[0..8)`: `"LITERTLM"` ASCII magic
 * - Bytes `[8..12)`: little-endian uint32 `major_version` (must equal `1`)
 * - Bytes `[12..20)`: little-endian uint32 `minor_version`, `patch_version`
 * - Bytes `[20..24)`: padding
 * - Bytes `[24..32)`: little-endian uint64 `header_end_offset` (`32 <= offset <= 16384`, `< file_size`)
 *
 * Rejected formats:
 * - `PK` (MediaPipe `.task` ZIP archives)
 * - `TFL3` (raw `.tflite` flatbuffers lacking LiteRT-LM tokenizer/metadata)
 * - `GGUF` (llama.cpp GGUF weights)
 * - HTML / JSON / Git-LFS pointer text documents
 */
object LocalModelIntegrity {

    const val LITERTLM_HEADER_PREAMBLE_BYTES = 32
    const val LITERTLM_MAJOR_VERSION = 1L
    const val LITERTLM_MIN_HEADER_END_OFFSET = 32L
    const val LITERTLM_MAX_HEADER_END_OFFSET = 16_384L

    private val LITERTLM_MAGIC = byteArrayOf(
        'L'.code.toByte(),
        'I'.code.toByte(),
        'T'.code.toByte(),
        'E'.code.toByte(),
        'R'.code.toByte(),
        'T'.code.toByte(),
        'L'.code.toByte(),
        'M'.code.toByte(),
    )

    private val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")

    fun buildValidHeaderPrefix(
        majorVersion: Int = LITERTLM_MAJOR_VERSION.toInt(),
        minorVersion: Int = 0,
        patchVersion: Int = 0,
        headerEndOffset: Long = 64L,
    ): ByteArray {
        val bytes = ByteArray(LITERTLM_HEADER_PREAMBLE_BYTES)
        System.arraycopy(LITERTLM_MAGIC, 0, bytes, 0, LITERTLM_MAGIC.size)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(8, majorVersion)
        bb.putInt(12, minorVersion)
        bb.putInt(16, patchVersion)
        bb.putInt(20, 0)
        bb.putLong(24, headerEndOffset)
        return bytes
    }

    fun verifyHeaderBytes(
        header: ByteArray,
        length: Int,
        totalSizeBytes: Long? = null,
    ): LocalModelFormatCheck {
        if (length < LITERTLM_MAGIC.size) {
            return LocalModelFormatCheck.Invalid(
                "Model file is too small or empty to be a valid .litertlm container.",
            )
        }
        val preview = String(header, 0, minOf(length, 64), Charsets.UTF_8)
            .trimStart()
            .lowercase(Locale.ROOT)
        if (preview.startsWith("<!doctype") ||
            preview.startsWith("<html") ||
            preview.startsWith("{") ||
            preview.startsWith("version https://git-lfs")
        ) {
            return LocalModelFormatCheck.Invalid(
                "Selected file is an HTML, JSON, or Git-LFS pointer text file rather than a binary .litertlm model.",
            )
        }
        if (header[0] == 'P'.code.toByte() && header[1] == 'K'.code.toByte()) {
            return LocalModelFormatCheck.Invalid(
                "Legacy MediaPipe .task (ZIP) bundles are incompatible with LiteRT-LM. Download or import a .litertlm model.",
            )
        }
        if (header[0] == 'G'.code.toByte() &&
            header[1] == 'G'.code.toByte() &&
            header[2] == 'U'.code.toByte() &&
            header[3] == 'F'.code.toByte()
        ) {
            return LocalModelFormatCheck.Invalid(
                "GGUF model files are incompatible with LiteRT-LM. Download or import a .litertlm model.",
            )
        }
        if ((header[4] == 'T'.code.toByte() &&
                header[5] == 'F'.code.toByte() &&
                header[6] == 'L'.code.toByte() &&
                header[7] == '3'.code.toByte()) ||
            (header[0] == 'T'.code.toByte() &&
                header[1] == 'F'.code.toByte() &&
                header[2] == 'L'.code.toByte() &&
                header[3] == '3'.code.toByte())
        ) {
            return LocalModelFormatCheck.Invalid(
                "Raw .tflite flatbuffers lack LiteRT-LM tokenizer and metadata sections. Import a .litertlm bundle.",
            )
        }
        if (!(0 until LITERTLM_MAGIC.size).all { idx -> header[idx] == LITERTLM_MAGIC[idx] }) {
            return LocalModelFormatCheck.Invalid(
                "Model file does not start with the required LITERTLM binary header.",
            )
        }
        if (length < LITERTLM_HEADER_PREAMBLE_BYTES) {
            return LocalModelFormatCheck.Invalid(
                "Model file is truncated (expected at least $LITERTLM_HEADER_PREAMBLE_BYTES-byte LITERTLM preamble, got $length bytes).",
            )
        }

        val bb = ByteBuffer.wrap(header, 0, LITERTLM_HEADER_PREAMBLE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        val majorVersion = bb.getInt(8).toLong() and 0xFFFF_FFFFL
        if (majorVersion != LITERTLM_MAJOR_VERSION) {
            return LocalModelFormatCheck.Invalid(
                "Unsupported LiteRT-LM container major version $majorVersion (expected $LITERTLM_MAJOR_VERSION).",
            )
        }
        val headerEndOffset = bb.getLong(24)
        if (headerEndOffset < LITERTLM_MIN_HEADER_END_OFFSET || headerEndOffset > LITERTLM_MAX_HEADER_END_OFFSET) {
            return LocalModelFormatCheck.Invalid(
                "Corrupted LiteRT-LM container header bounds (header_end_offset=$headerEndOffset).",
            )
        }
        if (totalSizeBytes != null && totalSizeBytes <= headerEndOffset) {
            return LocalModelFormatCheck.Invalid(
                "Model file is truncated before the end of its LiteRT-LM header section ($totalSizeBytes <= $headerEndOffset bytes).",
            )
        }
        return LocalModelFormatCheck.ValidLiteRtLm
    }

    fun verifyFileFormat(file: File): LocalModelFormatCheck {
        if (!file.isFile) {
            return LocalModelFormatCheck.Invalid("Model file \"${file.name}\" does not exist on disk.")
        }
        val fileLength = file.length()
        if (fileLength < LITERTLM_HEADER_PREAMBLE_BYTES.toLong()) {
            return LocalModelFormatCheck.Invalid(
                "Model file \"${file.name}\" is truncated or empty.",
            )
        }
        val buf = ByteArray(64)
        val read = runCatching {
            FileInputStream(file).use { input -> input.read(buf) }
        }.getOrElse { err ->
            return LocalModelFormatCheck.Invalid(
                "Unable to inspect header of \"${file.name}\": ${err.message ?: err::class.java.simpleName}",
            )
        }
        return verifyHeaderBytes(buf, read, totalSizeBytes = fileLength)
    }

    fun hasValidLiteRtLmHeader(file: File): Boolean =
        verifyFileFormat(file) is LocalModelFormatCheck.ValidLiteRtLm

    fun isValidSha256Hex(sha256: String): Boolean =
        SHA256_HEX_REGEX.matches(sha256.trim().lowercase(Locale.ROOT))

    fun isSafeManagedFilePath(candidate: File, managedDirectory: File): Boolean = runCatching {
        val basePath = managedDirectory.canonicalFile.path
        val targetPath = candidate.canonicalFile.path
        targetPath.startsWith(basePath + File.separator)
    }.getOrDefault(false)

    fun compareSemver(actual: String, required: String): Int {
        val actualParts = actual.trim().split('.').mapNotNull { part ->
            part.takeWhile { it.isDigit() }.toIntOrNull()
        }
        val requiredParts = required.trim().split('.').mapNotNull { part ->
            part.takeWhile { it.isDigit() }.toIntOrNull()
        }
        val count = maxOf(actualParts.size, requiredParts.size, 3)
        for (idx in 0 until count) {
            val a = actualParts.getOrElse(idx) { 0 }
            val r = requiredParts.getOrElse(idx) { 0 }
            if (a != r) return a.compareTo(r)
        }
        return 0
    }

    fun verifyInstalledModelOnDisk(
        model: LocalInstalledModel,
        verifySha256: Boolean = true,
        managedDirectory: File? = null,
    ): Result<Unit> {
        val file = File(model.filePath)
        if (managedDirectory != null && !isSafeManagedFilePath(file, managedDirectory)) {
            return Result.failure(
                LocalModelIntegrityException(
                    "Local model file \"${model.filename}\" resolves outside managed local storage.",
                ),
            )
        }
        if (!file.isFile || file.length() <= LITERTLM_HEADER_PREAMBLE_BYTES.toLong()) {
            return Result.failure(
                LocalModelIntegrityException(
                    "Local model file \"${model.filename}\" is missing or empty. Re-download or re-import it in Connections.",
                ),
            )
        }

        if (model.sizeBytes <= 0L || file.length() != model.sizeBytes) {
            return Result.failure(
                LocalModelIntegrityException(
                    "Local model file \"${model.filename}\" failed size verification (expected ${model.sizeBytes} bytes, found ${file.length()} bytes).",
                ),
            )
        }

        val formatCheck = verifyFileFormat(file)
        if (formatCheck is LocalModelFormatCheck.Invalid) {
            return Result.failure(LocalModelIntegrityException(formatCheck.userMessage))
        }

        val expectedHash = model.sha256.trim().lowercase(Locale.ROOT)
        if (!isValidSha256Hex(expectedHash)) {
            return Result.failure(
                LocalModelIntegrityException("Local model \"${model.displayName}\" lacks a valid SHA-256 digest."),
            )
        }

        if (model.sourceType == LocalModelSourceType.CURATED_DOWNLOAD ||
            model.trustState == LocalModelTrustState.VERIFIED_CATALOG
        ) {
            if (model.sourceType != LocalModelSourceType.CURATED_DOWNLOAD) {
                return Result.failure(
                    LocalModelIntegrityException(
                        "Custom import \"${model.displayName}\" cannot claim Verified Catalog trust.",
                    ),
                )
            }
            val spec = CuratedLocalModels.findById(model.id)
                ?: return Result.failure(
                    LocalModelIntegrityException(
                        "Catalog model \"${model.displayName}\" (${model.id}) is no longer in the verified .litertlm catalog.",
                    ),
                )
            if (model.sizeBytes != spec.sizeBytes || !expectedHash.equals(spec.sha256, ignoreCase = true)) {
                return Result.failure(
                    LocalModelIntegrityException(
                        "Catalog metadata mismatch for \"${model.displayName}\". Re-download the verified .litertlm bundle.",
                    ),
                )
            }
        }

        if (verifySha256) {
            val actualHash = runCatching { LocalModelDownloader.computeSha256Hex(file) }.getOrElse { err ->
                return Result.failure(
                    LocalModelIntegrityException(
                        "Unable to compute SHA-256 for \"${model.filename}\": ${err.message}",
                        err,
                    ),
                )
            }
            if (!actualHash.equals(expectedHash, ignoreCase = true)) {
                return Result.failure(
                    LocalModelIntegrityException(
                        "SHA-256 integrity verification failed for \"${model.filename}\". Remove and re-download or re-import the model.",
                    ),
                )
            }
        }

        return Result.success(Unit)
    }
}
