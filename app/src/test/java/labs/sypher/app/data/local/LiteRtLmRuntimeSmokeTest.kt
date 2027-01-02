package labs.sypher.app.data.local

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import labs.sypher.app.domain.local.LocalInferenceEngineEvent
import labs.sypher.app.domain.local.LocalInferenceRunRequest
import labs.sypher.app.domain.model.DeviceHardwareProfile
import labs.sypher.app.domain.model.GatewayChatMessage
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.GatewayMessageRole
import labs.sypher.app.domain.model.LocalEngineLifecycleState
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Pure-JVM native runtime smoke tests exercising the real [LiteRtLmLocalInferenceEngine] against
 * Google's `litertlm-jvm:0.21.0` (`liblitertlm_jni.so`) and the verified `test_lm.litertlm` fixture.
 *
 * Intentionally runs WITHOUT Robolectric so JNI classloader isolation never blocks native loading.
 * On CI, `-Dsypher.litertlm.smoke.required=true` enforces hard failure if the fixture is missing.
 */
class LiteRtLmRuntimeSmokeTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveSmokeModelOrFailOrAssume(): File? {
        val rawPath = System.getProperty("sypher.litertlm.smoke.model")?.takeIf { it.isNotBlank() }
            ?: System.getenv("SYPHER_LITERTLM_SMOKE_MODEL")?.takeIf { it.isNotBlank() }
        val isRequired = System.getProperty("sypher.litertlm.smoke.required")
            ?.equals("true", ignoreCase = true) == true

        val file = rawPath?.let(::File)
        if (file == null || !file.isFile) {
            if (isRequired) {
                throw AssertionError(
                    "SYPHER_LITERTLM_SMOKE_MODEL is required in CI but missing/invalid: $rawPath",
                )
            }
            assumeTrue("Skipping native LiteRT-LM smoke test: no SYPHER_LITERTLM_SMOKE_MODEL provided locally.", false)
            return null
        }
        return file
    }

    private fun buildFixtureModel(modelFile: File, shaOverride: String? = null): LocalInstalledModel {
        val sha = shaOverride ?: LocalModelDownloader.computeSha256Hex(modelFile)
        return LocalInstalledModel(
            id = "test-lm-smoke",
            displayName = "LiteRT-LM Smoke Fixture",
            filename = modelFile.name,
            filePath = modelFile.absolutePath,
            sizeBytes = modelFile.length(),
            sha256 = sha,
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
    }

    private fun buildSmokeEngine(): LiteRtLmLocalInferenceEngine =
        LiteRtLmLocalInferenceEngine(
            modelsDirectory = tempFolder.root,
            hardwareProfileProvider = {
                DeviceHardwareProfile(
                    supportedAbis = listOf("x86_64"),
                    isAbiSupported = true,
                    totalRamMb = 8192L,
                    availableRamMb = 4096L,
                    availableDiskBytes = 8L * 1024L * 1024L * 1024L,
                    isLowRamDevice = false,
                )
            },
            maxOutputTokensCap = 32,
        )

    @Test
    fun realEngineInitializesStreamsTokensAndUnloadsCleanly() = runBlocking {
        val fixture = resolveSmokeModelOrFailOrAssume() ?: return@runBlocking
        val model = buildFixtureModel(fixture)
        val engine = buildSmokeEngine()

        try {
            assertTrue("Expected native LiteRT-LM runtime ready", engine.isNativeRuntimeReady())
            val meta = engine.inspectContainer(fixture)
            assertTrue("Expected ModelInfo inspection success, got ${meta.exceptionOrNull()}", meta.isSuccess)
            val inspected = meta.getOrThrow()
            assertTrue("Expected positive maxContextTokens in fixture, got $inspected", (inspected.maxContextTokens ?: 0) > 0)

            val preload = engine.preloadModel(model, LocalRuntimeBackend.CPU)
            assertTrue("Native LiteRT-LM preload failed: ${preload.exceptionOrNull()}", preload.isSuccess)
            assertEquals(model.id, engine.loadedModelId)
            assertEquals(LocalEngineLifecycleState.READY, engine.engineStatus.value.lifecycleState)
            assertEquals(LocalRuntimeBackend.CPU, engine.engineStatus.value.activeBackend)

            val events = withTimeout(60_000) {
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
            assertTrue("Unexpected LiteRT-LM failure events: $failed", failed.isEmpty())
            val completed = events.filterIsInstance<LocalInferenceEngineEvent.Completed>().singleOrNull()
            assertTrue("Expected Completed event, got $events", completed != null)
            assertTrue(
                "Expected non-blank Completed.fullText, got '${completed!!.fullText}', events=$events",
                completed.fullText.isNotBlank(),
            )
            val deltas = events.filterIsInstance<LocalInferenceEngineEvent.TokenDelta>()
            assertTrue(
                "Expected streamed token deltas alongside non-blank Completed.fullText, got events=$events",
                deltas.isNotEmpty(),
            )
            assertTrue(
                "Expected positive output token count in Completed event, got $completed",
                (completed.outputTokens ?: 0) > 0,
            )
        } finally {
            engine.unloadModel()
        }

        assertNull(engine.loadedModelId)
        assertEquals(LocalEngineLifecycleState.UNLOADED, engine.engineStatus.value.lifecycleState)
    }

    @Test
    fun realEngineCancelMidStreamDrainsSafelyAndSupportsSubsequentTurn() = runBlocking {
        val fixture = resolveSmokeModelOrFailOrAssume() ?: return@runBlocking
        val model = buildFixtureModel(fixture)
        val engine = buildSmokeEngine()

        try {
            val preload = engine.preloadModel(model, LocalRuntimeBackend.CPU)
            assertTrue("Native preload failed: ${preload.exceptionOrNull()}", preload.isSuccess)

            val sawFirstDeltaOrEnd = CompletableDeferred<Unit>()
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
                            maxOutputTokens = 32,
                        ),
                    ).collect { event ->
                        when (event) {
                            is LocalInferenceEngineEvent.TokenDelta,
                            is LocalInferenceEngineEvent.Completed -> sawFirstDeltaOrEnd.complete(Unit)
                            is LocalInferenceEngineEvent.Failed ->
                                sawFirstDeltaOrEnd.completeExceptionally(
                                    AssertionError("Unexpected native LiteRT-LM stream failure: ${event.failure}"),
                                )
                            LocalInferenceEngineEvent.Started -> Unit
                        }
                    }
                } catch (_: CancellationException) {
                    // Expected cancellation after cancel()
                }
            }

            withTimeout(30_000) {
                sawFirstDeltaOrEnd.await()
            }
            streamJob.cancel()
            withTimeout(15_000) {
                streamJob.join()
            }

            // Immediately run a second turn on the same resident Engine to confirm zero UAF/deadlock.
            val secondTurnEvents = withTimeout(60_000) {
                engine.streamChat(
                    LocalInferenceRunRequest(
                        model = model,
                        messages = listOf(
                            GatewayChatMessage(GatewayMessageRole.USER, "Hi again."),
                        ),
                        preferredBackend = LocalRuntimeBackend.CPU,
                        temperature = 0.0f,
                        maxOutputTokens = 16,
                    ),
                ).toList()
            }
            assertTrue("Expected Started event on follow-up turn, got $secondTurnEvents", secondTurnEvents.firstOrNull() is LocalInferenceEngineEvent.Started)
            assertFalse("Unexpected failure on follow-up turn: $secondTurnEvents", secondTurnEvents.any { it is LocalInferenceEngineEvent.Failed })
            val secondCompleted = secondTurnEvents.filterIsInstance<LocalInferenceEngineEvent.Completed>().singleOrNull()
            assertTrue("Expected Completed event on follow-up turn, got $secondTurnEvents", secondCompleted != null)
            assertTrue(
                "Expected non-blank Completed.fullText on follow-up turn, got '${secondCompleted!!.fullText}', events=$secondTurnEvents",
                secondCompleted.fullText.isNotBlank(),
            )
        } finally {
            engine.unloadModel()
        }
    }

    @Test
    fun realEngineRejectsTamperedSha256BeforeNativeInitialization() = runBlocking {
        val fixture = resolveSmokeModelOrFailOrAssume() ?: return@runBlocking
        val tampered = buildFixtureModel(fixture, shaOverride = "0".repeat(64))
        val engine = buildSmokeEngine()

        val result = engine.preloadModel(tampered, LocalRuntimeBackend.CPU)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("SHA-256") == true)
        assertNull(engine.loadedModelId)

        val streamEvents = engine.streamChat(
            LocalInferenceRunRequest(
                model = tampered,
                messages = listOf(GatewayChatMessage(GatewayMessageRole.USER, "Hello")),
            ),
        ).toList()
        assertEquals(1, streamEvents.size)
        val failed = streamEvents.single() as LocalInferenceEngineEvent.Failed
        assertTrue(failed.failure is GatewayFailure.SecurityBlocked)
    }
}
