package labs.sypher.app.ui.navigation

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import kotlinx.coroutines.launch
import labs.sypher.app.di.AppContainer
import labs.sypher.app.di.viewModelFactory
import labs.sypher.app.domain.model.CloudAuthState
import labs.sypher.app.ui.components.AccountAccessDialog
import labs.sypher.app.ui.components.GuestTransferDialog
import labs.sypher.app.ui.components.SypherTopBar
import labs.sypher.app.ui.screens.agents.AgentsScreen
import labs.sypher.app.ui.screens.agents.AgentsViewModel
import labs.sypher.app.ui.screens.chat.ChatScreen
import labs.sypher.app.ui.screens.chat.ChatViewModel
import labs.sypher.app.ui.screens.connections.ConnectionsScreen
import labs.sypher.app.ui.screens.connections.ConnectionsViewModel
import labs.sypher.app.ui.screens.dashboard.DashboardScreen
import labs.sypher.app.ui.screens.dashboard.DashboardViewModel
import labs.sypher.app.ui.screens.discover.DiscoverScreen
import labs.sypher.app.ui.screens.discover.DiscoverViewModel
import labs.sypher.app.ui.screens.settings.SettingsScreen
import labs.sypher.app.ui.screens.settings.SettingsViewModel
import labs.sypher.app.ui.theme.LocalSypherTokens

@Composable
fun SypherAppShell(
    container: AppContainer,
    modifier: Modifier = Modifier,
) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = SypherDestination.fromRoute(backStackEntry?.destination?.route)
    val tokens = LocalSypherTokens.current
    val scope = rememberCoroutineScope()

    val cloudRepo = container.sypherCloudRepository
    val authState by cloudRepo.authState.collectAsStateWithLifecycle()
    val endpointInfo by cloudRepo.endpointInfo.collectAsStateWithLifecycle()
    val cloudCatalogState by cloudRepo.cloudCatalogState.collectAsStateWithLifecycle()
    val pendingTransfer by cloudRepo.pendingGuestTransfer.collectAsStateWithLifecycle()
    val transferError by cloudRepo.transferError.collectAsStateWithLifecycle()
    val isTransferring by cloudRepo.isTransferringGuest.collectAsStateWithLifecycle()

    var showAccountDialog by remember { mutableStateOf(false) }
    var accountCreateMode by remember { mutableStateOf(false) }

    fun openAccountModal(createAccount: Boolean = false) {
        accountCreateMode = createAccount
        showAccountDialog = true
    }

    fun navigateTo(destination: SypherDestination) {
        if (destination == currentDestination) return
        if (destination == SypherDestination.Settings) {
            navController.navigate(destination.route) {
                launchSingleTop = true
            }
        } else {
            navController.navigate(destination.route) {
                popUpTo(navController.graph.findStartDestination().id) {
                    saveState = true
                }
                launchSingleTop = true
                restoreState = true
            }
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp

        Row(modifier = Modifier.fillMaxSize()) {
            if (useRail) {
                SypherNavigationRail(
                    navController = navController,
                    onNavigate = ::navigateTo,
                )
                VerticalDivider(
                    modifier = Modifier.fillMaxHeight(),
                    thickness = 1.dp,
                    color = tokens.hairline,
                )
            }

            Scaffold(
                modifier = Modifier.weight(1f),
                containerColor = tokens.canvas,
                contentWindowInsets = if (useRail) {
                    WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical + WindowInsetsSides.End)
                } else {
                    WindowInsets.safeDrawing
                },
                topBar = {
                    val accountLabel = when (val auth = authState) {
                        is CloudAuthState.SignedIn -> "@${auth.username}"
                        is CloudAuthState.Guest -> "Guest"
                    }
                    SypherTopBar(
                        title = currentDestination.title,
                        subtitle = currentDestination.subtitle,
                        showBack = !useRail && currentDestination == SypherDestination.Settings,
                        showSettingsAction = !useRail && currentDestination != SypherDestination.Settings,
                        onBackClick = { navController.popBackStack() },
                        onSettingsClick = { navigateTo(SypherDestination.Settings) },
                        accountChipLabel = accountLabel,
                        isSignedInAccount = authState is CloudAuthState.SignedIn,
                        onAccountClick = { openAccountModal(createAccount = false) },
                    )
                },
                bottomBar = {
                    if (!useRail && currentDestination != SypherDestination.Settings) {
                        SypherBottomBar(
                            navController = navController,
                            onNavigate = ::navigateTo,
                        )
                    }
                },
            ) { innerPadding ->
                SypherNavHost(
                    navController = navController,
                    container = container,
                    onNavigate = ::navigateTo,
                    onOpenAccountModal = ::openAccountModal,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .consumeWindowInsets(innerPadding),
                )
            }
        }
    }

    if (showAccountDialog) {
        AccountAccessDialog(
            authState = authState,
            endpointInfo = endpointInfo,
            initialModeCreateAccount = accountCreateMode,
            onContinueAsGuest = {
                cloudRepo.continueAsGuest()
            },
            onSignIn = { u, p -> cloudRepo.signIn(u, p) },
            onRegister = { u, p -> cloudRepo.register(u, p) },
            onSignOut = { cloudRepo.signOut() },
            onSaveCloudEndpoint = { url -> cloudRepo.setCloudEndpointOverride(url) },
            onDismiss = { showAccountDialog = false },
            cloudCatalogState = cloudCatalogState,
            onRetryCloudCatalog = {
                scope.launch {
                    cloudRepo.refreshModels(force = true)
                }
            },
        )
    }

    pendingTransfer?.let { offer ->
        GuestTransferDialog(
            offer = offer,
            transferError = transferError,
            isTransferring = isTransferring,
            onApprove = {
                scope.launch {
                    cloudRepo.approveGuestTransfer()
                }
            },
            onDecline = {
                scope.launch {
                    cloudRepo.declineGuestTransfer()
                }
            },
        )
    }
}

@Composable
private fun SypherBottomBar(
    navController: NavHostController,
    onNavigate: (SypherDestination) -> Unit,
) {
    val tokens = LocalSypherTokens.current
    val backStackEntry by navController.currentBackStackEntryAsState()
    val hierarchy = backStackEntry?.destination?.hierarchy

    Column {
        HorizontalDivider(thickness = 1.dp, color = tokens.hairline)
        NavigationBar(
            containerColor = tokens.canvas,
            contentColor = tokens.primaryText,
            tonalElevation = 0.dp,
            windowInsets = WindowInsets.navigationBars,
        ) {
            SypherDestination.primaryTabs.forEach { destination ->
                val selected = hierarchy?.any { it.route == destination.route } == true
                NavigationBarItem(
                    selected = selected,
                    onClick = { onNavigate(destination) },
                    icon = {
                        Icon(
                            imageVector = if (selected) destination.selectedIcon else destination.unselectedIcon,
                            contentDescription = destination.navLabel,
                        )
                    },
                    label = {
                        Text(
                            text = destination.navLabel,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontSize = 10.sp,
                                letterSpacing = 0.sp,
                            ),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    alwaysShowLabel = true,
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = tokens.invertedFg,
                        selectedTextColor = tokens.primaryText,
                        indicatorColor = tokens.invertedBg,
                        unselectedIconColor = tokens.secondaryText,
                        unselectedTextColor = tokens.secondaryText,
                    ),
                )
            }
        }
    }
}

@Composable
private fun SypherNavigationRail(
    navController: NavHostController,
    onNavigate: (SypherDestination) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalSypherTokens.current
    val backStackEntry by navController.currentBackStackEntryAsState()
    val hierarchy = backStackEntry?.destination?.hierarchy

    NavigationRail(
        modifier = modifier,
        containerColor = tokens.canvas,
        contentColor = tokens.primaryText,
        windowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical + WindowInsetsSides.Start),
    ) {
        SypherDestination.entries.forEach { destination ->
            val selected = hierarchy?.any { it.route == destination.route } == true
            NavigationRailItem(
                selected = selected,
                onClick = { onNavigate(destination) },
                icon = {
                    Icon(
                        imageVector = if (selected) destination.selectedIcon else destination.unselectedIcon,
                        contentDescription = destination.navLabel,
                    )
                },
                label = {
                    Text(
                        text = destination.navLabel,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                colors = NavigationRailItemDefaults.colors(
                    selectedIconColor = tokens.invertedFg,
                    selectedTextColor = tokens.primaryText,
                    indicatorColor = tokens.invertedBg,
                    unselectedIconColor = tokens.secondaryText,
                    unselectedTextColor = tokens.secondaryText,
                ),
            )
        }
    }
}

@Composable
private fun SypherNavHost(
    navController: NavHostController,
    container: AppContainer,
    onNavigate: (SypherDestination) -> Unit,
    onOpenAccountModal: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    NavHost(
        navController = navController,
        startDestination = SypherDestination.Dashboard.route,
        modifier = modifier,
    ) {
        composable(SypherDestination.Dashboard.route) {
            val viewModel: DashboardViewModel = viewModel(
                factory = viewModelFactory {
                    DashboardViewModel(
                        preferencesRepository = container.preferencesRepository,
                        connectionRepository = container.connectionRepository,
                        agentRepository = container.agentRepository,
                        sypherCloudRepository = container.sypherCloudRepository,
                        localModelRepository = container.localModelRepository,
                    )
                },
            )
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
            DashboardScreen(
                uiState = uiState,
                onNavigate = onNavigate,
                onToggleStep = viewModel::toggleStep,
                onMarkStepCompleted = viewModel::markStepCompleted,
                onResetOnboarding = viewModel::resetOnboarding,
                onContinueAsGuest = viewModel::continueAsGuest,
                onOpenSignIn = { onOpenAccountModal(false) },
                onOpenCreateAccount = { onOpenAccountModal(true) },
            )
        }

        composable(SypherDestination.Discover.route) {
            val viewModel: DiscoverViewModel = viewModel(
                factory = viewModelFactory {
                    DiscoverViewModel(
                        modelCatalogRepository = container.modelCatalogRepository,
                        preferencesRepository = container.preferencesRepository,
                    )
                },
            )
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
            DiscoverScreen(
                uiState = uiState,
                onQueryChange = viewModel::onQueryChange,
                onCategorySelected = viewModel::onCategorySelected,
                onRefresh = viewModel::refresh,
                onSelectModel = viewModel::selectModel,
                onNavigateToConnections = { onNavigate(SypherDestination.Connections) },
                onNavigateToChat = { onNavigate(SypherDestination.Chat) },
                onOpenAccountAccess = { onOpenAccountModal(false) },
            )
        }

        composable(SypherDestination.Chat.route) {
            val viewModel: ChatViewModel = viewModel(
                factory = viewModelFactory {
                    ChatViewModel(
                        chatRepository = container.chatRepository,
                        connectionRepository = container.connectionRepository,
                        preferencesRepository = container.preferencesRepository,
                        sypherCloudRepository = container.sypherCloudRepository,
                        localModelRepository = container.localModelRepository,
                    )
                },
            )
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
            ChatScreen(
                uiState = uiState,
                onComposerTextChange = viewModel::onComposerTextChange,
                onApplyStarter = viewModel::applyStarter,
                onSendPrompt = viewModel::sendPrompt,
                onCancelResponse = viewModel::cancelResponse,
                onRetryLastTurn = viewModel::retryLastTurn,
                onClearSession = viewModel::clearSession,
                onOpenModelPicker = viewModel::openModelPicker,
                onDismissModelPicker = viewModel::dismissModelPicker,
                onSelectConnectionAndModel = viewModel::selectConnectionAndModel,
                onNavigateToConnections = { onNavigate(SypherDestination.Connections) },
                onSelectCloudModel = viewModel::selectCloudModel,
                onOpenChatsDrawer = viewModel::openChatsDrawer,
                onDismissChatsDrawer = viewModel::dismissChatsDrawer,
                onNewConversation = viewModel::startNewConversation,
                onOpenConversation = viewModel::openConversation,
                onLoadMoreConversations = viewModel::loadMoreConversations,
                onLoadOlderMessages = viewModel::loadOlderMessages,
                onRenameConversation = viewModel::renameConversation,
                onDeleteConversation = viewModel::deleteConversation,
                onOpenAccountAccess = { onOpenAccountModal(false) },
                onDismissGuestBanner = viewModel::dismissGuestBanner,
                onDismissAuthNotice = viewModel::dismissAuthNotice,
                onDismissConversationError = viewModel::dismissConversationError,
                onRetryCloudCatalog = viewModel::retryCloudCatalog,
                onWarmupLocalModel = viewModel::warmupLocalModel,
                onUnloadLocalModel = viewModel::unloadLocalModel,
            )
        }

        composable(SypherDestination.Agents.route) {
            val viewModel: AgentsViewModel = viewModel(
                factory = viewModelFactory {
                    AgentsViewModel(container.agentRepository)
                },
            )
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
            AgentsScreen(
                uiState = uiState,
                onNewBlueprint = viewModel::openNewBlueprint,
                onEditBlueprint = viewModel::openEditBlueprint,
                onDismissEditor = viewModel::dismissEditor,
                onUpdateEditor = viewModel::updateEditor,
                onSaveEditor = viewModel::saveEditor,
                onDuplicateBlueprint = viewModel::duplicateBlueprint,
                onRequestExecutionInfo = viewModel::requestExecutionInfo,
                onDismissExecutionInfo = viewModel::dismissExecutionInfo,
                onRequestDelete = viewModel::requestDelete,
                onDismissDelete = viewModel::dismissDelete,
                onConfirmDelete = viewModel::confirmDelete,
                onNavigateToConnections = { onNavigate(SypherDestination.Connections) },
            )
        }

        composable(SypherDestination.Connections.route) {
            val context = LocalContext.current
            val viewModel: ConnectionsViewModel = viewModel(
                factory = viewModelFactory {
                    ConnectionsViewModel(
                        connectionRepository = container.connectionRepository,
                        gatewayRegistry = container.gatewayRegistry,
                        credentialVault = container.credentialVault,
                        preferencesRepository = container.preferencesRepository,
                        oauthCoordinator = container.pollinationsOAuthCoordinator,
                        localModelRepository = container.localModelRepository,
                    )
                },
            )
            val localFilePicker = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocument(),
            ) { uri ->
                if (uri != null) {
                    viewModel.importLocalModelUri(uri)
                }
            }
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
            ConnectionsScreen(
                uiState = uiState,
                onNewConnection = viewModel::openNewConnection,
                onEditConnection = viewModel::openEditConnection,
                onDismissEditor = viewModel::dismissEditor,
                onUpdateEditor = viewModel::updateEditor,
                onSelectKind = viewModel::selectKindInEditor,
                onFillExampleUrl = viewModel::fillExampleUrl,
                onSaveEditor = viewModel::saveEditor,
                onProbeConnection = viewModel::probeConnection,
                onSetActiveConnection = viewModel::setActiveConnection,
                onClearStoredCredential = viewModel::clearStoredCredential,
                onRequestDelete = viewModel::requestDelete,
                onDismissDelete = viewModel::dismissDelete,
                onConfirmDelete = viewModel::confirmDelete,
                onDismissNotice = viewModel::dismissNotice,
                onSelectFreePreset = viewModel::openFreePreset,
                onStartPollinationsOAuth = { profile ->
                    viewModel.startPollinationsOAuth(profile) { authorizeUrl ->
                        launchVerifiedExternalAuthorizeUrl(context, authorizeUrl)
                    }
                },
                onOpenVerificationUrl = { url ->
                    launchVerifiedExternalAuthorizeUrl(context, url)
                },
                onCancelOAuth = viewModel::cancelOAuth,
                onDismissOAuthNotice = viewModel::dismissOAuthState,
                onDownloadLocalModel = viewModel::downloadCuratedLocalModel,
                onCancelLocalDownload = viewModel::cancelLocalDownload,
                onImportLocalModel = {
                    localFilePicker.launch(arrayOf("application/octet-stream", "*/*"))
                },
                onDeleteLocalModel = viewModel::deleteInstalledLocalModel,
                onSelectLocalRuntimeBackend = viewModel::setLocalRuntimeBackend,
                onUseLocalModelInChat = { modelId ->
                    viewModel.useInstalledLocalModelInChat(modelId) {
                        onNavigate(SypherDestination.Chat)
                    }
                },
                onWarmupLocalModel = viewModel::warmupLocalModel,
                onUnloadLocalModel = viewModel::unloadLocalModel,
            )
        }

        composable(SypherDestination.Settings.route) {
            val viewModel: SettingsViewModel = viewModel(
                factory = viewModelFactory {
                    SettingsViewModel(
                        preferencesRepository = container.preferencesRepository,
                        connectionRepository = container.connectionRepository,
                        agentRepository = container.agentRepository,
                        credentialVault = container.credentialVault,
                        resetWorkspaceAction = container::resetAllWorkspaceData,
                        sypherCloudRepository = container.sypherCloudRepository,
                        localModelRepository = container.localModelRepository,
                    )
                },
            )
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
            SettingsScreen(
                uiState = uiState,
                onSelectTheme = viewModel::setThemeMode,
                onToggleCompactDensity = viewModel::setCompactDensity,
                onToggleTechnicalDetails = viewModel::setShowTechnicalDetails,
                onOpenSecurityDialog = viewModel::openSecurityDialog,
                onDismissSecurityDialog = viewModel::dismissSecurityDialog,
                onOpenReleaseScopeDialog = viewModel::openReleaseScopeDialog,
                onDismissReleaseScopeDialog = viewModel::dismissReleaseScopeDialog,
                onOpenResetConfirmDialog = viewModel::openResetConfirmDialog,
                onDismissResetConfirmDialog = viewModel::dismissResetConfirmDialog,
                onConfirmResetWorkspace = viewModel::confirmResetWorkspace,
                onDismissStatusNotice = viewModel::clearStatusNotice,
                onOpenAccountAccess = { onOpenAccountModal(false) },
                onSelectDefaultBillingMode = viewModel::setDefaultBillingMode,
                onSelectLocalRuntimeBackend = viewModel::setLocalRuntimeBackend,
                onUnloadLocalModel = viewModel::unloadLocalModel,
            )
        }
    }
}

private fun launchVerifiedExternalAuthorizeUrl(context: Context, url: String) {
    val uri = Uri.parse(url)
    val isHttps = uri.scheme?.equals("https", ignoreCase = true) == true
    val isLoopbackHttp = uri.scheme?.equals("http", ignoreCase = true) == true &&
        uri.host in setOf("127.0.0.1", "localhost")
    if (!isHttps && !isLoopbackHttp) return
    val intent = Intent(Intent.ACTION_VIEW, uri).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(intent) }
}
