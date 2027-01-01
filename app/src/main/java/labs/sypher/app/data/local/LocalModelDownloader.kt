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
 * Security invariants:
 * - Never attaches API keys, cookies, or Sypher Cloud credentials on any request or redirect hop.
 * - Manually follows redirects up to [MAX_REDIRECTS] hops while validating every target URL against
 *   HTTPS-only scheme rules, disallowed special hosts, and [SsrfGuardedDns] per hop.
 * - Verifies available disk space via [StatFs] before writing, writes to `<filename>.part`,
 *   supports `Range` resumption (`206 Partial Content`), verifies exact byte length + SHA-256
 *   digest, and deletes corrupt `.part` payloads on mismatch.
 */
class LocalModelDownloader(
    private val baseClient: OkHttpClient = defaultDownloadClient(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val dnsDelegate: Dns = Dns.SYSTEM,
    private val allowLoopbackHttpForTesting: Boolean = false,
    private val diskSpaceProvider: (File) -> Long = ::defaultAvailableDiskBytes,
) {

    suspend fun download(
        url: String,
        destinationFile: File,
        expectedSizeBytes: Long,
        expectedSha256: String,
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
            if (partFile.isFile && expectedSizeBytes > 0L && partFile.length() > expectedSizeBytes) {
                partFile.delete()
            }

            if (partFile.isFile && expectedSizeBytes > 0L && partFile.length() == expectedSizeBytes) {
                onProgress(ModelDownloadProgress(expectedSizeBytes, expectedSizeBytes, isVerifying = true))
                val actualHash = computeSha256Hex(partFile)
                val formatCheck = LocalModelIntegrity.verifyFileFormat(partFile)
                if (actualHash.equals(normalizedExpectedHash, ignoreCase = true) &&
                    formatCheck is LocalModelFormatCheck.ValidLiteRtLm
                ) {
                    promotePartFile(partFile, destinationFile)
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
                                promotePartFile(partFile, destinationFile)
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

                    val appendMode = res.code == 206 && isExpectedContentRange(
                        header = res.header("Content-Range"),
                        expectedStart = currentOffset,
                    )
                    if (!appendMode && currentOffset > 0L) {
                        currentOffset = 0L
                    }

                    val body = res.body
                        ?: return@withContext ModelDownloadResult.Failed("Model download returned an empty response body.")
                    val contentLength = body.contentLength()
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
                    onProgress(ModelDownloadProgress(writtenTotal, resolvedTotalBytes))

                    val buffer = ByteArray(IO_BUFFER_BYTES)
                    body.byteStream().use { input ->
                        FileOutputStream(partFile, appendMode).use { output ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = input.read(buffer)
                                if (read < 0) break
                                if (read == 0) continue
                                output.write(buffer, 0, read)
                                writtenTotal += read
                                if (expectedSizeBytes > 0L && writtenTotal > expectedSizeBytes) {
                                    output.flush()
                                    partFile.delete()
                                    return@withContext ModelDownloadResult.Failed(
                                        message = "Downloaded payload exceeded expected model size ($expectedSizeBytes bytes); corrupt file deleted.",
                                    )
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
                    promotePartFile(partFile, destinationFile)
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

    private fun isExpectedContentRange(header: String?, expectedStart: Long): Boolean {
        if (header.isNullOrBlank() || expectedStart <= 0L) return false
        return header.trim().lowercase(Locale.ROOT).startsWith("bytes $expectedStart-")
    }

    private fun promotePartFile(partFile: File, destinationFile: File) {
        if (destinationFile.exists() && !destinationFile.delete()) {
            throw IOException("Unable to overwrite existing model file.")
        }
        if (partFile.renameTo(destinationFile)) {
            return
        }
        FileInputStream(partFile).use { input ->
            FileOutputStream(destinationFile, false).use { output ->
                input.copyTo(output, IO_BUFFER_BYTES)
                output.fd.sync()
            }
        }
        partFile.delete()
    }

    companion object {
        private const val MAX_REDIRECTS = 6
        private const val IO_BUFFER_BYTES = 64 * 1024
        private const val PROGRESS_STEP_BYTES = 256L * 1024L
        private const val PROGRESS_STEP_MS = 150L
        const val DISK_SAFETY_MARGIN_BYTES = 64L * 1024L * 1024L
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
        private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")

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
