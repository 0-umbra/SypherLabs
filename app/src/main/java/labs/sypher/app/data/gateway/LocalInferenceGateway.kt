package labs.sypher.app.data.gateway

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import labs.sypher.app.domain.gateway.EndpointValidationResult
import labs.sypher.app.domain.gateway.EndpointValidator
import labs.sypher.app.domain.gateway.FreeBillingPolicy
import labs.sypher.app.domain.gateway.ProviderGateway
import labs.sypher.app.domain.local.LocalInferenceEngine
import labs.sypher.app.domain.local.LocalInferenceEngineEvent
import labs.sypher.app.domain.local.LocalInferenceRunRequest
import labs.sypher.app.domain.model.AvailabilityState
import labs.sypher.app.domain.model.BillingConfidence
import labs.sypher.app.domain.model.BillingTier
import labs.sypher.app.domain.model.DiscoveryCategory
import labs.sypher.app.domain.model.GatewayChatRequest
import labs.sypher.app.domain.model.GatewayChatResponse
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.GatewayProbeResult
import labs.sypher.app.domain.model.GatewayStreamEvent
import labs.sypher.app.domain.model.GatewayUsage
import labs.sypher.app.domain.model.LocalModelSourceType
import labs.sypher.app.domain.model.ModelCatalogState
import labs.sypher.app.domain.model.ModelDescriptor
import labs.sypher.app.domain.model.ProviderConnectionDraft
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderDescriptor
import labs.sypher.app.domain.repository.LocalModelRepository
import java.io.File

class LocalInferenceGateway(
    override val descriptor: ProviderDescriptor,
    private val localModelRepository: LocalModelRepository,
    private val localInferenceEngine: LocalInferenceEngine,
    private val verifyModelFileOnDisk: Boolean = true,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : ProviderGateway {

    override suspend fun probeConnection(profile: ProviderConnectionProfile): GatewayProbeResult {
        val startedMs = clock()
        FreeBillingPolicy.assertProbeAllowed(profile, startedMs)?.let { failure ->
            return GatewayProbeResult.Failed(failure = failure, latencyMs = 0L)
        }

        val validation = validateLocalEndpoint(profile)
        if (validation is EndpointValidationResult.Invalid) {
            return GatewayProbeResult.ValidationFailed(validation.errors)
        }

        val hw = localInferenceEngine.hardwareProfile()
        if (!hw.isAbiSupportedForMediaPipe) {
            return GatewayProbeResult.Failed(
                failure = GatewayFailure.UnsupportedProvider(
                    "On-device inference requires arm64-v8a, armeabi-v7a, or x86_64 CPU architecture (detected: ${hw.supportedAbis.joinToString().ifEmpty { "none" }}).",
                ),
                latencyMs = (clock() - startedMs).coerceAtLeast(0L),
            )
        }

        val installed = localModelRepository.installedModels.first().filter { model ->
            !verifyModelFileOnDisk || File(model.filePath).let { it.isFile && it.length() > 0L }
        }
        if (installed.isEmpty()) {
            return GatewayProbeResult.Failed(
                failure = GatewayFailure.UnsupportedProvider(
                    "No local .task models are installed on this device yet. Download a curated model or import a .task file in Connections.",
                ),
                latencyMs = (clock() - startedMs).coerceAtLeast(0L),
            )
        }

        val descriptors = installed.map { model ->
            ModelDescriptor(
                id = model.id,
                displayName = model.displayName,
                sourceConnectionId = profile.id,
                sourceConnectionName = profile.displayName,
                ownedBy = model.licenseLabel ?: if (model.sourceType == LocalModelSourceType.CURATED_DOWNLOAD) {
                    "Apache-2.0 · On-Device"
                } else {
                    "Custom .task"
                },
                category = DiscoveryCategory.ON_DEVICE,
                contextWindowTokens = model.contextLengthTokens,
                supportsStreaming = true,
                supportsTools = false,
                isManagedCloud = false,
                cloudProviderName = null,
                sourceId = "local",
                upstreamModelId = model.id,
                billingTier = BillingTier.FREE,
                billingConfidence = BillingConfidence.VERIFIED_ZERO_PRICE,
                billingAssertionNote = "On-device offline execution (${model.filename}); $0.00 remote API billing.",
                availabilityState = AvailabilityState.AVAILABLE,
                supportsTextOutput = true,
            )
        }

        val elapsedMs = (clock() - startedMs).coerceAtLeast(1L)
        val primaryAbi = hw.supportedAbis.firstOrNull() ?: "on-device"
        return GatewayProbeResult.Verified(
            summary = "Verified · ${descriptors.size} local model(s) ready",
            detail = "MediaPipe Tasks GenAI ready on $primaryAbi with ${descriptors.size} installed .task bundle(s).",
            latencyMs = elapsedMs,
            models = descriptors,
        )
    }

    override suspend fun fetchCatalog(profile: ProviderConnectionProfile): ModelCatalogState {
        return when (val probe = probeConnection(profile)) {
            is GatewayProbeResult.Verified -> ModelCatalogState.Ready(probe.models)
            is GatewayProbeResult.ValidationFailed -> ModelCatalogState.Error(probe.reasons.joinToString("\n"))
            is GatewayProbeResult.GatewayUnavailable -> ModelCatalogState.Unconfigured(
                reason = probe.detail,
                plannedSources = Phase2ProviderGatewayRegistry.defaultPlannedSources(),
            )
            is GatewayProbeResult.Failed -> {
                if (probe.failure is GatewayFailure.UnsupportedProvider) {
                    ModelCatalogState.Empty(probe.failure.userMessage)
                } else {
                    ModelCatalogState.Error(probe.failure.userMessage)
                }
            }
        }
    }

    override fun streamCompletion(
        profile: ProviderConnectionProfile,
        request: GatewayChatRequest,
    ): Flow<GatewayStreamEvent> {
        FreeBillingPolicy.assertDispatchEligible(profile, request.modelId, clock())?.let { failure ->
            return flowOf(GatewayStreamEvent.Failed(failure))
        }

        val validation = validateLocalEndpoint(profile)
        if (validation is EndpointValidationResult.Invalid) {
            return flowOf(
                GatewayStreamEvent.Failed(
                    GatewayFailure.SecurityBlocked(validation.errors.firstOrNull() ?: "Invalid local:// endpoint."),
                ),
            )
        }

        return flow {
            val installedModel = localModelRepository.installedModels.first()
                .firstOrNull { it.id == request.modelId }
            if (installedModel == null) {
                emit(
                    GatewayStreamEvent.Failed(
                        GatewayFailure.UnsupportedProvider(
                            "Local model \"${request.modelId}\" is not installed. Download or import it in Connections.",
                        ),
                    ),
                )
                return@flow
            }
            if (verifyModelFileOnDisk && !File(installedModel.filePath).let { it.isFile && it.length() > 0L }) {
                emit(
                    GatewayStreamEvent.Failed(
                        GatewayFailure.UnsupportedProvider(
                            "Local model file for \"${installedModel.displayName}\" is missing on disk. Re-download or delete it in Connections.",
                        ),
                    ),
                )
                return@flow
            }

            val preferredBackend = localModelRepository.runtimeBackend.first()
            localInferenceEngine.streamChat(
                LocalInferenceRunRequest(
                    model = installedModel,
                    messages = request.messages,
                    systemDirective = request.systemDirective,
                    preferredBackend = preferredBackend,
                    temperature = request.temperature?.toFloat() ?: 0.7f,
                ),
            ).collect { event ->
                when (event) {
                    LocalInferenceEngineEvent.Started ->
                        emit(GatewayStreamEvent.Started(installedModel.id))

                    is LocalInferenceEngineEvent.TokenDelta ->
                        emit(GatewayStreamEvent.Delta(event.text))

                    is LocalInferenceEngineEvent.Completed -> {
                        val usage = if (event.inputTokens != null || event.outputTokens != null) {
                            GatewayUsage(
                                inputTokens = event.inputTokens,
                                outputTokens = event.outputTokens,
                                totalTokens = if (event.inputTokens != null && event.outputTokens != null) {
                                    event.inputTokens + event.outputTokens
                                } else {
                                    null
                                },
                            )
                        } else {
                            null
                        }
                        if (usage != null) {
                            emit(GatewayStreamEvent.Usage(usage))
                        }
                        emit(
                            GatewayStreamEvent.Completed(
                                finishReason = "stop",
                                usage = usage,
                                sourceId = "local",
                                billingTier = BillingTier.FREE,
                                upstreamModelId = installedModel.id,
                                fallbackUsed = false,
                                finalText = event.fullText,
                            ),
                        )
                    }

                    is LocalInferenceEngineEvent.Failed ->
                        emit(GatewayStreamEvent.Failed(event.failure))
                }
            }
        }
    }

    override suspend fun sendCompletion(
        profile: ProviderConnectionProfile,
        request: GatewayChatRequest,
    ): GatewayChatResponse {
        val text = StringBuilder()
        var latestUsage: GatewayUsage? = null
        var completedText: String? = null
        var failure: GatewayFailure? = null

        streamCompletion(profile, request).collect { event ->
            when (event) {
                is GatewayStreamEvent.Started -> Unit
                is GatewayStreamEvent.Delta -> text.append(event.text)
                is GatewayStreamEvent.Usage -> latestUsage = event.usage
                is GatewayStreamEvent.Completed -> {
                    latestUsage = event.usage ?: latestUsage
                    completedText = event.finalText?.takeIf { it.isNotEmpty() } ?: text.toString()
                }
                is GatewayStreamEvent.Failed -> failure = event.failure
            }
        }

        failure?.let { return GatewayChatResponse.Failed(it) }
        return GatewayChatResponse.Completed(
            content = completedText ?: text.toString(),
            finishReason = "stop",
            usage = latestUsage,
        )
    }

    private fun validateLocalEndpoint(profile: ProviderConnectionProfile): EndpointValidationResult =
        EndpointValidator.validate(
            ProviderConnectionDraft(
                id = profile.id,
                displayName = profile.displayName,
                kind = profile.kind,
                baseUrl = profile.baseUrl,
                authScheme = profile.authScheme,
                customHeaderName = profile.customHeaderName.orEmpty(),
                notes = profile.notes,
                presetId = profile.presetId,
                billingMode = profile.billingMode,
                billingTier = profile.billingTier,
                billingConfidence = profile.billingConfidence,
                oauthMetadata = profile.oauthMetadata,
            ),
        )
}
