package labs.sypher.app.data.gateway

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import labs.sypher.app.data.local.LocalModelIntegrity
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
import labs.sypher.app.domain.model.LocalInstalledModel
import labs.sypher.app.domain.model.LocalModelSourceType
import labs.sypher.app.domain.model.LocalModelTrustState
import labs.sypher.app.domain.model.ModelCatalogState
import labs.sypher.app.domain.model.ModelDescriptor
import labs.sypher.app.domain.model.ProviderConnectionDraft
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderDescriptor
import labs.sypher.app.domain.repository.LocalModelRepository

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

        val preferredBackend = localModelRepository.runtimeBackend.first()
        if (!localInferenceEngine.isNativeRuntimeReady()) {
            return GatewayProbeResult.Failed(
                failure = GatewayFailure.UnsupportedProvider(
                    "LiteRT-LM native runtime library (`liblitertlm_jni.so`) failed to load on this device.",
                ),
                latencyMs = (clock() - startedMs).coerceAtLeast(0L),
            )
        }

        val hw = localInferenceEngine.hardwareProfile()
        hw.hardwareBlockerSummary()?.let { blocker ->
            return GatewayProbeResult.Failed(
                failure = GatewayFailure.UnsupportedProvider(blocker),
                latencyMs = (clock() - startedMs).coerceAtLeast(0L),
            )
        }

        val allInstalled = localModelRepository.installedModels.first()
        if (allInstalled.isEmpty()) {
            return GatewayProbeResult.Failed(
                failure = GatewayFailure.UnsupportedProvider(
                    "No local .litertlm models are installed on this device yet. Download a curated model or import a .litertlm bundle in Connections.",
                ),
                latencyMs = (clock() - startedMs).coerceAtLeast(0L),
            )
        }

        val eligible = allInstalled.filter { model ->
            val integrityOk = !verifyModelFileOnDisk ||
                LocalModelIntegrity.verifyInstalledModelOnDisk(
                    model = model,
                    verifySha256 = false,
                ).isSuccess
            val hardwareOk = hw.evaluateRuntimeEligibility(
                modelDisplayName = model.displayName,
                estimatedRamMb = model.estimatedRamMb,
                recommendedMinDeviceRamMb = model.recommendedMinDeviceRamMb,
                minAvailableRamMb = model.minAvailableRamMb,
                requestedBackend = preferredBackend,
            ).isEligible
            integrityOk && hardwareOk
        }

        if (eligible.isEmpty()) {
            val firstProblem = allInstalled.firstNotNullOfOrNull { model ->
                val integrityMsg = if (verifyModelFileOnDisk) {
                    LocalModelIntegrity.verifyInstalledModelOnDisk(model, verifySha256 = false)
                        .exceptionOrNull()?.message
                } else {
                    null
                }
                integrityMsg ?: hw.evaluateRuntimeEligibility(
                    modelDisplayName = model.displayName,
                    estimatedRamMb = model.estimatedRamMb,
                    recommendedMinDeviceRamMb = model.recommendedMinDeviceRamMb,
                    minAvailableRamMb = model.minAvailableRamMb,
                    requestedBackend = preferredBackend,
                ).primaryReason
            }
            return GatewayProbeResult.Failed(
                failure = GatewayFailure.UnsupportedProvider(
                    firstProblem
                        ?: "Installed local model bundles are invalid or exceed this device's RAM limits.",
                ),
                latencyMs = (clock() - startedMs).coerceAtLeast(0L),
            )
        }

        val descriptors = eligible.map { it.toDescriptor(profile) }
        val elapsedMs = (clock() - startedMs).coerceAtLeast(1L)
        val primaryAbi = hw.supportedAbis.firstOrNull() ?: "on-device"
        return GatewayProbeResult.Verified(
            summary = "Verified · ${descriptors.size} local model(s) ready",
            detail = "LiteRT-LM ready on $primaryAbi with ${descriptors.size} verified .litertlm bundle(s).",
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
                            "Local model \"${request.modelId}\" is not installed. Download or import a .litertlm model in Connections.",
                        ),
                    ),
                )
                return@flow
            }
            if (verifyModelFileOnDisk) {
                val integrity = LocalModelIntegrity.verifyInstalledModelOnDisk(
                    model = installedModel,
                    verifySha256 = true,
                )
                if (integrity.isFailure) {
                    emit(
                        GatewayStreamEvent.Failed(
                            GatewayFailure.SecurityBlocked(
                                integrity.exceptionOrNull()?.message
                                    ?: "Local model \"${installedModel.displayName}\" failed integrity verification.",
                            ),
                        ),
                    )
                    return@flow
                }
            }

            val preferredBackend = localModelRepository.runtimeBackend.first()
            localInferenceEngine.streamChat(
                LocalInferenceRunRequest(
                    model = installedModel,
                    messages = request.messages,
                    systemDirective = request.systemDirective,
                    preferredBackend = preferredBackend,
                    temperature = request.temperature?.toFloat() ?: 0.7f,
                    maxOutputTokens = request.maxOutputTokens,
                ),
            ).collect { event ->
                when (event) {
                    LocalInferenceEngineEvent.Started ->
                        emit(GatewayStreamEvent.Started(installedModel.id))

                    is LocalInferenceEngineEvent.TokenDelta ->
                        emit(GatewayStreamEvent.Delta(event.text))

                    is LocalInferenceEngineEvent.Completed -> {
                        if (event.fullText.isBlank()) {
                            emit(
                                GatewayStreamEvent.Failed(
                                    GatewayFailure.MalformedResponse(
                                        "On-device model completed without returning any response text.",
                                    ),
                                ),
                            )
                        } else {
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
                                    finishReason = event.finishReason,
                                    usage = usage,
                                    sourceId = "local",
                                    billingTier = BillingTier.FREE,
                                    upstreamModelId = installedModel.id,
                                    fallbackUsed = false,
                                    finalText = event.fullText,
                                ),
                            )
                        }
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
        val finalContent = completedText ?: text.toString()
        if (finalContent.isBlank()) {
            return GatewayChatResponse.Failed(
                GatewayFailure.MalformedResponse(
                    "On-device model completed without returning any response text.",
                ),
            )
        }
        return GatewayChatResponse.Completed(
            content = finalContent,
            finishReason = "stop",
            usage = latestUsage,
        )
    }

    private fun LocalInstalledModel.toDescriptor(profile: ProviderConnectionProfile): ModelDescriptor {
        val isVerifiedCatalog = trustState == LocalModelTrustState.VERIFIED_CATALOG &&
            sourceType == LocalModelSourceType.CURATED_DOWNLOAD
        return ModelDescriptor(
            id = id,
            displayName = displayName,
            sourceConnectionId = profile.id,
            sourceConnectionName = profile.displayName,
            ownedBy = if (isVerifiedCatalog) {
                "${licenseLabel ?: "Apache-2.0"} · Verified Catalog"
            } else {
                "Unverified Custom Import"
            },
            category = DiscoveryCategory.ON_DEVICE,
            contextWindowTokens = contextLengthTokens,
            supportsStreaming = true,
            supportsTools = false,
            isManagedCloud = false,
            cloudProviderName = null,
            sourceId = "local",
            upstreamModelId = id,
            billingTier = BillingTier.FREE,
            billingConfidence = if (isVerifiedCatalog) {
                BillingConfidence.VERIFIED_ZERO_PRICE
            } else {
                BillingConfidence.OPERATOR_ASSERTED_FREE
            },
            billingAssertionNote = if (isVerifiedCatalog) {
                "Verified catalog LiteRT-LM bundle ($filename); $0.00 remote API billing."
            } else {
                "Unverified user-imported .litertlm bundle ($filename); executes offline with $0.00 remote API billing."
            },
            availabilityState = AvailabilityState.AVAILABLE,
            supportsTextOutput = true,
            localTrustState = trustState,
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
