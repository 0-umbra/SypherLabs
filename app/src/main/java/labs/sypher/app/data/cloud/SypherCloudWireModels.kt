package labs.sypher.app.data.cloud

import kotlinx.serialization.Serializable

@Serializable
internal data class CloudErrorEnvelopeDto(
    val error: CloudErrorBodyDto? = null,
)

@Serializable
internal data class CloudErrorBodyDto(
    val code: String? = null,
    val message: String? = null,
    val retryAfterSeconds: Int? = null,
)

@Serializable
internal data class CloudQuotaDto(
    val dayUtc: String = "",
    val requestsUsedToday: Int = 0,
    val requestsLimitToday: Int = 0,
    val tokensUsedToday: Int = 0,
    val tokensLimitToday: Int = 0,
    val rpmLimit: Int = 0,
)

@Serializable
internal data class CloudUserDto(
    val id: String,
    val username: String,
)

@Serializable
internal data class GuestAuthRequestDto(
    val clientInstallId: String,
)

@Serializable
internal data class UserAuthRequestDto(
    val username: String,
    val password: String,
)

@Serializable
internal data class RefreshAuthRequestDto(
    val refreshToken: String,
)

@Serializable
internal data class AuthResponseDto(
    val mode: String,
    val sessionId: String,
    val user: CloudUserDto? = null,
    val guestId: String? = null,
    val accessToken: String,
    val accessExpiresAtEpochMs: Long = 0L,
    val refreshToken: String,
    val refreshExpiresAtEpochMs: Long = 0L,
    val quota: CloudQuotaDto? = null,
)

@Serializable
internal data class SessionInfoDto(
    val mode: String,
    val sessionId: String,
    val user: CloudUserDto? = null,
    val guestId: String? = null,
    val quota: CloudQuotaDto? = null,
)

@Serializable
internal data class CloudModelDto(
    val id: String,
    val displayName: String? = null,
    val provider: String? = null,
    val ownedBy: String? = null,
    val contextWindowTokens: Int? = null,
    val supportsStreaming: Boolean = true,
)

@Serializable
internal data class CloudModelsResponseDto(
    val status: String = "",
    val configuredProviders: List<String> = emptyList(),
    val models: List<CloudModelDto> = emptyList(),
    val warnings: List<String> = emptyList(),
    val quota: CloudQuotaDto? = null,
)

@Serializable
internal data class CloudConversationDto(
    val id: String,
    val userId: String = "",
    val title: String,
    val activeModelId: String? = null,
    val messageCount: Int = 0,
    val lastMessagePreview: String? = null,
    val createdAtEpochMs: Long = 0L,
    val updatedAtEpochMs: Long = 0L,
)

@Serializable
internal data class CloudConversationsListDto(
    val conversations: List<CloudConversationDto> = emptyList(),
    val hasMore: Boolean = false,
    val nextCursor: String? = null,
)

@Serializable
internal data class CloudCreateConversationDto(
    val id: String? = null,
    val title: String? = null,
    val activeModelId: String? = null,
)

@Serializable
internal data class CloudRenameConversationDto(
    val title: String,
)

@Serializable
internal data class CloudConversationWrapperDto(
    val conversation: CloudConversationDto,
)

@Serializable
internal data class CloudMessageDto(
    val id: String,
    val role: String,
    val content: String,
    val status: String = "COMPLETED",
    val statusLabel: String = "",
    val modelId: String? = null,
    val providerId: String? = null,
    val errorDetail: String? = null,
    val retryable: Boolean = false,
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    val totalTokens: Int? = null,
    val timestampEpochMs: Long = 0L,
)

@Serializable
internal data class CloudMessagesListDto(
    val conversation: CloudConversationDto? = null,
    val messages: List<CloudMessageDto> = emptyList(),
    val hasMore: Boolean = false,
    val nextCursor: String? = null,
)

@Serializable
internal data class CloudUpsertMessagesRequestDto(
    val activeModelId: String? = null,
    val messages: List<CloudMessageDto>,
)

@Serializable
internal data class CloudUpsertMessagesResponseDto(
    val messages: List<CloudMessageDto> = emptyList(),
)

@Serializable
internal data class CloudImportConversationRequestDto(
    val importBatchId: String,
    val title: String,
    val activeModelId: String? = null,
    val messages: List<CloudMessageDto>,
)

@Serializable
internal data class CloudImportConversationResponseDto(
    val deduplicated: Boolean = false,
    val conversation: CloudConversationDto,
)

@Serializable
internal data class CloudChatMessagePayloadDto(
    val role: String,
    val content: String,
)

@Serializable
internal data class CloudChatStreamRequestDto(
    val modelId: String,
    val messages: List<CloudChatMessagePayloadDto>,
    val systemDirective: String? = null,
    val conversationId: String? = null,
    val userMessageId: String? = null,
    val assistantMessageId: String? = null,
)

@Serializable
internal data class CloudSseUsageDto(
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    val totalTokens: Int? = null,
)

@Serializable
internal data class CloudSseDeltaDto(
    val text: String? = null,
)

@Serializable
internal data class CloudSseDoneDto(
    val finishReason: String? = null,
    val usage: CloudSseUsageDto? = null,
    val quota: CloudQuotaDto? = null,
)

@Serializable
internal data class CloudSseErrorDto(
    val code: String? = null,
    val message: String? = null,
    val retryable: Boolean = false,
)
