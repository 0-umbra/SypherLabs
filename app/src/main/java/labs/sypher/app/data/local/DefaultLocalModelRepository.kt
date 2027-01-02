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
import kotlinx.coroutines.flow.combine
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

    private val recoveryCorruptedFlow = MutableStateFlow<Map<String, CorruptedLocalModel>>(emptyMap())
    private val recoveryDiagnosticsListFlow = MutableStateFlow<List<LocalModelRecoveryDiagnostic>>(emptyList())
    val recoveryDiagnostics: StateFlow<List<LocalModelRecoveryDiagnostic>> = recoveryDiagnosticsListFlow.asStateFlow()

    override val installedModels: Flow<List<LocalInstalledModel>> = combine(
        store.installedModels,
        recoveryCorruptedFlow,
    ) { installed, diagnostics ->
        if (diagnostics.isEmpty()) installed else installed.filterNot { it.id in diagnostics }
    }

    override val corruptedModels: Flow<List<CorruptedLocalModel>> = combine(
        store.corruptedModels,
        recoveryCorruptedFlow,
    ) { storeCorrupted, diagnostics ->
        if (diagnostics.isEmpty()) {
            storeCorrupted
        } else {
            val byId = linkedMapOf<String, CorruptedLocalModel>()
            storeCorrupted.forEach { byId[it.model.id] = it }
            diagnostics.forEach { (id, diag) -> byId[id] = diag }
            byId.values.toList()
        }
    }

    override val runtimeBackend: Flow<LocalRuntimeBackend> = store.runtimeBackend
    override val engineStatus: StateFlow<LocalEngineStatus> = inferenceEngine.engineStatus

    private val transfersFlow = MutableStateFlow<Map<String, LocalModelTransferState>>(emptyMap())
    override val transferStates: StateFlow<Map<String, LocalModelTransferState>> = transfersFlow.asStateFlow()

    private val stateLock = Any()
    private val activeDownloadJobs = mutableMapOf<String, Job>()
    private val downloadGenerations = mutableMapOf<String, Long>()
    private val perModelMutexes = mutableMapOf<String, Mutex>()
    private val discardPartialOnCancel = mutableSetOf<String>()

    private val startupRecoveryJob: Job = run {
        modelsDir.mkdirs()
        repositoryScope.launch(ioDispatcher) {
            runStartupRecovery()
        }
    }

    suspend fun awaitStartupRecovery() {
        startupRecoveryJob.join()
    }

    override fun hardwareProfile(): DeviceHardwareProfile = inferenceEngine.hardwareProfile()

    override fun refreshHardwareStatus() {
        store.notifyDiskStateChanged()
    }

    private fun mutexFor(modelId: String): Mutex = synchronized(stateLock) {
        perModelMutexes.getOrPut(modelId) { Mutex() }
    }

    private data class ManagedRecoveryTarget(
        val modelId: String,
        val displayName: String,
        val destinationFile: File,
        val persistedModel: LocalInstalledModel?,
        val catalogSpec: CuratedLocalModelSpec?,
    )

    private suspend fun runStartupRecovery() {
        val persisted = runCatching { store.getPersistedModels() }.getOrDefault(emptyList())
        val managedTargets = linkedMapOf<String, ManagedRecoveryTarget>()

        persisted.forEach { model ->
            val destFile = File(model.filePath)
            if (LocalModelIntegrity.isSafeManagedFilePath(destFile, modelsDir)) {
                val spec = if (model.sourceType == LocalModelSourceType.CURATED_DOWNLOAD) {
                    curatedCatalog.firstOrNull { it.id == model.id }
                } else {
                    null
                }
                val key = runCatching { destFile.canonicalPath }.getOrDefault(destFile.absolutePath)
                managedTargets[key] = ManagedRecoveryTarget(
                    modelId = model.id,
                    displayName = model.displayName,
                    destinationFile = destFile,
                    persistedModel = model,
                    catalogSpec = spec,
                )
            }
        }

        curatedCatalog.forEach { spec ->
            val destFile = File(modelsDir, spec.filename)
            val key = runCatching { destFile.canonicalPath }.getOrDefault(destFile.absolutePath)
            if (key !in managedTargets) {
                val matchingPersisted = persisted.firstOrNull { it.id == spec.id }
                managedTargets[key] = ManagedRecoveryTarget(
                    modelId = spec.id,
                    displayName = spec.displayName,
                    destinationFile = destFile,
                    persistedModel = matchingPersisted,
                    catalogSpec = spec,
                )
            }
        }

        val newDiagnosticsMap = linkedMapOf<String, CorruptedLocalModel>()
        val newDiagnosticsList = mutableListOf<LocalModelRecoveryDiagnostic>()

        managedTargets.values.forEach { target ->
            val outcome = LocalModelRecovery.recoverBackupForDestination(
                destinationFile = target.destinationFile,
                managedDirectory = modelsDir,
                expectedModel = target.persistedModel,
                catalogSpec = target.catalogSpec,
                verifySha256 = true,
            )
            when (outcome) {
                BackupRecoveryOutcome.NoBackupPresent -> Unit
                BackupRecoveryOutcome.HealthyDestinationDeletedStaleBackup,
                BackupRecoveryOutcome.RestoredFromMissingDestination,
                BackupRecoveryOutcome.RestoredOverCorruptDestination -> {
                    val spec = target.catalogSpec
                    if (spec != null &&
                        (target.persistedModel == null ||
                            !target.persistedModel.sha256.equals(spec.sha256, ignoreCase = true) ||
                            target.persistedModel.sizeBytes != spec.sizeBytes)
                    ) {
                        val candidate = buildCatalogInstalledModel(
                            spec = spec,
                            destination = target.destinationFile,
                            sha256 = spec.sha256,
                            sizeBytes = target.destinationFile.length(),
                        )
                        if (LocalModelIntegrity.verifyInstalledModelOnDisk(
                                model = candidate,
                                verifySha256 = true,
                                managedDirectory = modelsDir,
                            ).isSuccess
                        ) {
                            store.upsertInstalledModel(candidate)
                        }
                    }
                }

                is BackupRecoveryOutcome.Failed -> {
                    val diagModel = target.persistedModel ?: target.catalogSpec?.let { spec ->
                        buildCatalogInstalledModel(
                            spec = spec,
                            destination = target.destinationFile,
                            sha256 = spec.sha256,
                            sizeBytes = spec.sizeBytes,
                        )
                    }
                    if (diagModel != null) {
                        newDiagnosticsMap[diagModel.id] = CorruptedLocalModel(
                            model = diagModel,
                            reason = outcome.summary,
                        )
                    }
                    val backupFile = File(target.destinationFile.parentFile, "${target.destinationFile.name}.bak")
                    newDiagnosticsList += LocalModelRecoveryDiagnostic(
                        modelId = target.modelId,
                        modelDisplayName = target.displayName,
                        destinationPath = target.destinationFile.absolutePath,
                        backupPath = backupFile.absolutePath,
                        destinationStatus = outcome.destinationReason,
                        backupError = outcome.backupReason,
                        summary = outcome.summary,
                        detectedAtEpochMs = clock(),
                    )
                }
            }
        }

        recoveryCorruptedFlow.value = newDiagnosticsMap
        recoveryDiagnosticsListFlow.value = newDiagnosticsList
        cleanStaleImportTempFiles(persisted)
        restoreResumableTransferStates(newDiagnosticsMap)
        store.notifyDiskStateChanged()
    }

    private fun cleanStaleImportTempFiles(persisted: List<LocalInstalledModel>) {
        val activePersistedNames = persisted.map { File(it.filePath).name }.toSet()
        runCatching {
            modelsDir.listFiles()?.forEach { child ->
                if (!child.isFile || !LocalModelIntegrity.isSafeManagedFilePath(child, modelsDir)) {
                    return@forEach
                }
                val name = child.name
                val lower = name.lowercase(Locale.ROOT)
                if (name.startsWith("custom-") && lower.endsWith(".litertlm.part")) {
                    val finalizedName = name.removeSuffix(".part")
                    if (finalizedName !in activePersistedNames) {
                        child.delete()
                    }
                }
            }
        }
    }

    private fun restoreResumableTransferStates(diagnostics: Map<String, CorruptedLocalModel>) {
        val paused = mutableMapOf<String, LocalModelTransferState>()
        curatedCatalog.forEach { spec ->
            val finalFile = File(modelsDir, spec.filename)
            val partFile = File(modelsDir, "${spec.filename}.part")
            val finalHealthy = finalFile.isFile &&
                spec.id !in diagnostics &&
                finalFile.length() == spec.sizeBytes &&
                LocalModelIntegrity.hasValidLiteRtLmHeader(finalFile)
            if (finalHealthy) {
                if (partFile.isFile) partFile.delete()
                return@forEach
            }
            if (partFile.isFile) {
                val len = partFile.length()
                if (len < LocalModelIntegrity.LITERTLM_HEADER_PREAMBLE_BYTES.toLong() || len > spec.sizeBytes) {
                    partFile.delete()
                    return@forEach
                }
                val hdr = ByteArray(64)
                val read = runCatching {
                    FileInputStream(partFile).use { it.read(hdr) }
                }.getOrDefault(0)
                if (LocalModelIntegrity.verifyHeaderBytes(hdr, read) is LocalModelFormatCheck.Invalid) {
                    partFile.delete()
                    return@forEach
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
            transfersFlow.update { current ->
                paused + current
            }
        }
    }

    override fun startDownload(spec: CuratedLocalModelSpec) {
        val hardware = hardwareProfile()
        val partFile = File(modelsDir, "${spec.filename}.part")
        val existingValidPartBytes = if (partFile.isFile &&
            partFile.length() in LocalModelIntegrity.LITERTLM_HEADER_PREAMBLE_BYTES.toLong()..spec.sizeBytes &&
            LocalModelIntegrity.hasValidLiteRtLmHeader(partFile)
        ) {
            partFile.length()
        } else {
            0L
        }
        val requiredStorageBytes = (spec.sizeBytes - existingValidPartBytes).coerceAtLeast(0L) +
            LocalModelDownloader.DISK_SAFETY_MARGIN_BYTES
        val eligibility = hardware.evaluateDownloadEligibility(
            spec = spec,
            requiredStorageBytes = requiredStorageBytes,
            allowLoopbackHttpForTesting = downloader.allowsLoopbackHttp,
        )
        if (!eligibility.isEligible) {
            transfersFlow.update { current ->
                current + (
                    spec.id to LocalModelTransferState(
                        modelId = spec.id,
                        displayName = spec.displayName,
                        status = LocalDownloadStatus.FAILED,
                        bytesDownloaded = existingValidPartBytes,
                        totalBytes = spec.sizeBytes,
                        errorMessage = eligibility.primaryReason
                            ?: "Download requirements are not met for ${spec.displayName}.",
                        canResume = existingValidPartBytes > 0L,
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
        startupRecoveryJob.join()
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
                    recoveryCorruptedFlow.update { it - spec.id }
                    recoveryDiagnosticsListFlow.update { list -> list.filterNot { it.modelId == spec.id } }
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
                // Do not delete corrupt destination eagerly here; promotePartFile keeps any valid
                // .bak intact during download and atomically replaces destination only after SHA-256 succeeds.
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

            val persistedPrevious = runCatching { store.getPersistedModels() }
                .getOrDefault(emptyList())
                .firstOrNull { it.id == spec.id }
                ?: buildCatalogInstalledModel(spec, destination, spec.sha256, spec.sizeBytes)

            when (
                val result = downloader.download(
                    url = spec.downloadUrl,
                    destinationFile = destination,
                    expectedSizeBytes = spec.sizeBytes,
                    expectedSha256 = spec.sha256,
                    previousModel = persistedPrevious,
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
                    recoveryCorruptedFlow.update { it - spec.id }
                    recoveryDiagnosticsListFlow.update { list -> list.filterNot { it.modelId == spec.id } }
                    store.upsertInstalledModel(installed)
                    store.notifyDiskStateChanged()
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
        startupRecoveryJob.join()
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
            filename = sanitizedBase,
        )
        if (!eligibility.isEligible) {
            return@withContext Result.failure(
                IllegalStateException(
                    eligibility.primaryReason ?: "Storage or format requirements are not met for importing local LiteRT-LM models.",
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

            downloader.promotePartFile(
                partFile = tempFile,
                destinationFile = finalFile,
                expectedSizeBytes = totalBytes,
                expectedSha256 = sha256Hex,
            )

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
            startupRecoveryJob.join()
            cancelDownloadAndAwait(modelId, discardPartial = true)
            mutexFor(modelId).withLock {
                if (inferenceEngine.loadedModelId == modelId) {
                    inferenceEngine.unloadModel()
                }
                val persisted = store.getPersistedModels().firstOrNull { it.id == modelId }
                if (persisted != null) {
                    val file = File(persisted.filePath)
                    if (LocalModelIntegrity.isSafeManagedFilePath(file, modelsDir)) {
                        runCatching { file.delete() }
                        runCatching { File("${file.absolutePath}.part").delete() }
                        runCatching { File("${file.absolutePath}.bak").delete() }
                        LocalModelRecovery.cleanTransientStagingFiles(file, modelsDir)
                    }
                }
                CuratedLocalModels.findById(modelId)?.let { spec ->
                    val specFile = File(modelsDir, spec.filename)
                    if (LocalModelIntegrity.isSafeManagedFilePath(specFile, modelsDir)) {
                        runCatching { specFile.delete() }
                        runCatching { File(modelsDir, "${spec.filename}.part").delete() }
                        runCatching { File(modelsDir, "${spec.filename}.bak").delete() }
                        LocalModelRecovery.cleanTransientStagingFiles(specFile, modelsDir)
                    }
                }
                runCatching {
                    File(
                        modelsDir,
                        ".litertlm_cache_${modelId.replace(Regex("[^a-zA-Z0-9_-]"), "_")}",
                    ).deleteRecursively()
                }
                recoveryCorruptedFlow.update { it - modelId }
                recoveryDiagnosticsListFlow.update { list -> list.filterNot { it.modelId == modelId } }
                store.removeInstalledModel(modelId)
                store.notifyDiskStateChanged()
                transfersFlow.update { it - modelId }
            }
        }
    }

    override suspend fun setRuntimeBackend(backend: LocalRuntimeBackend) {
        store.setRuntimeBackend(backend)
    }

    override suspend fun warmupModel(modelId: String?): Result<Unit> = withContext(ioDispatcher) {
        startupRecoveryJob.join()
        val installed = installedModels.first()
        val target = if (modelId != null) {
            installed.firstOrNull { it.id == modelId }
        } else {
            installed.firstOrNull()
        } ?: return@withContext Result.failure(
            IllegalStateException("No verified local .litertlm model is available to initialize."),
        )
        val backend = store.runtimeBackend.first()
        val runtimeEligibility = hardwareProfile().evaluateRuntimeEligibility(
            modelDisplayName = target.displayName,
            estimatedRamMb = target.estimatedRamMb,
            recommendedMinDeviceRamMb = target.recommendedMinDeviceRamMb,
            minAvailableRamMb = target.minAvailableRamMb,
            requestedBackend = backend,
        )
        if (!runtimeEligibility.isEligible) {
            return@withContext Result.failure(
                UnsupportedLocalRuntimeException(
                    runtimeEligibility.primaryReason
                        ?: "${target.displayName} cannot run on this device's hardware.",
                ),
            )
        }
        inferenceEngine.preloadModel(target, backend)
    }

    override suspend fun unloadActiveModel() {
        inferenceEngine.unloadModel()
    }

    override suspend fun clearAll() {
        withContext(ioDispatcher) {
            startupRecoveryJob.join()
            val activeIds = synchronized(stateLock) {
                activeDownloadJobs.keys.toList()
            }
            activeIds.forEach { id ->
                cancelDownloadAndAwait(id, discardPartial = true)
            }
            inferenceEngine.unloadModel()
            recoveryCorruptedFlow.value = emptyMap()
            recoveryDiagnosticsListFlow.value = emptyList()
            store.clear()
            store.notifyDiskStateChanged()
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
