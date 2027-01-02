package labs.sypher.app.data.local

import android.os.StatFs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import labs.sypher.app.data.network.SsrfGuardedDns
import labs.sypher.app.domain.gateway.EndpointValidator
import labs.sypher.app.domain.model.CuratedLocalModels
import labs.sypher.app.domain.model.LocalInstalledModel
import okhttp3.Call
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

data class ModelDownloadProgress(
    val bytesDownloaded: Long,
    val totalBytes: Long,
    val isVerifying: Boolean = false,
)

sealed interface ModelDownloadResult {
    data class Success(
        val file: File,
        val sizeBytes: Long,
        val sha256: String,
    ) : ModelDownloadResult

    data class Failed(
        val message: String,
        val partialRetained: Boolean = false,
    ) : ModelDownloadResult

    data class Cancelled(
        val partialRetained: Boolean,
    ) : ModelDownloadResult
}

/**
 * Credential-free, HTTPS-only, SSRF-hardened resumable model downloader.
 *
 * Security & reliability invariants:
 * - Never attaches API keys, cookies, or Sypher Cloud credentials on any request or redirect hop.
 * - Manually follows redirects up to [MAX_REDIRECTS] hops while validating every target URL against
 *   HTTPS-only scheme rules, disallowed special hosts, and [SsrfGuardedDns] per hop.
 * - Verifies available disk space via [StatFs] before and during streaming writes to `<filename>.part`.
 * - Fails fast on non-LiteRT-LM binary preambles, invalid `Content-Range`, or mismatched `Content-Length`.
 * - Validates full 32-byte `.litertlm` preamble + SHA-256 digest and promotes atomically with backup rollback.
 */
class LocalModelDownloader(
    private val baseClient: OkHttpClient = defaultDownloadClient(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val dnsDelegate: Dns = Dns.SYSTEM,
    private val allowLoopbackHttpForTesting: Boolean = false,
    private val diskSpaceProvider: (File) -> Long = ::defaultAvailableDiskBytes,
) {
    internal val allowsLoopbackHttp: Boolean
        get() = allowLoopbackHttpForTesting

    suspend fun download(
        url: String,
        destinationFile: File,
        expectedSizeBytes: Long,
        expectedSha256: String,
        previousModel: LocalInstalledModel? = null,
        onProgress: (ModelDownloadProgress) -> Unit,
    ): ModelDownloadResult = withContext(ioDispatcher) {
        val parentDir = destinationFile.parentFile
            ?: return@withContext ModelDownloadResult.Failed("Invalid local storage directory.")
        if (!parentDir.exists() && !parentDir.mkdirs()) {
            return@withContext ModelDownloadResult.Failed("Unable to create local models directory.")
        }

        val partFile = File(parentDir, "${destinationFile.name}.part")
        val normalizedExpectedHash = expectedSha256.trim().lowercase(Locale.ROOT)
        if (!SHA256_REGEX.matches(normalizedExpectedHash)) {
            return@withContext ModelDownloadResult.Failed("Model catalog entry specifies an invalid SHA-256 digest.")
        }

        try {
            if (partFile.isFile) {
                val existingLen = partFile.length()
                if ((expectedSizeBytes > 0L && existingLen > expectedSizeBytes) ||
                    existingLen < LocalModelIntegrity.LITERTLM_HEADER_PREAMBLE_BYTES.toLong()
                ) {
                    partFile.delete()
                } else {
                    val existingHeader = ByteArray(64)
                    val headerLen = runCatching {
                        FileInputStream(partFile).use { it.read(existingHeader) }
                    }.getOrDefault(0)
                    if (LocalModelIntegrity.verifyHeaderBytes(existingHeader, headerLen) is LocalModelFormatCheck.Invalid) {
                        partFile.delete()
                    }
                }
            }

            if (partFile.isFile && expectedSizeBytes > 0L && partFile.length() == expectedSizeBytes) {
                onProgress(ModelDownloadProgress(expectedSizeBytes, expectedSizeBytes, isVerifying = true))
                val actualHash = computeSha256Hex(partFile)
                val formatCheck = LocalModelIntegrity.verifyFileFormat(partFile)
                if (actualHash.equals(normalizedExpectedHash, ignoreCase = true) &&
                    formatCheck is LocalModelFormatCheck.ValidLiteRtLm
                ) {
                    promotePartFile(
                        partFile = partFile,
                        destinationFile = destinationFile,
                        expectedSizeBytes = expectedSizeBytes,
                        expectedSha256 = normalizedExpectedHash,
                        previousModel = previousModel,
                    )
                    return@withContext ModelDownloadResult.Success(destinationFile, expectedSizeBytes, actualHash)
                } else {
                    partFile.delete()
                }
            }

            val existingBytes = if (partFile.isFile) partFile.length().coerceAtLeast(0L) else 0L
            if (expectedSizeBytes > 0L) {
                val neededBytes = (expectedSizeBytes - existingBytes).coerceAtLeast(0L) + DISK_SAFETY_MARGIN_BYTES
                val availableBytes = diskSpaceProvider(parentDir)
                if (availableBytes in 0L until neededBytes) {
                    return@withContext ModelDownloadResult.Failed(
                        message = "Not enough free storage space. Need at least ${CuratedLocalModels.formatByteCount(neededBytes)} free (${CuratedLocalModels.formatByteCount(availableBytes)} available).",
                        partialRetained = existingBytes > 0L,
                    )
                }
            }

            var currentOffset = existingBytes
            var retriedRangeReset = false

            while (true) {
                currentCoroutineContext().ensureActive()
                val response = executeFollowingVerifiedRedirects(
                    initialUrl = url,
                    rangeStart = if (currentOffset > 0L) currentOffset else null,
                )
                response.use { res ->
                    if (res.code == 416) {
                        if (partFile.isFile && expectedSizeBytes > 0L && partFile.length() == expectedSizeBytes) {
                            onProgress(ModelDownloadProgress(expectedSizeBytes, expectedSizeBytes, isVerifying = true))
                            val actualHash = computeSha256Hex(partFile)
                            val formatCheck = LocalModelIntegrity.verifyFileFormat(partFile)
                            if (actualHash.equals(normalizedExpectedHash, ignoreCase = true) &&
                                formatCheck is LocalModelFormatCheck.ValidLiteRtLm
                            ) {
                                promotePartFile(
                                    partFile = partFile,
                                    destinationFile = destinationFile,
                                    expectedSizeBytes = expectedSizeBytes,
                                    expectedSha256 = normalizedExpectedHash,
                                    previousModel = previousModel,
                                )
                                return@withContext ModelDownloadResult.Success(destinationFile, expectedSizeBytes, actualHash)
                            }
                        }
                        partFile.delete()
                        if (retriedRangeReset) {
                            return@withContext ModelDownloadResult.Failed("Remote server rejected download resume range (HTTP 416).")
                        }
                        currentOffset = 0L
                        retriedRangeReset = true
                        return@use
                    }

                    if (res.code != 200 && res.code != 206) {
                        return@withContext ModelDownloadResult.Failed(
                            message = "Model download failed with HTTP ${res.code}.",
                            partialRetained = partFile.isFile && partFile.length() > 0L,
                        )
                    }

                    val contentType = res.header("Content-Type")?.lowercase(Locale.ROOT).orEmpty()
                    if (contentType.contains("text/html") || contentType.contains("application/xhtml")) {
                        return@withContext ModelDownloadResult.Failed(
                            message = "Model endpoint returned an HTML page instead of a binary .litertlm file.",
                            partialRetained = partFile.isFile && partFile.length() > 0L,
                        )
                    }

                    val appendMode = if (res.code == 206) {
                        val contentRange = res.header("Content-Range")
                        if (!isExpectedContentRange(
                                header = contentRange,
                                expectedStart = currentOffset,
                                expectedTotalBytes = expectedSizeBytes,
                            )
                        ) {
                            partFile.delete()
                            return@withContext ModelDownloadResult.Failed(
                                message = "Server returned mismatched HTTP 206 Content-Range (${contentRange ?: "missing"}) for resume offset $currentOffset.",
                                partialRetained = false,
                            )
                        }
                        true
                    } else {
                        false
                    }
                    if (!appendMode && currentOffset > 0L) {
                        partFile.delete()
                        currentOffset = 0L
                    }

                    val body = res.body
                        ?: return@withContext ModelDownloadResult.Failed("Model download returned an empty response body.")
                    val contentLength = body.contentLength()
                    if (res.code == 200 &&
                        expectedSizeBytes > 0L &&
                        contentLength > 0L &&
                        contentLength != expectedSizeBytes
                    ) {
                        return@withContext ModelDownloadResult.Failed(
                            message = "Remote model size ($contentLength bytes) does not match verified catalog size ($expectedSizeBytes bytes).",
                            partialRetained = false,
                        )
                    }

                    val resolvedTotalBytes = when {
                        expectedSizeBytes > 0L -> expectedSizeBytes
                        contentLength > 0L -> currentOffset + contentLength
                        else -> 0L
                    }

                    if (resolvedTotalBytes > 0L) {
                        val remaining = (resolvedTotalBytes - currentOffset).coerceAtLeast(0L) + DISK_SAFETY_MARGIN_BYTES
                        val availableBytes = diskSpaceProvider(parentDir)
                        if (availableBytes in 0L until remaining) {
                            return@withContext ModelDownloadResult.Failed(
                                message = "Insufficient free disk space (${CuratedLocalModels.formatByteCount(availableBytes)} available).",
                                partialRetained = currentOffset > 0L,
                            )
                        }
                    }

                    var writtenTotal = currentOffset
                    var lastReportTimeMs = 0L
                    var lastReportedBytes = writtenTotal
                    var lastDiskCheckBytes = writtenTotal
                    val freshHeaderBuffer = ByteArray(64)
                    var freshHeaderCaptured = 0
                    var freshHeaderVerified = appendMode
                    onProgress(ModelDownloadProgress(writtenTotal, resolvedTotalBytes))

                    val buffer = ByteArray(IO_BUFFER_BYTES)
                    body.byteStream().use { input ->
                        FileOutputStream(partFile, appendMode).use { output ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = input.read(buffer)
                                if (read < 0) break
                                if (read == 0) continue

                                if (!freshHeaderVerified && freshHeaderCaptured < freshHeaderBuffer.size) {
                                    val toCopy = minOf(read, freshHeaderBuffer.size - freshHeaderCaptured)
                                    System.arraycopy(buffer, 0, freshHeaderBuffer, freshHeaderCaptured, toCopy)
                                    freshHeaderCaptured += toCopy
                                    if (freshHeaderCaptured >= LocalModelIntegrity.LITERTLM_HEADER_PREAMBLE_BYTES) {
                                        val earlyCheck = LocalModelIntegrity.verifyHeaderBytes(
                                            freshHeaderBuffer,
                                            freshHeaderCaptured,
                                        )
                                        if (earlyCheck is LocalModelFormatCheck.Invalid) {
                                            output.flush()
                                            output.close()
                                            partFile.delete()
                                            return@withContext ModelDownloadResult.Failed(
                                                message = earlyCheck.userMessage,
                                                partialRetained = false,
                                            )
                                        }
                                        freshHeaderVerified = true
                                    }
                                }

                                output.write(buffer, 0, read)
                                writtenTotal += read
                                if (expectedSizeBytes > 0L && writtenTotal > expectedSizeBytes) {
                                    output.flush()
                                    output.close()
                                    partFile.delete()
                                    return@withContext ModelDownloadResult.Failed(
                                        message = "Downloaded payload exceeded expected model size ($expectedSizeBytes bytes); corrupt file deleted.",
                                    )
                                }

                                if (writtenTotal - lastDiskCheckBytes >= PERIODIC_DISK_CHECK_BYTES) {
                                    lastDiskCheckBytes = writtenTotal
                                    val availableBytes = diskSpaceProvider(parentDir)
                                    if (availableBytes in 0L until DISK_SAFETY_MARGIN_BYTES) {
                                        output.flush()
                                        return@withContext ModelDownloadResult.Failed(
                                            message = "Stopped download because internal free space dropped below safety margin (${CuratedLocalModels.formatByteCount(availableBytes)} free). Tap Resume after freeing storage.",
                                            partialRetained = true,
                                        )
                                    }
                                }

                                val nowMs = System.currentTimeMillis()
                                if (writtenTotal - lastReportedBytes >= PROGRESS_STEP_BYTES ||
                                    nowMs - lastReportTimeMs >= PROGRESS_STEP_MS
                                ) {
                                    lastReportTimeMs = nowMs
                                    lastReportedBytes = writtenTotal
                                    onProgress(ModelDownloadProgress(writtenTotal, resolvedTotalBytes))
                                }
                            }
                            output.fd.sync()
                        }
                    }

                    if (!freshHeaderVerified && freshHeaderCaptured > 0) {
                        val check = LocalModelIntegrity.verifyHeaderBytes(freshHeaderBuffer, freshHeaderCaptured)
                        if (check is LocalModelFormatCheck.Invalid) {
                            partFile.delete()
                            return@withContext ModelDownloadResult.Failed(
                                message = check.userMessage,
                                partialRetained = false,
                            )
                        }
                    }

                    if (expectedSizeBytes > 0L && writtenTotal < expectedSizeBytes) {
                        return@withContext ModelDownloadResult.Failed(
                            message = "Connection closed early at ${CuratedLocalModels.formatByteCount(writtenTotal)} of ${CuratedLocalModels.formatByteCount(expectedSizeBytes)}. Tap Resume to continue.",
                            partialRetained = true,
                        )
                    }

                    onProgress(ModelDownloadProgress(writtenTotal, resolvedTotalBytes, isVerifying = true))
                    val actualHash = computeSha256Hex(partFile)
                    if (!actualHash.equals(normalizedExpectedHash, ignoreCase = true)) {
                        partFile.delete()
                        return@withContext ModelDownloadResult.Failed(
                            message = "SHA-256 verification failed; corrupted partial download was removed.",
                            partialRetained = false,
                        )
                    }

                    val formatCheck = LocalModelIntegrity.verifyFileFormat(partFile)
                    if (formatCheck is LocalModelFormatCheck.Invalid) {
                        partFile.delete()
                        return@withContext ModelDownloadResult.Failed(
                            message = formatCheck.userMessage,
                            partialRetained = false,
                        )
                    }

                    val finalSize = partFile.length()
                    promotePartFile(
                        partFile = partFile,
                        destinationFile = destinationFile,
                        expectedSizeBytes = expectedSizeBytes,
                        expectedSha256 = normalizedExpectedHash,
                        previousModel = previousModel,
                    )
                    return@withContext ModelDownloadResult.Success(
                        file = destinationFile,
                        sizeBytes = finalSize,
                        sha256 = actualHash,
                    )
                }
            }
        } catch (cancel: CancellationException) {
            return@withContext ModelDownloadResult.Cancelled(
                partialRetained = partFile.isFile && partFile.length() > 0L,
            )
        } catch (io: IOException) {
            return@withContext ModelDownloadResult.Failed(
                message = io.message ?: "Model download failed due to network or storage error.",
                partialRetained = partFile.isFile && partFile.length() > 0L,
            )
        } catch (term: SimulatedProcessTerminationError) {
            throw term
        } catch (t: Throwable) {
            return@withContext ModelDownloadResult.Failed(
                message = t.message ?: "Unexpected download error.",
                partialRetained = partFile.isFile && partFile.length() > 0L,
            )
        }
        @Suppress("UNREACHABLE_CODE")
        return@withContext ModelDownloadResult.Failed("Unexpected download exit.")
    }

    private suspend fun executeFollowingVerifiedRedirects(
        initialUrl: String,
        rangeStart: Long?,
    ): Response {
        var currentUrl = validateUrlForDownload(initialUrl)
        for (hop in 0..MAX_REDIRECTS) {
            currentCoroutineContext().ensureActive()
            val hopHost = currentUrl.host
            val isLoopback = EndpointValidator.isLoopbackHost(hopHost)
            val hopClient = baseClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .connectionSpecs(
                    if (allowLoopbackHttpForTesting && isLoopback && currentUrl.scheme == "http") {
                        listOf(ConnectionSpec.CLEARTEXT, ConnectionSpec.MODERN_TLS)
                    } else {
                        listOf(ConnectionSpec.RESTRICTED_TLS, ConnectionSpec.MODERN_TLS)
                    },
                )
                .dns(
                    SsrfGuardedDns(
                        expectedHost = hopHost,
                        allowPrivateOrLocal = allowLoopbackHttpForTesting && isLoopback,
                        loopbackOnly = allowLoopbackHttpForTesting && isLoopback,
                        delegate = dnsDelegate,
                    ),
                )
                .build()

            val requestBuilder = Request.Builder()
                .url(currentUrl)
                .get()
                .header("Accept", "application/octet-stream")
                .header("User-Agent", "SypherLabs-Android-LocalRuntime")
            if (rangeStart != null && rangeStart > 0L) {
                requestBuilder.header("Range", "bytes=$rangeStart-")
            }

            val call = hopClient.newCall(requestBuilder.build())
            val response = executeCancellable(call)
            if (response.code in REDIRECT_STATUS_CODES) {
                val location = response.header("Location")
                response.close()
                if (location.isNullOrBlank()) {
                    throw IOException("Redirect response (HTTP ${response.code}) omitted Location header.")
                }
                if (hop == MAX_REDIRECTS) {
                    throw IOException("Too many redirects while downloading model.")
                }
                val resolved = currentUrl.resolve(location)
                    ?: throw IOException("Malformed redirect URL received during model download.")
                currentUrl = validateUrlForDownload(resolved.toString())
                continue
            }
            return response
        }
        throw IOException("Too many redirects while downloading model.")
    }

    private suspend fun executeCancellable(call: Call): Response =
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : okhttp3.Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) {
                            cont.resumeWith(Result.failure(e))
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        if (cont.isActive) {
                            cont.resumeWith(Result.success(response))
                        } else {
                            response.close()
                        }
                    }
                },
            )
        }

    private fun validateUrlForDownload(rawUrl: String): HttpUrl {
        val trimmed = rawUrl.trim()
        val parsed = trimmed.toHttpUrlOrNull()
            ?: throw IOException("Invalid model download URL.")
        val rawAuthority = trimmed.substringAfter("://", "").substringBefore('/')
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty() || rawAuthority.contains('@')) {
            throw IOException("Download URL must not embed credentials.")
        }
        val scheme = parsed.scheme.lowercase(Locale.ROOT)
        val isLoopback = EndpointValidator.isLoopbackHost(parsed.host)
        if (scheme != "https") {
            if (!(allowLoopbackHttpForTesting && scheme == "http" && isLoopback)) {
                throw IOException("Model downloads require HTTPS (refused insecure $scheme:// target).")
            }
        }
        if (EndpointValidator.isDisallowedSpecialHost(parsed.host)) {
            throw IOException("Blocked unsafe model download host.")
        }
        return parsed
    }

    private fun isExpectedContentRange(
        header: String?,
        expectedStart: Long,
        expectedTotalBytes: Long,
    ): Boolean {
        if (header.isNullOrBlank() || expectedStart <= 0L) return false
        val match = CONTENT_RANGE_REGEX.matchEntire(header.trim()) ?: return false
        val start = match.groupValues[1].toLongOrNull() ?: return false
        val end = match.groupValues[2].toLongOrNull() ?: return false
        val totalRaw = match.groupValues[3]
        if (start != expectedStart || end < start) return false
        val total = if (totalRaw == "*") null else totalRaw.toLongOrNull() ?: return false
        if (total != null) {
            if (end >= total) return false
            if (expectedTotalBytes > 0L && total != expectedTotalBytes) return false
        }
        if (expectedTotalBytes > 0L && end >= expectedTotalBytes) return false
        return true
    }

    internal fun promotePartFile(
        partFile: File,
        destinationFile: File,
        expectedSizeBytes: Long = -1L,
        expectedSha256: String? = null,
        previousModel: LocalInstalledModel? = null,
        onStage: (PromotionStage) -> Unit = {},
    ) {
        val parentDir = destinationFile.parentFile
            ?: throw IOException("Invalid model destination directory.")
        val backupFile = File(parentDir, "${destinationFile.name}.bak")
        val stagingFile = File(parentDir, "${destinationFile.name}.promoting")
        val corruptTmp = File(parentDir, "${destinationFile.name}.corrupt-tmp")

        val verifyHash = !expectedSha256.isNullOrBlank()
        val partCheck = LocalModelRecovery.validateCandidateFile(
            candidate = partFile,
            managedDirectory = parentDir,
            expectedSizeBytes = expectedSizeBytes,
            expectedSha256 = expectedSha256,
            verifySha256 = verifyHash,
        )
        if (partCheck.isFailure) {
            throw IOException(
                "Refused to promote invalid partial model \"${partFile.name}\": ${partCheck.exceptionOrNull()?.message}",
                partCheck.exceptionOrNull(),
            )
        }

        val isPreviousValid: (File) -> Boolean = { candidate ->
            if (previousModel != null) {
                LocalModelRecovery.validateCandidateFile(
                    candidate = candidate,
                    managedDirectory = parentDir,
                    expectedModel = previousModel,
                    verifySha256 = true,
                ).isSuccess
            } else {
                candidate.isFile &&
                    LocalModelIntegrity.verifyFileFormat(candidate) is LocalModelFormatCheck.ValidLiteRtLm
            }
        }

        var hasValidBackup = false
        var destinationModified = false
        try {
            if (backupFile.exists()) {
                val backupValid = isPreviousValid(backupFile)
                if (destinationFile.exists()) {
                    val destValid = isPreviousValid(destinationFile)
                    if (destValid) {
                        onStage(PromotionStage.BEFORE_BACKUP_RENAME)
                        if (!destinationFile.renameTo(backupFile)) {
                            backupFile.delete()
                            if (!destinationFile.renameTo(backupFile)) {
                                throw IOException("Unable to stage existing model file for atomic replacement.")
                            }
                        }
                        hasValidBackup = true
                        destinationModified = true
                        onStage(PromotionStage.AFTER_BACKUP_RENAME)
                    } else if (backupValid) {
                        // Existing destination is corrupt while backup is valid: preserve verified backup.
                        hasValidBackup = true
                        if (corruptTmp.exists()) corruptTmp.delete()
                        if (!destinationFile.renameTo(corruptTmp)) {
                            destinationFile.delete()
                        }
                        destinationModified = true
                    } else {
                        // Neither destination nor backup validates: quarantine corrupt destination,
                        // retain corrupt backup until new destination verifies so diagnostics survive crash.
                        if (corruptTmp.exists()) corruptTmp.delete()
                        if (!destinationFile.renameTo(corruptTmp)) {
                            destinationFile.delete()
                        }
                        destinationModified = true
                    }
                } else {
                    hasValidBackup = backupValid
                    destinationModified = true
                }
            } else if (destinationFile.exists()) {
                if (isPreviousValid(destinationFile)) {
                    onStage(PromotionStage.BEFORE_BACKUP_RENAME)
                    if (!destinationFile.renameTo(backupFile)) {
                        throw IOException("Unable to stage existing model file for atomic replacement.")
                    }
                    hasValidBackup = true
                    destinationModified = true
                    onStage(PromotionStage.AFTER_BACKUP_RENAME)
                } else {
                    if (corruptTmp.exists()) corruptTmp.delete()
                    if (!destinationFile.renameTo(corruptTmp)) {
                        destinationFile.delete()
                    }
                    destinationModified = true
                }
            } else {
                destinationModified = true
            }

            if (!partFile.renameTo(destinationFile)) {
                if (stagingFile.exists()) stagingFile.delete()
                FileInputStream(partFile).use { input ->
                    FileOutputStream(stagingFile, false).use { output ->
                        input.copyTo(output, IO_BUFFER_BYTES)
                        output.fd.sync()
                    }
                }
                if (!stagingFile.renameTo(destinationFile)) {
                    stagingFile.delete()
                    throw IOException("Unable to stage promoted model file at \"${destinationFile.name}\".")
                }
                runCatching { partFile.delete() }
            }

            onStage(PromotionStage.AFTER_DESTINATION_PROMOTION)

            val postCheck = LocalModelRecovery.validateCandidateFile(
                candidate = destinationFile,
                managedDirectory = parentDir,
                expectedSizeBytes = expectedSizeBytes,
                expectedSha256 = expectedSha256,
                verifySha256 = verifyHash,
            )
            if (postCheck.isFailure) {
                throw IOException(
                    "Promoted model \"${destinationFile.name}\" failed integrity verification: ${postCheck.exceptionOrNull()?.message}",
                    postCheck.exceptionOrNull(),
                )
            }

            if (backupFile.exists()) {
                runCatching { backupFile.delete() }
            }
            if (corruptTmp.exists()) {
                runCatching { corruptTmp.delete() }
            }
        } catch (err: Throwable) {
            if (err is SimulatedProcessTerminationError) throw err

            runCatching { if (stagingFile.exists()) stagingFile.delete() }
            if (!destinationModified) {
                throw err
            }

            val destinationVerified = destinationFile.isFile &&
                LocalModelRecovery.validateCandidateFile(
                    candidate = destinationFile,
                    managedDirectory = parentDir,
                    expectedSizeBytes = expectedSizeBytes,
                    expectedSha256 = expectedSha256,
                    verifySha256 = verifyHash,
                ).isSuccess

            if (!destinationVerified) {
                if (destinationFile.exists()) {
                    runCatching { destinationFile.delete() }
                }
                onStage(PromotionStage.DURING_ROLLBACK_BEFORE_RESTORE)
                if (hasValidBackup && backupFile.isFile && isPreviousValid(backupFile)) {
                    val restoreResult = runCatching {
                        LocalModelRecovery.restoreBackupFileAtomically(
                            backupFile = backupFile,
                            destinationFile = destinationFile,
                            replaceCorruptDestination = false,
                        )
                    }
                    if (restoreResult.isFailure) {
                        throw IOException(
                            "Model promotion failed (${err.message}) and backup rollback also failed (${restoreResult.exceptionOrNull()?.message}).",
                            err,
                        )
                    }
                    runCatching { if (corruptTmp.exists()) corruptTmp.delete() }
                } else if (!hasValidBackup && !destinationFile.exists() && corruptTmp.exists()) {
                    runCatching { corruptTmp.renameTo(destinationFile) }
                }
            } else {
                runCatching { if (corruptTmp.exists()) corruptTmp.delete() }
            }
            throw err
        }
    }

    companion object {
        private const val MAX_REDIRECTS = 6
        private const val IO_BUFFER_BYTES = 64 * 1024
        private const val PROGRESS_STEP_BYTES = 256L * 1024L
        private const val PROGRESS_STEP_MS = 150L
        private const val PERIODIC_DISK_CHECK_BYTES = 8L * 1024L * 1024L
        const val DISK_SAFETY_MARGIN_BYTES = 64L * 1024L * 1024L
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
        private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")
        private val CONTENT_RANGE_REGEX = Regex(
            "^bytes\\s+(\\d+)-(\\d+)/(\\*|\\d+)$",
            RegexOption.IGNORE_CASE,
        )

        fun defaultDownloadClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        fun defaultAvailableDiskBytes(dir: File): Long = runCatching {
            val existing = if (dir.exists()) dir else (dir.parentFile ?: dir)
            StatFs(existing.absolutePath).availableBytes
        }.getOrDefault(-1L)

        fun computeSha256Hex(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(IO_BUFFER_BYTES)
            FileInputStream(file).use { input ->
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    digest.update(buf, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
        }
    }
}
