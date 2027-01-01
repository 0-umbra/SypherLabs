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
import labs.sypher.app.domain.model.LocalInstalledModel
import labs.sypher.app.domain.model.LocalModelSourceType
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

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(Locale.ROOT, it) }

    @Test
    fun `downloader follows redirect without auth headers verifies sha256 and promotes atomically`() = runTest {
        val payload = ByteArray(4096) { (it % 251).toByte() }
        val expectedHash = sha256(payload)

        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", "/cdn/model.task"),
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

        val dest = File(tempFolder.root, "models/smol.task")
        val progressUpdates = mutableListOf<ModelDownloadProgress>()
        val result = downloader.download(
            url = server.url("/resolve/main/model.task").toString(),
            destinationFile = dest,
            expectedSizeBytes = payload.size.toLong(),
            expectedSha256 = expectedHash,
            onProgress = { progressUpdates += it },
        )

        assertTrue(result is ModelDownloadResult.Success)
        assertTrue(dest.isFile)
        assertFalse(File(dest.parentFile, "smol.task.part").exists())
        assertEquals(payload.size.toLong(), dest.length())
        assertEquals(expectedHash, (result as ModelDownloadResult.Success).sha256)
        assertTrue(progressUpdates.any { it.isVerifying })

        val req1 = server.takeRequest()
        val req2 = server.takeRequest()
        assertNull(req1.getHeader("Authorization"))
        assertNull(req1.getHeader("Cookie"))
        assertNull(req2.getHeader("Authorization"))
        assertNull(req2.getHeader("Cookie"))
        assertEquals("/cdn/model.task", req2.path)
    }

    @Test
    fun `downloader rejects sha256 mismatch and deletes corrupted part file`() = runTest {
        val payload = ByteArray(2048) { 0x42.toByte() }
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
        val dest = File(tempFolder.root, "models/corrupt.task")
        val result = downloader.download(
            url = server.url("/model.task").toString(),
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
        assertFalse(File(dest.parentFile, "corrupt.task.part").exists())
    }

    @Test
    fun `downloader resumes partial download via HTTP 206 Range header`() = runTest {
        val fullPayload = ByteArray(4096) { (it * 7 % 256).toByte() }
        val expectedHash = sha256(fullPayload)
        val firstHalf = fullPayload.copyOfRange(0, 1500)
        val secondHalf = fullPayload.copyOfRange(1500, fullPayload.size)

        val modelsDir = File(tempFolder.root, "models_resume").apply { mkdirs() }
        val dest = File(modelsDir, "resume.task")
        File(modelsDir, "resume.task.part").writeBytes(firstHalf)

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
            url = server.url("/resume.task").toString(),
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
        val dest = File(tempFolder.root, "models_sec/block.task")
        val validSha = "a".repeat(64)

        val cleartextRes = prodDownloader.download(
            url = "http://huggingface.co/model.task",
            destinationFile = dest,
            expectedSizeBytes = 2048L,
            expectedSha256 = validSha,
            onProgress = {},
        )
        assertTrue(cleartextRes is ModelDownloadResult.Failed)
        assertTrue((cleartextRes as ModelDownloadResult.Failed).message.contains("HTTPS"))

        // Redirect from HTTPS/loopback to unsafe metadata IP must also be rejected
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

        // HTML response rejected before writing payload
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

        // Insufficient disk space blocked cleanly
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
    fun `datastore local model store persists verifies disk existence and updates backend`() = runTest {
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ds: DataStore<Preferences> = PreferenceDataStoreFactory.create(
                scope = dsScope,
                produceFile = { tempFolder.newFile("local_models.preferences_pb") },
            )
            val store = DataStoreLocalModelStore(ds, verifyFilesExistOnDisk = true)

            val taskFile = File(tempFolder.root, "smollm.task").apply {
                writeBytes(ByteArray(2048) { 1 })
            }
            val model = LocalInstalledModel(
                id = "smollm-135m-instruct-q8",
                displayName = "SmolLM 135M Instruct",
                filename = "smollm.task",
                filePath = taskFile.absolutePath,
                sizeBytes = 2048L,
                sha256 = "a".repeat(64),
                contextLengthTokens = 1280,
                estimatedRamMb = 579,
                supportsGpu = false,
                promptFormat = LocalPromptFormat.CHAT_ML,
                sourceType = LocalModelSourceType.CURATED_DOWNLOAD,
                licenseLabel = "Apache-2.0",
                installedAtEpochMs = 1234L,
            )

            store.upsertInstalledModel(model)
            store.setRuntimeBackend(LocalRuntimeBackend.CPU)

            assertEquals(listOf(model), store.installedModels.first())
            assertEquals(LocalRuntimeBackend.CPU, store.runtimeBackend.first())

            // Deleting underlying file hides phantom entry automatically
            assertTrue(taskFile.delete())
            assertTrue(store.installedModels.first().isEmpty())

            store.clear()
            assertEquals(LocalRuntimeBackend.AUTO, store.runtimeBackend.first())
        } finally {
            dsScope.cancel()
        }
    }
}
