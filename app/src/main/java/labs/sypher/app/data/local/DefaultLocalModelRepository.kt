package labs.sypher.app.data.local

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import labs.sypher.app.domain.local.LocalInferenceEngine
import labs.sypher.app.domain.model.CuratedLocalModelSpec
import labs.sypher.app.domain.model.CuratedLocalModels
import labs.sypher.app.domain.model.DeviceHardwareProfile
import labs.sypher.app.domain.model.LocalDownloadStatus
import labs.sypher.app.domain.model.LocalInstalledModel
import labs.sypher.app.domain.model.LocalModelSourceType
import labs.sypher.app.domain.model.LocalModelTransferState
import labs.sypher.app.domain.model.LocalPromptFormat
import labs.sypher.app.domain.model.LocalRuntimeBackend
import labs.sypher.app.domain.repository.LocalModelRepository
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

class DefaultLocalModelRepository(
    context: Context,
    private val store: LocalModelStore,
    private val downloader: LocalModelDownloader,
    private val inferenceEngine: LocalInferenceEngine,
    private val modelsDir: File = File(context.applicationContext.filesDir, "local_models"),
    private val repositoryScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : LocalModelRepository {

    private val appContext = context.applicationContext
    override val curatedCatalog: List<CuratedLocalModelSpec> = CuratedLocalModels.ALL

    override val installedModels: Flow<List<LocalInstalledModel>> = store.installedModels
    override val runtimeBackend: Flow<LocalRuntimeBackend> = store.runtimeBackend

    private val transfersMutable = MutableStateFlow<Map<String, LocalModelTransferState>>(emptyMap())
    override val transferStates: StateFlow<Map<String, LocalModelTransferState>> = transfersMutable.asStateFlow()

    private val activeDownloadJobs = mutableMapOf<String, Job>()

    init {
        modelsDir.mkdirs()
        restoreResumableTransferStates()
    }

    override fun hardwareProfile(): DeviceHardwareProfile = inferenceEngine.hardwareProfile()

    override fun startDownload(spec: CuratedLocalModelSpec) {
        synchronized(activeDownloadJobs) {
            if (activeDownloadJobs[spec.id]?.isActive == true) return
            val destFile = File(modelsDir, spec.filename)
            val job = repositoryScope.launch {
                val existing = store.installedModels.first().firstOrNull { it.id == spec.id }
                if (existing != null && File(existing.filePath).let { it.isFile && it.length() == spec.sizeBytes }) {
                    updateTransfer(
                        LocalModelTransferState(
                            modelId = spec.id,
                            displayName = spec.displayName,
                            status = LocalDownloadStatus.INSTALLED,
                            bytesDownloaded = spec.sizeBytes,
                            totalBytes = spec.sizeBytes,
                        ),
                    )
                    return@launch
                }

                val initialPart = File(modelsDir, "${spec.filename}.part")
                updateTransfer(
                    LocalModelTransferState(
                        modelId = spec.id,
                        displayName = spec.displayName,
                        status = LocalDownloadStatus.DOWNLOADING,
                        bytesDownloaded = if (initialPart.isFile) initialPart.length() else 0L,
                        totalBytes = spec.sizeBytes,
                    ),
                )

                val outcome = downloader.download(
                    url = spec.downloadUrl,
                    destinationFile = destFile,
                    expectedSizeBytes = spec.sizeBytes,
                    expectedSha256 = spec.sha256,
                    onProgress = { progress ->
                        updateTransfer(
                            LocalModelTransferState(
                                modelId = spec.id,
                                displayName = spec.displayName,
                                status = if (progress.isVerifying) {
                                    LocalDownloadStatus.VERIFYING
                                } else {
                                    LocalDownloadStatus.DOWNLOADING
                                },
                                bytesDownloaded = progress.bytesDownloaded,
                                totalBytes = progress.totalBytes,
                            ),
                        )
                    },
                )

                when (outcome) {
                    is ModelDownloadResult.Success -> {
                        val installed = LocalInstalledModel(
                            id = spec.id,
                            displayName = spec.displayName,
                            filename = spec.filename,
                            filePath = outcome.file.absolutePath,
                            sizeBytes = outcome.sizeBytes,
                            sha256 = outcome.sha256,
                            contextLengthTokens = spec.contextLengthTokens,
                            estimatedRamMb = spec.estimatedRamMb,
                            supportsGpu = spec.supportsGpu,
                            promptFormat = spec.promptFormat,
                            sourceType = LocalModelSourceType.CURATED_DOWNLOAD,
                            licenseLabel = spec.licenseLabel,
                            installedAtEpochMs = clock(),
                        )
                        store.upsertInstalledModel(installed)
                        updateTransfer(
                            LocalModelTransferState(
                                modelId = spec.id,
                                displayName = spec.displayName,
                                status = LocalDownloadStatus.INSTALLED,
                                bytesDownloaded = outcome.sizeBytes,
                                totalBytes = outcome.sizeBytes,
                            ),
                        )
                    }

                    is ModelDownloadResult.Cancelled -> {
                        val partLen = File(modelsDir, "${spec.filename}.part").let { if (it.isFile) it.length() else 0L }
                        updateTransfer(
                            LocalModelTransferState(
                                modelId = spec.id,
                                displayName = spec.displayName,
                                status = if (partLen > 0L) LocalDownloadStatus.CANCELLED else LocalDownloadStatus.NOT_INSTALLED,
                                bytesDownloaded = partLen,
                                totalBytes = spec.sizeBytes,
                                canResume = partLen > 0L,
                            ),
                        )
                    }

                    is ModelDownloadResult.Failed -> {
                        val partLen = File(modelsDir, "${spec.filename}.part").let { if (it.isFile) it.length() else 0L }
                        updateTransfer(
                            LocalModelTransferState(
                                modelId = spec.id,
                                displayName = spec.displayName,
                                status = LocalDownloadStatus.FAILED,
                                bytesDownloaded = partLen,
                                totalBytes = spec.sizeBytes,
                                errorMessage = outcome.message,
                                canResume = outcome.partialRetained && partLen > 0L,
                            ),
                        )
                    }
                }
            }
            activeDownloadJobs[spec.id] = job
            job.invokeOnCompletion {
                synchronized(activeDownloadJobs) {
                    if (activeDownloadJobs[spec.id] === job) {
                        activeDownloadJobs.remove(spec.id)
                    }
                }
            }
        }
    }

    override fun cancelDownload(modelId: String, discardPartial: Boolean) {
        synchronized(activeDownloadJobs) {
            activeDownloadJobs.remove(modelId)?.cancel()
        }
        val spec = CuratedLocalModels.findById(modelId)
        val partFile = spec?.let { File(modelsDir, "${it.filename}.part") }
        if (discardPartial && partFile != null && partFile.exists()) {
            partFile.delete()
        }
        val partLen = if (partFile != null && partFile.isFile) partFile.length() else 0L
        if (discardPartial || partLen == 0L || spec == null) {
            transfersMutable.update { it - modelId }
        } else {
            updateTransfer(
                LocalModelTransferState(
                    modelId = spec.id,
                    displayName = spec.displayName,
                    status = LocalDownloadStatus.CANCELLED,
                    bytesDownloaded = partLen,
                    totalBytes = spec.sizeBytes,
                    canResume = true,
                ),
            )
        }
    }

    override suspend fun importLocalTaskFile(
        uri: Uri,
        displayNameOverride: String?,
        promptFormat: LocalPromptFormat?,
    ): Result<LocalInstalledModel> = withContext(ioDispatcher) {
        runCatching {
            modelsDir.mkdirs()
            val metadata = queryUriMetadata(uri)
            val rawName = (metadata.first ?: uri.lastPathSegment ?: "custom-model.task")
                .substringAfterLast('/')
                .trim()
            if (!rawName.lowercase(Locale.ROOT).endsWith(".task")) {
                throw IllegalArgumentException(
                    "Only MediaPipe .task model bundles are supported for on-device import (selected: \"$rawName\").",
                )
            }
            val safeFilename = sanitizeFilename(rawName)
            val declaredSize = metadata.second
            if (declaredSize > 0L) {
                val needed = declaredSize + LocalModelDownloader.DISK_SAFETY_MARGIN_BYTES
                val available = LocalModelDownloader.defaultAvailableDiskBytes(modelsDir)
                if (available in 0L until needed) {
                    throw IOException(
                        "Insufficient storage to copy \"$safeFilename\". Need ${CuratedLocalModels.formatByteCount(needed)} free.",
                    )
                }
            }

            val importId = "custom-${UUID.randomUUID().toString().take(8)}"
            val destFile = File(modelsDir, "${importId}_$safeFilename")
            val partFile = File(modelsDir, "${importId}_$safeFilename.part")

            val digest = MessageDigest.getInstance("SHA-256")
            var totalBytes = 0L
            val headerBytes = ByteArray(64)
            var headerCaptured = 0

            val inputStream = appContext.contentResolver.openInputStream(uri)
                ?: throw IOException("Unable to open selected .task file URI.")

            try {
                inputStream.use { input ->
                    FileOutputStream(partFile, false).use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buf)
                            if (read < 0) break
                            if (read == 0) continue
                            if (headerCaptured < headerBytes.size) {
                                val take = minOf(read, headerBytes.size - headerCaptured)
                                System.arraycopy(buf, 0, headerBytes, headerCaptured, take)
                                headerCaptured += take
                            }
                            output.write(buf, 0, read)
                            digest.update(buf, 0, read)
                            totalBytes += read
                        }
                        output.fd.sync()
                    }
                }
            } catch (t: Throwable) {
                partFile.delete()
                throw t
            }

            if (totalBytes < 1024L || looksLikeTextOrHtmlError(headerBytes, headerCaptured)) {
                partFile.delete()
                throw IllegalArgumentException(
                    "Selected file does not appear to be a valid binary MediaPipe .task model bundle.",
                )
            }

            if (!partFile.renameTo(destFile)) {
                partFile.copyTo(destFile, overwrite = true)
                partFile.delete()
            }

            val sha256 = digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
            val resolvedName = displayNameOverride?.trim()?.takeIf { it.isNotEmpty() }
                ?: rawName.removeSuffix(".task").replace('_', ' ').replace('-', ' ').trim().ifEmpty { "Custom Local Model" }
            val resolvedFormat = promptFormat ?: LocalPromptFormat.inferFromName(rawName)
            val contextLen = inferContextLengthFromFilename(rawName)
            val estimatedRamMb = ((totalBytes / (1024.0 * 1024.0)) * 1.6)
                .toInt()
                .coerceAtLeast(384)

            val installed = LocalInstalledModel(
                id = importId,
                displayName = resolvedName,
                filename = safeFilename,
                filePath = destFile.absolutePath,
                sizeBytes = totalBytes,
                sha256 = sha256,
                contextLengthTokens = contextLen,
                estimatedRamMb = estimatedRamMb,
                supportsGpu = "gpu" in rawName.lowercase(Locale.ROOT),
                promptFormat = resolvedFormat,
                sourceType = LocalModelSourceType.CUSTOM_IMPORT,
                licenseLabel = "Custom .task",
                installedAtEpochMs = clock(),
            )
            store.upsertInstalledModel(installed)
            installed
        }
    }

    override suspend fun deleteInstalledModel(modelId: String) {
        cancelDownload(modelId, discardPartial = true)
        if (inferenceEngine.loadedModelId == modelId) {
            inferenceEngine.unloadModel()
        }
        val target = store.installedModels.first().firstOrNull { it.id == modelId }
        store.removeInstalledModel(modelId)
        withContext(ioDispatcher) {
            target?.let { model ->
                File(model.filePath).delete()
                File("${model.filePath}.part").delete()
            }
            CuratedLocalModels.findById(modelId)?.let { spec ->
                File(modelsDir, spec.filename).delete()
                File(modelsDir, "${spec.filename}.part").delete()
            }
        }
        transfersMutable.update { it - modelId }
    }

    override suspend fun setRuntimeBackend(backend: LocalRuntimeBackend) {
        store.setRuntimeBackend(backend)
    }

    override suspend fun clearAll() {
        val activeIds = synchronized(activeDownloadJobs) { activeDownloadJobs.keys.toList() }
        activeIds.forEach { cancelDownload(it, discardPartial = true) }
        inferenceEngine.unloadModel()
        store.clear()
        transfersMutable.value = emptyMap()
        withContext(ioDispatcher) {
            modelsDir.listFiles()?.forEach { file ->
                if (file.isFile) file.delete()
            }
        }
    }

    private fun restoreResumableTransferStates() {
        val restored = mutableMapOf<String, LocalModelTransferState>()
        CuratedLocalModels.ALL.forEach { spec ->
            val partFile = File(modelsDir, "${spec.filename}.part")
            if (partFile.isFile && partFile.length() in 1L until spec.sizeBytes) {
                restored[spec.id] = LocalModelTransferState(
                    modelId = spec.id,
                    displayName = spec.displayName,
                    status = LocalDownloadStatus.CANCELLED,
                    bytesDownloaded = partFile.length(),
                    totalBytes = spec.sizeBytes,
                    canResume = true,
                )
            }
        }
        if (restored.isNotEmpty()) {
            transfersMutable.value = restored
        }
    }

    private fun updateTransfer(state: LocalModelTransferState) {
        transfersMutable.update { it + (state.modelId to state) }
    }

    private fun queryUriMetadata(uri: Uri): Pair<String?, Long> {
        var name: String? = null
        var size = -1L
        runCatching {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIdx >= 0) name = cursor.getString(nameIdx)
                        val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                    }
                }
        }
        return name to size
    }

    private fun sanitizeFilename(raw: String): String {
        val clean = raw.replace(Regex("[^A-Za-z0-9._-]"), "_").trimStart('.')
        return clean.ifBlank { "imported_model.task" }
    }

    private fun inferContextLengthFromFilename(filename: String): Int {
        val match = Regex("ekv(\\d{3,5})", RegexOption.IGNORE_CASE).find(filename)
        val parsed = match?.groupValues?.getOrNull(1)?.toIntOrNull()
        return parsed?.coerceIn(512, 8192) ?: 2048
    }

    private fun looksLikeTextOrHtmlError(header: ByteArray, len: Int): Boolean {
        if (len <= 0) return true
        val preview = String(header, 0, len, Charsets.UTF_8).trimStart().lowercase(Locale.ROOT)
        return preview.startsWith("<!doctype") ||
            preview.startsWith("<html") ||
            preview.startsWith("{\"error") ||
            preview.startsWith("version https://git-lfs")
    }
}
