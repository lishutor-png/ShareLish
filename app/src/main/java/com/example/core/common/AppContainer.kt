package com.example.core.common

import android.content.Context
import com.example.core.network.AndroidNetworkMonitor
import com.example.core.network.NetworkMonitor
import com.example.core.network.nsd.AndroidNsdDiscoveryAdapter
import com.example.core.network.nsd.AndroidNsdPlatformAdapter
import com.example.core.network.nsd.NsdDiscoveryAdapter
import com.example.core.network.nsd.NsdDiscoveryManager
import com.example.core.network.nsd.NsdPlatformAdapter
import com.example.core.network.nsd.NsdServiceManager
import com.example.core.network.tcp.ConnectionSessionManager
import com.example.core.network.tcp.TcpClientManager
import com.example.core.network.tcp.TcpServerManager
import com.example.core.security.AndroidKeystoreIdentityProvider
import com.example.core.security.DataStoreTrustedPeerStore
import com.example.core.security.DeviceCertificateIdentityProvider
import com.example.core.security.MutualTlsTransportConfig
import com.example.core.security.SessionAuthenticator
import com.example.core.security.TrustedPeerStore
import com.example.core.security.shareLishTrustedPeersDataStore
import com.example.core.queue.DataStoreTransferQueueStore
import com.example.core.queue.TransferQueueManager
import com.example.core.queue.TransferQueueStore
import com.example.core.queue.shareLishTransferQueueDataStore
import com.example.core.storage.AndroidSafFileStreamReader
import com.example.core.storage.AndroidSafFolderScanner
import com.example.core.storage.AndroidShareLishStorageTarget
import com.example.core.storage.StorageLocationManager
import com.example.core.transfer.AndroidFileSelectionHelper
import com.example.core.transfer.AndroidTransferServiceController
import com.example.core.transfer.DataStoreTransferRecoveryStore
import com.example.core.transfer.FileTransferEngine
import com.example.core.transfer.FolderTransferEngine
import com.example.core.transfer.TransferPerformanceRecorder
import com.example.core.transfer.TransferRecoveryStore
import com.example.core.transfer.TransferServiceController
import com.example.core.transfer.isActive
import com.example.core.transfer.shareLishTransferRecoveryDataStore
import com.example.data.local.DataStorePreferencesDataSource
import com.example.data.local.PreferencesDataSource
import com.example.data.local.shareLishDataStore
import com.example.data.repository.DefaultConnectionRepository
import com.example.data.repository.DefaultDiscoveryRepository
import com.example.data.repository.DefaultNetworkRepository
import com.example.data.repository.DefaultNsdRegistrationRepository
import com.example.data.repository.DefaultSettingsRepository
import com.example.data.repository.DefaultTransferRepository
import com.example.data.repository.DefaultTrustedPeersRepository
import com.example.domain.model.StorageFolderOption
import com.example.domain.repository.ConnectionRepository
import com.example.domain.repository.DiscoveryRepository
import com.example.domain.repository.NetworkRepository
import com.example.domain.repository.NsdRegistrationRepository
import com.example.domain.repository.SettingsRepository
import com.example.domain.repository.TransferRepository
import com.example.domain.repository.TrustedPeersRepository
import com.example.domain.usecase.CancelFileTransferUseCase
import com.example.domain.usecase.ConnectToDeviceUseCase
import com.example.domain.usecase.DeleteResumableTransferUseCase
import com.example.domain.usecase.DeviceNameValidator
import com.example.domain.usecase.DisconnectSessionUseCase
import com.example.domain.usecase.GetDeviceSettingsUseCase
import com.example.domain.usecase.GetLastTransferSummaryUseCase
import com.example.domain.usecase.GetTransferHistoryUseCase
import com.example.domain.usecase.ManageSelectedFilesUseCase
import com.example.domain.usecase.ObserveConnectionStateUseCase
import com.example.domain.usecase.ObserveDiscoveredDevicesUseCase
import com.example.domain.usecase.ObserveDiscoveryStateUseCase
import com.example.domain.usecase.ObserveFileTransferStateUseCase
import com.example.domain.usecase.ObserveNetworkStatusUseCase
import com.example.domain.usecase.ObserveNsdRegistrationStateUseCase
import com.example.domain.usecase.ObserveResumableTransfersUseCase
import com.example.domain.usecase.RequestResumeTransferUseCase
import com.example.domain.usecase.RefreshDiscoveryUseCase
import com.example.domain.usecase.ResetDeviceNameUseCase
import com.example.domain.usecase.RespondIncomingConnectionUseCase
import com.example.domain.usecase.RespondIncomingTransferUseCase
import com.example.domain.usecase.RetryReceivingAdvertisementUseCase
import com.example.domain.usecase.StartDiscoveryUseCase
import com.example.domain.usecase.StartFileTransferUseCase
import com.example.domain.usecase.StartReceivingAdvertisementUseCase
import com.example.domain.usecase.StopDiscoveryUseCase
import com.example.domain.usecase.StopReceivingAdvertisementUseCase
import com.example.domain.usecase.UpdateDeviceNameUseCase
import com.example.domain.usecase.UpdateFilePickerModeUseCase
import com.example.domain.usecase.UpdateStorageFolderUseCase
import com.example.domain.usecase.UpdateThemeModeUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Lightweight manual Dependency Injection container using constructor injection.
 * Wires Stage 1, 2A (NSD advertise), 2B (NSD discovery), 3A (TCP/Auth), and 3B (Streaming File Transfer).
 */
interface AppContainer {
    val dispatchers: AppDispatchers
    val deviceInfoProvider: DeviceInfoProvider
    val networkMonitor: NetworkMonitor
    val sessionAuthenticator: SessionAuthenticator
    val deviceCertificateIdentityProvider: DeviceCertificateIdentityProvider
    val trustedPeerStore: TrustedPeerStore
    val mutualTlsTransportConfig: MutualTlsTransportConfig
    val connectionSessionManager: ConnectionSessionManager
    val tcpServerManager: TcpServerManager
    val tcpClientManager: TcpClientManager
    val nsdPlatformAdapter: NsdPlatformAdapter
    val nsdServiceManager: NsdServiceManager
    val nsdDiscoveryAdapter: NsdDiscoveryAdapter
    val nsdDiscoveryManager: NsdDiscoveryManager
    val storageLocationManager: StorageLocationManager
    val fileSelectionHelper: AndroidFileSelectionHelper
    val preferencesDataSource: PreferencesDataSource
    val networkRepository: NetworkRepository
    val connectionRepository: ConnectionRepository
    val nsdRegistrationRepository: NsdRegistrationRepository
    val discoveryRepository: DiscoveryRepository
    val settingsRepository: SettingsRepository
    val transferRepository: TransferRepository
    val trustedPeersRepository: TrustedPeersRepository
    val transferServiceController: TransferServiceController
    val transferRecoveryStore: TransferRecoveryStore
    val transferQueueStore: TransferQueueStore
    val transferQueueManager: TransferQueueManager
    val safFolderScanner: AndroidSafFolderScanner
    val folderTransferEngine: FolderTransferEngine
    val transferPerformanceRecorder: TransferPerformanceRecorder
    val deviceNameValidator: DeviceNameValidator
    val getDeviceSettingsUseCase: GetDeviceSettingsUseCase
    val updateDeviceNameUseCase: UpdateDeviceNameUseCase
    val resetDeviceNameUseCase: ResetDeviceNameUseCase
    val updateThemeModeUseCase: UpdateThemeModeUseCase
    val updateStorageFolderUseCase: UpdateStorageFolderUseCase
    val updateFilePickerModeUseCase: UpdateFilePickerModeUseCase
    val observeNetworkStatusUseCase: ObserveNetworkStatusUseCase
    val observeNsdRegistrationStateUseCase: ObserveNsdRegistrationStateUseCase
    val startReceivingAdvertisementUseCase: StartReceivingAdvertisementUseCase
    val stopReceivingAdvertisementUseCase: StopReceivingAdvertisementUseCase
    val retryReceivingAdvertisementUseCase: RetryReceivingAdvertisementUseCase
    val observeDiscoveryStateUseCase: ObserveDiscoveryStateUseCase
    val observeDiscoveredDevicesUseCase: ObserveDiscoveredDevicesUseCase
    val startDiscoveryUseCase: StartDiscoveryUseCase
    val refreshDiscoveryUseCase: RefreshDiscoveryUseCase
    val stopDiscoveryUseCase: StopDiscoveryUseCase
    val observeConnectionStateUseCase: ObserveConnectionStateUseCase
    val connectToDeviceUseCase: ConnectToDeviceUseCase
    val respondIncomingConnectionUseCase: RespondIncomingConnectionUseCase
    val disconnectSessionUseCase: DisconnectSessionUseCase
    val observeFileTransferStateUseCase: ObserveFileTransferStateUseCase
    val manageSelectedFilesUseCase: ManageSelectedFilesUseCase
    val startFileTransferUseCase: StartFileTransferUseCase
    val respondIncomingTransferUseCase: RespondIncomingTransferUseCase
    val cancelFileTransferUseCase: CancelFileTransferUseCase
    val observeResumableTransfersUseCase: ObserveResumableTransfersUseCase
    val requestResumeTransferUseCase: RequestResumeTransferUseCase
    val deleteResumableTransferUseCase: DeleteResumableTransferUseCase
    val getLastTransferSummaryUseCase: GetLastTransferSummaryUseCase
    val getTransferHistoryUseCase: GetTransferHistoryUseCase
}

class DefaultAppContainer(context: Context) : AppContainer {
    private val appContext = context.applicationContext
    private val containerScope = CoroutineScope(SupervisorJob() + DefaultAppDispatchers().io)

    @Volatile
    private var currentStorageFolderOption: StorageFolderOption = StorageFolderOption.DOWNLOADS

    override val dispatchers: AppDispatchers by lazy { DefaultAppDispatchers() }
    override val deviceInfoProvider: DeviceInfoProvider by lazy { AndroidDeviceInfoProvider() }
    override val networkMonitor: NetworkMonitor by lazy { AndroidNetworkMonitor(appContext) }
    override val sessionAuthenticator: SessionAuthenticator by lazy { SessionAuthenticator() }
    override val deviceCertificateIdentityProvider: DeviceCertificateIdentityProvider by lazy {
        AndroidKeystoreIdentityProvider()
    }
    override val trustedPeerStore: TrustedPeerStore by lazy {
        DataStoreTrustedPeerStore(appContext.shareLishTrustedPeersDataStore)
    }
    override val mutualTlsTransportConfig: MutualTlsTransportConfig by lazy {
        MutualTlsTransportConfig(
            identityProvider = deviceCertificateIdentityProvider,
            trustedPeerStore = trustedPeerStore
        )
    }
    override val connectionSessionManager: ConnectionSessionManager by lazy {
        ConnectionSessionManager()
    }
    override val fileSelectionHelper: AndroidFileSelectionHelper by lazy {
        AndroidFileSelectionHelper(appContext)
    }
    private val safStreamReader: AndroidSafFileStreamReader by lazy {
        AndroidSafFileStreamReader(appContext)
    }
    private val shareLishStorageTarget: AndroidShareLishStorageTarget by lazy {
        AndroidShareLishStorageTarget(
            context = appContext,
            folderOptionProvider = { currentStorageFolderOption }
        )
    }
    override val transferServiceController: TransferServiceController by lazy {
        AndroidTransferServiceController(appContext)
    }
    override val transferRecoveryStore: TransferRecoveryStore by lazy {
        DataStoreTransferRecoveryStore(appContext.shareLishTransferRecoveryDataStore)
    }
    override val transferQueueStore: TransferQueueStore by lazy {
        DataStoreTransferQueueStore(appContext.shareLishTransferQueueDataStore)
    }
    override val transferQueueManager: TransferQueueManager by lazy {
        TransferQueueManager(store = transferQueueStore)
    }
    override val safFolderScanner: AndroidSafFolderScanner by lazy {
        AndroidSafFolderScanner(appContext)
    }
    override val folderTransferEngine: FolderTransferEngine by lazy {
        FolderTransferEngine()
    }
    override val transferPerformanceRecorder: TransferPerformanceRecorder by lazy {
        TransferPerformanceRecorder()
    }
    private val defaultTransferRepository: DefaultTransferRepository by lazy {
        DefaultTransferRepository(
            dispatchers = dispatchers,
            streamReader = safStreamReader,
            streamWriter = shareLishStorageTarget,
            fileTransferEngine = FileTransferEngine(performanceRecorder = transferPerformanceRecorder),
            serviceController = transferServiceController,
            recoveryStore = transferRecoveryStore,
            onDisconnectSession = { connectionRepository.cancelOrDisconnect() }
        )
    }
    override val tcpServerManager: TcpServerManager by lazy {
        TcpServerManager(
            sessionManager = connectionSessionManager,
            authenticator = sessionAuthenticator,
            dispatchers = dispatchers,
            transportSecurity = mutualTlsTransportConfig,
            sessionChannelListener = defaultTransferRepository
        )
    }
    override val tcpClientManager: TcpClientManager by lazy {
        TcpClientManager(
            sessionManager = connectionSessionManager,
            authenticator = sessionAuthenticator,
            dispatchers = dispatchers,
            transportSecurity = mutualTlsTransportConfig,
            sessionChannelListener = defaultTransferRepository
        )
    }
    private val nsdScheduler: java.util.concurrent.ScheduledExecutorService by lazy {
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "ShareLish-NsdScheduler").apply { isDaemon = true }
        }
    }
    override val nsdPlatformAdapter: NsdPlatformAdapter by lazy {
        AndroidNsdPlatformAdapter(appContext)
    }
    override val nsdServiceManager: NsdServiceManager by lazy {
        NsdServiceManager(
            platformAdapter = nsdPlatformAdapter,
            busyRetryScheduler = { delayMs, action ->
                nsdScheduler.schedule(action, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
        )
    }
    override val nsdDiscoveryAdapter: NsdDiscoveryAdapter by lazy {
        AndroidNsdDiscoveryAdapter(appContext)
    }
    override val nsdDiscoveryManager: NsdDiscoveryManager by lazy {
        NsdDiscoveryManager(
            adapter = nsdDiscoveryAdapter,
            busyRetryScheduler = { delayMs, action ->
                nsdScheduler.schedule(action, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            },
            resolveTimeoutScheduler = { delayMs, action ->
                val future = nsdScheduler.schedule(action, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                val cancel: () -> Unit = { future.cancel(false) }
                cancel
            }
        )
    }
    override val storageLocationManager: StorageLocationManager by lazy { StorageLocationManager() }
    override val preferencesDataSource: PreferencesDataSource by lazy {
        DataStorePreferencesDataSource(appContext.shareLishDataStore)
    }

    override val networkRepository: NetworkRepository by lazy {
        DefaultNetworkRepository(networkMonitor)
    }
    override val settingsRepository: SettingsRepository by lazy {
        DefaultSettingsRepository(preferencesDataSource, deviceInfoProvider).also { repo ->
            containerScope.launch {
                repo.settings.collect { settings ->
                    currentStorageFolderOption = settings.storageFolder
                }
            }
        }
    }
    override val connectionRepository: ConnectionRepository by lazy {
        DefaultConnectionRepository(
            sessionManager = connectionSessionManager,
            tcpServerManager = tcpServerManager,
            tcpClientManager = tcpClientManager,
            networkRepository = networkRepository,
            settingsRepository = settingsRepository,
            dispatchers = dispatchers,
            onStartingNewConnection = { peerDeviceId ->
                defaultTransferRepository.clearStaleTransferStateForNewConnection(peerDeviceId)
            }
        )
    }
    override val nsdRegistrationRepository: NsdRegistrationRepository by lazy {
        DefaultNsdRegistrationRepository(
            nsdServiceManager = nsdServiceManager,
            networkRepository = networkRepository,
            settingsRepository = settingsRepository,
            dispatchers = dispatchers,
            tcpServerManager = tcpServerManager,
            restartSettleDelayMs = 200L
        )
    }
    override val discoveryRepository: DiscoveryRepository by lazy {
        DefaultDiscoveryRepository(
            nsdDiscoveryManager = nsdDiscoveryManager,
            networkRepository = networkRepository,
            settingsRepository = settingsRepository,
            dispatchers = dispatchers,
            restartSettleDelayMs = 200L
        )
    }
    override val transferRepository: TransferRepository
        get() = defaultTransferRepository
    override val trustedPeersRepository: TrustedPeersRepository by lazy {
        DefaultTrustedPeersRepository(
            trustedPeerStore = trustedPeerStore,
            sessionManager = connectionSessionManager,
            onActivePeerRevoked = { revokedPeerId ->
                if (defaultTransferRepository.transferState.value.isActive) {
                    defaultTransferRepository.cancelActiveTransfer()
                }
                if (revokedPeerId != null) {
                    transferQueueManager.onTrustRevokedForPeer(revokedPeerId)
                } else {
                    transferQueueManager.onAllTrustRevoked()
                }
            }
        )
    }

    override val deviceNameValidator: DeviceNameValidator by lazy { DeviceNameValidator() }

    override val getDeviceSettingsUseCase: GetDeviceSettingsUseCase by lazy {
        GetDeviceSettingsUseCase(settingsRepository)
    }
    override val updateDeviceNameUseCase: UpdateDeviceNameUseCase by lazy {
        UpdateDeviceNameUseCase(settingsRepository, deviceNameValidator)
    }
    override val resetDeviceNameUseCase: ResetDeviceNameUseCase by lazy {
        ResetDeviceNameUseCase(settingsRepository)
    }
    override val updateThemeModeUseCase: UpdateThemeModeUseCase by lazy {
        UpdateThemeModeUseCase(settingsRepository)
    }
    override val updateStorageFolderUseCase: UpdateStorageFolderUseCase by lazy {
        UpdateStorageFolderUseCase(settingsRepository)
    }
    override val updateFilePickerModeUseCase: UpdateFilePickerModeUseCase by lazy {
        UpdateFilePickerModeUseCase(settingsRepository)
    }
    override val observeNetworkStatusUseCase: ObserveNetworkStatusUseCase by lazy {
        ObserveNetworkStatusUseCase(networkRepository)
    }
    override val observeNsdRegistrationStateUseCase: ObserveNsdRegistrationStateUseCase by lazy {
        ObserveNsdRegistrationStateUseCase(nsdRegistrationRepository)
    }
    override val startReceivingAdvertisementUseCase: StartReceivingAdvertisementUseCase by lazy {
        StartReceivingAdvertisementUseCase(nsdRegistrationRepository)
    }
    override val stopReceivingAdvertisementUseCase: StopReceivingAdvertisementUseCase by lazy {
        StopReceivingAdvertisementUseCase(nsdRegistrationRepository)
    }
    override val retryReceivingAdvertisementUseCase: RetryReceivingAdvertisementUseCase by lazy {
        RetryReceivingAdvertisementUseCase(nsdRegistrationRepository)
    }
    override val observeDiscoveryStateUseCase: ObserveDiscoveryStateUseCase by lazy {
        ObserveDiscoveryStateUseCase(discoveryRepository)
    }
    override val observeDiscoveredDevicesUseCase: ObserveDiscoveredDevicesUseCase by lazy {
        ObserveDiscoveredDevicesUseCase(discoveryRepository)
    }
    override val startDiscoveryUseCase: StartDiscoveryUseCase by lazy {
        StartDiscoveryUseCase(discoveryRepository)
    }
    override val refreshDiscoveryUseCase: RefreshDiscoveryUseCase by lazy {
        RefreshDiscoveryUseCase(discoveryRepository)
    }
    override val stopDiscoveryUseCase: StopDiscoveryUseCase by lazy {
        StopDiscoveryUseCase(discoveryRepository)
    }
    override val observeConnectionStateUseCase: ObserveConnectionStateUseCase by lazy {
        ObserveConnectionStateUseCase(connectionRepository)
    }
    override val connectToDeviceUseCase: ConnectToDeviceUseCase by lazy {
        ConnectToDeviceUseCase(connectionRepository)
    }
    override val respondIncomingConnectionUseCase: RespondIncomingConnectionUseCase by lazy {
        RespondIncomingConnectionUseCase(connectionRepository)
    }
    override val disconnectSessionUseCase: DisconnectSessionUseCase by lazy {
        DisconnectSessionUseCase(connectionRepository)
    }
    override val observeFileTransferStateUseCase: ObserveFileTransferStateUseCase by lazy {
        ObserveFileTransferStateUseCase(transferRepository)
    }
    override val manageSelectedFilesUseCase: ManageSelectedFilesUseCase by lazy {
        ManageSelectedFilesUseCase(transferRepository)
    }
    override val startFileTransferUseCase: StartFileTransferUseCase by lazy {
        StartFileTransferUseCase(transferRepository)
    }
    override val respondIncomingTransferUseCase: RespondIncomingTransferUseCase by lazy {
        RespondIncomingTransferUseCase(transferRepository)
    }
    override val cancelFileTransferUseCase: CancelFileTransferUseCase by lazy {
        CancelFileTransferUseCase(transferRepository)
    }
    override val observeResumableTransfersUseCase: ObserveResumableTransfersUseCase by lazy {
        ObserveResumableTransfersUseCase(transferRepository)
    }
    override val requestResumeTransferUseCase: RequestResumeTransferUseCase by lazy {
        RequestResumeTransferUseCase(transferRepository)
    }
    override val deleteResumableTransferUseCase: DeleteResumableTransferUseCase by lazy {
        DeleteResumableTransferUseCase(transferRepository)
    }
    override val getLastTransferSummaryUseCase: GetLastTransferSummaryUseCase by lazy {
        GetLastTransferSummaryUseCase(transferRepository)
    }
    override val getTransferHistoryUseCase: GetTransferHistoryUseCase by lazy {
        GetTransferHistoryUseCase(transferRepository)
    }
}
