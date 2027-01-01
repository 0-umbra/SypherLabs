package labs.sypher.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import labs.sypher.app.data.local.LiteRtLmLocalInferenceEngine
import labs.sypher.app.data.local.LocalModelDownloader
import labs.sypher.app.data.local.LocalModelIntegrity
import labs.sypher.app.domain.local.LocalInferenceEngineEvent
import labs.sypher.app.domain.local.LocalInferenceRunRequest
import labs.sypher.app.domain.model.GatewayChatMessage
import labs.sypher.app.domain.model.GatewayMessageRole
import labs.sypher.app.domain.model.LocalInstalledModel
import labs.sypher.app.domain.model.LocalModelSourceType
import labs.sypher.app.domain.model.LocalModelTrustState
import labs.sypher.app.domain.model.LocalPromptFormat
import labs.sypher.app.domain.model.LocalRuntimeBackend
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Android instrumentation smoke harness compiled in CI via `compileDebugAndroidTestKotlin` and
 * runnable on any physical `arm64-v8a` device or x86_64 emulator with LiteRT-LM native JNI libs.
 */
@RunWith(AndroidJUnit4::class)
class LiteRtLmAndroidSmokeTest {

    @Test
    fun androidRuntimeDetectsHardwareAndVerifiesPushedModelIfPresent() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = LiteRtLmLocalInferenceEngine(context)
        val profile = engine.hardwareProfile()
        assertTrue("Expected non-empty Android ABI list", profile.supportedAbis.isNotEmpty())

        val pushedFixture = listOf(
            File(context.filesDir, "local_models/test_lm.litertlm"),
            File("/data/local/tmp/test_lm.litertlm"),
        ).firstOrNull { it.isFile && LocalModelIntegrity.hasValidLiteRtLmHeader(it) }

        assumeTrue("No pushed test_lm.litertlm fixture on device; skipping native execution.", pushedFixture != null)
        val fixture = pushedFixture!!
        val model = LocalInstalledModel(
            id = "android-smoke-lm",
            displayName = "Android Smoke Fixture",
            filename = fixture.name,
            filePath = fixture.absolutePath,
            sizeBytes = fixture.length(),
            sha256 = LocalModelDownloader.computeSha256Hex(fixture),
            contextLengthTokens = 1024,
            estimatedRamMb = 1600,
            supportsGpu = false,
            promptFormat = LocalPromptFormat.CHAT_ML,
            sourceType = LocalModelSourceType.CUSTOM_IMPORT,
            installedAtEpochMs = 1L,
            trustState = LocalModelTrustState.UNVERIFIED_CUSTOM_IMPORT,
        )

        try {
            val events = withTimeout(60_000) {
                engine.streamChat(
                    LocalInferenceRunRequest(
                        model = model,
                        messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hello.")),
                        preferredBackend = LocalRuntimeBackend.CPU,
                        temperature = 0.0f,
                        maxOutputTokens = 16,
                    ),
                ).toList()
            }
            assertTrue(events.any { it is LocalInferenceEngineEvent.Completed })
        } finally {
            engine.unloadModel()
        }
    }
}
