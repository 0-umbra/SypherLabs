package labs.sypher.app.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import labs.sypher.app.data.network.GatewayResponseLimits
import labs.sypher.app.domain.gateway.FreeBillingPolicy
import labs.sypher.app.domain.gateway.ProviderGatewayRegistry
import labs.sypher.app.domain.model.ActiveChatSelection
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.BillingTier
import labs.sypher.app.domain.model.ChatDispatchResult
import labs.sypher.app.domain.model.ChatMessage
import labs.sypher.app.domain.model.ChatMessageStatus
import labs.sypher.app.domain.model.ChatRole
import labs.sypher.app.domain.model.GatewayChatMessage
import labs.sypher.app.domain.model.GatewayChatRequest
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.GatewayMessageRole
import labs.sypher.app.domain.model.GatewayStreamEvent
import labs.sypher.app.domain.model.GatewayUsage
import labs.sypher.app.domain.model.PromptStarter
import labs.sypher.app.domain.repository.ChatRepository
import labs.sypher.app.domain.repository.ConnectionRepository
import labs.sypher.app.domain.repository.PreferencesRepository
import java.io.IOException
import java.util.UUID

interface ChatHistoryStore {
    val messages: Flow<List<ChatMessage>>
    suspend fun replaceAll(messages: List<ChatMessage>)
    suspend fun append(message: ChatMessage)
    suspend fun clear()
}

class InMemoryChatHistoryStore : ChatHistoryStore {
    private val state = MutableStateFlow<List<ChatMessage>>(emptyList())
    override val messages: Flow<List<ChatMessage>> = state.asStateFlow()

    override suspend fun replaceAll(messages: List<ChatMessage>) {
        state.value = messages
    }

    override suspend fun append(message: ChatMessage) {
        state.update { it + message }
    }

    override suspend fun clear() {
        state.value = emptyList()
    }
}

@Serializable
private data class PersistedChatMessageRecord(
    val id: String,
    val role: String,
    val content: String,
    val status: String,
    val statusLabel: String,
    val timestampEpochMs: Long,
    val modelId: String? = null,
    val connectionId: String? = null,
    val errorDetail: String? = null,
    val retryable: Boolean = false,
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    val totalTokens: Int? = null,
    val sourceId: String? = null,
    val billingTier: String? = null,
    val upstreamModelId: String? = null,
    val fallbackUsed: Boolean = false,
)

class DataStoreChatHistoryStore(
    private val dataStore: DataStore<Preferences>,
) : ChatHistoryStore {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    override val messages: Flow<List<ChatMessage>> = dataStore.data
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }
        .map { prefs ->
            val raw = prefs[KEY_CHAT_HISTORY].orEmpty()
            if (raw.isBlank()) {
                emptyList()
            } else {
                runCatching {
                    json.decodeFromString(
                        ListSerializer(PersistedChatMessageRecord.serializer()),
                        raw,
                    ).mapNotNull { it.toDomainOrNull() }
                }.getOrDefault(emptyList())
            }
        }

    override suspend fun replaceAll(messages: List<ChatMessage>) {
        dataStore.edit { prefs ->
            if (messages.isEmpty()) {
                prefs.remove(KEY_CHAT_HISTORY)
            } else {
                prefs[KEY_CHAT_HISTORY] = json.encodeToString(
                    ListSerializer(PersistedChatMessageRecord.serializer()),
                    messages.map { it.toRecord() },
                )
            }
        }
    }

    override suspend fun append(message: ChatMessage) {
        dataStore.edit { prefs ->
            val raw = prefs[KEY_CHAT_HISTORY].orEmpty()
            val current = if (raw.isBlank()) {
                emptyList()
            } else {
                runCatching {
                    json.decodeFromString(
                        ListSerializer(PersistedChatMessageRecord.serializer()),
                        raw,
                    ).mapNotNull { it.toDomainOrNull() }
                }.getOrDefault(emptyList())
            }
            val updated = current + message
            prefs[KEY_CHAT_HISTORY] = json.encodeToString(
                ListSerializer(PersistedChatMessageRecord.serializer()),
                updated.map { it.toRecord() },
            )
        }
    }

    override suspend fun clear() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_CHAT_HISTORY)
        }
    }

    private fun ChatMessage.toRecord(): PersistedChatMessageRecord =
        PersistedChatMessageRecord(
            id = id,
            role = role.name,
            content = content,
            status = status.name,
            statusLabel = statusLabel,
            timestampEpochMs = timestampEpochMs,
            modelId = modelId,
            connectionId = connectionId,
            errorDetail = errorDetail,
            retryable = retryable,
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            totalTokens = totalTokens,
            sourceId = sourceId,
            billingTier = billingTier.name,
            upstreamModelId = upstreamModelId,
            fallbackUsed = fallbackUsed,
        )

    private fun PersistedChatMessageRecord.toDomainOrNull(): ChatMessage? =
        runCatching {
            ChatMessage(
                id = id,
                role = ChatRole.entries.firstOrNull { it.name == role } ?: ChatRole.USER,
                content = content,
                status = ChatMessageStatus.entries.firstOrNull { it.name == status }
                    ?: ChatMessageStatus.COMPLETED,
                statusLabel = statusLabel,
                timestampEpochMs = timestampEpochMs,
                modelId = modelId,
                connectionId = connectionId,
                errorDetail = errorDetail,
                retryable = retryable,
                inputTokens = inputTokens,
                outputTokens = outputTokens,
                totalTokens = totalTokens,
                sourceId = sourceId,
                billingTier = BillingTier.fromWire(billingTier),
                upstreamModelId = upstreamModelId,
                fallbackUsed = fallbackUsed,
            )
        }.getOrNull()

    private companion object {
        val KEY_CHAT_HISTORY = stringPreferencesKey("chat_session_messages_v1")
    }
}

class PersistentChatRepository(
    private val historyStore: ChatHistoryStore,
    private val connectionRepository: ConnectionRepository,
    private val preferencesRepository: PreferencesRepository,
    private val gatewayRegistry: ProviderGatewayRegistry,
    private val repositoryScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val maxAssistantBufferChars: Int = GatewayResponseLimits.DEFAULT_MAX_SSE_ACCUMULATED_BYTES,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : ChatRepository {

    private val streamingDraft = MutableStateFlow<ChatMessage?>(null)
    private val streamingFlag = MutableStateFlow(false)
    private val dispatchMutex = Mutex()
    private var activeJob: Job? = null

    override val isStreaming: Flow<Boolean> = streamingFlag.asStateFlow()

    override val messages: Flow<List<ChatMessage>> = combine(
        historyStore.messages,
        streamingDraft,
    ) { persisted, liveDraft ->
        if (liveDraft == null) persisted else persisted + liveDraft
    }

    override val activeSelection: Flow<ActiveChatSelection> = combine(
        connectionRepository.connections,
        preferencesRepository.preferences,
    ) { connections, prefs ->
        val now = clock()
        val verified = connections.filter { it.isVerified }
        val pinnedConnection = prefs.activeConnectionId?.let { id ->
            connections.firstOrNull { it.id == id }
        }

        if (pinnedConnection != null) {
            if (!pinnedConnection.isVerified) {
                return@combine ActiveChatSelection.Unavailable(
                    headline = "Pinned Connection Not Verified",
                    explanation = "\"${pinnedConnection.displayName}\" is not verified yet. Run Test Connection in Connections or switch models.",
                    configuredDraftCount = connections.size,
                    verifiedCount = verified.size,
                )
            }
            if (pinnedConnection.isAuthExpired(now)) {
                val unknownExpiry = pinnedConnection.oauthMetadata?.effectiveExpiryState() ==
                    labs.sypher.app.domain.model.OAuthExpiryState.UNKNOWN
                return@combine ActiveChatSelection.Unavailable(
                    headline = if (unknownExpiry) "OAuth Credential Invalid" else "OAuth Credential Expired",
                    explanation = if (unknownExpiry) {
                        "Your OAuth credential for \"${pinnedConnection.displayName}\" has unknown or invalid expiry. Re-authorize in Connections."
                    } else {
                        "Your OAuth credential for \"${pinnedConnection.displayName}\" has expired. Re-authorize in Connections (no refresh token is issued)."
                    },
                    configuredDraftCount = connections.size,
                    verifiedCount = verified.size,
                )
            }
            val models = pinnedConnection.discoveredModels
            if (models.isEmpty()) {
                val pinnedModelId = prefs.activeModelId.orEmpty()
                val blocked = FreeBillingPolicy.assertDispatchEligible(pinnedConnection, pinnedModelId, now)
                if (blocked != null) {
                    return@combine ActiveChatSelection.Unavailable(
                        headline = "Model Blocked by Billing Policy",
                        explanation = blocked.userMessage,
                        configuredDraftCount = connections.size,
                        verifiedCount = verified.size,
                    )
                }
                return@combine ActiveChatSelection.Unavailable(
                    headline = "No Models Discovered",
                    explanation = "\"${pinnedConnection.displayName}\" returned zero eligible models. Refresh discovery or choose another endpoint.",
                    configuredDraftCount = connections.size,
                    verifiedCount = verified.size,
                )
            }
            val pinnedModelId = prefs.activeModelId
            val matchedModel = if (pinnedModelId != null) {
                models.firstOrNull { it.id == pinnedModelId }
            } else {
                null
            }
            if (pinnedModelId != null && matchedModel == null && pinnedConnection.billingMode == BillingMode.FREE_ONLY) {
                val blocked = FreeBillingPolicy.assertDispatchEligible(pinnedConnection, pinnedModelId, now)
                if (blocked != null) {
                    return@combine ActiveChatSelection.Unavailable(
                        headline = "Model Blocked by Billing Policy",
                        explanation = blocked.userMessage,
                        configuredDraftCount = connections.size,
                        verifiedCount = verified.size,
                    )
                }
            }
            val chosenModel = matchedModel
                ?: models.firstOrNull { FreeBillingPolicy.assertDispatchEligible(pinnedConnection, it.id, now) == null }
                ?: models.first()
            FreeBillingPolicy.assertDispatchEligible(pinnedConnection, chosenModel.id, now)?.let { failure ->
                return@combine ActiveChatSelection.Unavailable(
                    headline = "Model Blocked by Billing Policy",
                    explanation = failure.userMessage,
                    configuredDraftCount = connections.size,
                    verifiedCount = verified.size,
                )
            }
            return@combine ActiveChatSelection.Ready(
                connection = pinnedConnection,
                model = chosenModel,
            )
        }

        val readyConnections = verified.filter { conn ->
            !conn.isAuthExpired(now) && conn.discoveredModels.any { model ->
                FreeBillingPolicy.assertDispatchEligible(conn, model.id, now) == null
            }
        }
        if (readyConnections.isEmpty()) {
            val expiredCount = verified.count { it.isAuthExpired(now) }
            val explanation = when {
                expiredCount > 0 ->
                    "Your OAuth credential has expired. Re-authorize in Connections (no refresh token is issued)."
                connections.isEmpty() ->
                    "No verified AI provider is available. Add an OpenAI-compatible, Anthropic Claude, or Google Gemini connection and run Test Connection first."
                verified.isEmpty() ->
                    "You have ${connections.size} endpoint configuration(s), but none are verified. Verify a connection in Connections before chatting."
                else ->
                    "Verified endpoints returned zero eligible models. Refresh discovery or choose another endpoint."
            }
            return@combine ActiveChatSelection.Unavailable(
                headline = if (expiredCount > 0) "OAuth Credential Expired" else "No Verified Provider",
                explanation = explanation,
                configuredDraftCount = connections.size,
                verifiedCount = verified.size,
            )
        }

        val chosenConnection = readyConnections.first()
        val chosenModel = chosenConnection.discoveredModels.firstOrNull {
            it.id == prefs.activeModelId &&
                FreeBillingPolicy.assertDispatchEligible(chosenConnection, it.id, now) == null
        } ?: chosenConnection.discoveredModels.first {
            FreeBillingPolicy.assertDispatchEligible(chosenConnection, it.id, now) == null
        }

        ActiveChatSelection.Ready(
            connection = chosenConnection,
            model = chosenModel,
        )
    }

    override fun promptStarters(): List<PromptStarter> = listOf(
        PromptStarter(
            id = "starter-arch",
            label = "Architecture Review",
            prompt = "Summarize the key security boundaries to verify before promoting an inference API to production.",
        ),
        PromptStarter(
            id = "starter-code",
            label = "Refactor Plan",
            prompt = "Propose a concise step-by-step plan for adding retries and idempotency keys to an HTTP client.",
        ),
        PromptStarter(
            id = "starter-eval",
            label = "Model Evaluation",
            prompt = "List practical criteria for evaluating latency, accuracy, and instruction adherence on a new model.",
        ),
    )

    override suspend fun sendMessage(
        rawPrompt: String,
        systemDirective: String?,
    ): ChatDispatchResult = dispatchMutex.withLock {
        val trimmed = rawPrompt.trim()
        if (trimmed.isEmpty()) {
            return@withLock ChatDispatchResult.ValidationError("Enter a prompt message before sending.")
        }
        if (streamingFlag.value) {
            return@withLock ChatDispatchResult.ValidationError("Cancel or wait for the active response first.")
        }

        val selection = activeSelection.first()
        if (selection !is ActiveChatSelection.Ready) {
            val unavailable = selection as ActiveChatSelection.Unavailable
            return@withLock ChatDispatchResult.ProviderUnavailable(
                headline = unavailable.headline,
                explanation = unavailable.explanation,
            )
        }

        val now = clock()
        val userMessage = ChatMessage(
            id = UUID.randomUUID().toString(),
            role = ChatRole.USER,
            content = trimmed,
            status = ChatMessageStatus.COMPLETED,
            statusLabel = "You",
            timestampEpochMs = now,
            modelId = selection.model.id,
            connectionId = selection.connection.id,
        )

        val priorHistory = historyStore.messages.first()
        historyStore.append(userMessage)
        val fullConversation = priorHistory + userMessage

        launchStreamForConversation(
            selection = selection,
            conversation = fullConversation,
            userMessageId = userMessage.id,
            systemDirective = systemDirective,
        )
    }

    override suspend fun cancelActiveResponse() {
        val job = activeJob
        if (job != null && job.isActive) {
            job.cancel(CancellationException("Cancelled by user."))
            job.join()
        }
    }

    override suspend fun retryLastTurn(): ChatDispatchResult = dispatchMutex.withLock {
        if (streamingFlag.value) {
            return@withLock ChatDispatchResult.ValidationError("A response is already streaming.")
        }
        val selection = activeSelection.first()
        if (selection !is ActiveChatSelection.Ready) {
            val unavailable = selection as ActiveChatSelection.Unavailable
            return@withLock ChatDispatchResult.ProviderUnavailable(
                headline = unavailable.headline,
                explanation = unavailable.explanation,
            )
        }

        val history = historyStore.messages.first()
        val last = history.lastOrNull()
            ?: return@withLock ChatDispatchResult.ValidationError("Nothing to retry yet.")
        if (last.status != ChatMessageStatus.FAILED && last.status != ChatMessageStatus.CANCELLED) {
            return@withLock ChatDispatchResult.ValidationError("The latest response did not fail or cancel.")
        }

        val trimmedHistory = history.dropLast(1)
        val lastUser = trimmedHistory.lastOrNull { it.role == ChatRole.USER }
            ?: return@withLock ChatDispatchResult.ValidationError("No prompt message found to retry.")

        historyStore.replaceAll(trimmedHistory)
        launchStreamForConversation(
            selection = selection,
            conversation = trimmedHistory,
            userMessageId = lastUser.id,
            systemDirective = null,
        )
    }

    override suspend fun clearSession() {
        cancelActiveResponse()
        dispatchMutex.withLock {
            streamingDraft.value = null
            historyStore.clear()
        }
    }

    private fun launchStreamForConversation(
        selection: ActiveChatSelection.Ready,
        conversation: List<ChatMessage>,
        userMessageId: String,
        systemDirective: String?,
    ): ChatDispatchResult.Started {
        val assistantId = UUID.randomUUID().toString()
        val modelId = selection.model.id
        val connection = selection.connection
        val requestMessages = buildWireMessages(conversation)
        val request = GatewayChatRequest(
            requestId = UUID.randomUUID().toString(),
            modelId = modelId,
            messages = requestMessages,
            systemDirective = systemDirective,
            stream = true,
        )

        streamingFlag.value = true
        streamingDraft.value = ChatMessage(
            id = assistantId,
            role = ChatRole.ASSISTANT,
            content = "",
            status = ChatMessageStatus.STREAMING,
            statusLabel = "$modelId · Streaming...",
            timestampEpochMs = clock(),
            modelId = modelId,
            connectionId = connection.id,
        )

        activeJob = repositoryScope.launch {
            val buffer = StringBuilder()
            var latestUsage: GatewayUsage? = null
            var finalized = false
            try {
                val gateway = gatewayRegistry.gatewayFor(connection.kind)
                gateway.streamCompletion(connection, request).collect { event ->
                    if (finalized) return@collect
                    when (event) {
                        is GatewayStreamEvent.Started -> Unit
                        is GatewayStreamEvent.Usage -> {
                            latestUsage = mergeUsage(latestUsage, event.usage)
                            streamingDraft.value = streamingDraft.value?.copy(
                                inputTokens = latestUsage?.inputTokens,
                                outputTokens = latestUsage?.outputTokens,
                                totalTokens = latestUsage?.resolvedTotalTokens,
                            )
                        }
                        is GatewayStreamEvent.Delta -> {
                            if (buffer.length + event.text.length > maxAssistantBufferChars) {
                                val failure = GatewayFailure.ResponseTooLarge(
                                    maxBytes = maxAssistantBufferChars.toLong(),
                                    userMessage = "Assistant response buffer exceeded the $maxAssistantBufferChars-character safety limit.",
                                )
                                val partial = buffer.toString()
                                val failed = ChatMessage(
                                    id = assistantId,
                                    role = if (partial.isEmpty()) ChatRole.ERROR else ChatRole.ASSISTANT,
                                    content = if (partial.isEmpty()) failure.userMessage else partial,
                                    status = ChatMessageStatus.FAILED,
                                    statusLabel = "$modelId · ${failureTitle(failure)}",
                                    timestampEpochMs = clock(),
                                    modelId = modelId,
                                    connectionId = connection.id,
                                    errorDetail = if (partial.isEmpty()) null else failure.userMessage,
                                    retryable = false,
                                    inputTokens = latestUsage?.inputTokens,
                                    outputTokens = latestUsage?.outputTokens,
                                    totalTokens = latestUsage?.resolvedTotalTokens,
                                )
                                streamingDraft.value = null
                                withContext(NonCancellable) {
                                    historyStore.append(failed)
                                }
                                finalized = true
                                activeJob?.cancel(CancellationException("Assistant buffer safety limit exceeded."))
                            } else {
                                buffer.append(event.text)
                                streamingDraft.value = streamingDraft.value?.copy(
                                    content = buffer.toString(),
                                )
                            }
                        }
                        is GatewayStreamEvent.Completed -> {
                            event.usage?.let { latestUsage = mergeUsage(latestUsage, it) }
                            val finalContent = event.finalText
                                ?.takeIf { it.isNotEmpty() && it.length <= maxAssistantBufferChars }
                                ?: buffer.toString()
                            val resolvedBillingTier = if (event.billingTier != BillingTier.UNKNOWN) {
                                event.billingTier
                            } else {
                                selection.model.billingTier
                            }
                            val completed = if (finalContent.isBlank()) {
                                ChatMessage(
                                    id = assistantId,
                                    role = ChatRole.ERROR,
                                    content = "Model completed without returning any response text.",
                                    status = ChatMessageStatus.FAILED,
                                    statusLabel = "$modelId · Empty Response",
                                    timestampEpochMs = clock(),
                                    modelId = modelId,
                                    connectionId = connection.id,
                                    retryable = true,
                                    inputTokens = latestUsage?.inputTokens,
                                    outputTokens = latestUsage?.outputTokens,
                                    totalTokens = latestUsage?.resolvedTotalTokens,
                                    sourceId = event.sourceId ?: selection.model.sourceId,
                                    billingTier = resolvedBillingTier,
                                    upstreamModelId = event.upstreamModelId ?: selection.model.upstreamModelId,
                                    fallbackUsed = event.fallbackUsed,
                                )
                            } else {
                                ChatMessage(
                                    id = assistantId,
                                    role = ChatRole.ASSISTANT,
                                    content = finalContent,
                                    status = ChatMessageStatus.COMPLETED,
                                    statusLabel = "$modelId · Completed",
                                    timestampEpochMs = clock(),
                                    modelId = modelId,
                                    connectionId = connection.id,
                                    inputTokens = latestUsage?.inputTokens,
                                    outputTokens = latestUsage?.outputTokens,
                                    totalTokens = latestUsage?.resolvedTotalTokens,
                                    sourceId = event.sourceId ?: selection.model.sourceId,
                                    billingTier = resolvedBillingTier,
                                    upstreamModelId = event.upstreamModelId ?: selection.model.upstreamModelId,
                                    fallbackUsed = event.fallbackUsed,
                                )
                            }
                            streamingDraft.value = null
                            withContext(NonCancellable) {
                                historyStore.append(completed)
                            }
                            finalized = true
                        }
                        is GatewayStreamEvent.Failed -> {
                            val partial = buffer.toString()
                            val failed = ChatMessage(
                                id = assistantId,
                                role = if (partial.isEmpty()) ChatRole.ERROR else ChatRole.ASSISTANT,
                                content = if (partial.isEmpty()) event.failure.userMessage else partial,
                                status = ChatMessageStatus.FAILED,
                                statusLabel = "$modelId · ${failureTitle(event.failure)}",
                                timestampEpochMs = clock(),
                                modelId = modelId,
                                connectionId = connection.id,
                                errorDetail = if (partial.isEmpty()) null else event.failure.userMessage,
                                retryable = event.failure.isRetryable || (
                                    partial.isEmpty() &&
                                        event.failure !is GatewayFailure.SecurityBlocked &&
                                        event.failure !is GatewayFailure.ResponseTooLarge &&
                                        event.failure !is GatewayFailure.UnsupportedProvider
                                    ),
                                inputTokens = latestUsage?.inputTokens,
                                outputTokens = latestUsage?.outputTokens,
                                totalTokens = latestUsage?.resolvedTotalTokens,
                            )
                            streamingDraft.value = null
                            withContext(NonCancellable) {
                                historyStore.append(failed)
                            }
                            finalized = true
                        }
                    }
                }
                if (!finalized) {
                    val partial = buffer.toString()
                    val fallbackMsg = ChatMessage(
                        id = assistantId,
                        role = if (partial.isEmpty()) ChatRole.ERROR else ChatRole.ASSISTANT,
                        content = if (partial.isEmpty()) {
                            "Provider stream closed without sending a completion signal."
                        } else {
                            partial
                        },
                        status = ChatMessageStatus.FAILED,
                        statusLabel = "$modelId · Stream Ended",
                        timestampEpochMs = clock(),
                        modelId = modelId,
                        connectionId = connection.id,
                        errorDetail = if (partial.isEmpty()) null else "Stream ended before completion signal.",
                        retryable = true,
                        inputTokens = latestUsage?.inputTokens,
                        outputTokens = latestUsage?.outputTokens,
                        totalTokens = latestUsage?.resolvedTotalTokens,
                    )
                    streamingDraft.value = null
                    withContext(NonCancellable) {
                        historyStore.append(fallbackMsg)
                    }
                    finalized = true
                }
            } catch (_: CancellationException) {
                if (!finalized) {
                    val partial = buffer.toString()
                    val cancelledMsg = ChatMessage(
                        id = assistantId,
                        role = ChatRole.ASSISTANT,
                        content = partial,
                        status = ChatMessageStatus.CANCELLED,
                        statusLabel = "$modelId · Cancelled",
                        timestampEpochMs = clock(),
                        modelId = modelId,
                        connectionId = connection.id,
                        errorDetail = if (partial.isEmpty()) {
                            "Request cancelled before receiving tokens."
                        } else {
                            "Response cancelled mid-stream."
                        },
                        retryable = true,
                        inputTokens = latestUsage?.inputTokens,
                        outputTokens = latestUsage?.outputTokens,
                        totalTokens = latestUsage?.resolvedTotalTokens,
                    )
                    streamingDraft.value = null
                    withContext(NonCancellable) {
                        historyStore.append(cancelledMsg)
                    }
                    finalized = true
                }
            } finally {
                streamingDraft.value = null
                streamingFlag.value = false
                activeJob = null
            }
        }

        return ChatDispatchResult.Started(
            userMessageId = userMessageId,
            assistantMessageId = assistantId,
        )
    }

    private fun buildWireMessages(history: List<ChatMessage>): List<GatewayChatMessage> =
        history.mapNotNull { msg ->
            when (msg.role) {
                ChatRole.USER -> GatewayChatMessage(
                    role = GatewayMessageRole.USER,
                    content = msg.content,
                )
                ChatRole.ASSISTANT -> if (
                    msg.content.isNotBlank() &&
                    (msg.status == ChatMessageStatus.COMPLETED || msg.status == ChatMessageStatus.CANCELLED)
                ) {
                    GatewayChatMessage(
                        role = GatewayMessageRole.ASSISTANT,
                        content = msg.content,
                    )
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
        return GatewayUsage(
            inputTokens = input,
            outputTokens = output,
            totalTokens = total,
        )
    }

    private fun failureTitle(failure: GatewayFailure): String = when (failure) {
        is GatewayFailure.Authentication -> "Auth Failed"
        is GatewayFailure.RateLimited -> "Rate Limited"
        is GatewayFailure.Timeout -> "Timed Out"
        is GatewayFailure.SecurityBlocked -> "Blocked"
        is GatewayFailure.CredentialUnavailable -> "Credential Error"
        is GatewayFailure.MalformedResponse -> "Bad Response"
        is GatewayFailure.ResponseTooLarge -> "Response Too Large"
        is GatewayFailure.UnsupportedProvider -> "Unsupported"
        is GatewayFailure.Http -> "HTTP ${failure.httpStatus}"
        is GatewayFailure.Network -> "Network Error"
    }
}
