package com.example.navigation

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.core.common.AppContainer
import com.example.feature.devices.DevicesScreen
import com.example.feature.devices.DevicesViewModel
import com.example.feature.history.HistoryScreen
import com.example.feature.history.HistoryViewModel
import com.example.feature.home.HomeScreen
import com.example.feature.home.HomeViewModel
import com.example.feature.receiver.ReceiverScreen
import com.example.feature.receiver.ReceiverViewModel
import com.example.feature.sender.SenderScreen
import com.example.feature.sender.SenderViewModel
import com.example.feature.settings.SettingsScreen
import com.example.feature.settings.SettingsViewModel
import com.example.feature.transfer.TransferScreen
import com.example.feature.transfer.TransferViewModel
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.example.core.network.tcp.ConnectionState
import com.example.core.queue.TransferQueueDirection
import com.example.core.queue.TransferQueueItem
import com.example.core.queue.TransferQueueJobType
import com.example.core.storage.FolderScanResult
import com.example.core.transfer.FolderScanSummary
import com.example.feature.queue.TransferQueueScreen
import com.example.feature.queue.TransferQueueViewModel
import com.example.feature.trusted.TrustedDevicesScreen
import com.example.feature.trusted.TrustedDevicesViewModel
import java.util.UUID
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ShareLishApp(
    appContainer: AppContainer,
    navController: NavHostController = rememberNavController(),
    openTransferRequested: Boolean = false,
    onOpenTransferConsumed: () -> Unit = {}
) {
    androidx.compose.runtime.LaunchedEffect(openTransferRequested) {
        if (openTransferRequested) {
            navController.navigate(ShareLishRoutes.TRANSFER) {
                launchSingleTop = true
            }
            onOpenTransferConsumed()
        }
    }
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route ?: ShareLishRoutes.HOME
    val showTopLevelNav = TopLevelDestination.entries.any { it.route == currentRoute }
    val queueItems by appContainer.transferQueueManager.items.collectAsStateWithLifecycle()
    val queueActiveCount = queueItems.count { it.status.isActive }
    val queueWaitingCount = queueItems.count { it.status == com.example.core.queue.TransferQueueStatus.QUEUED }

    val navigateToTopLevel: (TopLevelDestination) -> Unit = { destination ->
        navController.navigate(destination.route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useNavigationRail = maxWidth >= 600.dp

        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.safeDrawing,
            bottomBar = {
                if (showTopLevelNav && !useNavigationRail) {
                    ShareLishBottomBar(
                        currentRoute = currentRoute,
                        onSelectDestination = navigateToTopLevel
                    )
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (showTopLevelNav && useNavigationRail) {
                    ShareLishNavigationRail(
                        currentRoute = currentRoute,
                        onSelectDestination = navigateToTopLevel,
                        modifier = Modifier.fillMaxHeight()
                    )
                }

                NavHost(
                    navController = navController,
                    startDestination = ShareLishRoutes.HOME,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                ) {
                    composable(ShareLishRoutes.HOME) {
                        val viewModel: HomeViewModel = viewModel(
                            factory = HomeViewModel.factory(
                                getDeviceSettingsUseCase = appContainer.getDeviceSettingsUseCase,
                                observeNetworkStatusUseCase = appContainer.observeNetworkStatusUseCase,
                                getLastTransferSummaryUseCase = appContainer.getLastTransferSummaryUseCase,
                                observeFileTransferStateUseCase = appContainer.observeFileTransferStateUseCase,
                                cancelFileTransferUseCase = appContainer.cancelFileTransferUseCase,
                                observeResumableTransfersUseCase = appContainer.observeResumableTransfersUseCase,
                                requestResumeTransferUseCase = appContainer.requestResumeTransferUseCase,
                                deleteResumableTransferUseCase = appContainer.deleteResumableTransferUseCase
                            )
                        )
                        val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                        HomeScreen(
                            uiState = uiState,
                            onNavigateToSender = { navController.navigate(ShareLishRoutes.SENDER) },
                            onNavigateToReceiver = { navController.navigate(ShareLishRoutes.RECEIVER) },
                            onNavigateToHistory = { navigateToTopLevel(TopLevelDestination.HISTORY) },
                            onNavigateToSettings = { navigateToTopLevel(TopLevelDestination.SETTINGS) },
                            onNavigateToDevices = { navController.navigate(ShareLishRoutes.DEVICES) },
                            onOpenActiveTransfer = {
                                navController.navigate(ShareLishRoutes.TRANSFER) {
                                    launchSingleTop = true
                                }
                            },
                            onCancelActiveTransfer = viewModel::cancelActiveTransfer,
                            onResumeTransfer = viewModel::resumeTransfer,
                            onDeleteResumableTransfer = viewModel::deleteResumableTransfer,
                            onResumeFeedbackShown = viewModel::consumeResumeFeedback,
                            queueActiveCount = queueActiveCount,
                            queueWaitingCount = queueWaitingCount,
                            onNavigateToQueue = {
                                navController.navigate(ShareLishRoutes.TRANSFER_QUEUE) {
                                    launchSingleTop = true
                                }
                            }
                        )
                    }

                    composable(ShareLishRoutes.HISTORY) {
                        val viewModel: HistoryViewModel = viewModel(
                            factory = HistoryViewModel.factory(
                                getTransferHistoryUseCase = appContainer.getTransferHistoryUseCase,
                                observeResumableTransfersUseCase = appContainer.observeResumableTransfersUseCase,
                                requestResumeTransferUseCase = appContainer.requestResumeTransferUseCase,
                                deleteResumableTransferUseCase = appContainer.deleteResumableTransferUseCase
                            )
                        )
                        val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                        HistoryScreen(
                            uiState = uiState,
                            onGoHome = { navigateToTopLevel(TopLevelDestination.HOME) },
                            onOpenSender = { navController.navigate(ShareLishRoutes.SENDER) },
                            onResumeTransfer = viewModel::resumeTransfer,
                            onDeleteResumableTransfer = viewModel::deleteResumableTransfer,
                            onResumeFeedbackShown = viewModel::consumeResumeFeedback,
                            onOpenQueue = {
                                navController.navigate(ShareLishRoutes.TRANSFER_QUEUE) {
                                    launchSingleTop = true
                                }
                            }
                        )
                    }

                    composable(ShareLishRoutes.SETTINGS) {
                        val viewModel: SettingsViewModel = viewModel(
                            factory = SettingsViewModel.factory(
                                getDeviceSettingsUseCase = appContainer.getDeviceSettingsUseCase,
                                updateDeviceNameUseCase = appContainer.updateDeviceNameUseCase,
                                resetDeviceNameUseCase = appContainer.resetDeviceNameUseCase,
                                updateThemeModeUseCase = appContainer.updateThemeModeUseCase,
                                updateStorageFolderUseCase = appContainer.updateStorageFolderUseCase,
                                deviceNameValidator = appContainer.deviceNameValidator,
                                updateFilePickerModeUseCase = appContainer.updateFilePickerModeUseCase
                            )
                        )
                        val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                        SettingsScreen(
                            uiState = uiState,
                            onEditNameClick = viewModel::openDeviceNameDialog,
                            onDismissNameDialog = viewModel::dismissDeviceNameDialog,
                            onDraftNameChanged = viewModel::onDraftDeviceNameChanged,
                            onSaveDeviceName = viewModel::saveDeviceName,
                            onResetDeviceName = viewModel::resetDeviceName,
                            onSelectThemeMode = viewModel::selectThemeMode,
                            onSelectStorageFolder = viewModel::selectStorageFolder,
                            onSelectFilePickerMode = viewModel::selectFilePickerMode,
                            onFeedbackShown = viewModel::consumeFeedback,
                            onOpenTrustedDevices = { navController.navigate(ShareLishRoutes.TRUSTED_DEVICES) }
                        )
                    }

                    composable(ShareLishRoutes.SENDER) {
                        val viewModel: SenderViewModel = viewModel(
                            factory = SenderViewModel.factory(
                                getDeviceSettingsUseCase = appContainer.getDeviceSettingsUseCase,
                                observeNetworkStatusUseCase = appContainer.observeNetworkStatusUseCase,
                                observeDiscoveryStateUseCase = appContainer.observeDiscoveryStateUseCase,
                                observeDiscoveredDevicesUseCase = appContainer.observeDiscoveredDevicesUseCase,
                                observeConnectionStateUseCase = appContainer.observeConnectionStateUseCase,
                                startDiscoveryUseCase = appContainer.startDiscoveryUseCase,
                                refreshDiscoveryUseCase = appContainer.refreshDiscoveryUseCase,
                                stopDiscoveryUseCase = appContainer.stopDiscoveryUseCase,
                                connectToDeviceUseCase = appContainer.connectToDeviceUseCase
                            )
                        )
                        val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                        SenderScreen(
                            uiState = uiState,
                            onBack = { navController.popBackStack() },
                            onStartDiscovery = viewModel::startDiscovery,
                            onRefreshDiscovery = viewModel::refreshDiscovery,
                            onStopDiscovery = viewModel::stopDiscovery,
                            onConnectToDevice = { device ->
                                viewModel.connectToDevice(device)
                                navController.navigate(ShareLishRoutes.TRANSFER)
                            },
                            onOpenDevices = { navController.navigate(ShareLishRoutes.DEVICES) },
                            onOpenSettings = {
                                navController.navigate(ShareLishRoutes.SETTINGS) {
                                    popUpTo(navController.graph.findStartDestination().id) {
                                        saveState = true
                                    }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            }
                        )
                    }

                    composable(ShareLishRoutes.RECEIVER) {
                        val viewModel: ReceiverViewModel = viewModel(
                            factory = ReceiverViewModel.factory(
                                getDeviceSettingsUseCase = appContainer.getDeviceSettingsUseCase,
                                observeNetworkStatusUseCase = appContainer.observeNetworkStatusUseCase,
                                observeNsdRegistrationStateUseCase = appContainer.observeNsdRegistrationStateUseCase,
                                observeConnectionStateUseCase = appContainer.observeConnectionStateUseCase,
                                startReceivingAdvertisementUseCase = appContainer.startReceivingAdvertisementUseCase,
                                stopReceivingAdvertisementUseCase = appContainer.stopReceivingAdvertisementUseCase,
                                retryReceivingAdvertisementUseCase = appContainer.retryReceivingAdvertisementUseCase,
                                respondIncomingConnectionUseCase = appContainer.respondIncomingConnectionUseCase
                            )
                        )
                        val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                        ReceiverScreen(
                            uiState = uiState,
                            onBack = { navController.popBackStack() },
                            onToggleReceiving = viewModel::toggleReceiving,
                            onRetryRegistration = viewModel::retryRegistration,
                            onApproveIncoming = { sessionId ->
                                viewModel.approveIncoming(sessionId)
                                navController.navigate(ShareLishRoutes.TRANSFER)
                            },
                            onRejectIncoming = viewModel::rejectIncoming,
                            onOpenTransfer = { navController.navigate(ShareLishRoutes.TRANSFER) },
                            onOpenSettings = {
                                navController.navigate(ShareLishRoutes.SETTINGS) {
                                    popUpTo(navController.graph.findStartDestination().id) {
                                        saveState = true
                                    }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            }
                        )
                    }

                    composable(ShareLishRoutes.DEVICES) {
                        val viewModel: DevicesViewModel = viewModel(
                            factory = DevicesViewModel.factory(
                                observeNetworkStatusUseCase = appContainer.observeNetworkStatusUseCase
                            )
                        )
                        val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                        DevicesScreen(
                            uiState = uiState,
                            onBack = { navController.popBackStack() },
                            onOpenTrustedDevices = { navController.navigate(ShareLishRoutes.TRUSTED_DEVICES) }
                        )
                    }

                    composable(ShareLishRoutes.TRUSTED_DEVICES) {
                        val viewModel: TrustedDevicesViewModel = viewModel(
                            factory = TrustedDevicesViewModel.factory(
                                trustedPeersRepository = appContainer.trustedPeersRepository,
                                observeConnectionStateUseCase = appContainer.observeConnectionStateUseCase
                            )
                        )
                        val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                        TrustedDevicesScreen(
                            uiState = uiState,
                            onBack = { navController.popBackStack() },
                            onSelectPeer = viewModel::selectPeer,
                            onDismissDetail = viewModel::dismissDetail,
                            onOpenRenameDialog = viewModel::openRenameDialog,
                            onDraftLabelChanged = viewModel::onDraftLabelChanged,
                            onDismissRenameDialog = viewModel::dismissRenameDialog,
                            onSaveLocalLabel = viewModel::saveLocalLabel,
                            onRequestRevokePeer = viewModel::requestRevokePeer,
                            onDismissRevokeDialog = viewModel::dismissRevokeDialog,
                            onConfirmRevokePeer = viewModel::confirmRevokePeer,
                            onRequestClearAll = viewModel::requestClearAll,
                            onDismissClearAllDialog = viewModel::dismissClearAllDialog,
                            onConfirmClearAll = viewModel::confirmClearAll,
                            onFeedbackShown = viewModel::consumeFeedback
                        )
                    }

                    composable(ShareLishRoutes.TRANSFER_QUEUE) {
                        val viewModel: TransferQueueViewModel = viewModel(
                            factory = TransferQueueViewModel.factory(
                                queueManager = appContainer.transferQueueManager
                            )
                        )
                        val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                        TransferQueueScreen(
                            uiState = uiState,
                            onBack = { navController.popBackStack() },
                            onSelectFilter = viewModel::selectFilter,
                            onPauseJob = viewModel::pauseJob,
                            onResumeJob = viewModel::resumeJob,
                            onRetryJob = viewModel::retryJob,
                            onCancelJob = viewModel::cancelJob,
                            onRequestDelete = viewModel::requestDelete,
                            onDismissDeleteDialog = viewModel::dismissDeleteDialog,
                            onConfirmDelete = viewModel::confirmDelete,
                            onClearCompleted = viewModel::clearCompleted,
                            onFeedbackShown = viewModel::consumeFeedback
                        )
                    }

                    composable(ShareLishRoutes.TRANSFER) {
                        val viewModel: TransferViewModel = viewModel(
                            factory = TransferViewModel.factory(
                                observeConnectionStateUseCase = appContainer.observeConnectionStateUseCase,
                                observeFileTransferStateUseCase = appContainer.observeFileTransferStateUseCase,
                                respondIncomingConnectionUseCase = appContainer.respondIncomingConnectionUseCase,
                                disconnectSessionUseCase = appContainer.disconnectSessionUseCase,
                                manageSelectedFilesUseCase = appContainer.manageSelectedFilesUseCase,
                                startFileTransferUseCase = appContainer.startFileTransferUseCase,
                                respondIncomingTransferUseCase = appContainer.respondIncomingTransferUseCase,
                                cancelFileTransferUseCase = appContainer.cancelFileTransferUseCase
                            )
                        )
                        val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                        val settingsState by appContainer.getDeviceSettingsUseCase()
                            .collectAsStateWithLifecycle(initialValue = null)
                        val scope = rememberCoroutineScope()
                        var folderSummary by remember { mutableStateOf<FolderScanSummary?>(null) }
                        var isScanningFolder by remember { mutableStateOf(false) }
                        var folderErrorMessage by remember { mutableStateOf<String?>(null) }
                        var folderStatusMessage by remember { mutableStateOf<String?>(null) }
                        val permissionRevokedMsg = stringResource(com.example.R.string.transfer_folder_permission_revoked)

                        TransferScreen(
                            uiState = uiState,
                            filePickerMode = settingsState?.filePickerMode
                                ?: com.example.domain.model.FilePickerMode.SYSTEM_DOCUMENT_PICKER,
                            storageLocationLabel = settingsState?.storageFolder?.relativeDisplayPath
                                ?: com.example.domain.model.StorageFolderOption.DOWNLOADS.relativeDisplayPath,
                            onBack = { navController.popBackStack() },
                            onApproveIncomingConnection = viewModel::approveIncomingConnection,
                            onRejectIncomingConnection = viewModel::rejectIncomingConnection,
                            onConfirmVerificationCode = viewModel::confirmVerificationCode,
                            onRejectVerificationCode = viewModel::rejectVerificationCode,
                            onUrisPicked = { uris ->
                                scope.launch {
                                    val resolved = withContext(appContainer.dispatchers.io) {
                                        appContainer.fileSelectionHelper.resolveSelectedFiles(uris)
                                    }
                                    if (resolved.isNotEmpty()) {
                                        viewModel.addSelectedFiles(resolved)
                                    }
                                }
                            },
                            onRemoveSelectedFile = viewModel::removeSelectedFile,
                            onClearSelectedFiles = viewModel::clearSelectedFiles,
                            onStartSendingFiles = viewModel::startSendingFiles,
                            onSelectDuplicatePolicy = viewModel::selectDuplicatePolicy,
                            onApproveIncomingTransfer = viewModel::approveIncomingTransfer,
                            onRejectIncomingTransfer = viewModel::rejectIncomingTransfer,
                            onCancelTransfer = viewModel::cancelActiveTransfer,
                            onResetTransferState = viewModel::resetTransferState,
                            onCancelOrDisconnect = viewModel::cancelOrDisconnect,
                            onReturnHome = {
                                navController.navigate(ShareLishRoutes.HOME) {
                                    popUpTo(navController.graph.findStartDestination().id) {
                                        inclusive = false
                                    }
                                    launchSingleTop = true
                                }
                            },
                            folderSummary = folderSummary,
                            isScanningFolder = isScanningFolder,
                            folderErrorMessage = folderErrorMessage,
                            folderStatusMessage = folderStatusMessage,
                            onFolderTreeUriPicked = { uri ->
                                isScanningFolder = true
                                folderErrorMessage = null
                                folderStatusMessage = null
                                scope.launch {
                                    val result = withContext(appContainer.dispatchers.io) {
                                        appContainer.safFolderScanner.scanTreeUri(uri)
                                    }
                                    isScanningFolder = false
                                    when (result) {
                                        is FolderScanResult.Success -> {
                                            folderSummary = result.summary
                                        }
                                        FolderScanResult.PermissionRevoked -> {
                                            folderSummary = null
                                            folderErrorMessage = permissionRevokedMsg
                                        }
                                        is FolderScanResult.Failed -> {
                                            folderSummary = null
                                            folderErrorMessage = result.reason
                                        }
                                    }
                                }
                            },
                            onEnqueueFolder = {
                                val summary = folderSummary ?: return@TransferScreen
                                val session = (uiState.connectionState as? ConnectionState.Connected)?.session
                                scope.launch {
                                    appContainer.transferQueueManager.enqueue(
                                        TransferQueueItem(
                                            transferId = "fld_${UUID.randomUUID().toString().take(12)}",
                                            jobName = summary.rootFolderName,
                                            type = TransferQueueJobType.FOLDER,
                                            direction = TransferQueueDirection.SEND,
                                            totalItems = summary.fileCount,
                                            totalSizeBytes = summary.totalSizeBytes,
                                            createdAtMillis = System.currentTimeMillis(),
                                            peerDeviceId = session?.peerDeviceId.orEmpty(),
                                            peerDisplayName = session?.peerDisplayName.orEmpty(),
                                            sourceRef = summary.rootUri,
                                            canRetry = true,
                                            isResumable = true
                                        )
                                    )
                                    folderStatusMessage = "Folder \"${summary.rootFolderName}\" ditambahkan ke antrean transfer."
                                    folderSummary = null
                                }
                            },
                            onClearFolder = {
                                folderSummary = null
                                folderErrorMessage = null
                                folderStatusMessage = null
                            },
                            onOpenQueue = {
                                navController.navigate(ShareLishRoutes.TRANSFER_QUEUE) {
                                    launchSingleTop = true
                                }
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ShareLishBottomBar(
    currentRoute: String,
    onSelectDestination: (TopLevelDestination) -> Unit
) {
    NavigationBar(
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        windowInsets = WindowInsets.navigationBars,
        tonalElevation = 0.dp
    ) {
        TopLevelDestination.entries.forEach { destination ->
            val selected = currentRoute == destination.route
            val label = stringResource(destination.labelResId)
            NavigationBarItem(
                selected = selected,
                onClick = { onSelectDestination(destination) },
                icon = {
                    Icon(
                        imageVector = if (selected) destination.selectedIcon else destination.unselectedIcon,
                        contentDescription = label
                    )
                },
                label = { Text(text = label) },
                colors = NavigationBarItemDefaults.colors(
                    indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                    selectedIconColor = MaterialTheme.colorScheme.primary,
                    selectedTextColor = MaterialTheme.colorScheme.primary
                ),
                modifier = Modifier.testTag(destination.testTag)
            )
        }
    }
}

@Composable
private fun ShareLishNavigationRail(
    currentRoute: String,
    onSelectDestination: (TopLevelDestination) -> Unit,
    modifier: Modifier = Modifier
) {
    NavigationRail(
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        TopLevelDestination.entries.forEach { destination ->
            val selected = currentRoute == destination.route
            val label = stringResource(destination.labelResId)
            NavigationRailItem(
                selected = selected,
                onClick = { onSelectDestination(destination) },
                icon = {
                    Icon(
                        imageVector = if (selected) destination.selectedIcon else destination.unselectedIcon,
                        contentDescription = label
                    )
                },
                label = { Text(text = label) },
                modifier = Modifier.testTag(destination.testTag)
            )
        }
    }
}
