package labs.sypher.app.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import labs.sypher.app.domain.model.CuratedLocalModels
import labs.sypher.app.domain.model.LocalInstalledModel
import labs.sypher.app.domain.model.LocalModelSourceType
import labs.sypher.app.domain.model.LocalModelTrustState
import labs.sypher.app.domain.model.LocalPromptFormat
import labs.sypher.app.domain.model.LocalRuntimeBackend
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.Locale

class LocalModelDownloaderAndStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun createLiteRtLmPayload(size: Int, fillSeed: Int = 1): ByteArray =
        ByteArray(size) { idx -> ((idx * fillSeed + 7) % 251).toByte() }.also { bytes ->
            val prefix = LocalModelIntegrity.buildValidHeaderPrefix()
            System.arraycopy(prefix, 0, bytes, 0, minOf(prefix.size, bytes.size))
        }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(Locale.ROOT, it) }

    @Test
    fun `downloader follows redirect without auth headers verifies sha256 and LITERTLM header and promotes atomically`() = runTest {
        val payload = createLiteRtLmPayload(4096)
        val expectedHash = sha256(payload)

        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", "/cdn/model.litertlm"),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/octet-stream")
                .setBody(Buffer().write(payload)),
        )

        val downloader = LocalModelDownloader(
            baseClient = OkHttpClient(),
            allowLoopbackHttpForTesting = true,
            diskSpaceProvider = { 500L * 1024L * 1024L },
        )

        val dest = File(tempFolder.root, "models/qwen3.litertlm")
        val progressUpdates = mutableListOf<ModelDownloadProgress>()
        val result = downloader.download(
            url = server.url("/resolve/main/model.litertlm").toString(),
            destinationFile = dest,
            expectedSizeBytes = payload.size.toLong(),
            expectedSha256 = expectedHash,
            onProgress = { progressUpdates += it },
        )

        assertTrue(result is ModelDownloadResult.Success)
        assertTrue(dest.isFile)
        assertFalse(File(dest.parentFile, "qwen3.litertlm.part").exists())
        assertEquals(payload.size.toLong(), dest.length())
        assertEquals(expectedHash, (result as ModelDownloadResult.Success).sha256)
        assertTrue(progressUpdates.any { it.isVerifying })

        val req1 = server.takeRequest()
        val req2 = server.takeRequest()
        assertNull(req1.getHeader("Authorization"))
        assertNull(req1.getHeader("Cookie"))
        assertNull(req2.getHeader("Authorization"))
        assertNull(req2.getHeader("Cookie"))
        assertEquals("/cdn/model.litertlm", req2.path)
    }

    @Test
    fun `downloader rejects sha256 mismatch and deletes corrupted part file`() = runTest {
        val payload = createLiteRtLmPayload(2048, fillSeed = 3)
        val wrongHash = "0".repeat(64)

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(payload)),
        )

        val downloader = LocalModelDownloader(
            baseClient = OkHttpClient(),
            allowLoopbackHttpForTesting = true,
            diskSpaceProvider = { 500L * 1024L * 1024L },
        )
        val dest = File(tempFolder.root, "models/corrupt.litertlm")
        val result = downloader.download(
            url = server.url("/model.litertlm").toString(),
            destinationFile = dest,
            expectedSizeBytes = payload.size.toLong(),
            expectedSha256 = wrongHash,
            onProgress = {},
        )

        assertTrue(result is ModelDownloadResult.Failed)
        val failed = result as ModelDownloadResult.Failed
        assertFalse(failed.partialRetained)
        assertTrue(failed.message.contains("SHA-256"))
        assertFalse(dest.exists())
        assertFalse(File(dest.parentFile, "corrupt.litertlm.part").exists())
    }

    @Test
    fun `downloader rejects legacy mediapipe zip and raw tflite headers even when sha256 matches`() = runTest {
        val zipPayload = ByteArray(2048) { 0x11.toByte() }.apply {
            this[0] = 'P'.code.toByte()
            this[1] = 'K'.code.toByte()
            this[2] = 0x03
            this[3] = 0x04
        }
        val tflitePayload = ByteArray(2048) { 0x22.toByte() }.apply {
            this[4] = 'T'.code.toByte()
            this[5] = 'F'.code.toByte()
            this[6] = 'L'.code.toByte()
            this[7] = '3'.code.toByte()
        }

        val downloader = LocalModelDownloader(
            baseClient = OkHttpClient(),
            allowLoopbackHttpForTesting = true,
            diskSpaceProvider = { 500L * 1024L * 1024L },
        )

        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(zipPayload)))
        val zipDest = File(tempFolder.root, "models/legacy.litertlm")
        val zipResult = downloader.download(
            url = server.url("/legacy.litertlm").toString(),
            destinationFile = zipDest,
            expectedSizeBytes = zipPayload.size.toLong(),
            expectedSha256 = sha256(zipPayload),
            onProgress = {},
        )
        assertTrue(zipResult is ModelDownloadResult.Failed)
        assertTrue((zipResult as ModelDownloadResult.Failed).message.contains(".task"))
        assertFalse(zipDest.exists())

        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(tflitePayload)))
        val tfliteDest = File(tempFolder.root, "models/raw.litertlm")
        val tfliteResult = downloader.download(
            url = server.url("/raw.litertlm").toString(),
            destinationFile = tfliteDest,
            expectedSizeBytes = tflitePayload.size.toLong(),
            expectedSha256 = sha256(tflitePayload),
            onProgress = {},
        )
        assertTrue(tfliteResult is ModelDownloadResult.Failed)
        assertTrue((tfliteResult as ModelDownloadResult.Failed).message.contains(".tflite"))
        assertFalse(tfliteDest.exists())
    }

    @Test
    fun `downloader resumes partial download via HTTP 206 Range header`() = runTest {
        val fullPayload = createLiteRtLmPayload(4096, fillSeed = 7)
        val expectedHash = sha256(fullPayload)
        val firstHalf = fullPayload.copyOfRange(0, 1500)
        val secondHalf = fullPayload.copyOfRange(1500, fullPayload.size)

        val modelsDir = File(tempFolder.root, "models_resume").apply { mkdirs() }
        val dest = File(modelsDir, "resume.litertlm")
        File(modelsDir, "resume.litertlm.part").writeBytes(firstHalf)

        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 1500-${fullPayload.size - 1}/${fullPayload.size}")
                .setBody(Buffer().write(secondHalf)),
        )

        val downloader = LocalModelDownloader(
            baseClient = OkHttpClient(),
            allowLoopbackHttpForTesting = true,
            diskSpaceProvider = { 500L * 1024L * 1024L },
        )
        val result = downloader.download(
            url = server.url("/resume.litertlm").toString(),
            destinationFile = dest,
            expectedSizeBytes = fullPayload.size.toLong(),
            expectedSha256 = expectedHash,
            onProgress = {},
        )

        assertTrue(result is ModelDownloadResult.Success)
        assertTrue(dest.readBytes().contentEquals(fullPayload))
        val req = server.takeRequest()
        assertEquals("bytes=1500-", req.getHeader("Range"))
    }

    @Test
    fun `downloader blocks cleartext non-loopback urls html error responses and low disk space`() = runTest {
        val prodDownloader = LocalModelDownloader(
            baseClient = OkHttpClient(),
            allowLoopbackHttpForTesting = false,
            diskSpaceProvider = { 500L * 1024L * 1024L },
        )
        val dest = File(tempFolder.root, "models_sec/block.litertlm")
        val validSha = "a".repeat(64)

        val cleartextRes = prodDownloader.download(
            url = "http://huggingface.co/model.litertlm",
            destinationFile = dest,
            expectedSizeBytes = 2048L,
            expectedSha256 = validSha,
            onProgress = {},
        )
        assertTrue(cleartextRes is ModelDownloadResult.Failed)
        assertTrue((cleartextRes as ModelDownloadResult.Failed).message.contains("HTTPS"))

        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", "http://169.254.169.254/latest/meta-data"),
        )
        val testDownloader = LocalModelDownloader(
            baseClient = OkHttpClient(),
            allowLoopbackHttpForTesting = true,
            diskSpaceProvider = { 500L * 1024L * 1024L },
        )
        val ssrfRes = testDownloader.download(
            url = server.url("/start").toString(),
            destinationFile = dest,
            expectedSizeBytes = 2048L,
            expectedSha256 = validSha,
            onProgress = {},
        )
        assertTrue(ssrfRes is ModelDownloadResult.Failed)

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/html; charset=utf-8")
                .setBody("<html>Sign in</html>"),
        )
        val htmlRes = testDownloader.download(
            url = server.url("/html").toString(),
            destinationFile = dest,
            expectedSizeBytes = 2048L,
            expectedSha256 = validSha,
            onProgress = {},
        )
        assertTrue(htmlRes is ModelDownloadResult.Failed)
        assertTrue((htmlRes as ModelDownloadResult.Failed).message.contains("HTML"))

        val lowDiskDownloader = LocalModelDownloader(
            baseClient = OkHttpClient(),
            allowLoopbackHttpForTesting = true,
            diskSpaceProvider = { 10L * 1024L * 1024L },
        )
        val diskRes = lowDiskDownloader.download(
            url = server.url("/big").toString(),
            destinationFile = dest,
            expectedSizeBytes = 100L * 1024L * 1024L,
            expectedSha256 = validSha,
            onProgress = {},
        )
        assertTrue(diskRes is ModelDownloadResult.Failed)
        assertTrue((diskRes as ModelDownloadResult.Failed).message.contains("storage space"))
    }

    @Test
    fun `datastore local model store validates LITERTLM header enforces trust state and hides missing or stale records`() = runTest {
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ds: DataStore<Preferences> = PreferenceDataStoreFactory.create(
                scope = dsScope,
                produceFile = { tempFolder.newFile("local_models.preferences_pb") },
            )
            val store = DataStoreLocalModelStore(ds, verifyFilesExistOnDisk = true)

            val spec = CuratedLocalModels.QWEN3_0_6B_INT4
            // Custom import with valid LITERTLM header
            val customPayload = createLiteRtLmPayload(2048)
            val customFile = File(tempFolder.root, "custom_qwen.litertlm").apply {
                writeBytes(customPayload)
            }
            val customModel = LocalInstalledModel(
                id = "custom-1",
                displayName = "Custom Qwen",
                filename = "custom_qwen.litertlm",
                filePath = customFile.absolutePath,
                sizeBytes = customPayload.size.toLong(),
                sha256 = sha256(customPayload),
                contextLengthTokens = 4096,
                estimatedRamMb = 2123,
                supportsGpu = false,
                promptFormat = LocalPromptFormat.CHAT_ML,
                sourceType = LocalModelSourceType.CUSTOM_IMPORT,
                licenseLabel = "Custom .litertlm (Unverified)",
                installedAtEpochMs = 1234L,
                trustState = LocalModelTrustState.VERIFIED_CATALOG, // must be forced to UNVERIFIED_CUSTOM_IMPORT on read
            )

            // Legacy .task ZIP entry must be filtered out on read
            val legacyZipFile = File(tempFolder.root, "legacy.task").apply {
                writeBytes(byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4, 5, 6, 7, 8, 9, 10))
            }
            val legacyModel = LocalInstalledModel(
                id = "legacy-task",
                displayName = "Legacy",
                filename = "legacy.task",
                filePath = legacyZipFile.absolutePath,
                sizeBytes = legacyZipFile.length(),
                sha256 = "b".repeat(64),
                contextLengthTokens = 1280,
                estimatedRamMb = 500,
                supportsGpu = false,
                promptFormat = LocalPromptFormat.CHAT_ML,
                sourceType = LocalModelSourceType.CUSTOM_IMPORT,
                installedAtEpochMs = 1L,
            )

            // Mismatched catalog size must be rejected
            val badCatalogFile = File(tempFolder.root, spec.filename).apply {
                writeBytes(createLiteRtLmPayload(1024))
            }
            val badCatalogModel = LocalInstalledModel(
                id = spec.id,
                displayName = spec.displayName,
                filename = spec.filename,
                filePath = badCatalogFile.absolutePath,
                sizeBytes = 1024L,
                sha256 = spec.sha256,
                contextLengthTokens = spec.contextLengthTokens,
                estimatedRamMb = spec.estimatedRamMb,
                supportsGpu = true,
                promptFormat = LocalPromptFormat.CHAT_ML,
                sourceType = LocalModelSourceType.CURATED_DOWNLOAD,
                installedAtEpochMs = 2L,
            )

            store.upsertInstalledModel(legacyModel)
            store.upsertInstalledModel(badCatalogModel)
            store.upsertInstalledModel(customModel)
            store.setRuntimeBackend(LocalRuntimeBackend.CPU)

            val loaded = store.installedModels.first()
            assertEquals(1, loaded.size)
            assertEquals("custom-1", loaded.single().id)
            assertEquals(LocalModelTrustState.UNVERIFIED_CUSTOM_IMPORT, loaded.single().trustState)
            assertEquals(LocalRuntimeBackend.CPU, store.runtimeBackend.first())

            assertTrue(customFile.delete())
            assertTrue(store.installedModels.first().isEmpty())
            val corrupted = store.corruptedModels.first()
            assertEquals(3, corrupted.size)
            assertTrue(corrupted.any { it.model.id == "custom-1" })
            assertEquals(3, store.getPersistedModels().size)

            store.clear()
            assertEquals(LocalRuntimeBackend.AUTO, store.runtimeBackend.first())
            assertTrue(store.corruptedModels.first().isEmpty())
        } finally {
            dsScope.cancel()
        }
    }

    @Test
    fun `LocalModelIntegrity validates 32 byte LiteRT LM container preamble bounds and semver comparison`() {
        val valid = createLiteRtLmPayload(4096)
        assertTrue(
            LocalModelIntegrity.verifyHeaderBytes(
                header = valid,
                length = valid.size,
                totalSizeBytes = valid.size.toLong(),
            ) is LocalModelFormatCheck.ValidLiteRtLm,
        )

        val badVersion = valid.copyOf().apply {
            this[8] = 2 // major_version = 2
        }
        val badVerResult = LocalModelIntegrity.verifyHeaderBytes(
            header = badVersion,
            length = badVersion.size,
            totalSizeBytes = badVersion.size.toLong(),
        )
        assertTrue(badVerResult is LocalModelFormatCheck.Invalid)
        assertTrue((badVerResult as LocalModelFormatCheck.Invalid).userMessage.contains("major version"))

        val badHeaderEnd = LocalModelIntegrity.buildValidHeaderPrefix(
            headerEndOffset = 20_000L, // > 16384 max bound
        ) + ByteArray(4096 - LocalModelIntegrity.LITERTLM_HEADER_PREAMBLE_BYTES)
        assertTrue(
            LocalModelIntegrity.verifyHeaderBytes(
                header = badHeaderEnd,
                length = badHeaderEnd.size,
                totalSizeBytes = 4096L,
            ) is LocalModelFormatCheck.Invalid,
        )

        val truncatedHeader = LocalModelIntegrity.buildValidHeaderPrefix(
            headerEndOffset = 512L,
        ) + ByteArray(200) // file length < headerEndOffset
        assertTrue(
            LocalModelIntegrity.verifyHeaderBytes(
                header = truncatedHeader,
                length = truncatedHeader.size,
                totalSizeBytes = truncatedHeader.size.toLong(),
            ) is LocalModelFormatCheck.Invalid,
        )

        assertTrue(LocalModelIntegrity.compareSemver("0.21.0", "0.19.0") > 0)
        assertEquals(0, LocalModelIntegrity.compareSemver("0.21", "0.21.0"))
        assertTrue(LocalModelIntegrity.compareSemver("0.21.0", "0.22.0") < 0)
    }

    @Test
    fun `downloader discards corrupted part before resuming and rejects mismatched HTTP 206 Content Range`() = runTest {
        val validPayload = createLiteRtLmPayload(4096, fillSeed = 11)
        val expectedHash = sha256(validPayload)

        val modelsDir = File(tempFolder.root, "models_corrupt_part").apply { mkdirs() }
        val dest = File(modelsDir, "recover.litertlm")
        // Write bogus HTML .part file -> downloader must delete stale .part and restart from byte 0
        File(modelsDir, "recover.litertlm.part").writeText("<html>corrupted partial</html>")

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Length", validPayload.size.toString())
                .setBody(Buffer().write(validPayload)),
        )

        val downloader = LocalModelDownloader(
            baseClient = OkHttpClient(),
            allowLoopbackHttpForTesting = true,
            diskSpaceProvider = { 500L * 1024L * 1024L },
        )
        val recoverResult = downloader.download(
            url = server.url("/recover.litertlm").toString(),
            destinationFile = dest,
            expectedSizeBytes = validPayload.size.toLong(),
            expectedSha256 = expectedHash,
            onProgress = {},
        )
        assertTrue("Expected recovery download success, got $recoverResult", recoverResult is ModelDownloadResult.Success)
        val req1 = server.takeRequest()
        assertNull("Corrupted .part should trigger clean GET without Range header", req1.getHeader("Range"))

        // Now test mismatched HTTP 206 Content-Range start offset rejection
        val modelsDir2 = File(tempFolder.root, "models_bad_range").apply { mkdirs() }
        val dest2 = File(modelsDir2, "bad_range.litertlm")
        File(modelsDir2, "bad_range.litertlm.part").writeBytes(validPayload.copyOfRange(0, 1024))
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 0-${validPayload.size - 1}/${validPayload.size}")
                .setBody(Buffer().write(validPayload)),
        )
        val badRangeResult = downloader.download(
            url = server.url("/bad-range.litertlm").toString(),
            destinationFile = dest2,
            expectedSizeBytes = validPayload.size.toLong(),
            expectedSha256 = expectedHash,
            onProgress = {},
        )
        assertTrue(badRangeResult is ModelDownloadResult.Failed)
        assertTrue((badRangeResult as ModelDownloadResult.Failed).message.contains("Content-Range"))
    }

    @Test
    fun `promotePartFile preserves valid pre-existing backup rolls back on error and surfaces dual corruption`() {
        val downloader = LocalModelDownloader()

        // 1a. Pre-existing valid .bak with missing destination must NEVER be deleted when promotion rejects invalid part
        val dir1 = File(tempFolder.root, "promote_preserve_bak").apply { mkdirs() }
        val v1Bytes = createLiteRtLmPayload(2048, fillSeed = 5)
        val v2Bytes = createLiteRtLmPayload(4096, fillSeed = 9)
        val dest1 = File(dir1, "model.litertlm")
        val bak1 = File(dir1, "model.litertlm.bak").apply { writeBytes(v1Bytes) }
        val badPart1 = File(dir1, "model.litertlm.part").apply { writeBytes(v2Bytes) }

        val rejectedBadHash = runCatching {
            downloader.promotePartFile(
                partFile = badPart1,
                destinationFile = dest1,
                expectedSizeBytes = v2Bytes.size.toLong(),
                expectedSha256 = "f".repeat(64), // mismatch -> must refuse before touching .bak
            )
        }
        assertTrue(rejectedBadHash.isFailure)
        assertTrue("Pre-existing valid .bak must survive rejected promotion", bak1.readBytes().contentEquals(v1Bytes))
        assertFalse(dest1.exists())

        // 1b. Pre-existing valid .bak with missing destination succeeds cleanly once verified part promotes
        val okPromote = runCatching {
            downloader.promotePartFile(
                partFile = badPart1,
                destinationFile = dest1,
                expectedSizeBytes = v2Bytes.size.toLong(),
                expectedSha256 = sha256(v2Bytes),
            )
        }
        assertTrue(okPromote.isSuccess)
        assertTrue(dest1.readBytes().contentEquals(v2Bytes))
        assertFalse(bak1.exists())

        // 2. Synchronous in-process rollback restores backup when promotion throws after backup rename
        val dir2 = File(tempFolder.root, "promote_sync_rollback").apply { mkdirs() }
        val dest2 = File(dir2, "model.litertlm").apply { writeBytes(v1Bytes) }
        val bak2 = File(dir2, "model.litertlm.bak")
        val part2 = File(dir2, "model.litertlm.part").apply { writeBytes(v2Bytes) }

        val failedPromote = runCatching {
            downloader.promotePartFile(
                partFile = part2,
                destinationFile = dest2,
                expectedSizeBytes = v2Bytes.size.toLong(),
                expectedSha256 = sha256(v2Bytes),
            ) { stage ->
                if (stage == PromotionStage.AFTER_BACKUP_RENAME) {
                    throw java.io.IOException("Simulated promotion write error")
                }
            }
        }
        assertTrue(failedPromote.isFailure)
        assertTrue("Rollback must restore original v1 destination", dest2.readBytes().contentEquals(v1Bytes))
        assertFalse(bak2.exists())

        // 2b. Synchronous error BEFORE backup rename must never delete existing destination
        val preRenameFail = runCatching {
            downloader.promotePartFile(
                partFile = part2,
                destinationFile = dest2,
                expectedSizeBytes = v2Bytes.size.toLong(),
                expectedSha256 = sha256(v2Bytes),
            ) { stage ->
                if (stage == PromotionStage.BEFORE_BACKUP_RENAME) {
                    throw java.io.IOException("Simulated pre-rename error")
                }
            }
        }
        assertTrue(preRenameFail.isFailure)
        assertTrue("Pre-rename error must leave v1 destination intact", dest2.readBytes().contentEquals(v1Bytes))
        assertFalse(bak2.exists())

        // 3. Corrupt destination + corrupt backup -> recoverBackupForDestination fails with diagnostics and never overwrites
        val dir3 = File(tempFolder.root, "recover_both_corrupt").apply { mkdirs() }
        val dest3 = File(dir3, "model.litertlm").apply { writeBytes(ByteArray(256) { 0x01 }) }
        val bak3 = File(dir3, "model.litertlm.bak").apply { writeBytes(ByteArray(256) { 0x02 }) }
        val outcome = LocalModelRecovery.recoverBackupForDestination(
            destinationFile = dest3,
            managedDirectory = dir3,
            expectedSizeBytes = v1Bytes.size.toLong(),
            expectedSha256 = sha256(v1Bytes),
            verifySha256 = true,
        )
        assertTrue(outcome is BackupRecoveryOutcome.Failed)
        val failure = outcome as BackupRecoveryOutcome.Failed
        assertTrue(failure.summary.contains("corrupted", ignoreCase = true))
        assertTrue(dest3.readBytes().contentEquals(ByteArray(256) { 0x01 }))
        assertTrue(bak3.readBytes().contentEquals(ByteArray(256) { 0x02 }))
    }

    @Test
    fun `notifyDiskStateChanged re-validates files on foreground return without losing persisted records`() = runTest {
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ds: DataStore<Preferences> = PreferenceDataStoreFactory.create(
                scope = dsScope,
                produceFile = { tempFolder.newFile("refresh_hw.preferences_pb") },
            )
            val store = DataStoreLocalModelStore(ds, verifyFilesExistOnDisk = true)
            val payload = createLiteRtLmPayload(2048)
            val file = File(tempFolder.root, "resume_check.litertlm").apply { writeBytes(payload) }
            val model = LocalInstalledModel(
                id = "custom-resume",
                displayName = "Resume Model",
                filename = "resume_check.litertlm",
                filePath = file.absolutePath,
                sizeBytes = payload.size.toLong(),
                sha256 = sha256(payload),
                contextLengthTokens = 4096,
                estimatedRamMb = 2123,
                supportsGpu = false,
                promptFormat = LocalPromptFormat.CHAT_ML,
                sourceType = LocalModelSourceType.CUSTOM_IMPORT,
                installedAtEpochMs = 1L,
            )
            store.upsertInstalledModel(model)
            assertEquals(1, store.installedModels.first().size)

            // Simulate user deleting file in external file manager while backgrounded, then returning to foreground
            assertTrue(file.delete())
            store.notifyDiskStateChanged()
            assertTrue(store.installedModels.first().isEmpty())
            assertEquals(1, store.corruptedModels.first().size)
        } finally {
            dsScope.cancel()
        }
    }
}
