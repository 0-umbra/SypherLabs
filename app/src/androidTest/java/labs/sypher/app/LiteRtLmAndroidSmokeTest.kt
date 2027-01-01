package labs.sypher.app

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Real Android instrumentation test suite exercising `litertlm-android:0.21.0` (`liblitertlm_jni.so`)
 * on a 64-bit (`arm64-v8a` / `x86_64`) Android device or emulator against `test_lm.litertlm`.
 *
 * When `sypher_litertlm_smoke_required=true` is passed in instrumentation arguments (as enforced
 * by the Android Emulator CI job), a missing or invalid `test_lm.litertlm` fixture fails hard
 * instead of silently skipping.
 */
@RunWith(AndroidJUnit4::class)
class LiteRtLmAndroidSmokeTest {

    private fun isSmokeRequired(): Boolean =
        InstrumentationRegistry.getArguments()
            .getString(ARG_SMOKE_REQUIRED)
            ?.equals("true", ignoreCase = true) == true

    private fun resolveSmokeModelOrFailOrAssume(context: Context): File? {
        val candidates = listOfNotNull(
            File(context.filesDir, "local_models/test_lm.litertlm"),
            context.getExternalFilesDir(null)?.let { File(it, "local_models/test_lm.litertlm") },
            File("/data/local/tmp/test_lm.litertlm"),
        )
        val validFixture = candidates.firstOrNull { candidate ->
            candidate.isFile &&
                candidate.length() > 8L &&
                LocalModelIntegrity.hasValidLiteRtLmHeader(candidate)
        }
        if (validFixture == null) {
            val details = candidates.joinToString {
                "${it.absolutePath}(exists=${it.exists()},len=${it.length()})"
            }
            if (isSmokeRequired()) {
                throw AssertionError(
                    "Required Android LiteRT-LM fixture test_lm.litertlm missing or invalid. Checked: $details",
                )
            }
            assumeTrue(
                "No staged test_lm.litertlm fixture on local device; skipping Android runtime test. Checked: $details",
                false,
            )
            return null
        }
        return validFixture
    }

    private fun buildFixtureModel(fixture: File): LocalInstalledModel =
        LocalInstalledModel(
            id = "android-smoke-lm",
            displayName = "Android Smoke Fixture",
            filename = fixture.name,
            filePath = fixture.absolutePath,
            sizeBytes = fixture.length(),
            sha256 = LocalModelDownloader.computeSha256Hex(fixture),
            contextLengthTokens = 1024,
            estimatedRamMb = 1600,
            recommendedMinDeviceRamMb = 3584,
            minAvailableRamMb = 512,
            supportsGpu = false,
            promptFormat = LocalPromptFormat.CHAT_ML,
            sourceType = LocalModelSourceType.CUSTOM_IMPORT,
            licenseLabel = "Apache-2.0 · Smoke Fixture",
            installedAtEpochMs = 1L,
            trustState = LocalModelTrustState.UNVERIFIED_CUSTOM_IMPORT,
        )

    @Test
    fun directAndroidEngineAndConversationGeneratesNonBlankResponse() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fixture = resolveSmokeModelOrFailOrAssume(context) ?: return@runBlocking

        val engine = Engine(
            EngineConfig(
                modelPath = fixture.absolutePath,
                backend = Backend.CPU(),
                maxNumTokens = 512,
                cacheDir = ":nocache",
            ),
        )
        withTimeout(90_000) {
            withContext(Dispatchers.IO) {
                engine.initialize()
                try {
                    val conversation = engine.createConversation(
                        ConversationConfig(
                            systemInstruction = Contents.of("Be concise."),
                            prefillPrefaceOnInit = false,
                            maxOutputToken = 24,
                        ),
                    )
                    try {
                        val reply = conversation.sendMessage(
                            message = Message.user("Say hello."),
                            maxOutputToken = 24,
                        )
                        val replyText = reply.contents.toString().trim()
                        Log.i(TAG, "Direct Android LiteRT-LM reply length=${replyText.length}")
                        assertTrue(
                            "Expected non-blank response from direct Android Engine/Conversation, got '$replyText'",
                            replyText.isNotBlank(),
                        )
                    } finally {
                        conversation.close()
                    }
                } finally {
                    engine.close()
                }
            }
        }
    }

    @Test
    fun androidRuntimeInitializesStreamsNonBlankResponseAndUnloadsCleanly() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fixture = resolveSmokeModelOrFailOrAssume(context) ?: return@runBlocking
        val model = buildFixtureModel(fixture)
        val engine = LiteRtLmLocalInferenceEngine(context, maxOutputTokensCap = 32)

        val profile = engine.hardwareProfile()
        Log.i(TAG, "Android hardwareProfile=$profile")
        assertTrue(
            "Expected supported 64-bit ABI (arm64-v8a or x86_64), got ${profile.supportedAbis}",
            profile.isAbiSupported,
        )
        assertFalse("Emulator/test device must not report low-RAM Go profile", profile.isLowRamDevice)

        try {
            val preload = engine.preloadModel(model, LocalRuntimeBackend.CPU)
            assertTrue("Android LiteRT-LM preload failed: ${preload.exceptionOrNull()}", preload.isSuccess)
            assertEquals(model.id, engine.loadedModelId)

            val events = withTimeout(90_000) {
                engine.streamChat(
                    LocalInferenceRunRequest(
                        model = model,
                        messages = listOf(
                            GatewayChatMessage(GatewayMessageRole.USER, "Say hello."),
                        ),
                        systemDirective = "Be brief.",
                        preferredBackend = LocalRuntimeBackend.CPU,
                        temperature = 0.0f,
                        maxOutputTokens = 24,
                    ),
                ).toList()
            }

            assertTrue("Expected Started event, got $events", events.firstOrNull() is LocalInferenceEngineEvent.Started)
            val failed = events.filterIsInstance<LocalInferenceEngineEvent.Failed>()
            assertTrue("Unexpected Android LiteRT-LM failures: $failed", failed.isEmpty())
            val completed = events.filterIsInstance<LocalInferenceEngineEvent.Completed>().singleOrNull()
            assertTrue("Expected Completed event, got $events", completed != null)
            assertTrue(
                "Expected non-blank Completed.fullText on Android runtime, got '${completed!!.fullText}', events=$events",
                completed.fullText.isNotBlank(),
            )
            val deltas = events.filterIsInstance<LocalInferenceEngineEvent.TokenDelta>()
            assertTrue(
                "Expected streamed token deltas alongside non-blank Completed.fullText, got events=$events",
                deltas.isNotEmpty(),
            )
            assertTrue("Expected positive outputTokens, got $completed", (completed.outputTokens ?: 0) > 0)
        } finally {
            engine.unloadModel()
        }

        assertNull(engine.loadedModelId)
    }

    @Test
    fun androidRuntimeCancelMidStreamCleansUpAndSupportsFollowUpTurn() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fixture = resolveSmokeModelOrFailOrAssume(context) ?: return@runBlocking
        val model = buildFixtureModel(fixture)
        val engine = LiteRtLmLocalInferenceEngine(context, maxOutputTokensCap = 64)

        try {
            val preload = engine.preloadModel(model, LocalRuntimeBackend.CPU)
            assertTrue("Android LiteRT-LM preload failed: ${preload.exceptionOrNull()}", preload.isSuccess)

            val sawFirstDeltaOrEnd = CompletableDeferred<Unit>()
            val completedBeforeCancel = AtomicBoolean(false)
            val streamJob = launch(Dispatchers.Default) {
                try {
                    engine.streamChat(
                        LocalInferenceRunRequest(
                            model = model,
                            messages = listOf(
                                GatewayChatMessage(GatewayMessageRole.USER, "Write a long story about space."),
                            ),
                            preferredBackend = LocalRuntimeBackend.CPU,
                            temperature = 0.0f,
                            maxOutputTokens = 64,
                        ),
                    ).collect { event ->
                        when (event) {
                            is LocalInferenceEngineEvent.TokenDelta -> {
                                sawFirstDeltaOrEnd.complete(Unit)
                            }
                            is LocalInferenceEngineEvent.Completed -> {
                                completedBeforeCancel.set(true)
                                sawFirstDeltaOrEnd.complete(Unit)
                            }
                            is LocalInferenceEngineEvent.Failed ->
                                sawFirstDeltaOrEnd.completeExceptionally(
                                    AssertionError("Unexpected Android LiteRT-LM stream failure: ${event.failure}"),
                                )
                            LocalInferenceEngineEvent.Started -> Unit
                        }
                    }
                } catch (_: CancellationException) {
                    // Expected cancellation after streamJob.cancel()
                }
            }

            withTimeout(45_000) {
                sawFirstDeltaOrEnd.await()
            }
            streamJob.cancel()
            withTimeout(20_000) {
                streamJob.join()
            }
            Log.i(TAG, "Cancelled stream (completedBeforeCancel=${completedBeforeCancel.get()}); running follow-up turn.")

            val secondTurnEvents = withTimeout(90_000) {
                engine.streamChat(
                    LocalInferenceRunRequest(
                        model = model,
                        messages = listOf(
                            GatewayChatMessage(GatewayMessageRole.USER, "Hi again."),
                        ),
                        preferredBackend = LocalRuntimeBackend.CPU,
                        temperature = 0.0f,
                        maxOutputTokens = 24,
                    ),
                ).toList()
            }
            assertTrue(
                "Expected Started event on post-cancel Android turn, got $secondTurnEvents",
                secondTurnEvents.firstOrNull() is LocalInferenceEngineEvent.Started,
            )
            assertFalse(
                "Unexpected failure on post-cancel Android turn: $secondTurnEvents",
                secondTurnEvents.any { it is LocalInferenceEngineEvent.Failed },
            )
            val secondCompleted = secondTurnEvents.filterIsInstance<LocalInferenceEngineEvent.Completed>().singleOrNull()
            assertTrue("Expected Completed event on post-cancel Android turn, got $secondTurnEvents", secondCompleted != null)
            assertTrue(
                "Expected non-blank Completed.fullText on post-cancel Android turn, got '${secondCompleted!!.fullText}', events=$secondTurnEvents",
                secondCompleted.fullText.isNotBlank(),
            )
        } finally {
            engine.unloadModel()
        }

        assertNull(engine.loadedModelId)
    }

    private companion object {
        const val TAG = "LiteRtLmAndroidSmokeTest"
        const val ARG_SMOKE_REQUIRED = "sypher_litertlm_smoke_required"
    }
}
