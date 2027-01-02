package labs.sypher.app.data.local

import labs.sypher.app.domain.model.CuratedLocalModelSpec
import labs.sypher.app.domain.model.LocalInstalledModel
import labs.sypher.app.domain.model.LocalModelSourceType
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

enum class PromotionStage {
    BEFORE_BACKUP_RENAME,
    AFTER_BACKUP_RENAME,
    AFTER_DESTINATION_PROMOTION,
    DURING_ROLLBACK_BEFORE_RESTORE,
}

internal class SimulatedProcessTerminationError(
    message: String = "Simulated process termination during model promotion.",
) : Error(message)

sealed interface BackupRecoveryOutcome {
    data object NoBackupPresent : BackupRecoveryOutcome
    data object HealthyDestinationDeletedStaleBackup : BackupRecoveryOutcome
    data object RestoredFromMissingDestination : BackupRecoveryOutcome
    data object RestoredOverCorruptDestination : BackupRecoveryOutcome
    data class Failed(
        val destinationReason: String,
        val backupReason: String,
        val summary: String,
    ) : BackupRecoveryOutcome
}

data class LocalModelRecoveryDiagnostic(
    val modelId: String,
    val modelDisplayName: String,
    val destinationPath: String,
    val backupPath: String,
    val destinationStatus: String,
    val backupError: String,
    val summary: String,
    val detectedAtEpochMs: Long,
)

object LocalModelRecovery {
    private const val IO_BUFFER_BYTES = 64 * 1024

    fun validateCandidateFile(
        candidate: File,
        managedDirectory: File? = null,
        expectedModel: LocalInstalledModel? = null,
        catalogSpec: CuratedLocalModelSpec? = null,
        expectedSizeBytes: Long = -1L,
        expectedSha256: String? = null,
        verifySha256: Boolean = true,
    ): Result<Unit> {
        if (managedDirectory != null && !LocalModelIntegrity.isSafeManagedFilePath(candidate, managedDirectory)) {
            return Result.failure(
                LocalModelIntegrityException(
                    "Model file \"${candidate.name}\" resolves outside managed local storage.",
                ),
            )
        }
        if (!candidate.isFile || candidate.length() <= LocalModelIntegrity.LITERTLM_HEADER_PREAMBLE_BYTES.toLong()) {
            return Result.failure(
                LocalModelIntegrityException(
                    "Model file \"${candidate.name}\" is missing or empty.",
                ),
            )
        }
        val formatCheck = LocalModelIntegrity.verifyFileFormat(candidate)
        if (formatCheck is LocalModelFormatCheck.Invalid) {
            return Result.failure(LocalModelIntegrityException(formatCheck.userMessage))
        }

        if (catalogSpec != null) {
            if (candidate.length() != catalogSpec.sizeBytes) {
                return Result.failure(
                    LocalModelIntegrityException(
                        "File \"${candidate.name}\" failed catalog size verification (expected ${catalogSpec.sizeBytes} bytes, found ${candidate.length()} bytes).",
                    ),
                )
            }
            if (verifySha256) {
                val actualHash = runCatching { LocalModelDownloader.computeSha256Hex(candidate) }.getOrElse { err ->
                    return Result.failure(
                        LocalModelIntegrityException(
                            "Unable to compute SHA-256 for \"${candidate.name}\": ${err.message}",
                            err,
                        ),
                    )
                }
                if (!actualHash.equals(catalogSpec.sha256, ignoreCase = true)) {
                    return Result.failure(
                        LocalModelIntegrityException(
                            "SHA-256 integrity verification failed for \"${candidate.name}\".",
                        ),
                    )
                }
            }
            return Result.success(Unit)
        }

        if (expectedModel != null) {
            return LocalModelIntegrity.verifyInstalledModelOnDisk(
                model = expectedModel.copy(filePath = candidate.absolutePath),
                verifySha256 = verifySha256,
                managedDirectory = managedDirectory,
            )
        }

        if (expectedSizeBytes > 0L && candidate.length() != expectedSizeBytes) {
            return Result.failure(
                LocalModelIntegrityException(
                    "File \"${candidate.name}\" failed size verification (expected $expectedSizeBytes bytes, found ${candidate.length()} bytes).",
                ),
            )
        }
        if (!expectedSha256.isNullOrBlank()) {
            if (!LocalModelIntegrity.isValidSha256Hex(expectedSha256)) {
                return Result.failure(
                    LocalModelIntegrityException("Expected SHA-256 digest for \"${candidate.name}\" is invalid."),
                )
            }
            if (verifySha256) {
                val actualHash = runCatching { LocalModelDownloader.computeSha256Hex(candidate) }.getOrElse { err ->
                    return Result.failure(
                        LocalModelIntegrityException(
                            "Unable to compute SHA-256 for \"${candidate.name}\": ${err.message}",
                            err,
                        ),
                    )
                }
                if (!actualHash.equals(expectedSha256.trim(), ignoreCase = true)) {
                    return Result.failure(
                        LocalModelIntegrityException(
                            "SHA-256 integrity verification failed for \"${candidate.name}\".",
                        ),
                    )
                }
            }
        }
        return Result.success(Unit)
    }

    fun recoverBackupForDestination(
        destinationFile: File,
        managedDirectory: File? = destinationFile.parentFile,
        expectedModel: LocalInstalledModel? = null,
        catalogSpec: CuratedLocalModelSpec? = null,
        expectedSizeBytes: Long = -1L,
        expectedSha256: String? = null,
        backupExpectedModel: LocalInstalledModel? = expectedModel,
        backupCatalogSpec: CuratedLocalModelSpec? = catalogSpec,
        backupExpectedSizeBytes: Long = expectedSizeBytes,
        backupExpectedSha256: String? = expectedSha256,
        verifySha256: Boolean = true,
    ): BackupRecoveryOutcome {
        val parentDir = destinationFile.parentFile
            ?: return BackupRecoveryOutcome.Failed(
                destinationReason = "Invalid model parent directory.",
                backupReason = "Invalid model parent directory.",
                summary = "Cannot recover \"${destinationFile.name}\": invalid local storage directory.",
            )

        if (managedDirectory != null && !LocalModelIntegrity.isSafeManagedFilePath(destinationFile, managedDirectory)) {
            return BackupRecoveryOutcome.Failed(
                destinationReason = "Destination resolves outside managed directory.",
                backupReason = "Skipped outside managed directory.",
                summary = "Refused recovery for \"${destinationFile.name}\" outside managed local storage.",
            )
        }

        val backupFile = File(parentDir, "${destinationFile.name}.bak")
        if (!backupFile.exists()) {
            cleanTransientStagingFiles(destinationFile, managedDirectory)
            return BackupRecoveryOutcome.NoBackupPresent
        }
        if (managedDirectory != null && !LocalModelIntegrity.isSafeManagedFilePath(backupFile, managedDirectory)) {
            return BackupRecoveryOutcome.Failed(
                destinationReason = "Backup symlink/path escapes managed directory.",
                backupReason = "Backup resolves outside managed directory.",
                summary = "Refused backup recovery for \"${backupFile.name}\" outside managed local storage.",
            )
        }
        if (!backupFile.isFile) {
            return BackupRecoveryOutcome.Failed(
                destinationReason = if (destinationFile.exists()) "Destination exists" else "Destination missing",
                backupReason = "Backup path \"${backupFile.name}\" is not a regular file.",
                summary = "Backup path \"${backupFile.name}\" is not a regular file; manual inspection required.",
            )
        }

        val destExists = destinationFile.exists()
        if (destExists) {
            val destCheck = validateCandidateFile(
                candidate = destinationFile,
                managedDirectory = managedDirectory,
                expectedModel = expectedModel,
                catalogSpec = catalogSpec,
                expectedSizeBytes = expectedSizeBytes,
                expectedSha256 = expectedSha256,
                verifySha256 = verifySha256,
            )
            if (destCheck.isSuccess) {
                runCatching { backupFile.delete() }
                cleanTransientStagingFiles(destinationFile, managedDirectory)
                return BackupRecoveryOutcome.HealthyDestinationDeletedStaleBackup
            }

            val destReason = destCheck.exceptionOrNull()?.message
                ?: "Destination file \"${destinationFile.name}\" failed integrity verification."
            val backupCheck = validateBackupCandidate(
                backupFile = backupFile,
                managedDirectory = managedDirectory,
                primaryModel = backupExpectedModel,
                primarySpec = backupCatalogSpec,
                primarySize = backupExpectedSizeBytes,
                primarySha = backupExpectedSha256,
                fallbackModel = expectedModel,
                fallbackSpec = catalogSpec,
                verifySha256 = verifySha256,
            )
            if (backupCheck.isSuccess) {
                return try {
                    restoreBackupFileAtomically(
                        backupFile = backupFile,
                        destinationFile = destinationFile,
                        replaceCorruptDestination = true,
                    )
                    cleanTransientStagingFiles(destinationFile, managedDirectory)
                    BackupRecoveryOutcome.RestoredOverCorruptDestination
                } catch (err: Throwable) {
                    val ioReason = err.message ?: err::class.java.simpleName
                    BackupRecoveryOutcome.Failed(
                        destinationReason = destReason,
                        backupReason = "Backup verified but restoration failed: $ioReason",
                        summary = "Model \"${destinationFile.name}\" is corrupted ($destReason) and restoring verified backup \"${backupFile.name}\" failed ($ioReason).",
                    )
                }
            }

            val backupReason = backupCheck.exceptionOrNull()?.message
                ?: "Backup file \"${backupFile.name}\" failed integrity verification."
            return BackupRecoveryOutcome.Failed(
                destinationReason = destReason,
                backupReason = backupReason,
                summary = "Model \"${destinationFile.name}\" is corrupted ($destReason) and backup \"${backupFile.name}\" also failed validation ($backupReason).",
            )
        }

        // Destination is missing while .bak exists -> validate backup before restoring.
        val missingDestReason = "Model file \"${destinationFile.name}\" is missing on disk."
        val backupCheck = validateBackupCandidate(
            backupFile = backupFile,
            managedDirectory = managedDirectory,
            primaryModel = backupExpectedModel,
            primarySpec = backupCatalogSpec,
            primarySize = backupExpectedSizeBytes,
            primarySha = backupExpectedSha256,
            fallbackModel = expectedModel,
            fallbackSpec = catalogSpec,
            verifySha256 = verifySha256,
        )
        if (backupCheck.isSuccess) {
            return try {
                restoreBackupFileAtomically(
                    backupFile = backupFile,
                    destinationFile = destinationFile,
                    replaceCorruptDestination = false,
                )
                cleanTransientStagingFiles(destinationFile, managedDirectory)
                BackupRecoveryOutcome.RestoredFromMissingDestination
            } catch (err: Throwable) {
                val ioReason = err.message ?: err::class.java.simpleName
                BackupRecoveryOutcome.Failed(
                    destinationReason = missingDestReason,
                    backupReason = "Backup verified but restoration failed: $ioReason",
                    summary = "Model \"${destinationFile.name}\" was missing and restoring verified backup \"${backupFile.name}\" failed ($ioReason).",
                )
            }
        }

        val backupReason = backupCheck.exceptionOrNull()?.message
            ?: "Backup file \"${backupFile.name}\" failed integrity verification."
        return BackupRecoveryOutcome.Failed(
            destinationReason = missingDestReason,
            backupReason = backupReason,
            summary = "Model \"${destinationFile.name}\" is missing and backup \"${backupFile.name}\" failed validation ($backupReason).",
        )
    }

    private fun validateBackupCandidate(
        backupFile: File,
        managedDirectory: File?,
        primaryModel: LocalInstalledModel?,
        primarySpec: CuratedLocalModelSpec?,
        primarySize: Long,
        primarySha: String?,
        fallbackModel: LocalInstalledModel?,
        fallbackSpec: CuratedLocalModelSpec?,
        verifySha256: Boolean,
    ): Result<Unit> {
        val primary = validateCandidateFile(
            candidate = backupFile,
            managedDirectory = managedDirectory,
            expectedModel = primaryModel,
            catalogSpec = primarySpec,
            expectedSizeBytes = primarySize,
            expectedSha256 = primarySha,
            verifySha256 = verifySha256,
        )
        if (primary.isSuccess) return primary

        val backupExpectedDiffersFromPrimary =
            (fallbackModel != null && fallbackModel != primaryModel) ||
                (fallbackSpec != null && fallbackSpec != primarySpec)
        if (backupExpectedDiffersFromPrimary) {
            val secondary = validateCandidateFile(
                candidate = backupFile,
                managedDirectory = managedDirectory,
                expectedModel = fallbackModel,
                catalogSpec = fallbackSpec,
                verifySha256 = verifySha256,
            )
            if (secondary.isSuccess) return secondary
        }

        // If a curated model persisted record exists with older non-custom metadata, still enforce
        // strict expected model validation when primaryModel has CUSTOM_IMPORT or matching catalogSpec.
        if (primarySpec != null &&
            primaryModel != null &&
            primaryModel.sourceType != LocalModelSourceType.CUSTOM_IMPORT &&
            !primaryModel.sha256.equals(primarySpec.sha256, ignoreCase = true)
        ) {
            val olderCustomCheck = validateCandidateFile(
                candidate = backupFile,
                managedDirectory = managedDirectory,
                expectedSizeBytes = primaryModel.sizeBytes,
                expectedSha256 = primaryModel.sha256,
                verifySha256 = verifySha256,
            )
            if (olderCustomCheck.isSuccess) return olderCustomCheck
        }

        return primary
    }

    internal fun restoreBackupFileAtomically(
        backupFile: File,
        destinationFile: File,
        replaceCorruptDestination: Boolean,
    ) {
        if (!backupFile.isFile) {
            throw IOException("Backup file \"${backupFile.name}\" does not exist.")
        }
        val parentDir = destinationFile.parentFile
            ?: throw IOException("Invalid destination parent directory.")
        val corruptTmp = File(parentDir, "${destinationFile.name}.corrupt-tmp")

        if (destinationFile.exists()) {
            if (!replaceCorruptDestination) {
                throw IOException("Refused to overwrite existing destination \"${destinationFile.name}\".")
            }
            if (backupFile.renameTo(destinationFile)) {
                return
            }
            if (corruptTmp.exists()) corruptTmp.delete()
            if (!destinationFile.renameTo(corruptTmp)) {
                if (!destinationFile.delete()) {
                    throw IOException("Unable to clear corrupt model file \"${destinationFile.name}\" before backup restore.")
                }
            }
        }

        try {
            if (backupFile.renameTo(destinationFile)) {
                runCatching { corruptTmp.delete() }
                return
            }
            val staging = File(parentDir, "${destinationFile.name}.promoting")
            if (staging.exists()) staging.delete()
            FileInputStream(backupFile).use { input ->
                FileOutputStream(staging, false).use { output ->
                    input.copyTo(output, IO_BUFFER_BYTES)
                    output.fd.sync()
                }
            }
            if (!staging.renameTo(destinationFile)) {
                staging.delete()
                throw IOException("Unable to finalize restored backup at \"${destinationFile.name}\".")
            }
            val formatCheck = LocalModelIntegrity.verifyFileFormat(destinationFile)
            if (formatCheck is LocalModelFormatCheck.Invalid) {
                destinationFile.delete()
                throw IOException("Restored backup failed format verification: ${formatCheck.userMessage}")
            }
            runCatching { backupFile.delete() }
            runCatching { corruptTmp.delete() }
        } catch (err: Throwable) {
            if (err is SimulatedProcessTerminationError) throw err
            if (!destinationFile.exists() && corruptTmp.exists() && !backupFile.exists()) {
                runCatching { corruptTmp.renameTo(destinationFile) }
            }
            throw err
        }
    }

    internal fun cleanTransientStagingFiles(destinationFile: File, managedDirectory: File?) {
        val parentDir = destinationFile.parentFile ?: return
        listOf(
            File(parentDir, "${destinationFile.name}.promoting"),
            File(parentDir, "${destinationFile.name}.corrupt-tmp"),
        ).forEach { staging ->
            if (staging.isFile &&
                (managedDirectory == null || LocalModelIntegrity.isSafeManagedFilePath(staging, managedDirectory))
            ) {
                runCatching { staging.delete() }
            }
        }
    }
}
