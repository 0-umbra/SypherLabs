package labs.sypher.app.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import labs.sypher.app.data.gateway.AndroidKeystoreCredentialVault
import labs.sypher.app.data.gateway.DataStoreEncryptedCredentialStore
import labs.sypher.app.data.gateway.Phase2ProviderGatewayRegistry
import labs.sypher.app.data.preferences.DataStorePreferencesRepository
import labs.sypher.app.data.repository.DataStoreAgentBlueprintStore
import labs.sypher.app.data.repository.DataStoreChatHistoryStore
import labs.sypher.app.data.repository.DataStoreConnectionProfileStore
import labs.sypher.app.data.repository.FoundationAgentRepository
import labs.sypher.app.data.repository.FoundationConnectionRepository
import labs.sypher.app.data.repository.LiveModelCatalogRepository
import labs.sypher.app.data.repository.PersistentChatRepository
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

private val Context.sypherVaultDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "sypher_credential_vault",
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
    private val vaultDataStore: DataStore<Preferences> = appContext.sypherVaultDataStore

    override val preferencesRepository: PreferencesRepository =
        DataStorePreferencesRepository(dataStore)

    override val credentialVault: CredentialVault =
        AndroidKeystoreCredentialVault(
            encryptedStore = DataStoreEncryptedCredentialStore(vaultDataStore),
        )

    override val gatewayRegistry: ProviderGatewayRegistry =
        Phase2ProviderGatewayRegistry(credentialVault = credentialVault)

    override val connectionRepository: ConnectionRepository =
        FoundationConnectionRepository(
            store = DataStoreConnectionProfileStore(dataStore),
            gatewayRegistry = gatewayRegistry,
            credentialVault = credentialVault,
        )

    override val modelCatalogRepository: ModelCatalogRepository =
        LiveModelCatalogRepository(connectionRepository)

    override val chatRepository: ChatRepository =
        PersistentChatRepository(
            historyStore = DataStoreChatHistoryStore(dataStore),
            connectionRepository = connectionRepository,
            preferencesRepository = preferencesRepository,
            gatewayRegistry = gatewayRegistry,
        )

    override val agentRepository: AgentRepository =
        FoundationAgentRepository(DataStoreAgentBlueprintStore(dataStore))

    override suspend fun resetAllWorkspaceData() {
        chatRepository.clearSession()
        connectionRepository.clearAll()
        agentRepository.clearAll()
        preferencesRepository.setActiveSelection(connectionId = null, modelId = null)
        preferencesRepository.resetOnboarding()
    }
}

inline fun <reified VM : ViewModel> viewModelFactory(
    crossinline create: () -> VM,
): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(VM::class.java)) {
            "Unexpected ViewModel class: ${modelClass.name}"
        }
        return create() as T
    }
}
