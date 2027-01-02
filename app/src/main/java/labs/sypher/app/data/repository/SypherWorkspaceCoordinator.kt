package labs.sypher.app.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import labs.sypher.app.BuildConfig
import labs.sypher.app.data.cloud.AuthResponseDto
import labs.sypher.app.data.cloud.CloudApiOutcome
import labs.sypher.app.data.cloud.CloudSessionMetadata
import labs.sypher.app.data.cloud.CloudSessionVault
import labs.sypher.app.data.cloud.CloudStreamEvent
import labs.sypher.app.data.cloud.SypherCloudApiClient
import labs.sypher.app.data.cloud.parseBillingMode
import labs.sypher.app.data.cloud.toDomain
import labs.sypher.app.domain.gateway.FreeBillingPolicy
import labs.sypher.app.domain.model.ActiveChatSelection
import labs.sypher.app.domain.model.AvailabilityState
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.BillingTier
import labs.sypher.app.domain.model.ChatDispatchResult
import labs.sypher.app.domain.model.ChatMessage
import labs.sypher.app.domain.model.ChatMessageStatus
import labs.sypher.app.domain.model.ChatRole
import labs.sypher.app.domain.model.ChatUnavailableReason
import labs.sypher.app.domain.model.CloudAccessMode
import labs.sypher.app.domain.model.CloudAuthResult
import labs.sypher.app.domain.model.CloudAuthState
import labs.sypher.app.domain.model.CloudCatalogState
import labs.sypher.app.domain.model.CloudConversationSummary
import labs.sypher.app.domain.model.CloudEndpointInfo
import labs.sypher.app.domain.model.CloudQuotaStatus
import labs.sypher.app.domain.model.CorruptedLocalModel
import labs.sypher.app.domain.model.CuratedLocalModels
import labs.sypher.app.domain.model.DeviceHardwareProfile
import labs.sypher.app.domain.model.GatewayChatMessage
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.GatewayMessageRole
import labs.sypher.app.domain.model.GatewayStreamEvent
import labs.sypher.app.domain.model.GatewayUsage
import labs.sypher.app.domain.model.GuestTransferOffer
import labs.sypher.app.domain.model.GuestTransferOutcome
import labs.sypher.app.domain.model.LocalDownloadStatus
import labs.sypher.app.domain.model.LocalEngineLifecycleState
import labs.sypher.app.domain.model.LocalEngineStatus
import labs.sypher.app.domain.model.LocalInstalledModel
import labs.sypher.app.domain.model.LocalModelTransferState
import labs.sypher.app.domain.model.LocalRuntimeBackend
import labs.sypher.app.domain.model.ModelDescriptor
import labs.sypher.app.domain.model.OAuthExpiryState
import labs.sypher.app.domain.model.PromptStarter
import labs.sypher.app.domain.model.ProviderKind
import labs.sypher.app.domain.repository.ChatRepository
import labs.sypher.app.domain.repository.ConnectionRepository
import labs.sypher.app.domain.repository.LocalModelRepository
import labs.sypher.app.domain.repository.PreferencesRepository
import labs.sypher.app.domain.repository.SypherCloudRepository
import java.util.UUID

internal class SypherWorkspaceCoordinator(
    private val apiClient: SypherCloudApiClient,
    private val sessionVault: CloudSessionVault,
    private val accountCacheStore: AccountScopedChatCacheStore,
    private val preferencesRepository: PreferencesRepository,
    private val connectionRepository: ConnectionRepository,
    private val byokChatRepository: ChatRepository,
    private val localModelRepository: LocalModelRepository? = null,
    private val buildCloudBaseUrl: String = BuildConfig.SYPHER_CLOUD_BASE_URL,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val maxAssistantBufferChars: Int = 512 * 1024,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : SypherCloudRepository, ChatRepository {

    private val tokenMutex = Mutex()
    private val dispatchMutex = Mutex()
    private var activeCloudJob: Job? = null

    private val quotaState = MutableStateFlow<CloudQuotaStatus?>(null)
    private val authNoticeState = MutableStateFlow<String?>(null)
    private val cloudCatalogMutable = MutableStateFlow<CloudCatalogState>(CloudCatalogState.Unconfigured)
    private val pendingTransferMutable = MutableStateFlow<GuestTransferOffer?>(null)
    private val transferErrorMutable = MutableStateFlow<String?>(null)
    private val isTransferringMutable = MutableStateFlow(false)

    // Ephemeral in-memory buffer ONLY for temporary Guest Cloud chats (never persisted to DataStore)
    private val guestMessagesMutable = MutableStateFlow<List<ChatMessage>>(emptyList())
    private var guestImportBatchId: String = UUID.randomUUID().toString()
    private val guestBannerDismissedMutable = MutableStateFlow(false)

    // Strict userId-scoped Signed-In account conversation state
    private val savedConversationsMutable = MutableStateFlow<List<CloudConversationSummary>>(emptyList())
    private val hasMoreConversationsMutable = MutableStateFlow(false)
    private var conversationsNextCursor: String? = null
    private val activeConversationIdMutable = MutableStateFlow<String?>(null)
    private val signedInMessagesMutable = MutableStateFlow<List<ChatMessage>>(emptyList())
    private val hasMoreOlderMessagesMutable = MutableStateFlow(false)
    private var messagesNextCursor: String? = null
    private val isConversationsLoadingMutable = MutableStateFlow(false)
    private val isMessagesLoadingMutable = MutableStateFlow(false)
    private val conversationErrorMutable = MutableStateFlow<String?>(null)

    private val cloudStreamingDraftMutable = MutableStateFlow<ChatMessage?>(null)
    private val cloudStreamingFlagMutable = MutableStateFlow(false)

    override val endpointInfo: StateFlow<CloudEndpointInfo> = preferencesRepository.preferences
        .map { prefs ->
            val override = prefs.cloudEndpointOverride
                ?.trim()
                ?.trimEnd('/')
                ?.takeIf { it.isNotEmpty() }
                ?.let { apiClient.validateEndpoint(it).getOrNull()?.baseUrl }
            val buildUrl = buildCloudBaseUrl
                .trim()
                .trimEnd('/')
                .takeIf { it.isNotEmpty() }
                ?.let { apiClient.validateEndpoint(it).getOrNull()?.baseUrl }
            val effective = override ?: buildUrl
            CloudEndpointInfo(
                effectiveUrl = effective,
                buildConfiguredUrl = buildUrl,
                overrideUrl = override,
                isConfigured = effective != null,
            )
        }
        .stateIn(
            scope = scope,
            started = SharingStarted.Eagerly,
            initialValue = run {
                val buildUrl = buildCloudBaseUrl
                    .trim()
                    .trimEnd('/')
                    .takeIf { it.isNotEmpty() }
                    ?.let { apiClient.validateEndpoint(it).getOrNull()?.baseUrl }
                CloudEndpointInfo(
                    effectiveUrl = buildUrl,
                    buildConfiguredUrl = buildUrl,
                    overrideUrl = null,
                    isConfigured = buildUrl != null,
                )
            },
        )

    override val authState: StateFlow<CloudAuthState> = combine(
        sessionVault.metadata,
        endpointInfo,
        quotaState,
        authNoticeState,
    ) { meta, endpoint, quota, notice ->
        if (meta.mode == CloudAccessMode.SIGNED_IN && !meta.userId.isNullOrBlank()) {
            CloudAuthState.SignedIn(
                userId = meta.userId,
                username = meta.username ?: "account",
                sessionId = meta.sessionId.orEmpty(),
                quota = quota,
                statusNotice = notice,
            )
        } else {
            CloudAuthState.Guest(
                sessionId = meta.sessionId,
                guestId = meta.guestId,
                isSessionActive = !meta.sessionId.isNullOrBlank(),
                isEndpointConfigured = endpoint.isConfigured,
                quota = quota,
                statusNotice = notice,
            )
        }
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = CloudAuthState.Guest(isEndpointConfigured = buildCloudBaseUrl.isNotBlank()),
    )

    override val cloudCatalogState: StateFlow<CloudCatalogState> = cloudCatalogMutable.asStateFlow()
    override val pendingGuestTransfer: StateFlow<GuestTransferOffer?> = pendingTransferMutable.asStateFlow()
    override val transferError: StateFlow<String?> = transferErrorMutable.asStateFlow()
    override val isTransferringGuest: StateFlow<Boolean> = isTransferringMutable.asStateFlow()
    override val savedConversations: StateFlow<List<CloudConversationSummary>> = savedConversationsMutable.asStateFlow()
    override val hasMoreConversations: StateFlow<Boolean> = hasMoreConversationsMutable.asStateFlow()
    override val activeConversationId: StateFlow<String?> = activeConversationIdMutable.asStateFlow()
    override val hasMoreOlderMessages: StateFlow<Boolean> = hasMoreOlderMessagesMutable.asStateFlow()
    override val isConversationsLoading: StateFlow<Boolean> = isConversationsLoadingMutable.asStateFlow()
    override val isMessagesLoading: StateFlow<Boolean> = isMessagesLoadingMutable.asStateFlow()
    override val conversationError: StateFlow<String?> = conversationErrorMutable.asStateFlow()
    override val isGuestBannerDismissed: StateFlow<Boolean> = guestBannerDismissedMutable.asStateFlow()

    override val activeConversationTitle: StateFlow<String?> = combine(
        activeConversationIdMutable,
        savedConversationsMutable,
    ) { activeId, list ->
        if (activeId == null) null else list.firstOrNull { it.id == activeId }?.title
    }.stateIn(scope, SharingStarted.WhileSubscribed(5_000), null)

    init {
        // Hydrate signed-in user's isolated local cache on startup if signed in, and sync endpoint changes
        scope.launch {
            val initialMeta = sessionVault.metadata.first()
            if (initialMeta.mode == CloudAccessMode.SIGNED_IN && !initialMeta.userId.isNullOrBlank()) {
                hydrateSignedInCache(initialMeta.userId)
            }
            endpointInfo.collect { info ->
                if (!info.isConfigured) {
                    cloudCatalogMutable.value = CloudCatalogState.Unconfigured
                } else {
                    refreshModels(force = false)
                    val signedIn = signedInUserOrNull()
                    if (signedIn != null) {
                        loadConversationsForUser(userId = signedIn.first)
                    }
                }
            }
        }
    }

    private data class LocalRuntimeSnapshot(
        val hasLocalRepository: Boolean = false,
        val installedModels: List<LocalInstalledModel> = emptyList(),
        val corruptedModels: List<CorruptedLocalModel> = emptyList(),
        val transferStates: Map<String, LocalModelTransferState> = emptyMap(),
        val engineStatus: LocalEngineStatus = LocalEngineStatus(),
        val preferredBackend: LocalRuntimeBackend = LocalRuntimeBackend.AUTO,
        val hardwareProfile: DeviceHardwareProfile = DeviceHardwareProfile(),
    ) {
        val activeTransfer: LocalModelTransferState?
            get() = transferStates.values.firstOrNull {
                it.status == LocalDownloadStatus.DOWNLOADING || it.status == LocalDownloadStatus.VERIFYING
            }
    }

    private val localRuntimeFlow: Flow<LocalRuntimeSnapshot> = if (localModelRepository == null) {
        flowOf(LocalRuntimeSnapshot())
    } else {
        combine(
            localModelRepository.installedModels,
            localModelRepository.corruptedModels,
            localModelRepository.transferStates,
            localModelRepository.engineStatus,
            localModelRepository.runtimeBackend,
        ) { installed, corrupted, transfers, engineStatus, backend ->
            LocalRuntimeSnapshot(
                hasLocalRepository = true,
                installedModels = installed,
                corruptedModels = corrupted,
                transferStates = transfers,
                engineStatus = engineStatus,
                preferredBackend = backend,
                hardwareProfile = localModelRepository.hardwareProfile(),
            )
        }
    }

    override val activeSelection: Flow<ActiveChatSelection> = combine(
        preferencesRepository.preferences,
        connectionRepository.connections,
        cloudCatalogMutable,
        authState,
        combine(endpointInfo, localRuntimeFlow) { ep, local -> ep to local },
    ) { prefs, connections, cloudCatalog, auth, (endpoint, local) ->
        val now = clock()
        val verifiedByok = connections.filter { it.isVerified }
        val pinnedConnectionId = prefs.activeConnectionId

        val useCloudExplicit = pinnedConnectionId == ModelDescriptor.SYPHER_CLOUD_CONNECTION_ID
        val pinnedConn = if (!useCloudExplicit && pinnedConnectionId != null) {
            connections.firstOrNull { it.id == pinnedConnectionId }
        } else {
            null
        }

        if (pinnedConn != null) {
            if (pinnedConn.kind == ProviderKind.LOCAL_INFERENCE && local.hasLocalRepository) {
                val transfer = local.activeTransfer
                if (!pinnedConn.isVerified) {
                    if (transfer != null) {
                        val actionLabel = if (transfer.status == LocalDownloadStatus.VERIFYING) {
                            "Verifying"
                        } else {
                            "Downloading"
                        }
                        return@combine ActiveChatSelection.Unavailable(
                            headline = "$actionLabel ${transfer.displayName}",
                            explanation = "${CuratedLocalModels.formatByteCount(transfer.bytesDownloaded)} / ${CuratedLocalModels.formatByteCount(transfer.totalBytes)} downloaded for offline inference.",
                            configuredDraftCount = connections.size,
                            verifiedCount = verifiedByok.size,
                            reason = ChatUnavailableReason.LOCAL_DOWNLOADING,
                            transferProgress = transfer,
                        )
                    }
                    local.hardwareProfile.hardwareBlockerSummary()?.let { blocker ->
                        return@combine ActiveChatSelection.Unavailable(
                            headline = "Local AI Unavailable on This Device",
                            explanation = blocker,
                            configuredDraftCount = connections.size,
                            verifiedCount = verifiedByok.size,
                            reason = ChatUnavailableReason.LOCAL_DEVICE_UNAVAILABLE,
                        )
                    }
                    if (local.engineStatus.lifecycleState == LocalEngineLifecycleState.FAILED) {
                        return@combine ActiveChatSelection.Unavailable(
                            headline = "Local Model Failed to Initialize",
                            explanation = local.engineStatus.errorMessage
                                ?: "On-device LiteRT-LM runtime failed to initialize the selected model.",
                            configuredDraftCount = connections.size,
                            verifiedCount = verifiedByok.size,
                            reason = ChatUnavailableReason.LOCAL_INIT_FAILED,
                        )
                    }
                    local.corruptedModels.firstOrNull()?.let { broken ->
                        return@combine ActiveChatSelection.Unavailable(
                            headline = "Local Model Bundle Corrupted",
                            explanation = broken.reason,
                            configuredDraftCount = connections.size,
                            verifiedCount = verifiedByok.size,
                            reason = ChatUnavailableReason.LOCAL_CORRUPTED,
                        )
                    }
                }
            }

            if (!pinnedConn.isVerified) {
                return@combine ActiveChatSelection.Unavailable(
                    headline = "Pinned Connection Not Verified",
                    explanation = "\"${pinnedConn.displayName}\" is not verified yet. Run Test Connection in Connections or switch models.",
                    configuredDraftCount = connections.size,
                    verifiedCount = verifiedByok.size,
                    reason = if (pinnedConn.kind == ProviderKind.LOCAL_INFERENCE) {
                        ChatUnavailableReason.NO_ACTIVE_PROVIDER
                    } else {
                        ChatUnavailableReason.CLOUD_UNAVAILABLE
                    },
                )
            }
            if (pinnedConn.isAuthExpired(now)) {
                val unknownExpiry = pinnedConn.oauthMetadata?.effectiveExpiryState() == OAuthExpiryState.UNKNOWN
                return@combine ActiveChatSelection.Unavailable(
                    headline = if (unknownExpiry) "OAuth Credential Invalid" else "OAuth Credential Expired",
                    explanation = if (unknownExpiry) {
                        "Your OAuth credential for \"${pinnedConn.displayName}\" has unknown or invalid expiry. Re-authorize in Connections."
                    } else {
                        "Your OAuth credential for \"${pinnedConn.displayName}\" has expired. Re-authorize in Connections (no refresh token is issued)."
                    },
                    configuredDraftCount = connections.size,
                    verifiedCount = verifiedByok.size,
                    reason = ChatUnavailableReason.CLOUD_UNAVAILABLE,
                )
            }
            if (pinnedConn.discoveredModels.isEmpty()) {
                val blocked = FreeBillingPolicy.assertDispatchEligible(pinnedConn, prefs.activeModelId.orEmpty(), now)
                if (blocked != null) {
                    return@combine ActiveChatSelection.Unavailable(
                        headline = "Model Blocked by Billing Policy",
                        explanation = blocked.userMessage,
                        configuredDraftCount = connections.size,
                        verifiedCount = verifiedByok.size,
                        reason = ChatUnavailableReason.CLOUD_UNAVAILABLE,
                    )
                }
                return@combine ActiveChatSelection.Unavailable(
                    headline = "No Models Discovered",
                    explanation = "\"${pinnedConn.displayName}\" has zero eligible models under ${pinnedConn.billingMode.name}. Refresh discovery or switch providers.",
                    configuredDraftCount = connections.size,
                    verifiedCount = verifiedByok.size,
                    reason = ChatUnavailableReason.CLOUD_UNAVAILABLE,
                )
            }
            val pinnedModelId = prefs.activeModelId
            val matchedModel = if (pinnedModelId != null) {
                pinnedConn.discoveredModels.firstOrNull { it.id == pinnedModelId }
            } else {
                null
            }
            if (pinnedModelId != null && matchedModel == null && pinnedConn.billingMode == BillingMode.FREE_ONLY) {
                val blocked = FreeBillingPolicy.assertDispatchEligible(pinnedConn, pinnedModelId, now)
                if (blocked != null) {
                    return@combine ActiveChatSelection.Unavailable(
                        headline = "Model Blocked by Billing Policy",
                        explanation = blocked.userMessage,
                        configuredDraftCount = connections.size,
                        verifiedCount = verifiedByok.size,
                        reason = ChatUnavailableReason.CLOUD_UNAVAILABLE,
                    )
                }
            }
            val model = matchedModel
                ?: pinnedConn.discoveredModels.firstOrNull {
                    FreeBillingPolicy.assertDispatchEligible(pinnedConn, it.id, now) == null
                }
                ?: pinnedConn.discoveredModels.first()
            FreeBillingPolicy.assertDispatchEligible(pinnedConn, model.id, now)?.let { failure ->
                return@combine ActiveChatSelection.Unavailable(
                    headline = "Model Blocked by Billing Policy",
                    explanation = failure.userMessage,
                    configuredDraftCount = connections.size,
                    verifiedCount = verifiedByok.size,
                    reason = ChatUnavailableReason.CLOUD_UNAVAILABLE,
                )
            }
            if (pinnedConn.kind == ProviderKind.LOCAL_INFERENCE && local.hasLocalRepository) {
                val installed = local.installedModels.firstOrNull { it.id == model.id }
                if (installed != null) {
                    val runtimeCheck = local.hardwareProfile.evaluateRuntimeEligibility(
                        modelDisplayName = installed.displayName,
                        estimatedRamMb = installed.estimatedRamMb,
                        recommendedMinDeviceRamMb = installed.recommendedMinDeviceRamMb,
                        minAvailableRamMb = installed.minAvailableRamMb,
                        requestedBackend = local.preferredBackend,
                    )
                    if (!runtimeCheck.isEligible) {
                        return@combine ActiveChatSelection.Unavailable(
                            headline = "Local AI Unavailable on This Device",
                            explanation = runtimeCheck.primaryReason
                                ?: "Device memory cannot safely run ${installed.displayName}.",
                            configuredDraftCount = connections.size,
                            verifiedCount = verifiedByok.size,
                            reason = ChatUnavailableReason.LOCAL_DEVICE_UNAVAILABLE,
                        )
                    }
                }
            }
            return@combine ActiveChatSelection.Ready(pinnedConn, model)
        }

        val cloudModels = (cloudCatalog as? CloudCatalogState.Ready)?.models.orEmpty()
        if (cloudModels.isNotEmpty() && (useCloudExplicit || pinnedConn == null)) {
            val chosen = cloudModels.firstOrNull { it.id == prefs.activeModelId }
                ?: cloudModels.firstOrNull { it.isSelectableInCatalog }
                ?: cloudModels.first()
            val modeLabel = when (auth) {
                is CloudAuthState.SignedIn -> "Saved · @${auth.username}"
                is CloudAuthState.Guest -> "Guest · Temporary"
            }
            return@combine ActiveChatSelection.CloudReady(model = chosen, modeLabel = modeLabel)
        }

        if (!useCloudExplicit) {
            val fallbackByok = verifiedByok.firstOrNull { conn ->
                !conn.isAuthExpired(now) && conn.discoveredModels.any { m ->
                    FreeBillingPolicy.assertDispatchEligible(conn, m.id, now) == null
                }
            }
            if (fallbackByok != null) {
                val chosenModel = fallbackByok.discoveredModels.firstOrNull {
                    it.id == prefs.activeModelId &&
                        FreeBillingPolicy.assertDispatchEligible(fallbackByok, it.id, now) == null
                } ?: fallbackByok.discoveredModels.first {
                    FreeBillingPolicy.assertDispatchEligible(fallbackByok, it.id, now) == null
                }
                return@combine ActiveChatSelection.Ready(fallbackByok, chosenModel)
            }
        }

        val activeTransfer = local.activeTransfer
        if (activeTransfer != null && !useCloudExplicit) {
            val actionLabel = if (activeTransfer.status == LocalDownloadStatus.VERIFYING) {
                "Verifying"
            } else {
                "Downloading"
            }
            val hwBlocker = local.hardwareProfile.hardwareBlockerSummary()
            val progressLine = "${CuratedLocalModels.formatByteCount(activeTransfer.bytesDownloaded)} / ${CuratedLocalModels.formatByteCount(activeTransfer.totalBytes)}"
            val explanation = if (hwBlocker != null) {
                "$progressLine downloaded. Note: on-device execution stays disabled on this hardware ($hwBlocker)."
            } else {
                "$progressLine downloaded for offline inference."
            }
            return@combine ActiveChatSelection.Unavailable(
                headline = "$actionLabel ${activeTransfer.displayName}",
                explanation = explanation,
                configuredDraftCount = connections.size,
                verifiedCount = verifiedByok.size,
                reason = ChatUnavailableReason.LOCAL_DOWNLOADING,
                transferProgress = activeTransfer,
            )
        }

        if (local.hasLocalRepository &&
            !useCloudExplicit &&
            local.engineStatus.lifecycleState == LocalEngineLifecycleState.FAILED &&
            local.installedModels.isNotEmpty()
        ) {
            return@combine ActiveChatSelection.Unavailable(
                headline = "Local Model Failed to Initialize",
                explanation = local.engineStatus.errorMessage
                    ?: "On-device LiteRT-LM runtime failed to initialize the downloaded model.",
                configuredDraftCount = connections.size,
                verifiedCount = verifiedByok.size,
                reason = ChatUnavailableReason.LOCAL_INIT_FAILED,
            )
        }

        if (local.hasLocalRepository && !useCloudExplicit && local.corruptedModels.isNotEmpty()) {
            val broken = local.corruptedModels.first()
            return@combine ActiveChatSelection.Unavailable(
                headline = "Local Model Bundle Corrupted",
                explanation = broken.reason,
                configuredDraftCount = connections.size,
                verifiedCount = verifiedByok.size,
                reason = ChatUnavailableReason.LOCAL_CORRUPTED,
            )
        }

        if (local.hasLocalRepository &&
            !useCloudExplicit &&
            (!endpoint.isConfigured || local.installedModels.isNotEmpty() || connections.any { it.kind == ProviderKind.LOCAL_INFERENCE })
        ) {
            local.hardwareProfile.hardwareBlockerSummary()?.let { blocker ->
                return@combine ActiveChatSelection.Unavailable(
                    headline = "Local AI Unavailable on This Device",
                    explanation = blocker,
                    configuredDraftCount = connections.size,
                    verifiedCount = verifiedByok.size,
                    reason = ChatUnavailableReason.LOCAL_DEVICE_UNAVAILABLE,
                )
            }
            val firstInstalled = local.installedModels.firstOrNull()
            if (firstInstalled != null) {
                val runtimeCheck = local.hardwareProfile.evaluateRuntimeEligibility(
                    modelDisplayName = firstInstalled.displayName,
                    estimatedRamMb = firstInstalled.estimatedRamMb,
                    recommendedMinDeviceRamMb = firstInstalled.recommendedMinDeviceRamMb,
                    minAvailableRamMb = firstInstalled.minAvailableRamMb,
                    requestedBackend = local.preferredBackend,
                )
                if (!runtimeCheck.isEligible) {
                    return@combine ActiveChatSelection.Unavailable(
                        headline = "Local AI Unavailable on This Device",
                        explanation = runtimeCheck.primaryReason
                            ?: "Device memory cannot safely run ${firstInstalled.displayName}.",
                        configuredDraftCount = connections.size,
                        verifiedCount = verifiedByok.size,
                        reason = ChatUnavailableReason.LOCAL_DEVICE_UNAVAILABLE,
                    )
                }
            }
        }

        val (headline, explanation, reason) = when {
            !endpoint.isConfigured && verifiedByok.isEmpty() -> Triple(
                "No Active AI Provider",
                "No Sypher Cloud gateway URL is configured in this build, and no local or BYOK providers are ready. Download an offline model or add a connection in Connections.",
                ChatUnavailableReason.NO_ACTIVE_PROVIDER,
            )
            cloudCatalog is CloudCatalogState.Loading -> Triple(
                "Connecting to Sypher Cloud",
                "Discovering enabled models from Sypher Cloud...",
                ChatUnavailableReason.CLOUD_UNAVAILABLE,
            )
            cloudCatalog is CloudCatalogState.Error -> Triple(
                "Sypher Cloud Unavailable",
                cloudCatalog.message,
                ChatUnavailableReason.CLOUD_UNAVAILABLE,
            )
            cloudCatalog is CloudCatalogState.Empty -> Triple(
                "No Cloud Models Enabled",
                cloudCatalog.reason,
                ChatUnavailableReason.CLOUD_UNAVAILABLE,
            )
            verifiedByok.any { it.isAuthExpired(now) } -> Triple(
                "OAuth Credential Expired",
                "Your OAuth credential has expired. Re-authorize in Connections (no refresh token is issued).",
                ChatUnavailableReason.CLOUD_UNAVAILABLE,
            )
            else -> Triple(
                "No Verified Provider",
                "Verify a BYOK connection, download an on-device model in Connections, or configure Sypher Cloud to start chatting.",
                ChatUnavailableReason.NO_ACTIVE_PROVIDER,
            )
        }
        ActiveChatSelection.Unavailable(
            headline = headline,
            explanation = explanation,
            configuredDraftCount = connections.size,
            verifiedCount = verifiedByok.size,
            reason = reason,
        )
    }

    override val isStreaming: Flow<Boolean> = combine(
        cloudStreamingFlagMutable,
        byokChatRepository.isStreaming,
    ) { cloudStreaming, byokStreaming ->
        cloudStreaming || byokStreaming
    }

    override val messages: Flow<List<ChatMessage>> = combine(
        activeSelection,
        authState,
        guestMessagesMutable,
        signedInMessagesMutable,
        combine(cloudStreamingDraftMutable, byokChatRepository.messages) { draft, byok -> draft to byok },
    ) { selection, auth, guestMsgs, signedInMsgs, (draft, byokMsgs) ->
        if (selection is ActiveChatSelection.Ready) {
            byokMsgs
        } else {
            val base = when (auth) {
                is CloudAuthState.SignedIn -> signedInMsgs
                is CloudAuthState.Guest -> guestMsgs
            }
            if (draft == null) base else base + draft
        }
    }

    override fun promptStarters(): List<PromptStarter> = byokChatRepository.promptStarters()

    override suspend fun continueAsGuest(): CloudAuthResult {
        preferencesRepository.setHasChosenAccessMode(true)
        authNoticeState.value = null
        val current = authState.value
        if (current is CloudAuthState.SignedIn) {
            signOut()
        }
        val baseUrl = endpointInfo.value.effectiveUrl
            ?: return CloudAuthResult.Success
        return when (val tokenOutcome = ensureAccessToken(baseUrl)) {
            is CloudApiOutcome.Success -> {
                refreshModels(force = false)
                CloudAuthResult.Success
            }
            is CloudApiOutcome.Error -> CloudAuthResult.Failure(
                code = tokenOutcome.code,
                message = tokenOutcome.message,
            )
        }
    }

    override suspend fun signIn(username: String, password: String): CloudAuthResult {
        val baseUrl = endpointInfo.value.effectiveUrl
            ?: return CloudAuthResult.Failure(
                code = "NOT_CONFIGURED",
                message = "Configure a Sypher Cloud endpoint first before signing in.",
            )
        val cleanUser = username.trim()
        if (cleanUser.isEmpty() || password.isEmpty()) {
            return CloudAuthResult.Failure("INVALID_INPUT", "Enter both username and password.")
        }

        val guestSnapshot = snapshotGuestChatBeforeAuth()
        val outcome = apiClient.login(baseUrl, cleanUser, password)
        return handleAccountAuthOutcome(baseUrl, outcome, guestSnapshot)
    }

    override suspend fun register(username: String, password: String): CloudAuthResult {
        val baseUrl = endpointInfo.value.effectiveUrl
            ?: return CloudAuthResult.Failure(
                code = "NOT_CONFIGURED",
                message = "Configure a Sypher Cloud endpoint first before creating an account.",
            )
        val cleanUser = username.trim()
        if (cleanUser.length < 3 || password.length < 8) {
            return CloudAuthResult.Failure(
                "INVALID_INPUT",
                "Username must be at least 3 characters and password at least 8 characters.",
            )
        }

        val guestSnapshot = snapshotGuestChatBeforeAuth()
        val outcome = apiClient.register(baseUrl, cleanUser, password)
        return handleAccountAuthOutcome(baseUrl, outcome, guestSnapshot)
    }

    private data class GuestSnapshot(
        val importBatchId: String,
        val messages: List<ChatMessage>,
        val modelId: String?,
    )

    private fun snapshotGuestChatBeforeAuth(): GuestSnapshot? {
        if (authState.value !is CloudAuthState.Guest) return null
        val eligible = guestMessagesMutable.value.filter {
            it.status != ChatMessageStatus.STREAMING && (it.role == ChatRole.USER || it.role == ChatRole.ASSISTANT)
        }
        if (eligible.isEmpty()) return null
        val modelId = eligible.lastOrNull { !it.modelId.isNullOrBlank() }?.modelId
        return GuestSnapshot(
            importBatchId = guestImportBatchId,
            messages = eligible,
            modelId = modelId,
        )
    }

    private suspend fun handleAccountAuthOutcome(
        baseUrl: String,
        outcome: CloudApiOutcome<AuthResponseDto>,
        guestSnapshot: GuestSnapshot?,
    ): CloudAuthResult {
        return when (outcome) {
            is CloudApiOutcome.Error -> CloudAuthResult.Failure(outcome.code, outcome.message)
            is CloudApiOutcome.Success -> {
                cancelActiveResponse()
                val dto = outcome.data
                val userId = dto.user?.id
                    ?: return CloudAuthResult.Failure("MALFORMED_AUTH", "Missing user profile in response.")

                // Clear any previous user's in-memory state cleanly before activating new account
                savedConversationsMutable.value = emptyList()
                activeConversationIdMutable.value = null
                signedInMessagesMutable.value = emptyList()
                hasMoreOlderMessagesMutable.value = false
                messagesNextCursor = null
                conversationErrorMutable.value = null

                val sealedOk = tokenMutex.withLock {
                    sessionVault.saveSessionTokens(
                        meta = CloudSessionMetadata(
                            mode = CloudAccessMode.SIGNED_IN,
                            sessionId = dto.sessionId,
                            userId = userId,
                            username = dto.user.username,
                            guestId = null,
                            accessExpiresAtEpochMs = dto.accessExpiresAtEpochMs,
                            refreshExpiresAtEpochMs = dto.refreshExpiresAtEpochMs,
                        ),
                        accessToken = dto.accessToken,
                        refreshToken = dto.refreshToken,
                    )
                }
                if (!sealedOk) {
                    return CloudAuthResult.Failure(
                        "KEYSTORE_ERROR",
                        "Failed to seal session tokens inside Android Keystore.",
                    )
                }

                dto.quota?.toDomain()?.let { quotaState.value = it }
                authNoticeState.value = null
                preferencesRepository.setHasChosenAccessMode(true)

                if (guestSnapshot != null) {
                    transferErrorMutable.value = null
                    pendingTransferMutable.value = GuestTransferOffer(
                        importBatchId = guestSnapshot.importBatchId,
                        messages = guestSnapshot.messages,
                        activeModelId = guestSnapshot.modelId,
                        targetUsername = dto.user.username,
                    )
                } else {
                    guestMessagesMutable.value = emptyList()
                    guestImportBatchId = UUID.randomUUID().toString()
                }

                hydrateSignedInCache(userId)
                refreshModels(force = false)
                loadConversationsForUser(userId = userId)
                CloudAuthResult.Success
            }
        }
    }

    override suspend fun signOut() {
        cancelActiveResponse()
        val previousUserId = signedInUserOrNull()?.first
        val baseUrl = endpointInfo.value.effectiveUrl
        if (baseUrl != null) {
            val access = sessionVault.withAccessToken { it }
            if (!access.isNullOrBlank()) {
                runCatching { apiClient.logout(baseUrl, access) }
            }
        }
        tokenMutex.withLock {
            sessionVault.clearSession()
        }
        if (!previousUserId.isNullOrBlank()) {
            accountCacheStore.clearUserCache(previousUserId)
        }
        savedConversationsMutable.value = emptyList()
        hasMoreConversationsMutable.value = false
        conversationsNextCursor = null
        activeConversationIdMutable.value = null
        signedInMessagesMutable.value = emptyList()
        hasMoreOlderMessagesMutable.value = false
        messagesNextCursor = null
        conversationErrorMutable.value = null
        pendingTransferMutable.value = null
        transferErrorMutable.value = null
        guestMessagesMutable.value = emptyList()
        guestImportBatchId = UUID.randomUUID().toString()
        quotaState.value = null
        authNoticeState.value = null

        if (baseUrl != null) {
            refreshModels(force = false)
        }
    }

    override suspend fun approveGuestTransfer(): GuestTransferOutcome {
        val offer = pendingTransferMutable.value ?: return GuestTransferOutcome.Empty
        val signedIn = signedInUserOrNull()
            ?: return GuestTransferOutcome.Failed("Sign in first to save the guest conversation.")
        val userId = signedIn.first
        val baseUrl = endpointInfo.value.effectiveUrl
            ?: return GuestTransferOutcome.Failed("Sypher Cloud endpoint is not configured.")

        isTransferringMutable.value = true
        transferErrorMutable.value = null
        return try {
            val title = offer.messages
                .firstOrNull { it.role == ChatRole.USER }
                ?.content
                ?.replace(Regex("\\s+"), " ")
                ?.trim()
                ?.take(60)
                ?.ifBlank { "Imported Guest Chat" }
                ?: "Imported Guest Chat"

            val outcome = withAuthorizedCall(baseUrl) { token ->
                apiClient.importConversation(
                    baseUrl = baseUrl,
                    accessToken = token,
                    importBatchId = offer.importBatchId,
                    title = title,
                    activeModelId = offer.activeModelId,
                    messages = offer.messages,
                )
            }

            when (outcome) {
                is CloudApiOutcome.Error -> {
                    transferErrorMutable.value = outcome.message
                    GuestTransferOutcome.Failed(outcome.message)
                }
                is CloudApiOutcome.Success -> {
                    val summary = outcome.data.conversation.toDomain()
                    // Transfer succeeded: now clear guest temporary buffer and open saved conversation
                    pendingTransferMutable.value = null
                    transferErrorMutable.value = null
                    guestMessagesMutable.value = emptyList()
                    guestImportBatchId = UUID.randomUUID().toString()
                    activeConversationIdMutable.value = summary.id
                    signedInMessagesMutable.value = offer.messages
                    accountCacheStore.saveConversationMessages(userId, summary.id, offer.messages)
                    loadConversationsForUser(userId = userId)
                    openConversation(summary.id)
                    GuestTransferOutcome.Saved(summary, deduplicated = outcome.data.deduplicated)
                }
            }
        } finally {
            isTransferringMutable.value = false
        }
    }

    override suspend fun declineGuestTransfer() {
        pendingTransferMutable.value = null
        transferErrorMutable.value = null
        guestMessagesMutable.value = emptyList()
        guestImportBatchId = UUID.randomUUID().toString()
    }

    override fun dismissGuestBanner() {
        guestBannerDismissedMutable.value = true
    }

    override fun dismissAuthNotice() {
        authNoticeState.value = null
    }

    override fun dismissConversationError() {
        conversationErrorMutable.value = null
    }

    override suspend fun setCloudEndpointOverride(rawUrl: String?): Result<Unit> {
        val trimmed = rawUrl?.trim()?.trimEnd('/').orEmpty()
        if (trimmed.isEmpty()) {
            val prevEffective = endpointInfo.value.effectiveUrl
            val nextEffective = endpointInfo.value.buildConfiguredUrl
            if (prevEffective != nextEffective) {
                resetEndpointSessionState()
            }
            preferencesRepository.setCloudEndpointOverride(null)
            return Result.success(Unit)
        }
        val validated = apiClient.validateEndpoint(trimmed)
        if (validated.isFailure) {
            return Result.failure(validated.exceptionOrNull()!!)
        }
        val normalized = validated.getOrThrow().baseUrl
        val prevEffective = endpointInfo.value.effectiveUrl
        // If changing endpoint URL while holding an old session from another server, reset session cleanly
        if (prevEffective != normalized) {
            resetEndpointSessionState()
        }
        preferencesRepository.setCloudEndpointOverride(normalized)
        if (prevEffective == normalized) {
            scope.launch { refreshModels(force = true) }
        }
        return Result.success(Unit)
    }

    private suspend fun resetEndpointSessionState() {
        tokenMutex.withLock { sessionVault.clearSession() }
        savedConversationsMutable.value = emptyList()
        hasMoreConversationsMutable.value = false
        conversationsNextCursor = null
        activeConversationIdMutable.value = null
        signedInMessagesMutable.value = emptyList()
        hasMoreOlderMessagesMutable.value = false
        messagesNextCursor = null
        pendingTransferMutable.value = null
        transferErrorMutable.value = null
        quotaState.value = null
    }

    private suspend fun signedInUserOrNull(): Pair<String, String>? {
        val meta = sessionVault.metadata.first()
        val uid = meta.userId
        return if (meta.mode == CloudAccessMode.SIGNED_IN && !uid.isNullOrBlank()) {
            uid to (meta.username ?: "account")
        } else {
            null
        }
    }

    override suspend fun refreshModels(force: Boolean) {
        val baseUrl = endpointInfo.value.effectiveUrl
        if (baseUrl == null) {
            cloudCatalogMutable.value = CloudCatalogState.Unconfigured
            return
        }

        cloudCatalogMutable.value = CloudCatalogState.Loading
        val outcome = withAuthorizedCall(baseUrl) { token ->
            apiClient.fetchModels(baseUrl = baseUrl, accessToken = token, forceRefresh = force)
        }

        when (outcome) {
            is CloudApiOutcome.Error -> {
                cloudCatalogMutable.value = CloudCatalogState.Error(
                    message = outcome.message,
                    isOffline = outcome.isOffline,
                )
            }
            is CloudApiOutcome.Success -> {
                val dto = outcome.data
                dto.quota?.toDomain()?.let { quotaState.value = it }
                val models = dto.models.map { it.toDomain() }
                val billingMode = parseBillingMode(dto.billingMode)
                val sources = dto.sources.map { it.toDomain() }
                cloudCatalogMutable.value = when {
                    dto.status == "no_upstream_providers_configured" -> {
                        val hasBillingBlocked = sources.any { it.availabilityState == AvailabilityState.BILLING_BLOCKED }
                        CloudCatalogState.Empty(
                            reason = if (hasBillingBlocked && billingMode == BillingMode.FREE_ONLY) {
                                "Sypher Cloud gateway is reachable, but configured upstream providers are blocked under FREE_ONLY billing mode."
                            } else {
                                "Sypher Cloud gateway is reachable, but no upstream AI provider keys are configured on the server yet."
                            },
                            billingMode = billingMode,
                            configuredProviders = dto.configuredProviders,
                            sources = sources,
                            warnings = dto.warnings,
                        )
                    }
                    dto.status == "error" && models.isEmpty() ->
                        CloudCatalogState.Error(
                            message = dto.warnings.firstOrNull()
                                ?: "Configured upstream AI providers are currently unreachable. Please retry shortly.",
                            isOffline = false,
                        )
                    models.isEmpty() ->
                        CloudCatalogState.Empty(
                            reason = dto.warnings.firstOrNull()
                                ?: "Sypher Cloud returned zero enabled models.",
                            billingMode = billingMode,
                            configuredProviders = dto.configuredProviders,
                            sources = sources,
                            warnings = dto.warnings,
                        )
                    else -> CloudCatalogState.Ready(
                        models = models,
                        warnings = dto.warnings,
                        billingMode = billingMode,
                        configuredProviders = dto.configuredProviders,
                        sources = sources,
                        refreshedAtEpochMs = dto.refreshedAtEpochMs,
                    )
                }
            }
        }
    }

    override suspend fun refreshSessionQuota() {
        val baseUrl = endpointInfo.value.effectiveUrl ?: return
        val outcome = withAuthorizedCall(baseUrl) { token ->
            apiClient.getSessionInfo(baseUrl, token)
        }
        if (outcome is CloudApiOutcome.Success) {
            outcome.data.quota?.toDomain()?.let { quotaState.value = it }
        }
    }

    override suspend fun loadConversations(refresh: Boolean) {
        val signedIn = signedInUserOrNull() ?: return
        loadConversationsForUser(signedIn.first)
    }

    private suspend fun loadConversationsForUser(userId: String) {
        val baseUrl = endpointInfo.value.effectiveUrl ?: return

        isConversationsLoadingMutable.value = true
        conversationErrorMutable.value = null
        try {
            val outcome = withAuthorizedCall(baseUrl) { token ->
                apiClient.listConversations(baseUrl, token, limit = 20, cursor = null)
            }
            when (outcome) {
                is CloudApiOutcome.Error -> conversationErrorMutable.value = outcome.message
                is CloudApiOutcome.Success -> {
                    if (signedInUserOrNull()?.first != userId) return
                    val list = outcome.data.conversations.map { it.toDomain() }
                    savedConversationsMutable.value = list
                    hasMoreConversationsMutable.value = outcome.data.hasMore
                    conversationsNextCursor = outcome.data.nextCursor
                    accountCacheStore.saveConversations(
                        userId = userId,
                        conversations = list,
                        activeConversationId = activeConversationIdMutable.value,
                    )
                }
            }
        } finally {
            isConversationsLoadingMutable.value = false
        }
    }

    override suspend fun loadMoreConversations() {
        val userId = signedInUserOrNull()?.first ?: return
        val baseUrl = endpointInfo.value.effectiveUrl ?: return
        val cursor = conversationsNextCursor ?: return
        if (isConversationsLoadingMutable.value) return

        isConversationsLoadingMutable.value = true
        try {
            val outcome = withAuthorizedCall(baseUrl) { token ->
                apiClient.listConversations(baseUrl, token, limit = 20, cursor = cursor)
            }
            when (outcome) {
                is CloudApiOutcome.Error -> conversationErrorMutable.value = outcome.message
                is CloudApiOutcome.Success -> {
                    if (signedInUserOrNull()?.first != userId) return
                    val merged = (savedConversationsMutable.value + outcome.data.conversations.map { it.toDomain() })
                        .distinctBy { it.id }
                    savedConversationsMutable.value = merged
                    hasMoreConversationsMutable.value = outcome.data.hasMore
                    conversationsNextCursor = outcome.data.nextCursor
                    accountCacheStore.saveConversations(userId, merged, activeConversationIdMutable.value)
                }
            }
        } finally {
            isConversationsLoadingMutable.value = false
        }
    }

    override suspend fun openConversation(conversationId: String) {
        val userId = signedInUserOrNull()?.first ?: return
        cancelActiveResponse()
        activeConversationIdMutable.value = conversationId
        hasMoreOlderMessagesMutable.value = false
        messagesNextCursor = null
        conversationErrorMutable.value = null

        val cached = accountCacheStore.loadSnapshot(userId).messagesByConversation[conversationId]
        if (!cached.isNullOrEmpty()) {
            signedInMessagesMutable.value = cached
        }

        val baseUrl = endpointInfo.value.effectiveUrl ?: return
        isMessagesLoadingMutable.value = true
        try {
            val outcome = withAuthorizedCall(baseUrl) { token ->
                apiClient.getConversationMessages(
                    baseUrl = baseUrl,
                    accessToken = token,
                    conversationId = conversationId,
                    limit = 50,
                    cursor = null,
                )
            }
            if (signedInUserOrNull()?.first != userId) return
            when (outcome) {
                is CloudApiOutcome.Error -> {
                    if (outcome.httpStatus == 404) {
                        savedConversationsMutable.value = savedConversationsMutable.value.filterNot { it.id == conversationId }
                        activeConversationIdMutable.value = null
                        signedInMessagesMutable.value = emptyList()
                        accountCacheStore.removeConversation(userId, conversationId)
                    }
                    conversationErrorMutable.value = outcome.message
                }
                is CloudApiOutcome.Success -> {
                    val msgs = outcome.data.messages.map { it.toDomain(conversationId) }
                    signedInMessagesMutable.value = msgs
                    hasMoreOlderMessagesMutable.value = outcome.data.hasMore
                    messagesNextCursor = outcome.data.nextCursor
                    accountCacheStore.saveConversationMessages(userId, conversationId, msgs)
                }
            }
        } finally {
            isMessagesLoadingMutable.value = false
        }
    }

    override suspend fun loadOlderMessages() {
        val userId = signedInUserOrNull()?.first ?: return
        val convId = activeConversationIdMutable.value ?: return
        val baseUrl = endpointInfo.value.effectiveUrl ?: return
        val cursor = messagesNextCursor ?: return
        if (isMessagesLoadingMutable.value) return

        isMessagesLoadingMutable.value = true
        try {
            val outcome = withAuthorizedCall(baseUrl) { token ->
                apiClient.getConversationMessages(
                    baseUrl = baseUrl,
                    accessToken = token,
                    conversationId = convId,
                    limit = 50,
                    cursor = cursor,
                )
            }
            if (signedInUserOrNull()?.first != userId) return
            when (outcome) {
                is CloudApiOutcome.Error -> conversationErrorMutable.value = outcome.message
                is CloudApiOutcome.Success -> {
                    val older = outcome.data.messages.map { it.toDomain(convId) }
                    val existingIds = signedInMessagesMutable.value.mapTo(HashSet()) { it.id }
                    val merged = older.filterNot { it.id in existingIds } + signedInMessagesMutable.value
                    signedInMessagesMutable.value = merged
                    hasMoreOlderMessagesMutable.value = outcome.data.hasMore
                    messagesNextCursor = outcome.data.nextCursor
                    accountCacheStore.saveConversationMessages(userId, convId, merged)
                }
            }
        } finally {
            isMessagesLoadingMutable.value = false
        }
    }

    override suspend fun startNewConversation() {
        cancelActiveResponse()
        if (signedInUserOrNull() != null) {
            activeConversationIdMutable.value = null
            signedInMessagesMutable.value = emptyList()
            hasMoreOlderMessagesMutable.value = false
            messagesNextCursor = null
            conversationErrorMutable.value = null
        } else {
            guestMessagesMutable.value = emptyList()
            guestImportBatchId = UUID.randomUUID().toString()
        }
    }

    override suspend fun renameConversation(conversationId: String, newTitle: String): Result<Unit> {
        val userId = signedInUserOrNull()?.first
            ?: return Result.failure(IllegalStateException("Sign in to rename conversations."))
        val baseUrl = endpointInfo.value.effectiveUrl
            ?: return Result.failure(IllegalStateException("Sypher Cloud endpoint is not configured."))
        val clean = newTitle.trim()
        if (clean.isEmpty()) return Result.failure(IllegalArgumentException("Title cannot be empty."))

        return when (
            val outcome = withAuthorizedCall(baseUrl) { token ->
                apiClient.renameConversation(baseUrl, token, conversationId, clean)
            }
        ) {
            is CloudApiOutcome.Error -> Result.failure(IllegalStateException(outcome.message))
            is CloudApiOutcome.Success -> {
                val updatedSummary = outcome.data.toDomain()
                val updatedList = savedConversationsMutable.value.map {
                    if (it.id == conversationId) updatedSummary else it
                }
                savedConversationsMutable.value = updatedList
                accountCacheStore.saveConversations(userId, updatedList, activeConversationIdMutable.value)
                Result.success(Unit)
            }
        }
    }

    override suspend fun deleteConversation(conversationId: String): Result<Unit> {
        val userId = signedInUserOrNull()?.first
            ?: return Result.failure(IllegalStateException("Sign in to delete conversations."))
        val baseUrl = endpointInfo.value.effectiveUrl
            ?: return Result.failure(IllegalStateException("Sypher Cloud endpoint is not configured."))

        if (activeConversationIdMutable.value == conversationId) {
            cancelActiveResponse()
        }

        return when (
            val outcome = withAuthorizedCall(baseUrl) { token ->
                apiClient.deleteConversation(baseUrl, token, conversationId)
            }
        ) {
            is CloudApiOutcome.Error -> {
                if (outcome.httpStatus == 404) {
                    removeLocalConversationState(userId, conversationId)
                    Result.success(Unit)
                } else {
                    Result.failure(IllegalStateException(outcome.message))
                }
            }
            is CloudApiOutcome.Success -> {
                removeLocalConversationState(userId, conversationId)
                Result.success(Unit)
            }
        }
    }

    private suspend fun removeLocalConversationState(userId: String, conversationId: String) {
        savedConversationsMutable.value = savedConversationsMutable.value.filterNot { it.id == conversationId }
        if (activeConversationIdMutable.value == conversationId) {
            activeConversationIdMutable.value = null
            signedInMessagesMutable.value = emptyList()
            hasMoreOlderMessagesMutable.value = false
            messagesNextCursor = null
        }
        accountCacheStore.removeConversation(userId, conversationId)
    }

    override suspend fun selectCloudModel(modelId: String) {
        preferencesRepository.setActiveSelection(
            connectionId = ModelDescriptor.SYPHER_CLOUD_CONNECTION_ID,
            modelId = modelId,
        )
    }

    override suspend fun sendMessage(
        rawPrompt: String,
        systemDirective: String?,
    ): ChatDispatchResult {
        val selection = activeSelection.first()
        if (selection is ActiveChatSelection.Ready) {
            return byokChatRepository.sendMessage(rawPrompt, systemDirective)
        }
        if (selection !is ActiveChatSelection.CloudReady) {
            val unavail = selection as ActiveChatSelection.Unavailable
            return ChatDispatchResult.ProviderUnavailable(unavail.headline, unavail.explanation)
        }

        return dispatchMutex.withLock {
            val trimmed = rawPrompt.trim()
            if (trimmed.isEmpty()) {
                return@withLock ChatDispatchResult.ValidationError("Enter a prompt message before sending.")
            }
            if (cloudStreamingFlagMutable.value) {
                return@withLock ChatDispatchResult.ValidationError("Cancel or wait for the active response first.")
            }

            val baseUrl = endpointInfo.value.effectiveUrl
                ?: return@withLock ChatDispatchResult.ProviderUnavailable(
                    "Sypher Cloud Not Configured",
                    "Configure a Sypher Cloud gateway URL or verify a BYOK connection.",
                )

            val accessToken = when (val tokenOutcome = ensureAccessToken(baseUrl)) {
                is CloudApiOutcome.Success -> tokenOutcome.data
                is CloudApiOutcome.Error -> return@withLock ChatDispatchResult.ProviderUnavailable(
                    "Session Unavailable",
                    tokenOutcome.message,
                )
            }

            val now = clock()
            val userMsgId = UUID.randomUUID().toString()
            val modelId = selection.model.id
            val signedInUserId = signedInUserOrNull()?.first

            val conversationId = if (signedInUserId != null) {
                var convId = activeConversationIdMutable.value
                if (convId == null) {
                    val created = withAuthorizedCall(baseUrl) { token ->
                        apiClient.createConversation(
                            baseUrl = baseUrl,
                            accessToken = token,
                            id = null,
                            title = deriveTitle(trimmed),
                            activeModelId = modelId,
                        )
                    }
                    when (created) {
                        is CloudApiOutcome.Error -> {
                            return@withLock ChatDispatchResult.ProviderUnavailable(
                                "Conversation Sync Failed",
                                created.message,
                            )
                        }
                        is CloudApiOutcome.Success -> {
                            val summary = created.data.toDomain()
                            convId = summary.id
                            activeConversationIdMutable.value = convId
                            savedConversationsMutable.value = listOf(summary) + savedConversationsMutable.value
                        }
                    }
                }
                convId
            } else {
                null
            }

            val userMsg = ChatMessage(
                id = userMsgId,
                role = ChatRole.USER,
                content = trimmed,
                status = ChatMessageStatus.COMPLETED,
                statusLabel = "You",
                timestampEpochMs = now,
                modelId = modelId,
                connectionId = ModelDescriptor.SYPHER_CLOUD_CONNECTION_ID,
                sourceId = selection.model.sourceId,
                billingTier = selection.model.billingTier,
                upstreamModelId = selection.model.upstreamModelId,
            )

            val priorHistory = appendMessageForActiveMode(signedInUserId, conversationId, userMsg)
            launchCloudStream(
                baseUrl = baseUrl,
                initialAccessToken = accessToken,
                modelId = modelId,
                initialSourceId = selection.model.sourceId,
                initialBillingTier = selection.model.billingTier,
                initialUpstreamModelId = selection.model.upstreamModelId,
                conversationHistory = priorHistory,
                userMessageId = userMsgId,
                conversationId = conversationId,
                signedInUserIdAtStart = signedInUserId,
                systemDirective = systemDirective,
            )
        }
    }

    override suspend fun cancelActiveResponse() {
        byokChatRepository.cancelActiveResponse()
        val job = activeCloudJob
        if (job != null && job.isActive) {
            job.cancel(CancellationException("Cancelled by user."))
            job.join()
        }
    }

    override suspend fun retryLastTurn(): ChatDispatchResult {
        val selection = activeSelection.first()
        if (selection is ActiveChatSelection.Ready) {
            return byokChatRepository.retryLastTurn()
        }
        if (selection !is ActiveChatSelection.CloudReady) {
            val unavail = selection as ActiveChatSelection.Unavailable
            return ChatDispatchResult.ProviderUnavailable(unavail.headline, unavail.explanation)
        }

        return dispatchMutex.withLock {
            if (cloudStreamingFlagMutable.value) {
                return@withLock ChatDispatchResult.ValidationError("A response is already streaming.")
            }
            val signedInUserId = signedInUserOrNull()?.first
            val currentList = if (signedInUserId != null) {
                signedInMessagesMutable.value
            } else {
                guestMessagesMutable.value
            }
            val last = currentList.lastOrNull()
                ?: return@withLock ChatDispatchResult.ValidationError("Nothing to retry yet.")
            if (last.status != ChatMessageStatus.FAILED && last.status != ChatMessageStatus.CANCELLED) {
                return@withLock ChatDispatchResult.ValidationError("The latest response did not fail or cancel.")
            }
            val trimmedHistory = currentList.dropLast(1)
            val lastUser = trimmedHistory.lastOrNull { it.role == ChatRole.USER }
                ?: return@withLock ChatDispatchResult.ValidationError("No prompt message found to retry.")

            val baseUrl = endpointInfo.value.effectiveUrl
                ?: return@withLock ChatDispatchResult.ProviderUnavailable("Sypher Cloud Not Configured", "Missing endpoint.")
            val token = when (val tokenOutcome = ensureAccessToken(baseUrl)) {
                is CloudApiOutcome.Success -> tokenOutcome.data
                is CloudApiOutcome.Error -> return@withLock ChatDispatchResult.ProviderUnavailable(
                    "Session Unavailable",
                    tokenOutcome.message,
                )
            }

            if (signedInUserId != null) {
                signedInMessagesMutable.value = trimmedHistory
                val convId = activeConversationIdMutable.value
                if (convId != null) {
                    accountCacheStore.saveConversationMessages(signedInUserId, convId, trimmedHistory)
                }
            } else {
                guestMessagesMutable.value = trimmedHistory
            }

            launchCloudStream(
                baseUrl = baseUrl,
                initialAccessToken = token,
                modelId = selection.model.id,
                initialSourceId = selection.model.sourceId,
                initialBillingTier = selection.model.billingTier,
                initialUpstreamModelId = selection.model.upstreamModelId,
                conversationHistory = trimmedHistory,
                userMessageId = lastUser.id,
                conversationId = if (signedInUserId != null) activeConversationIdMutable.value else null,
                signedInUserIdAtStart = signedInUserId,
                systemDirective = null,
                assistantMessageIdOverride = last.id,
            )
        }
    }

    override suspend fun clearSession() {
        val selection = activeSelection.first()
        if (selection is ActiveChatSelection.Ready) {
            byokChatRepository.clearSession()
            return
        }
        startNewConversation()
    }

    private fun appendMessageForActiveMode(
        signedInUserId: String?,
        conversationId: String?,
        msg: ChatMessage,
    ): List<ChatMessage> {
        return if (signedInUserId != null) {
            val next = signedInMessagesMutable.value + msg
            signedInMessagesMutable.value = next
            if (conversationId != null) {
                scope.launch {
                    accountCacheStore.saveConversationMessages(signedInUserId, conversationId, next)
                }
            }
            next
        } else {
            val next = guestMessagesMutable.value + msg
            guestMessagesMutable.value = next
            next
        }
    }

    private fun launchCloudStream(
        baseUrl: String,
        initialAccessToken: String,
        modelId: String,
        initialSourceId: String? = null,
        initialBillingTier: BillingTier = BillingTier.UNKNOWN,
        initialUpstreamModelId: String? = null,
        conversationHistory: List<ChatMessage>,
        userMessageId: String,
        conversationId: String?,
        signedInUserIdAtStart: String?,
        systemDirective: String?,
        assistantMessageIdOverride: String? = null,
    ): ChatDispatchResult.Started {
        val assistantId = assistantMessageIdOverride ?: UUID.randomUUID().toString()
        val wireMessages = buildWireMessages(conversationHistory)

        cloudStreamingFlagMutable.value = true
        cloudStreamingDraftMutable.value = ChatMessage(
            id = assistantId,
            role = ChatRole.ASSISTANT,
            content = "",
            status = ChatMessageStatus.STREAMING,
            statusLabel = "$modelId · Streaming...",
            timestampEpochMs = clock(),
            modelId = modelId,
            connectionId = ModelDescriptor.SYPHER_CLOUD_CONNECTION_ID,
            sourceId = initialSourceId,
            billingTier = initialBillingTier,
            upstreamModelId = initialUpstreamModelId,
        )

        activeCloudJob = scope.launch {
            val buffer = StringBuilder()
            var latestUsage: GatewayUsage? = null
            var finalized = false
            var tokenToUse = initialAccessToken
            var retriedAuth = false
            var resolvedModelId = modelId

            try {
                while (true) {
                    var needsRefreshRetry = false
                    apiClient.streamChat(
                        baseUrl = baseUrl,
                        accessToken = tokenToUse,
                        modelId = modelId,
                        messages = wireMessages,
                        systemDirective = systemDirective,
                        conversationId = conversationId,
                        userMessageId = userMessageId,
                        assistantMessageId = assistantId,
                        sourceId = null,
                        allowFallback = true,
                    ).collect { cloudEvent ->
                        if (finalized) return@collect
                        when (cloudEvent) {
                            CloudStreamEvent.Unauthorized -> {
                                if (!retriedAuth) {
                                    retriedAuth = true
                                    needsRefreshRetry = true
                                } else {
                                    finalized = true
                                    val failed = ChatMessage(
                                        id = assistantId,
                                        role = ChatRole.ERROR,
                                        content = "Your Sypher Cloud session expired. Sign in again or retry as guest.",
                                        status = ChatMessageStatus.FAILED,
                                        statusLabel = "$resolvedModelId · Session Expired",
                                        timestampEpochMs = clock(),
                                        modelId = resolvedModelId,
                                        connectionId = ModelDescriptor.SYPHER_CLOUD_CONNECTION_ID,
                                        retryable = true,
                                        sourceId = initialSourceId,
                                        billingTier = initialBillingTier,
                                        upstreamModelId = initialUpstreamModelId,
                                    )
                                    finalizeStreamMessage(signedInUserIdAtStart, conversationId, failed)
                                }
                            }
                            is CloudStreamEvent.QuotaUpdated -> {
                                quotaState.value = cloudEvent.quota
                            }
                            is CloudStreamEvent.GatewayEvent -> when (val ev = cloudEvent.event) {
                                is GatewayStreamEvent.Started -> {
                                    if (ev.modelId.isNotBlank() && ev.modelId != resolvedModelId) {
                                        resolvedModelId = ev.modelId
                                        cloudStreamingDraftMutable.value = cloudStreamingDraftMutable.value?.copy(
                                            modelId = resolvedModelId,
                                            statusLabel = "$resolvedModelId · Streaming...",
                                        )
                                    }
                                }
                                is GatewayStreamEvent.Usage -> {
                                    latestUsage = mergeUsage(latestUsage, ev.usage)
                                    cloudStreamingDraftMutable.value = cloudStreamingDraftMutable.value?.copy(
                                        inputTokens = latestUsage?.inputTokens,
                                        outputTokens = latestUsage?.outputTokens,
                                        totalTokens = latestUsage?.resolvedTotalTokens,
                                    )
                                }
                                is GatewayStreamEvent.Delta -> {
                                    if (buffer.length + ev.text.length <= maxAssistantBufferChars) {
                                        buffer.append(ev.text)
                                        cloudStreamingDraftMutable.value = cloudStreamingDraftMutable.value?.copy(
                                            content = buffer.toString(),
                                        )
                                    }
                                }
                                is GatewayStreamEvent.Completed -> {
                                    ev.usage?.let { latestUsage = mergeUsage(latestUsage, it) }
                                    val finalBillingTier = if (ev.billingTier != BillingTier.UNKNOWN) {
                                        ev.billingTier
                                    } else {
                                        initialBillingTier
                                    }
                                    val finalText = buffer.toString()
                                    val completed = if (finalText.isBlank()) {
                                        ChatMessage(
                                            id = assistantId,
                                            role = ChatRole.ERROR,
                                            content = "Sypher Cloud completed without returning any response text.",
                                            status = ChatMessageStatus.FAILED,
                                            statusLabel = "$resolvedModelId · Empty Response",
                                            timestampEpochMs = clock(),
                                            modelId = resolvedModelId,
                                            connectionId = ModelDescriptor.SYPHER_CLOUD_CONNECTION_ID,
                                            retryable = true,
                                            inputTokens = latestUsage?.inputTokens,
                                            outputTokens = latestUsage?.outputTokens,
                                            totalTokens = latestUsage?.resolvedTotalTokens,
                                            sourceId = ev.sourceId ?: initialSourceId,
                                            billingTier = finalBillingTier,
                                            upstreamModelId = ev.upstreamModelId ?: initialUpstreamModelId,
                                            fallbackUsed = ev.fallbackUsed,
                                        )
                                    } else {
                                        val completedLabel = if (ev.fallbackUsed) {
                                            "$resolvedModelId · Completed (fallback)"
                                        } else {
                                            "$resolvedModelId · Completed"
                                        }
                                        ChatMessage(
                                            id = assistantId,
                                            role = ChatRole.ASSISTANT,
                                            content = finalText,
                                            status = ChatMessageStatus.COMPLETED,
                                            statusLabel = completedLabel,
                                            timestampEpochMs = clock(),
                                            modelId = resolvedModelId,
                                            connectionId = ModelDescriptor.SYPHER_CLOUD_CONNECTION_ID,
                                            inputTokens = latestUsage?.inputTokens,
                                            outputTokens = latestUsage?.outputTokens,
                                            totalTokens = latestUsage?.resolvedTotalTokens,
                                            sourceId = ev.sourceId ?: initialSourceId,
                                            billingTier = finalBillingTier,
                                            upstreamModelId = ev.upstreamModelId ?: initialUpstreamModelId,
                                            fallbackUsed = ev.fallbackUsed,
                                        )
                                    }
                                    finalized = true
                                    finalizeStreamMessage(signedInUserIdAtStart, conversationId, completed)
                                }
                                is GatewayStreamEvent.Failed -> {
                                    if (ev.failure is GatewayFailure.RateLimited) {
                                        scope.launch { refreshSessionQuota() }
                                    }
                                    val partial = buffer.toString()
                                    val failed = ChatMessage(
                                        id = assistantId,
                                        role = if (partial.isEmpty()) ChatRole.ERROR else ChatRole.ASSISTANT,
                                        content = if (partial.isEmpty()) ev.failure.userMessage else partial,
                                        status = ChatMessageStatus.FAILED,
                                        statusLabel = "$resolvedModelId · ${failureLabel(ev.failure)}",
                                        timestampEpochMs = clock(),
                                        modelId = resolvedModelId,
                                        connectionId = ModelDescriptor.SYPHER_CLOUD_CONNECTION_ID,
                                        errorDetail = if (partial.isEmpty()) null else ev.failure.userMessage,
                                        retryable = ev.failure.isRetryable,
                                        inputTokens = latestUsage?.inputTokens,
                                        outputTokens = latestUsage?.outputTokens,
                                        totalTokens = latestUsage?.resolvedTotalTokens,
                                        sourceId = initialSourceId,
                                        billingTier = initialBillingTier,
                                        upstreamModelId = initialUpstreamModelId,
                                    )
                                    finalized = true
                                    finalizeStreamMessage(signedInUserIdAtStart, conversationId, failed)
                                }
                            }
                        }
                    }

                    if (needsRefreshRetry && !finalized) {
                        when (val refreshedOutcome = forceRefreshSession(baseUrl)) {
                            is CloudApiOutcome.Success -> {
                                tokenToUse = refreshedOutcome.data
                                continue
                            }
                            is CloudApiOutcome.Error -> {
                                finalized = true
                                val failed = ChatMessage(
                                    id = assistantId,
                                    role = ChatRole.ERROR,
                                    content = refreshedOutcome.message,
                                    status = ChatMessageStatus.FAILED,
                                    statusLabel = if (refreshedOutcome.isAuthFailure) {
                                        "$modelId · Session Expired"
                                    } else {
                                        "$modelId · Interrupted"
                                    },
                                    timestampEpochMs = clock(),
                                    modelId = modelId,
                                    connectionId = ModelDescriptor.SYPHER_CLOUD_CONNECTION_ID,
                                    retryable = !refreshedOutcome.isAuthFailure,
                                )
                                finalizeStreamMessage(signedInUserIdAtStart, conversationId, failed)
                            }
                        }
                    }
                    break
                }
            } catch (_: CancellationException) {
                if (!finalized) {
                    val partial = buffer.toString()
                    val cancelled = ChatMessage(
                        id = assistantId,
                        role = ChatRole.ASSISTANT,
                        content = partial,
                        status = ChatMessageStatus.CANCELLED,
                        statusLabel = "$modelId · Cancelled",
                        timestampEpochMs = clock(),
                        modelId = modelId,
                        connectionId = ModelDescriptor.SYPHER_CLOUD_CONNECTION_ID,
                        errorDetail = if (partial.isEmpty()) "Request cancelled." else "Response cancelled mid-stream.",
                        retryable = true,
                        inputTokens = latestUsage?.inputTokens,
                        outputTokens = latestUsage?.outputTokens,
                        totalTokens = latestUsage?.resolvedTotalTokens,
                    )
                    finalized = true
                    finalizeStreamMessage(signedInUserIdAtStart, conversationId, cancelled)
                }
            } finally {
                cloudStreamingDraftMutable.value = null
                cloudStreamingFlagMutable.value = false
                activeCloudJob = null
            }
        }

        return ChatDispatchResult.Started(userMessageId = userMessageId, assistantMessageId = assistantId)
    }

    private suspend fun finalizeStreamMessage(
        signedInUserIdAtStart: String?,
        conversationId: String?,
        finalMsg: ChatMessage,
    ) = withContext(NonCancellable) {
        cloudStreamingDraftMutable.value = null
        val currentSignedInId = signedInUserOrNull()?.first
        if (signedInUserIdAtStart != null) {
            if (currentSignedInId == signedInUserIdAtStart && activeConversationIdMutable.value == conversationId) {
                val updated = signedInMessagesMutable.value + finalMsg
                signedInMessagesMutable.value = updated
                if (conversationId != null) {
                    accountCacheStore.saveConversationMessages(signedInUserIdAtStart, conversationId, updated)
                    val baseUrl = endpointInfo.value.effectiveUrl
                    if (baseUrl != null) {
                        val userMsg = updated.dropLast(1).lastOrNull { it.role == ChatRole.USER }
                        val syncBatch = listOfNotNull(userMsg, finalMsg)
                        val upsertOutcome = withAuthorizedCall(baseUrl) { token ->
                            apiClient.upsertConversationMessages(
                                baseUrl = baseUrl,
                                accessToken = token,
                                conversationId = conversationId,
                                activeModelId = finalMsg.modelId,
                                messages = syncBatch,
                            )
                        }
                        when (upsertOutcome) {
                            is CloudApiOutcome.Success -> loadConversationsForUser(signedInUserIdAtStart)
                            is CloudApiOutcome.Error -> if (!upsertOutcome.isAuthFailure) {
                                conversationErrorMutable.value =
                                    "Saved on device, but cloud sync failed: ${upsertOutcome.message}"
                            }
                        }
                    }
                }
            } else if (currentSignedInId == null && finalMsg.role == ChatRole.ERROR) {
                // Signed-in session expired mid-stream and cleared private history; surface only the non-private error.
                guestMessagesMutable.value = guestMessagesMutable.value + finalMsg
            }
        } else {
            if (currentSignedInId == null) {
                guestMessagesMutable.value = guestMessagesMutable.value + finalMsg
            }
        }
    }

    private suspend fun hydrateSignedInCache(userId: String) {
        val snap = accountCacheStore.loadSnapshot(userId)
        savedConversationsMutable.value = snap.conversations
        val targetId = snap.activeConversationId
        activeConversationIdMutable.value = targetId
        if (targetId != null) {
            signedInMessagesMutable.value = snap.messagesByConversation[targetId].orEmpty()
        }
    }

    private suspend fun ensureAccessToken(baseUrl: String): CloudApiOutcome<String> = tokenMutex.withLock {
        val meta = sessionVault.metadata.first()
        val now = clock()
        if (!meta.sessionId.isNullOrBlank() && meta.accessExpiresAtEpochMs > now + 30_000L) {
            val access = sessionVault.withAccessToken { it }
            if (!access.isNullOrBlank()) return@withLock CloudApiOutcome.Success(access)
        }

        if (sessionVault.hasSealedRefreshToken()) {
            when (val refreshed = performRefreshLocked(baseUrl, meta)) {
                is CloudApiOutcome.Success -> return@withLock refreshed
                is CloudApiOutcome.Error -> {
                    if (!refreshed.isAuthFailure) {
                        return@withLock refreshed
                    }
                    if (meta.mode == CloudAccessMode.SIGNED_IN && !meta.userId.isNullOrBlank()) {
                        return@withLock refreshed
                    }
                }
            }
        }

        // If Guest mode has no valid session yet, automatically create an authenticated guest session
        if (meta.mode == CloudAccessMode.GUEST || meta.userId.isNullOrBlank()) {
            return@withLock createGuestSessionLocked(baseUrl)
        }

        CloudApiOutcome.Error(
            httpStatus = 401,
            code = "SESSION_UNAVAILABLE",
            message = authNoticeState.value ?: "Your signed-in session expired. Please sign in again.",
            isAuthFailure = true,
        )
    }

    private suspend fun forceRefreshSession(baseUrl: String): CloudApiOutcome<String> = tokenMutex.withLock {
        val meta = sessionVault.metadata.first()
        performRefreshLocked(baseUrl, meta)
    }

    private suspend fun performRefreshLocked(baseUrl: String, meta: CloudSessionMetadata): CloudApiOutcome<String> {
        val refreshToken = sessionVault.withRefreshToken { it }
            ?: return CloudApiOutcome.Error(
                httpStatus = 401,
                code = "SESSION_UNAVAILABLE",
                message = "No refresh token available. Please sign in again.",
                isAuthFailure = true,
            )
        return when (val outcome = apiClient.refresh(baseUrl, refreshToken)) {
            is CloudApiOutcome.Success -> {
                val dto = outcome.data
                val nextMode = if (dto.mode == "user") CloudAccessMode.SIGNED_IN else CloudAccessMode.GUEST
                val saved = sessionVault.saveSessionTokens(
                    meta = CloudSessionMetadata(
                        mode = nextMode,
                        sessionId = dto.sessionId,
                        userId = dto.user?.id,
                        username = dto.user?.username,
                        guestId = dto.guestId,
                        accessExpiresAtEpochMs = dto.accessExpiresAtEpochMs,
                        refreshExpiresAtEpochMs = dto.refreshExpiresAtEpochMs,
                    ),
                    accessToken = dto.accessToken,
                    refreshToken = dto.refreshToken,
                )
                dto.quota?.toDomain()?.let { quotaState.value = it }
                if (saved) {
                    CloudApiOutcome.Success(dto.accessToken)
                } else {
                    CloudApiOutcome.Error(
                        httpStatus = 0,
                        code = "KEYSTORE_ERROR",
                        message = "Failed to seal Sypher Cloud session on device.",
                    )
                }
            }
            is CloudApiOutcome.Error -> {
                if (outcome.isAuthFailure) {
                    val prevUserId = meta.userId
                    sessionVault.clearSession()
                    if (meta.mode == CloudAccessMode.SIGNED_IN) {
                        if (!prevUserId.isNullOrBlank()) {
                            accountCacheStore.clearUserCache(prevUserId)
                        }
                        savedConversationsMutable.value = emptyList()
                        activeConversationIdMutable.value = null
                        signedInMessagesMutable.value = emptyList()
                        authNoticeState.value = "Your signed-in session expired. Please sign in again."
                    } else {
                        return createGuestSessionLocked(baseUrl)
                    }
                }
                outcome
            }
        }
    }

    private suspend fun createGuestSessionLocked(baseUrl: String): CloudApiOutcome<String> {
        val installId = sessionVault.getOrCreateInstallId()
        return when (val outcome = apiClient.createGuestSession(baseUrl, installId)) {
            is CloudApiOutcome.Error -> {
                authNoticeState.value = outcome.message
                outcome
            }
            is CloudApiOutcome.Success -> {
                val dto = outcome.data
                val saved = sessionVault.saveSessionTokens(
                    meta = CloudSessionMetadata(
                        mode = CloudAccessMode.GUEST,
                        sessionId = dto.sessionId,
                        userId = null,
                        username = null,
                        guestId = dto.guestId,
                        accessExpiresAtEpochMs = dto.accessExpiresAtEpochMs,
                        refreshExpiresAtEpochMs = dto.refreshExpiresAtEpochMs,
                    ),
                    accessToken = dto.accessToken,
                    refreshToken = dto.refreshToken,
                )
                dto.quota?.toDomain()?.let { quotaState.value = it }
                if (saved) {
                    authNoticeState.value = null
                    CloudApiOutcome.Success(dto.accessToken)
                } else {
                    CloudApiOutcome.Error(
                        httpStatus = 0,
                        code = "KEYSTORE_ERROR",
                        message = "Failed to seal guest session on device.",
                    )
                }
            }
        }
    }

    private suspend fun <T> withAuthorizedCall(
        baseUrl: String,
        call: suspend (accessToken: String) -> CloudApiOutcome<T>,
    ): CloudApiOutcome<T> {
        val token = when (val tokenOutcome = ensureAccessToken(baseUrl)) {
            is CloudApiOutcome.Success -> tokenOutcome.data
            is CloudApiOutcome.Error -> return tokenOutcome
        }
        val first = call(token)
        if (first is CloudApiOutcome.Error && first.isAuthFailure) {
            val refreshed = forceRefreshSession(baseUrl)
            if (refreshed is CloudApiOutcome.Success) {
                return call(refreshed.data)
            }
            if (refreshed is CloudApiOutcome.Error && refreshed.isAuthFailure) {
                return refreshed
            }
        }
        return first
    }

    private fun buildWireMessages(history: List<ChatMessage>): List<GatewayChatMessage> =
        history.mapNotNull { msg ->
            when (msg.role) {
                ChatRole.USER -> GatewayChatMessage(GatewayMessageRole.USER, msg.content)
                ChatRole.ASSISTANT -> if (
                    msg.content.isNotBlank() &&
                    (msg.status == ChatMessageStatus.COMPLETED || msg.status == ChatMessageStatus.CANCELLED)
                ) {
                    GatewayChatMessage(GatewayMessageRole.ASSISTANT, msg.content)
                } else {
                    null
                }
                ChatRole.SYSTEM_NOTICE,
                ChatRole.ERROR -> null
            }
        }

    private fun mergeUsage(existing: GatewayUsage?, incoming: GatewayUsage): GatewayUsage {
        val input = incoming.inputTokens ?: existing?.inputTokens
        val output = incoming.outputTokens ?: existing?.outputTokens
        val total = incoming.totalTokens ?: existing?.totalTokens ?: if (input != null && output != null) {
            input + output
        } else {
            null
        }
        return GatewayUsage(inputTokens = input, outputTokens = output, totalTokens = total)
    }

    private fun deriveTitle(prompt: String): String {
        val cleaned = prompt.replace(Regex("\\s+"), " ").trim()
        return if (cleaned.length <= 48) cleaned else "${cleaned.take(45)}..."
    }

    private fun failureLabel(failure: GatewayFailure): String = when (failure) {
        is GatewayFailure.RateLimited -> "Quota / Rate Limit"
        is GatewayFailure.Timeout -> "Timed Out"
        is GatewayFailure.Authentication -> "Session Expired"
        is GatewayFailure.SecurityBlocked -> "Blocked"
        is GatewayFailure.Http -> "HTTP ${failure.httpStatus}"
        else -> "Error"
    }
}
