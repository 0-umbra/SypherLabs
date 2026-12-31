package labs.sypher.app.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import labs.sypher.app.data.gateway.KeystoreCredentialVaultPlaceholder
import labs.sypher.app.data.gateway.UnlinkedProviderGatewayRegistry
import labs.sypher.app.data.preferences.DataStorePreferencesRepository
import labs.sypher.app.data.repository.DataStoreAgentBlueprintStore
import labs.sypher.app.data.repository.DataStoreConnectionProfileStore
import labs.sypher.app.data.repository.EmptyModelCatalogRepository
import labs.sypher.app.data.repository.FoundationAgentRepository
import labs.sypher.app.data.repository.FoundationChatRepository
import labs.sypher.app.data.repository.FoundationConnectionRepository
import labs.sypher.app.domain.gateway.CredentialVault
import labs.sypher.app.domain.gateway.ProviderGatewayRegistry
import labs.sypher.app.domain.repository.AgentRepository
import labs.sypher.app.domain.repository.ChatRepository
import labs.sypher.app.domain.repository.ConnectionRepository
import labs.sypher.app.domain.repository.ModelCatalogRepository
import labs.sypher.app.domain.repository.PreferencesRepository

private val Context.sypherDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "sypher_workspace_prefs",
)

interface AppContainer {
    val preferencesRepository: PreferencesRepository
    val gatewayRegistry: ProviderGatewayRegistry
    val credentialVault: CredentialVault
    val connectionRepository: ConnectionRepository
    val modelCatalogRepository: ModelCatalogRepository
    val chatRepository: ChatRepository
    val agentRepository: AgentRepository

    suspend fun resetAllWorkspaceData()
}

class DefaultAppContainer(context: Context) : AppContainer {
    private val appContext = context.applicationContext
    private val dataStore: DataStore<Preferences> = appContext.sypherDataStore

    override val preferencesRepository: PreferencesRepository =
        DataStorePreferencesRepository(dataStore)

    override val gatewayRegistry: ProviderGatewayRegistry =
        UnlinkedProviderGatewayRegistry()

    override val credentialVault: CredentialVault =
        KeystoreCredentialVaultPlaceholder()

    override val connectionRepository: ConnectionRepository =
        FoundationConnectionRepository(
            store = DataStoreConnectionProfileStore(dataStore),
            gatewayRegistry = gatewayRegistry,
        )

    override val modelCatalogRepository: ModelCatalogRepository =
        EmptyModelCatalogRepository(connectionRepository)

    override val chatRepository: ChatRepository =
        FoundationChatRepository(connectionRepository)

    override val agentRepository: AgentRepository =
        FoundationAgentRepository(DataStoreAgentBlueprintStore(dataStore))

    override suspend fun resetAllWorkspaceData() {
        connectionRepository.clearAll()
        agentRepository.clearAll()
        chatRepository.clearSession()
        preferencesRepository.resetOnboarding()
    }
}

inline fun <reified VM : ViewModel> viewModelFactory(
    crossinline create: () -> VM,
): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T = create() as T
}
