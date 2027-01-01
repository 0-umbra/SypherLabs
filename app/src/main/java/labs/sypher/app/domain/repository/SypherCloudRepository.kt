package labs.sypher.app.domain.repository

import kotlinx.coroutines.flow.StateFlow
import labs.sypher.app.domain.model.CloudAuthResult
import labs.sypher.app.domain.model.CloudAuthState
import labs.sypher.app.domain.model.CloudCatalogState
import labs.sypher.app.domain.model.CloudConversationSummary
import labs.sypher.app.domain.model.CloudEndpointInfo
import labs.sypher.app.domain.model.GuestTransferOffer
import labs.sypher.app.domain.model.GuestTransferOutcome

interface SypherCloudRepository {
    val authState: StateFlow<CloudAuthState>
    val endpointInfo: StateFlow<CloudEndpointInfo>
    val cloudCatalogState: StateFlow<CloudCatalogState>
    val pendingGuestTransfer: StateFlow<GuestTransferOffer?>
    val transferError: StateFlow<String?>
    val isTransferringGuest: StateFlow<Boolean>
    val savedConversations: StateFlow<List<CloudConversationSummary>>
    val hasMoreConversations: StateFlow<Boolean>
    val activeConversationId: StateFlow<String?>
    val activeConversationTitle: StateFlow<String?>
    val hasMoreOlderMessages: StateFlow<Boolean>
    val isConversationsLoading: StateFlow<Boolean>
    val isMessagesLoading: StateFlow<Boolean>
    val conversationError: StateFlow<String?>
    val isGuestBannerDismissed: StateFlow<Boolean>

    suspend fun continueAsGuest(): CloudAuthResult
    suspend fun signIn(username: String, password: String): CloudAuthResult
    suspend fun register(username: String, password: String): CloudAuthResult
    suspend fun signOut()
    suspend fun refreshModels(force: Boolean = false)
    suspend fun refreshSessionQuota()
    suspend fun setCloudEndpointOverride(rawUrl: String?): Result<Unit>
    suspend fun approveGuestTransfer(): GuestTransferOutcome
    suspend fun declineGuestTransfer()
    fun dismissGuestBanner()
    fun dismissAuthNotice()
    fun dismissConversationError() {}
    suspend fun loadConversations(refresh: Boolean = true)
    suspend fun loadMoreConversations()
    suspend fun openConversation(conversationId: String)
    suspend fun loadOlderMessages()
    suspend fun startNewConversation()
    suspend fun renameConversation(conversationId: String, newTitle: String): Result<Unit>
    suspend fun deleteConversation(conversationId: String): Result<Unit>
    suspend fun selectCloudModel(modelId: String)
}
