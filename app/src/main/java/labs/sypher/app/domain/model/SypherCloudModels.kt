package labs.sypher.app.domain.model

enum class CloudAccessMode {
    GUEST,
    SIGNED_IN,
}

data class CloudQuotaStatus(
    val dayUtc: String = "",
    val requestsUsedToday: Int = 0,
    val requestsLimitToday: Int = 0,
    val tokensUsedToday: Int = 0,
    val tokensLimitToday: Int = 0,
    val rpmLimit: Int = 0,
)

data class CloudSourceStatus(
    val sourceId: String,
    val enabled: Boolean = false,
    val availabilityState: AvailabilityState = AvailabilityState.UNKNOWN,
    val cooldownUntilEpochMs: Long? = null,
    val cooldownReason: String? = null,
    val dailyRemainingHint: Int? = null,
    val billingTier: BillingTier = BillingTier.UNKNOWN,
    val billingConfidence: BillingConfidence = BillingConfidence.UNKNOWN,
)

sealed interface CloudAuthState {
    val statusNotice: String?

    data class Guest(
        val sessionId: String? = null,
        val guestId: String? = null,
        val isSessionActive: Boolean = false,
        val isEndpointConfigured: Boolean = false,
        val quota: CloudQuotaStatus? = null,
        override val statusNotice: String? = null,
    ) : CloudAuthState

    data class SignedIn(
        val userId: String,
        val username: String,
        val sessionId: String,
        val quota: CloudQuotaStatus? = null,
        override val statusNotice: String? = null,
    ) : CloudAuthState
}

sealed interface CloudCatalogState {
    data object Unconfigured : CloudCatalogState
    data object Loading : CloudCatalogState
    data class Ready(
        val models: List<ModelDescriptor>,
        val warnings: List<String> = emptyList(),
        val billingMode: BillingMode = BillingMode.UNKNOWN,
        val configuredProviders: List<String> = emptyList(),
        val sources: List<CloudSourceStatus> = emptyList(),
        val refreshedAtEpochMs: Long? = null,
    ) : CloudCatalogState

    data class Empty(
        val reason: String,
        val billingMode: BillingMode = BillingMode.UNKNOWN,
        val configuredProviders: List<String> = emptyList(),
        val sources: List<CloudSourceStatus> = emptyList(),
        val warnings: List<String> = emptyList(),
    ) : CloudCatalogState

    data class Error(
        val message: String,
        val isOffline: Boolean = false,
    ) : CloudCatalogState
}

data class CloudConversationSummary(
    val id: String,
    val title: String,
    val activeModelId: String? = null,
    val messageCount: Int = 0,
    val lastMessagePreview: String? = null,
    val createdAtEpochMs: Long = 0L,
    val updatedAtEpochMs: Long = 0L,
)

data class GuestTransferOffer(
    val importBatchId: String,
    val messages: List<ChatMessage>,
    val activeModelId: String? = null,
    val targetUsername: String,
)

sealed interface GuestTransferOutcome {
    data class Saved(
        val conversation: CloudConversationSummary,
        val deduplicated: Boolean,
    ) : GuestTransferOutcome

    data class Failed(val message: String) : GuestTransferOutcome
    data object Empty : GuestTransferOutcome
}

sealed interface CloudAuthResult {
    data object Success : CloudAuthResult
    data class Failure(
        val code: String,
        val message: String,
    ) : CloudAuthResult
}

data class CloudEndpointInfo(
    val effectiveUrl: String? = null,
    val buildConfiguredUrl: String? = null,
    val overrideUrl: String? = null,
    val isConfigured: Boolean = false,
)
