package com.example

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.example.core.transfer.TransferNotificationPolicy
import com.example.core.transfer.isActive
import com.example.domain.model.ThemeMode
import com.example.navigation.ShareLishApp
import com.example.ui.theme.ShareLishTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val openTransferRequest = MutableStateFlow(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        checkOpenTransferIntent(intent)

        val appContainer = (application as ShareLishApplication).container
        val themeModeFlow = appContainer.getDeviceSettingsUseCase().map { it.themeMode }

        setContent {
            val themeMode by themeModeFlow.collectAsStateWithLifecycle(initialValue = ThemeMode.SYSTEM)
            val shouldOpenTransfer by openTransferRequest.collectAsStateWithLifecycle()
            ShareLishTheme(themeMode = themeMode) {
                ShareLishApp(
                    appContainer = appContainer,
                    openTransferRequested = shouldOpenTransfer,
                    onOpenTransferConsumed = { openTransferRequest.value = false }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        checkOpenTransferIntent(intent)
    }

    private fun checkOpenTransferIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(TransferNotificationPolicy.EXTRA_OPEN_TRANSFER, false) == true) {
            openTransferRequest.value = true
            intent.removeExtra(TransferNotificationPolicy.EXTRA_OPEN_TRANSFER)
        }
    }

    override fun onDestroy() {
        if (isFinishing) {
            val appContainer = (application as ShareLishApplication).container
            // Stage 3D: if a transfer is actively running, let ShareLishTransferService keep owning
            // the encrypted mutual-TLS session instead of cancelling it when the Activity closes.
            val transferActive = appContainer.transferRepository.transferState.value.isActive
            if (!transferActive) {
                lifecycleScope.launch {
                    appContainer.connectionRepository.cancelOrDisconnect()
                    appContainer.nsdRegistrationRepository.stopAdvertising()
                    appContainer.discoveryRepository.stopDiscovery()
                }
            }
        }
        super.onDestroy()
    }
}
