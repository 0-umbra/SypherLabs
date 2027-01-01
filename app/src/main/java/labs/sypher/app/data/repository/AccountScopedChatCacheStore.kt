package labs.sypher.app.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import labs.sypher.app.domain.model.BillingTier
import labs.sypher.app.domain.model.ChatMessage
import labs.sypher.app.domain.model.ChatMessageStatus
import labs.sypher.app.domain.model.ChatRole
import labs.sypher.app.domain.model.CloudConversationSummary
import java.io.IOException

@Serializable
private data class CachedConversationRecord(
    val id: String,
    val title: String,
    val activeModelId: String? = null,
    val messageCount: Int = 0,
    val lastMessagePreview: String? = null,
    val createdAtEpochMs: Long = 0L,
    val updatedAtEpochMs: Long = 0L,
)

@Serializable
private data class CachedMessageRecord(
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

@Serializable
private data class UserAccountChatSnapshot(
    val userId: String,
    val activeConversationId: String? = null,
    val conversations: List<CachedConversationRecord> = emptyList(),
    val messagesByConversation: Map<String, List<CachedMessageRecord>> = emptyMap(),
)

data class AccountChatSnapshotData(
    val activeConversationId: String? = null,
    val conversations: List<CloudConversationSummary> = emptyList(),
    val messagesByConversation: Map<String, List<ChatMessage>> = emptyMap(),
)

interface AccountScopedChatCacheStore {
    suspend fun loadSnapshot(userId: String): AccountChatSnapshotData
    suspend fun saveConversations(userId: String, conversations: List<CloudConversationSummary>, activeConversationId: String?)
    suspend fun saveConversationMessages(userId: String, conversationId: String, messages: List<ChatMessage>)
    suspend fun removeConversation(userId: String, conversationId: String)
    suspend fun clearUserCache(userId: String)
    suspend fun clearAll()
}

class InMemoryAccountScopedChatCacheStore : AccountScopedChatCacheStore {
    private val map = LinkedHashMap<String, AccountChatSnapshotData>()

    override suspend fun loadSnapshot(userId: String): AccountChatSnapshotData =
        map[userId] ?: AccountChatSnapshotData()

    override suspend fun saveConversations(
        userId: String,
        conversations: List<CloudConversationSummary>,
        activeConversationId: String?,
    ) {
        val current = map[userId] ?: AccountChatSnapshotData()
        map[userId] = current.copy(
            activeConversationId = activeConversationId,
            conversations = conversations,
        )
    }

    override suspend fun saveConversationMessages(
        userId: String,
        conversationId: String,
        messages: List<ChatMessage>,
    ) {
        val current = map[userId] ?: AccountChatSnapshotData()
        map[userId] = current.copy(
            messagesByConversation = current.messagesByConversation + (conversationId to messages),
        )
    }

    override suspend fun removeConversation(userId: String, conversationId: String) {
        val current = map[userId] ?: return
        map[userId] = current.copy(
            activeConversationId = if (current.activeConversationId == conversationId) null else current.activeConversationId,
            conversations = current.conversations.filterNot { it.id == conversationId },
            messagesByConversation = current.messagesByConversation - conversationId,
        )
    }

    override suspend fun clearUserCache(userId: String) {
        map.remove(userId)
    }

    override suspend fun clearAll() {
        map.clear()
    }
}

class DataStoreAccountScopedChatCacheStore(
    private val dataStore: DataStore<Preferences>,
) : AccountScopedChatCacheStore {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    private fun keyForUser(userId: String): Preferences.Key<String> =
        stringPreferencesKey("$KEY_PREFIX${userId.replace(Regex("[^a-zA-Z0-9_-]"), "_")}")

    override suspend fun loadSnapshot(userId: String): AccountChatSnapshotData {
        val prefs = dataStore.data
            .catch { err -> if (err is IOException) emit(emptyPreferences()) else throw err }
            .first()
        val raw = prefs[keyForUser(userId)].orEmpty()
        if (raw.isBlank()) return AccountChatSnapshotData()
        val decoded = runCatching {
            json.decodeFromString(UserAccountChatSnapshot.serializer(), raw)
        }.getOrNull() ?: return AccountChatSnapshotData()
        if (decoded.userId != userId) return AccountChatSnapshotData()

        return AccountChatSnapshotData(
            activeConversationId = decoded.activeConversationId,
            conversations = decoded.conversations.map {
                CloudConversationSummary(
                    id = it.id,
                    title = it.title,
                    activeModelId = it.activeModelId,
                    messageCount = it.messageCount,
                    lastMessagePreview = it.lastMessagePreview,
                    createdAtEpochMs = it.createdAtEpochMs,
                    updatedAtEpochMs = it.updatedAtEpochMs,
                )
            },
            messagesByConversation = decoded.messagesByConversation.mapValues { (_, list) ->
                list.map { it.toDomain() }
            },
        )
    }

    override suspend fun saveConversations(
        userId: String,
        conversations: List<CloudConversationSummary>,
        activeConversationId: String?,
    ) {
        dataStore.edit { prefs ->
            val key = keyForUser(userId)
            val existing = decodeOrEmpty(prefs[key], userId)
            val updated = existing.copy(
                userId = userId,
                activeConversationId = activeConversationId,
                conversations = conversations.map {
                    CachedConversationRecord(
                        id = it.id,
                        title = it.title,
                        activeModelId = it.activeModelId,
                        messageCount = it.messageCount,
                        lastMessagePreview = it.lastMessagePreview,
                        createdAtEpochMs = it.createdAtEpochMs,
                        updatedAtEpochMs = it.updatedAtEpochMs,
                    )
                },
            )
            prefs[key] = json.encodeToString(UserAccountChatSnapshot.serializer(), updated)
        }
    }

    override suspend fun saveConversationMessages(
        userId: String,
        conversationId: String,
        messages: List<ChatMessage>,
    ) {
        dataStore.edit { prefs ->
            val key = keyForUser(userId)
            val existing = decodeOrEmpty(prefs[key], userId)
            val updatedMap = existing.messagesByConversation.toMutableMap()
            updatedMap[conversationId] = messages.map { it.toRecord() }
            val updated = existing.copy(
                userId = userId,
                messagesByConversation = updatedMap,
            )
            prefs[key] = json.encodeToString(UserAccountChatSnapshot.serializer(), updated)
        }
    }

    override suspend fun removeConversation(userId: String, conversationId: String) {
        dataStore.edit { prefs ->
            val key = keyForUser(userId)
            val existing = decodeOrEmpty(prefs[key], userId)
            val updated = existing.copy(
                activeConversationId = if (existing.activeConversationId == conversationId) null else existing.activeConversationId,
                conversations = existing.conversations.filterNot { it.id == conversationId },
                messagesByConversation = existing.messagesByConversation - conversationId,
            )
            prefs[key] = json.encodeToString(UserAccountChatSnapshot.serializer(), updated)
        }
    }

    override suspend fun clearUserCache(userId: String) {
        dataStore.edit { prefs ->
            prefs.remove(keyForUser(userId))
        }
    }

    override suspend fun clearAll() {
        dataStore.edit { prefs ->
            val toDelete = prefs.asMap().keys.filter { it.name.startsWith(KEY_PREFIX) }
            toDelete.forEach { prefs.remove(it) }
        }
    }

    private fun decodeOrEmpty(raw: String?, userId: String): UserAccountChatSnapshot {
        if (raw.isNullOrBlank()) return UserAccountChatSnapshot(userId = userId)
        val parsed = runCatching {
            json.decodeFromString(UserAccountChatSnapshot.serializer(), raw)
        }.getOrNull() ?: return UserAccountChatSnapshot(userId = userId)
        return if (parsed.userId == userId) parsed else UserAccountChatSnapshot(userId = userId)
    }

    private fun ChatMessage.toRecord(): CachedMessageRecord =
        CachedMessageRecord(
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

    private fun CachedMessageRecord.toDomain(): ChatMessage =
        ChatMessage(
            id = id,
            role = ChatRole.entries.firstOrNull { it.name == role } ?: ChatRole.USER,
            content = content,
            status = ChatMessageStatus.entries.firstOrNull { it.name == status } ?: ChatMessageStatus.COMPLETED,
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

    private companion object {
        const val KEY_PREFIX = "account_chat_cache_v4_"
    }
}
