package labs.sypher.app.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import labs.sypher.app.data.cloud.CloudSessionVault
import labs.sypher.app.data.cloud.DataStoreCloudSessionMetadataStore
import labs.sypher.app.data.cloud.SypherCloudApiClient
import labs.sypher.app.data.gateway.AndroidKeystoreCredentialVault
import labs.sypher.app.data.gateway.DataStoreEncryptedCredentialStore
import labs.sypher.app.data.gateway.Phase2ProviderGatewayRegistry
import labs.sypher.app.data.local.DataStoreLocalModelStore
import labs.sypher.app.data.local.DefaultLocalModelRepository
import labs.sypher.app.data.local.LiteRtLmLocalInferenceEngine
import labs.sypher.app.data.local.LocalModelDownloader
import labs.sypher.app.data.oauth.DataStoreOAuthPendingStore
import labs.sypher.app.data.oauth.PollinationsOAuthCoordinator
import labs.sypher.app.data.preferences.DataStorePreferencesRepository
import labs.sypher.app.data.preferences.WorkspaceDataMigrator
import labs.sypher.app.data.repository.DataStoreAccountScopedChatCacheStore
import labs.sypher.app.data.repository.DataStoreAgentBlueprintStore
import labs.sypher.app.data.repository.DataStoreChatHistoryStore
import labs.sypher.app.data.repository.DataStoreConnectionProfileStore
import labs.sypher.app.data.repository.FoundationAgentRepository
import labs.sypher.app.data.repository.FoundationConnectionRepository
import labs.sypher.app.data.repository.LiveModelCatalogRepository
import labs.sypher.app.data.repository.PersistentChatRepository
import labs.sypher.app.data.repository.SypherWorkspaceCoordinator
import labs.sypher.app.domain.gateway.CredentialVault
import labs.sypher.app.domain.gateway.ProviderGatewayRegistry
import labs.sypher.app.domain.local.LocalInferenceEngine
import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.ProviderConnectionDraft
import labs.sypher.app.domain.model.ProviderKind
import labs.sypher.app.domain.repository.AgentRepository
import labs.sypher.app.domain.repository.ChatRepository
import labs.sypher.app.domain.repository.ConnectionMutationResult
import labs.sypher.app.domain.repository.ConnectionRepository
import labs.sypher.app.domain.repository.LocalModelRepository
import labs.sypher.app.domain.repository.ModelCatalogRepository
import labs.sypher.app.domain.repository.PreferencesRepository
import labs.sypher.app.domain.repository.SypherCloudRepository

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
    val localInferenceEngine: LocalInferenceEngine
    val localModelRepository: LocalModelRepository
    val pollinationsOAuthCoordinator: PollinationsOAuthCoordinator
    val sypherCloudRepository: SypherCloudRepository
    val modelCatalogRepository: ModelCatalogRepository
    val chatRepository: ChatRepository
    val agentRepository: AgentRepository

    fun onTrimMemory(level: Int) = Unit

    suspend fun resetAllWorkspaceData()
}

class DefaultAppContainer(context: Context) : AppContainer {
    private val appContext = context.applicationContext
    private val dataStore: DataStore<Preferences> = appContext.sypherDataStore
    private val vaultDataStore: DataStore<Preferences> = appContext.sypherVaultDataStore
    private val containerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override val preferencesRepository: PreferencesRepository =
        DataStorePreferencesRepository(dataStore)

    override val credentialVault: CredentialVault =
        AndroidKeystoreCredentialVault(
            encryptedStore = DataStoreEncryptedCredentialStore(vaultDataStore),
        )

    private val liteRtLmEngine = LiteRtLmLocalInferenceEngine(appContext)
    override val localInferenceEngine: LocalInferenceEngine = liteRtLmEngine

    override val localModelRepository: LocalModelRepository =
        DefaultLocalModelRepository(
            context = appContext,
            store = DataStoreLocalModelStore(dataStore),
            downloader = LocalModelDownloader(),
            inferenceEngine = localInferenceEngine,
            repositoryScope = containerScope,
        )

    override val gatewayRegistry: ProviderGatewayRegistry =
        Phase2ProviderGatewayRegistry(
            credentialVault = credentialVault,
            localModelRepository = localModelRepository,
            localInferenceEngine = localInferenceEngine,
        )

    override val connectionRepository: ConnectionRepository =
        FoundationConnectionRepository(
            store = DataStoreConnectionProfileStore(dataStore),
            gatewayRegistry = gatewayRegistry,
            credentialVault = credentialVault,
        )

    override val pollinationsOAuthCoordinator: PollinationsOAuthCoordinator =
        PollinationsOAuthCoordinator(
            credentialVault = credentialVault,
            pendingStore = DataStoreOAuthPendingStore(dataStore),
            connectionRepository = connectionRepository,
            coroutineScope = containerScope,
        )

    init {
        containerScope.launch {
            runCatching { WorkspaceDataMigrator.migrateIfNeeded(dataStore) }
            runCatching { localInferenceEngine.isNativeRuntimeReady() }
            runCatching { pollinationsOAuthCoordinator.resumePendingIfActive() }
        }

        containerScope.launch {
            var previousInstalledIds: Set<String>? = null
            var previousCorruptedIds: Set<String>? = null
            var previousBackend: labs.sypher.app.domain.model.LocalRuntimeBackend? = null
            combine(
                localModelRepository.installedModels,
                localModelRepository.corruptedModels,
                localModelRepository.runtimeBackend,
            ) { installed, corrupted, backend ->
                Triple(installed, corrupted, backend)
            }.collect { (installed, corrupted, backend) ->
                val currentIds = installed.map { it.id }.toSet()
                val corruptedIds = corrupted.map { it.model.id }.toSet()
                val changed = (previousInstalledIds != null && previousInstalledIds != currentIds) ||
                    (previousCorruptedIds != null && previousCorruptedIds != corruptedIds) ||
                    (previousBackend != null && previousBackend != backend)
                val firstLoadWithModels = previousInstalledIds == null &&
                    (currentIds.isNotEmpty() || corruptedIds.isNotEmpty())
                previousInstalledIds = currentIds
                previousCorruptedIds = corruptedIds
                previousBackend = backend

                if (!changed && !firstLoadWithModels) return@collect

                runCatching {
                    val allConns = connectionRepository.connections.first()
                    val existingLocal = allConns.firstOrNull { it.kind == ProviderKind.LOCAL_INFERENCE }
                    if (existingLocal != null) {
                        val needsProbe = changed ||
                            !existingLocal.isVerified ||
                            existingLocal.discoveredModels.map { it.id }.toSet() != currentIds
                        if (needsProbe) {
                            connectionRepository.probeConnection(existingLocal.id)
                            val prefs = preferencesRepository.preferences.first()
                            if (prefs.activeConnectionId == existingLocal.id &&
                                prefs.activeModelId != null &&
                                prefs.activeModelId !in currentIds
                            ) {
                                val fallbackModelId = installed.firstOrNull()?.id
                                if (fallbackModelId != null) {
                                    preferencesRepository.setActiveSelection(existingLocal.id, fallbackModelId)
                                } else {
                                    preferencesRepository.setActiveSelection(null, null)
                                }
                            }
                        }
                    } else if ((changed || firstLoadWithModels) && currentIds.isNotEmpty()) {
                        val saved = connectionRepository.saveConnection(
                            draft = ProviderConnectionDraft(
                                displayName = "On-Device Local AI",
                                kind = ProviderKind.LOCAL_INFERENCE,
                                baseUrl = ProviderKind.LOCAL_INFERENCE.defaultEndpointExample,
                                authScheme = AuthScheme.NONE_LOCAL,
                                billingMode = BillingMode.FREE_ONLY,
                                notes = "Private offline execution via LiteRT-LM ($0.00 offline).",
                            ),
                        )
                        if (saved is ConnectionMutationResult.Saved) {
                            connectionRepository.probeConnection(saved.profile.id)
                        }
                    }
                }
            }
        }
    }

    private val byokChatRepository = PersistentChatRepository(
        historyStore = DataStoreChatHistoryStore(dataStore),
        connectionRepository = connectionRepository,
        preferencesRepository = preferencesRepository,
        gatewayRegistry = gatewayRegistry,
    )

    private val accountChatCacheStore = DataStoreAccountScopedChatCacheStore(dataStore)

    private val workspaceCoordinator = SypherWorkspaceCoordinator(
        apiClient = SypherCloudApiClient(),
        sessionVault = CloudSessionVault(
            credentialVault = credentialVault,
            metadataStore = DataStoreCloudSessionMetadataStore(dataStore),
        ),
        accountCacheStore = accountChatCacheStore,
        preferencesRepository = preferencesRepository,
        connectionRepository = connectionRepository,
        byokChatRepository = byokChatRepository,
        localModelRepository = localModelRepository,
        scope = containerScope,
    )

    override val sypherCloudRepository: SypherCloudRepository = workspaceCoordinator

    override val modelCatalogRepository: ModelCatalogRepository =
        LiveModelCatalogRepository(
            connectionRepository = connectionRepository,
            cloudCatalogFlow = sypherCloudRepository.cloudCatalogState,
            refreshCloudAction = { sypherCloudRepository.refreshModels(force = true) },
        )

    override val chatRepository: ChatRepository = workspaceCoordinator

    override val agentRepository: AgentRepository =
        FoundationAgentRepository(DataStoreAgentBlueprintStore(dataStore))

    override fun onTrimMemory(level: Int) {
        liteRtLmEngine.onTrimMemory(level)
    }

    override suspend fun resetAllWorkspaceData() {
        pollinationsOAuthCoordinator.cancelAuthorization()
        sypherCloudRepository.signOut()
        accountChatCacheStore.clearAll()
        byokChatRepository.clearSession()
        connectionRepository.clearAll()
        localModelRepository.clearAll()
        agentRepository.clearAll()
        preferencesRepository.setActiveSelection(connectionId = null, modelId = null)
        preferencesRepository.setCloudEndpointOverride(null)
        preferencesRepository.setHasChosenAccessMode(false)
        preferencesRepository.setDefaultBillingMode(BillingMode.FREE_ONLY)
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
