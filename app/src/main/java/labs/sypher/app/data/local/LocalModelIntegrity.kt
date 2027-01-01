package labs.sypher.app.data.local

import labs.sypher.app.domain.model.CuratedLocalModels
import labs.sypher.app.domain.model.LocalInstalledModel
import labs.sypher.app.domain.model.LocalModelSourceType
import java.io.File
import java.io.FileInputStream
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
 * Validates LiteRT-LM `.litertlm` binary headers and cryptographic SHA-256 digests before a model
 * is stored, advertised by probe/catalog, or passed to native JNI `Engine`.
 *
 * Magic signatures follow `google-ai-edge/LiteRT-LM/runtime/util/file_format_util.cc`:
 * - `LITERTLM` (bytes 0..7): valid LiteRT-LM container
 * - `PK` (bytes 0..1): legacy MediaPipe `.task` ZIP archive (explicitly unsupported)
 * - `TFL3` (bytes 4..7): raw TFLite flatbuffer lacking LiteRT-LM metadata/tokenizer
 */
object LocalModelIntegrity {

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

    fun verifyHeaderBytes(header: ByteArray, length: Int): LocalModelFormatCheck {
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
            preview.startsWith("{\"error") ||
            preview.startsWith("version https://git-lfs")
        ) {
            return LocalModelFormatCheck.Invalid(
                "Selected file is an HTML, JSON, or Git-LFS pointer text file rather than a binary .litertlm model.",
            )
        }
        if ((0 until LITERTLM_MAGIC.size).all { idx -> header[idx] == LITERTLM_MAGIC[idx] }) {
            return LocalModelFormatCheck.ValidLiteRtLm
        }
        if (header[0] == 'P'.code.toByte() && header[1] == 'K'.code.toByte()) {
            return LocalModelFormatCheck.Invalid(
                "Legacy MediaPipe .task (ZIP) bundles are incompatible with LiteRT-LM. Download or import a .litertlm model.",
            )
        }
        if (header[4] == 'T'.code.toByte() &&
            header[5] == 'F'.code.toByte() &&
            header[6] == 'L'.code.toByte() &&
            header[7] == '3'.code.toByte()
        ) {
            return LocalModelFormatCheck.Invalid(
                "Raw .tflite flatbuffers lack LiteRT-LM tokenizer and metadata sections. Import a .litertlm bundle.",
            )
        }
        return LocalModelFormatCheck.Invalid(
            "Model file does not start with the required LITERTLM binary header.",
        )
    }

    fun verifyFileFormat(file: File): LocalModelFormatCheck {
        if (!file.isFile) {
            return LocalModelFormatCheck.Invalid("Model file \"${file.name}\" does not exist on disk.")
        }
        if (file.length() < LITERTLM_MAGIC.size.toLong()) {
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
        return verifyHeaderBytes(buf, read)
    }

    fun hasValidLiteRtLmHeader(file: File): Boolean =
        verifyFileFormat(file) is LocalModelFormatCheck.ValidLiteRtLm

    fun isValidSha256Hex(sha256: String): Boolean =
        SHA256_HEX_REGEX.matches(sha256.trim().lowercase(Locale.ROOT))

    fun verifyInstalledModelOnDisk(
        model: LocalInstalledModel,
        verifySha256: Boolean = true,
    ): Result<Unit> {
        val file = File(model.filePath)
        if (!file.isFile || file.length() <= LITERTLM_MAGIC.size.toLong()) {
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

        if (model.sourceType == LocalModelSourceType.CURATED_DOWNLOAD) {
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
