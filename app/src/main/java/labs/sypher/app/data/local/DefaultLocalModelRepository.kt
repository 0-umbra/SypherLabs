package labs.sypher.app.data.local

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import labs.sypher.app.domain.local.LocalInferenceEngine
import labs.sypher.app.domain.model.CorruptedLocalModel
import labs.sypher.app.domain.model.CuratedLocalModelSpec
import labs.sypher.app.domain.model.CuratedLocalModels
import labs.sypher.app.domain.model.DeviceHardwareProfile
import labs.sypher.app.domain.model.LocalDownloadStatus
import labs.sypher.app.domain.model.LocalEngineStatus
import labs.sypher.app.domain.model.LocalInstalledModel
import labs.sypher.app.domain.model.LocalModelSourceType
import labs.sypher.app.domain.model.LocalModelTransferState
import labs.sypher.app.domain.model.LocalModelTrustState
import labs.sypher.app.domain.model.LocalPromptFormat
import labs.sypher.app.domain.model.LocalRuntimeBackend
import labs.sypher.app.domain.repository.LocalModelRepository
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

class DefaultLocalModelRepository(
    context: Context? = null,
    private val store: LocalModelStore,
    private val downloader: LocalModelDownloader,
    private val inferenceEngine: LocalInferenceEngine,
    private val modelsDir: File = File(
        requireNotNull(context?.applicationContext) {
            "modelsDir must be specified when Android Context is omitted."
        }.filesDir,
        "local_models",
    ),
    private val repositoryScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val diskSpaceProvider: (File) -> Long = LocalModelDownloader::defaultAvailableDiskBytes,
) : LocalModelRepository {

    private val appContext = context?.applicationContext
    override val curatedCatalog: List<CuratedLocalModelSpec> = CuratedLocalModels.ALL

    override val installedModels: Flow<List<LocalInstalledModel>> = store.installedModels
    override val corruptedModels: Flow<List<CorruptedLocalModel>> = store.corruptedModels
    override val runtimeBackend: Flow<LocalRuntimeBackend> = store.runtimeBackend
    override val engineStatus: StateFlow<LocalEngineStatus> = inferenceEngine.engineStatus

    private val transfersFlow = MutableStateFlow<Map<String, LocalModelTransferState>>(emptyMap())
    override val transferStates: StateFlow<Map<String, LocalModelTransferState>> = transfersFlow.asStateFlow()

    private val stateLock = Any()
    private val activeDownloadJobs = mutableMapOf<String, Job>()
    private val downloadGenerations = mutableMapOf<String, Long>()
    private val perModelMutexes = mutableMapOf<String, Mutex>()
    private val discardPartialOnCancel = mutableSetOf<String>()

    init {
        modelsDir.mkdirs()
        cleanStaleImportOrBackupFiles()
        restoreResumableTransferStates()
    }

    override fun hardwareProfile(): DeviceHardwareProfile = inferenceEngine.hardwareProfile()

    private fun mutexFor(modelId: String): Mutex = synchronized(stateLock) {
        perModelMutexes.getOrPut(modelId) { Mutex() }
    }

    private fun cleanStaleImportOrBackupFiles() {
        runCatching {
            modelsDir.listFiles()?.forEach { child ->
                val name = child.name
                if (child.isFile && (
                        (name.startsWith("custom-") && name.endsWith(".part")) ||
                            name.endsWith(".bak")
                        )
                ) {
                    child.delete()
                }
            }
        }
    }

    private fun restoreResumableTransferStates() {
        val paused = mutableMapOf<String, LocalModelTransferState>()
        CuratedLocalModels.ALL.forEach { spec ->
            val finalFile = File(modelsDir, spec.filename)
            val partFile = File(modelsDir, "${spec.filename}.part")
            if (finalFile.isFile) {
                if (partFile.isFile) partFile.delete()
                return@forEach
            }
            if (partFile.isFile) {
                val len = partFile.length()
                if (len <= 0L || len > spec.sizeBytes) {
                    partFile.delete()
                    return@forEach
                }
                if (len >= LocalModelIntegrity.LITERTLM_HEADER_PREAMBLE_BYTES.toLong()) {
                    val hdr = ByteArray(64)
                    val read = runCatching {
                        FileInputStream(partFile).use { it.read(hdr) }
                    }.getOrDefault(0)
                    if (LocalModelIntegrity.verifyHeaderBytes(hdr, read) is LocalModelFormatCheck.Invalid) {
                        partFile.delete()
                        return@forEach
                    }
                }
                paused[spec.id] = LocalModelTransferState(
                    modelId = spec.id,
                    displayName = spec.displayName,
                    status = LocalDownloadStatus.CANCELLED,
                    bytesDownloaded = len,
                    totalBytes = spec.sizeBytes,
                    canResume = true,
                )
            }
        }
        if (paused.isNotEmpty()) {
            transfersFlow.value = paused
        }
    }

    override fun startDownload(spec: CuratedLocalModelSpec) {
        val hardware = hardwareProfile()
        val requiredStorageBytes = spec.sizeBytes + LocalModelDownloader.DISK_SAFETY_MARGIN_BYTES
        val eligibility = hardware.evaluateDownloadEligibility(
            modelDisplayName = spec.displayName,
            estimatedRamMb = spec.estimatedRamMb,
            recommendedMinDeviceRamMb = spec.recommendedMinDeviceRamMb,
            requiredStorageBytes = requiredStorageBytes,
        )
        if (!eligibility.isEligible) {
            transfersFlow.update { current ->
                current + (
                    spec.id to LocalModelTransferState(
                        modelId = spec.id,
                        displayName = spec.displayName,
                        status = LocalDownloadStatus.FAILED,
                        bytesDownloaded = 0L,
                        totalBytes = spec.sizeBytes,
                        errorMessage = eligibility.primaryReason
                            ?: "Device hardware does not meet requirements for ${spec.displayName}.",
                        canResume = false,
                    )
                    )
            }
            return
        }

        synchronized(stateLock) {
            val existing = activeDownloadJobs[spec.id]
            if (existing != null && existing.isActive) return
            discardPartialOnCancel.remove(spec.id)
            val generation = (downloadGenerations[spec.id] ?: 0L) + 1L
            downloadGenerations[spec.id] = generation

            val job = repositoryScope.launch {
                runDownloadJob(spec)
            }
            activeDownloadJobs[spec.id] = job
            job.invokeOnCompletion {
                synchronized(stateLock) {
                    if (activeDownloadJobs[spec.id] === job) {
                        activeDownloadJobs.remove(spec.id)
                    }
                }
            }
        }
    }

    private suspend fun runDownloadJob(spec: CuratedLocalModelSpec) {
        mutexFor(spec.id).withLock {
            modelsDir.mkdirs()
            val destination = File(modelsDir, spec.filename)
            val partFile = File(modelsDir, "${spec.filename}.part")

            if (destination.isFile) {
                val existingCheck = LocalModelIntegrity.verifyInstalledModelOnDisk(
                    model = buildCatalogInstalledModel(spec, destination, spec.sha256, spec.sizeBytes),
                    verifySha256 = true,
                    managedDirectory = modelsDir,
                )
                if (existingCheck.isSuccess) {
                    val existingRecord = buildCatalogInstalledModel(
                        spec = spec,
                        destination = destination,
                        sha256 = spec.sha256,
                        sizeBytes = destination.length(),
                    )
                    store.upsertInstalledModel(existingRecord)
                    transfersFlow.update { current ->
                        current + (
                            spec.id to LocalModelTransferState(
                                modelId = spec.id,
                                displayName = spec.displayName,
                                status = LocalDownloadStatus.INSTALLED,
                                bytesDownloaded = spec.sizeBytes,
                                totalBytes = spec.sizeBytes,
                            )
                            )
                    }
                    return@withLock
                }
                destination.delete()
            }

            transfersFlow.update { current ->
                current + (
                    spec.id to LocalModelTransferState(
                        modelId = spec.id,
                        displayName = spec.displayName,
                        status = LocalDownloadStatus.DOWNLOADING,
                        bytesDownloaded = partFile.takeIf { it.isFile }?.length() ?: 0L,
                        totalBytes = spec.sizeBytes,
                        canResume = partFile.isFile && partFile.length() > 0L,
                    )
                    )
            }

            when (
                val result = downloader.download(
                    url = spec.downloadUrl,
                    destinationFile = destination,
                    expectedSizeBytes = spec.sizeBytes,
                    expectedSha256 = spec.sha256,
                    onProgress = { progress ->
                        transfersFlow.update { current ->
                            current + (
                                spec.id to LocalModelTransferState(
                                    modelId = spec.id,
                                    displayName = spec.displayName,
                                    status = if (progress.isVerifying) {
                                        LocalDownloadStatus.VERIFYING
                                    } else {
                                        LocalDownloadStatus.DOWNLOADING
                                    },
                                    bytesDownloaded = progress.bytesDownloaded,
                                    totalBytes = progress.totalBytes,
                                )
                                )
                        }
                    },
                )
            ) {
                is ModelDownloadResult.Success -> {
                    val installed = buildCatalogInstalledModel(
                        spec = spec,
                        destination = result.file,
                        sha256 = result.sha256,
                        sizeBytes = result.sizeBytes,
                    )
                    store.upsertInstalledModel(installed)
                    transfersFlow.update { current ->
                        current + (
                            spec.id to LocalModelTransferState(
                                modelId = spec.id,
                                displayName = spec.displayName,
                                status = LocalDownloadStatus.INSTALLED,
                                bytesDownloaded = result.sizeBytes,
                                totalBytes = result.sizeBytes,
                            )
                            )
                    }
                }

                is ModelDownloadResult.Cancelled -> {
                    val shouldDiscard = synchronized(stateLock) {
                        discardPartialOnCancel.remove(spec.id)
                    }
                    if (shouldDiscard) {
                        partFile.delete()
                        transfersFlow.update { it - spec.id }
                    } else {
                        val retainedBytes = partFile.takeIf { it.isFile }?.length() ?: 0L
                        transfersFlow.update { current ->
                            current + (
                                spec.id to LocalModelTransferState(
                                    modelId = spec.id,
                                    displayName = spec.displayName,
                                    status = LocalDownloadStatus.CANCELLED,
                                    bytesDownloaded = retainedBytes,
                                    totalBytes = spec.sizeBytes,
                                    canResume = retainedBytes > 0L,
                                )
                                )
                        }
                    }
                }

                is ModelDownloadResult.Failed -> {
                    val shouldDiscard = synchronized(stateLock) {
                        discardPartialOnCancel.remove(spec.id)
                    }
                    if (shouldDiscard) {
                        partFile.delete()
                    }
                    val retainedBytes = if (!shouldDiscard && result.partialRetained && partFile.isFile) {
                        partFile.length()
                    } else {
                        0L
                    }
                    transfersFlow.update { current ->
                        current + (
                            spec.id to LocalModelTransferState(
                                modelId = spec.id,
                                displayName = spec.displayName,
                                status = LocalDownloadStatus.FAILED,
                                bytesDownloaded = retainedBytes,
                                totalBytes = spec.sizeBytes,
                                errorMessage = result.message,
                                canResume = retainedBytes > 0L,
                            )
                            )
                    }
                }
            }
        }
    }

    private fun buildCatalogInstalledModel(
        spec: CuratedLocalModelSpec,
        destination: File,
        sha256: String,
        sizeBytes: Long,
    ): LocalInstalledModel = LocalInstalledModel(
        id = spec.id,
        displayName = spec.displayName,
        filename = spec.filename,
        filePath = destination.absolutePath,
        sizeBytes = sizeBytes,
        sha256 = sha256,
        contextLengthTokens = spec.contextLengthTokens,
        estimatedRamMb = spec.estimatedRamMb,
        supportsGpu = spec.supportsGpu,
        promptFormat = spec.promptFormat,
        sourceType = LocalModelSourceType.CURATED_DOWNLOAD,
        licenseLabel = spec.licenseLabel,
        installedAtEpochMs = clock(),
        recommendedMinDeviceRamMb = spec.recommendedMinDeviceRamMb,
        minAvailableRamMb = spec.minAvailableRamMb,
        trustState = LocalModelTrustState.VERIFIED_CATALOG,
    )

    override fun cancelDownload(modelId: String, discardPartial: Boolean) {
        val (jobToCancel, capturedGeneration) = synchronized(stateLock) {
            if (discardPartial) {
                discardPartialOnCancel += modelId
            }
            val job = activeDownloadJobs[modelId]?.also { it.cancel() }
            job to (downloadGenerations[modelId] ?: 0L)
        }
        repositoryScope.launch {
            finalizeCancelledDownload(modelId, discardPartial, jobToCancel, capturedGeneration)
        }
    }

    override suspend fun cancelDownloadAndAwait(modelId: String, discardPartial: Boolean) {
        val (jobToCancel, capturedGeneration) = synchronized(stateLock) {
            if (discardPartial) {
                discardPartialOnCancel += modelId
            }
            val job = activeDownloadJobs[modelId]?.also { it.cancel() }
            job to (downloadGenerations[modelId] ?: 0L)
        }
        finalizeCancelledDownload(modelId, discardPartial, jobToCancel, capturedGeneration)
    }

    private suspend fun finalizeCancelledDownload(
        modelId: String,
        discardPartial: Boolean,
        jobToCancel: Job?,
        capturedGeneration: Long,
    ) {
        jobToCancel?.join()
        mutexFor(modelId).withLock {
            val supersededByNewerDownload = synchronized(stateLock) {
                val active = activeDownloadJobs[modelId]
                val currentGen = downloadGenerations[modelId] ?: 0L
                (active != null && active.isActive) || currentGen != capturedGeneration
            }
            if (supersededByNewerDownload) {
                return@withLock
            }

            val spec = CuratedLocalModels.findById(modelId)
            val partFile = spec?.let { File(modelsDir, "${it.filename}.part") }
            val forceDiscard = synchronized(stateLock) {
                discardPartialOnCancel.remove(modelId) || discardPartial
            }
            if (forceDiscard) {
                partFile?.delete()
                transfersFlow.update { it - modelId }
            } else if (spec != null) {
                val retainedBytes = partFile?.takeIf { it.isFile }?.length() ?: 0L
                val existingState = transfersFlow.value[modelId]
                if (existingState?.status != LocalDownloadStatus.INSTALLED) {
                    transfersFlow.update { current ->
                        current + (
                            modelId to LocalModelTransferState(
                                modelId = modelId,
                                displayName = spec.displayName,
                                status = LocalDownloadStatus.CANCELLED,
                                bytesDownloaded = retainedBytes,
                                totalBytes = spec.sizeBytes,
                                canResume = retainedBytes > 0L,
                            )
                            )
                    }
                }
            }
        }
    }

    override suspend fun importLocalModelFile(
        uri: Uri,
        displayNameOverride: String?,
        promptFormat: LocalPromptFormat?,
    ): Result<LocalInstalledModel> = withContext(ioDispatcher) {
        val context = appContext
            ?: return@withContext Result.failure(IllegalStateException("Android Context is required to import URI files."))
        val resolver = context.contentResolver

        val rawName = queryDisplayName(resolver, uri)
            ?: uri.lastPathSegment?.substringAfterLast('/')
            ?: "custom-model.litertlm"
        val sanitizedBase = rawName.replace(Regex("[^a-zA-Z0-9._-]"), "_").trim('.')
            .ifBlank { "custom_model.litertlm" }
        if (!sanitizedBase.lowercase(Locale.ROOT).endsWith(".litertlm")) {
            return@withContext Result.failure(
                IllegalArgumentException(
                    "Only LiteRT-LM .litertlm bundles are supported (selected \"$rawName\"). Legacy .task, .gguf, and raw .tflite files are rejected.",
                ),
            )
        }

        val hardware = hardwareProfile()
        val reportedSize = queryFileSize(resolver, uri) ?: 0L
        val resolvedNameCandidate = displayNameOverride?.trim()?.takeIf { it.isNotEmpty() } ?: rawName
        val eligibility = hardware.evaluateImportEligibility(
            modelDisplayName = resolvedNameCandidate,
            reportedSizeBytes = reportedSize,
            recommendedMinDeviceRamMb = LocalInstalledModel.DEFAULT_MIN_DEVICE_RAM_MB,
        )
        if (!eligibility.isEligible) {
            return@withContext Result.failure(
                IllegalStateException(
                    eligibility.primaryReason ?: "Device hardware does not support importing local LiteRT-LM models.",
                ),
            )
        }

        val customId = "custom-${clock().toString(36)}-${UUID.randomUUID().toString().take(8)}"
        val targetFilename = "${customId}_$sanitizedBase"
        modelsDir.mkdirs()
        val tempFile = File(modelsDir, "$targetFilename.part")
        val finalFile = File(modelsDir, targetFilename)
        if (!LocalModelIntegrity.isSafeManagedFilePath(finalFile, modelsDir)) {
            return@withContext Result.failure(IllegalArgumentException("Unsafe target filename for local model import."))
        }

        try {
            val input = resolver.openInputStream(uri)
                ?: return@withContext Result.failure(IllegalStateException("Unable to open selected .litertlm file."))
            val digest = MessageDigest.getInstance("SHA-256")
            var totalBytes = 0L
            var lastDiskCheckBytes = 0L
            val headerBytes = ByteArray(64)
            var headerCaptured = 0
            var headerPrevalidated = false

            input.use { stream ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = stream.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        if (headerCaptured < headerBytes.size) {
                            val toCopy = minOf(read, headerBytes.size - headerCaptured)
                            System.arraycopy(buffer, 0, headerBytes, headerCaptured, toCopy)
                            headerCaptured += toCopy
                            if (!headerPrevalidated &&
                                headerCaptured >= LocalModelIntegrity.LITERTLM_HEADER_PREAMBLE_BYTES
                            ) {
                                val earlyFormat = LocalModelIntegrity.verifyHeaderBytes(headerBytes, headerCaptured)
                                if (earlyFormat is LocalModelFormatCheck.Invalid) {
                                    output.flush()
                                    output.close()
                                    tempFile.delete()
                                    return@withContext Result.failure(IllegalArgumentException(earlyFormat.userMessage))
                                }
                                headerPrevalidated = true
                            }
                        }
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        totalBytes += read
                        if (totalBytes - lastDiskCheckBytes >= IMPORT_DISK_CHECK_STEP_BYTES) {
                            lastDiskCheckBytes = totalBytes
                            val avail = diskSpaceProvider(modelsDir)
                            if (avail in 0L until LocalModelDownloader.DISK_SAFETY_MARGIN_BYTES) {
                                output.flush()
                                output.close()
                                tempFile.delete()
                                return@withContext Result.failure(
                                    IllegalStateException(
                                        "Import aborted because free storage dropped below safety threshold (${CuratedLocalModels.formatByteCount(avail)} free).",
                                    ),
                                )
                            }
                        }
                    }
                    output.fd.sync()
                }
            }

            if (totalBytes <= LocalModelIntegrity.LITERTLM_HEADER_PREAMBLE_BYTES.toLong()) {
                tempFile.delete()
                return@withContext Result.failure(IllegalStateException("Selected .litertlm file is empty or truncated."))
            }

            val formatCheck = LocalModelIntegrity.verifyFileFormat(tempFile)
            if (formatCheck is LocalModelFormatCheck.Invalid) {
                tempFile.delete()
                return@withContext Result.failure(IllegalArgumentException(formatCheck.userMessage))
            }

            val sha256Hex = digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
            val duplicate = store.getPersistedModels().firstOrNull { existing ->
                existing.sha256.equals(sha256Hex, ignoreCase = true) && File(existing.filePath).isFile
            }
            if (duplicate != null) {
                tempFile.delete()
                return@withContext Result.failure(
                    IllegalStateException(
                        "\"${duplicate.displayName}\" is already installed with the same SHA-256 digest.",
                    ),
                )
            }

            var resolvedContextTokens = DEFAULT_CUSTOM_MODEL_CONTEXT_TOKENS
            var resolvedSupportsGpu = false
            val containerInspection = inferenceEngine.inspectContainer(tempFile)
            if (containerInspection.isSuccess) {
                val meta = containerInspection.getOrThrow()
                if (meta.isEmbedding) {
                    tempFile.delete()
                    return@withContext Result.failure(
                        IllegalArgumentException(
                            "Selected .litertlm container is an embedding model and cannot be used for chat inference.",
                        ),
                    )
                }
                if (!meta.isLlm) {
                    tempFile.delete()
                    return@withContext Result.failure(
                        IllegalArgumentException(
                            "Selected .litertlm container does not advertise a supported LLM chat model.",
                        ),
                    )
                }
                val minRuntime = meta.minRuntimeVersion
                if (minRuntime != null &&
                    LocalModelIntegrity.compareSemver(BUNDLED_LITERTLM_VERSION, minRuntime) < 0
                ) {
                    tempFile.delete()
                    return@withContext Result.failure(
                        IllegalArgumentException(
                            "Imported model requires LiteRT-LM >= $minRuntime (app bundles $BUNDLED_LITERTLM_VERSION).",
                        ),
                    )
                }
                meta.maxContextTokens?.takeIf { it >= 256 }?.let {
                    resolvedContextTokens = it.coerceAtMost(MAX_CUSTOM_MODEL_CONTEXT_TOKENS)
                }
                resolvedSupportsGpu = LocalRuntimeBackend.GPU in meta.supportedBackends
            } else {
                val inspectionErr = containerInspection.exceptionOrNull()
                if (inspectionErr is LocalModelIntegrityException ||
                    inspectionErr is IllegalArgumentException
                ) {
                    tempFile.delete()
                    return@withContext Result.failure(inspectionErr)
                }
            }

            if (finalFile.exists()) finalFile.delete()
            if (!tempFile.renameTo(finalFile)) {
                tempFile.delete()
                return@withContext Result.failure(IllegalStateException("Unable to finalize imported model file."))
            }

            val resolvedDisplayName = displayNameOverride?.trim()?.takeIf { it.isNotEmpty() }
                ?: rawName.removeSuffix(".litertlm").removeSuffix(".LITERTLM")
            val resolvedFormat = promptFormat ?: LocalPromptFormat.inferFromName(rawName)
            val fileSizeMb = (totalBytes / (1024L * 1024L)).toInt()
            val estimatedRamMb = maxOf(DEFAULT_CUSTOM_MODEL_ESTIMATED_RAM_MB, (fileSizeMb * 1.4).toInt())
            val recommendedMinDeviceRamMb = maxOf(
                LocalInstalledModel.DEFAULT_MIN_DEVICE_RAM_MB,
                ((estimatedRamMb * 1.35).toInt()),
            )
            val minAvailRamMb = maxOf(
                LocalInstalledModel.DEFAULT_MIN_AVAILABLE_RAM_MB,
                (estimatedRamMb * 0.55).toInt(),
            )

            val installed = LocalInstalledModel(
                id = customId,
                displayName = resolvedDisplayName,
                filename = targetFilename,
                filePath = finalFile.absolutePath,
                sizeBytes = totalBytes,
                sha256 = sha256Hex,
                contextLengthTokens = resolvedContextTokens,
                estimatedRamMb = estimatedRamMb,
                supportsGpu = resolvedSupportsGpu,
                promptFormat = resolvedFormat,
                sourceType = LocalModelSourceType.CUSTOM_IMPORT,
                licenseLabel = "Custom .litertlm (Unverified)",
                installedAtEpochMs = clock(),
                recommendedMinDeviceRamMb = recommendedMinDeviceRamMb,
                minAvailableRamMb = minAvailRamMb,
                trustState = LocalModelTrustState.UNVERIFIED_CUSTOM_IMPORT,
            )
            store.upsertInstalledModel(installed)
            Result.success(installed)
        } catch (cancel: CancellationException) {
            tempFile.delete()
            throw cancel
        } catch (error: Throwable) {
            tempFile.delete()
            Result.failure(error)
        }
    }

    override suspend fun deleteInstalledModel(modelId: String) {
        withContext(ioDispatcher) {
            cancelDownloadAndAwait(modelId, discardPartial = true)
            mutexFor(modelId).withLock {
                if (inferenceEngine.loadedModelId == modelId) {
                    inferenceEngine.unloadModel()
                }
                val persisted = store.getPersistedModels().firstOrNull { it.id == modelId }
                if (persisted != null) {
                    val file = File(persisted.filePath)
                    if (LocalModelIntegrity.isSafeManagedFilePath(file, modelsDir) ||
                        file.parentFile == null ||
                        file.exists()
                    ) {
                        runCatching { file.delete() }
                    }
                    runCatching { File("${file.absolutePath}.part").delete() }
                }
                CuratedLocalModels.findById(modelId)?.let { spec ->
                    runCatching { File(modelsDir, spec.filename).delete() }
                    runCatching { File(modelsDir, "${spec.filename}.part").delete() }
                    runCatching { File(modelsDir, "${spec.filename}.bak").delete() }
                }
                runCatching {
                    File(
                        modelsDir,
                        ".litertlm_cache_${modelId.replace(Regex("[^a-zA-Z0-9_-]"), "_")}",
                    ).deleteRecursively()
                }
                store.removeInstalledModel(modelId)
                transfersFlow.update { it - modelId }
            }
        }
    }

    override suspend fun setRuntimeBackend(backend: LocalRuntimeBackend) {
        store.setRuntimeBackend(backend)
    }

    override suspend fun warmupModel(modelId: String?): Result<Unit> = withContext(ioDispatcher) {
        val installed = store.installedModels.first()
        val target = if (modelId != null) {
            installed.firstOrNull { it.id == modelId }
        } else {
            installed.firstOrNull()
        } ?: return@withContext Result.failure(
            IllegalStateException("No verified local .litertlm model is available to initialize."),
        )
        val backend = store.runtimeBackend.first()
        inferenceEngine.preloadModel(target, backend)
    }

    override suspend fun unloadActiveModel() {
        inferenceEngine.unloadModel()
    }

    override suspend fun clearAll() {
        withContext(ioDispatcher) {
            val activeIds = synchronized(stateLock) {
                activeDownloadJobs.keys.toList()
            }
            activeIds.forEach { id ->
                cancelDownloadAndAwait(id, discardPartial = true)
            }
            inferenceEngine.unloadModel()
            store.clear()
            transfersFlow.value = emptyMap()
            runCatching {
                modelsDir.listFiles()?.forEach { child ->
                    if (child.isDirectory) child.deleteRecursively() else child.delete()
                }
            }
        }
    }

    private fun queryDisplayName(resolver: android.content.ContentResolver, uri: Uri): String? =
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
            }
        }.getOrNull()

    private fun queryFileSize(resolver: android.content.ContentResolver, uri: Uri): Long? =
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (idx >= 0 && cursor.moveToFirst() && !cursor.isNull(idx)) cursor.getLong(idx) else null
            }
        }.getOrNull()

    private companion object {
        const val BUNDLED_LITERTLM_VERSION = "0.21.0"
        const val DEFAULT_CUSTOM_MODEL_CONTEXT_TOKENS = 2048
        const val MAX_CUSTOM_MODEL_CONTEXT_TOKENS = 16384
        const val DEFAULT_CUSTOM_MODEL_ESTIMATED_RAM_MB = 2200
        const val IMPORT_DISK_CHECK_STEP_BYTES = 4L * 1024L * 1024L
    }
}
