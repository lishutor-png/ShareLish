package com.example.feature.receiver

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.BroadcastOnPersonal
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.PortableWifiOff
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material.icons.rounded.WifiTethering
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.network.nsd.NetworkUnavailableReason
import com.example.core.network.nsd.NsdRegistrationState
import com.example.core.network.tcp.ConnectionState
import com.example.core.network.tcp.IncomingConnectionRequest
import com.example.core.network.tcp.TcpServerState
import com.example.feature.sender.ReadinessChecklistCard
import com.example.feature.sender.ReadinessItem
import com.example.ui.components.NetworkStatusCard
import com.example.ui.components.StageNoticeCard
import com.example.ui.theme.ShareLishTheme

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReceiverScreen(
    uiState: ReceiverUiState,
    onBack: () -> Unit,
    onToggleReceiving: (Boolean) -> Unit,
    onRetryRegistration: () -> Unit,
    onApproveIncoming: (String) -> Unit,
    onRejectIncoming: (String) -> Unit,
    onOpenTransfer: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val semantic = ShareLishTheme.semanticColors
    val isNsdRegistered = uiState.nsdState is NsdRegistrationState.Registered
    val isServerListening = uiState.serverState is TcpServerState.Listening

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                ),
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.receiver_title),
                            style = MaterialTheme.typography.titleLarge
                        )
                        Text(
                            text = stringResource(R.string.receiver_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.mutedText
                        )
                    }
                },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("receiver_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.action_back)
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 680.dp)
                    .testTag("receiver_screen"),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                item {
                    ReceiveModeControlCard(
                        isEnabled = uiState.isReceiveModeEnabled,
                        onToggle = onToggleReceiving
                    )
                }

                uiState.incomingRequest?.let { request ->
                    item(key = "incoming_${request.sessionId}") {
                        IncomingConnectionCard(
                            request = request,
                            onApprove = { onApproveIncoming(request.sessionId) },
                            onReject = { onRejectIncoming(request.sessionId) }
                        )
                    }
                }

                if (uiState.connectionState is ConnectionState.Connected) {
                    item(key = "active_session_banner") {
                        ActiveSessionBannerCard(
                            peerName = uiState.connectionState.session.peerDisplayName,
                            onOpenTransfer = onOpenTransfer
                        )
                    }
                }

                item {
                    NsdStatusCard(
                        nsdState = uiState.nsdState,
                        serverState = uiState.serverState,
                        onStartReceiving = { onToggleReceiving(true) },
                        onStopReceiving = { onToggleReceiving(false) },
                        onRetry = onRetryRegistration
                    )
                }

                item {
                    NetworkStatusCard(networkStatus = uiState.networkStatus)
                }

                item {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, semantic.cardBorder)
                    ) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Folder,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(26.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.receiver_folder_label),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = semantic.mutedText
                                )
                                Text(
                                    text = uiState.storageFolder.relativeDisplayPath,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }

                item {
                    ReadinessChecklistCard(
                        title = stringResource(R.string.sender_checklist_title),
                        items = listOf(
                            ReadinessItem(
                                label = stringResource(R.string.receiver_check_nsd),
                                detail = if (isNsdRegistered) {
                                    stringResource(R.string.receiver_check_nsd_active)
                                } else {
                                    stringResource(R.string.receiver_check_nsd_inactive)
                                },
                                isReady = isNsdRegistered
                            ),
                            ReadinessItem(
                                label = stringResource(R.string.receiver_check_storage),
                                detail = uiState.storageFolder.relativeDisplayPath,
                                isReady = true
                            ),
                            ReadinessItem(
                                label = stringResource(R.string.sender_check_wifi),
                                detail = if (uiState.networkStatus.isReadyForLocalSharing) {
                                    stringResource(R.string.status_connected)
                                } else {
                                    stringResource(R.string.status_disconnected)
                                },
                                isReady = uiState.networkStatus.isReadyForLocalSharing
                            ),
                            ReadinessItem(
                                label = stringResource(R.string.receiver_check_server_active),
                                detail = if (isServerListening) {
                                    stringResource(R.string.receiver_check_server_listening)
                                } else {
                                    stringResource(R.string.receiver_check_server_inactive)
                                },
                                isReady = isServerListening
                            ),
                            ReadinessItem(
                                label = stringResource(R.string.receiver_check_qr),
                                detail = stringResource(R.string.devices_layer_next),
                                isReady = false
                            )
                        )
                    )
                }

                item {
                    StageNoticeCard(
                        title = stringResource(R.string.receiver_stage3c_notice_title),
                        description = stringResource(R.string.receiver_stage3c_notice_desc)
                    )
                }

                item {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = onOpenTransfer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("receiver_open_transfer_button"),
                            shape = MaterialTheme.shapes.medium,
                            contentPadding = PaddingValues(vertical = 14.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.SwapHoriz,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = stringResource(R.string.receiver_open_transfer),
                                modifier = Modifier.padding(start = 8.dp)
                            )
                        }

                        OutlinedButton(
                            onClick = onOpenSettings,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("receiver_open_settings_button"),
                            shape = MaterialTheme.shapes.medium,
                            contentPadding = PaddingValues(vertical = 14.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Settings,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = stringResource(R.string.receiver_open_settings),
                                modifier = Modifier.padding(start = 8.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReceiveModeControlCard(
    isEnabled: Boolean,
    onToggle: (Boolean) -> Unit
) {
    val semantic = ShareLishTheme.semanticColors
    val containerColor by animateColorAsState(
        targetValue = if (isEnabled) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        label = "receive_mode_container"
    )

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("receiver_mode_control_card"),
        shape = MaterialTheme.shapes.large,
        color = containerColor,
        border = BorderStroke(
            width = 1.dp,
            color = if (isEnabled) MaterialTheme.colorScheme.primary else semantic.cardBorder
        )
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(
                        if (isEnabled) {
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                        } else {
                            semantic.subtleSurface
                        }
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (isEnabled) {
                        Icons.Rounded.BroadcastOnPersonal
                    } else {
                        Icons.Rounded.PortableWifiOff
                    },
                    contentDescription = stringResource(R.string.cd_nsd_status_icon),
                    tint = if (isEnabled) MaterialTheme.colorScheme.primary else semantic.mutedText,
                    modifier = Modifier.size(22.dp)
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.receiver_mode_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = if (isEnabled) {
                        stringResource(R.string.receiver_mode_on_label)
                    } else {
                        stringResource(R.string.receiver_mode_off_label)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isEnabled) MaterialTheme.colorScheme.primary else semantic.mutedText
                )
            }

            Switch(
                checked = isEnabled,
                onCheckedChange = onToggle,
                modifier = Modifier.testTag("receiver_mode_switch")
            )
        }
    }
}

@Composable
private fun IncomingConnectionCard(
    request: IncomingConnectionRequest,
    onApprove: () -> Unit,
    onReject: () -> Unit
) {
    val semantic = ShareLishTheme.semanticColors
    val borderColor = if (request.isFingerprintChanged) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.primary
    }
    val containerColor = if (request.isFingerprintChanged) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.primaryContainer
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("receiver_incoming_request_card"),
        shape = MaterialTheme.shapes.large,
        color = containerColor,
        border = BorderStroke(1.5.dp, borderColor)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = stringResource(
                    when {
                        request.isFingerprintChanged -> R.string.receiver_incoming_fingerprint_changed_title
                        request.requiresCodeVerification -> R.string.receiver_incoming_code_title
                        else -> R.string.receiver_incoming_title
                    }
                ),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = if (request.isFingerprintChanged) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onPrimaryContainer
                }
            )
            if (request.isTlsVerified && request.tlsProtocol != null) {
                Text(
                    text = stringResource(R.string.receiver_incoming_tls_badge, request.tlsProtocol),
                    style = MaterialTheme.typography.labelMedium,
                    color = semantic.connected,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Text(
                text = stringResource(R.string.receiver_incoming_desc, request.senderDisplayName),
                style = MaterialTheme.typography.bodySmall,
                color = semantic.mutedText
            )
            if (request.isFingerprintChanged) {
                Text(
                    text = stringResource(R.string.tls_fingerprint_changed_warning),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error
                )
            }
            if (request.requiresCodeVerification && request.verificationCode != null) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("receiver_verification_code_box"),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.tls_code_label),
                            style = MaterialTheme.typography.labelSmall,
                            color = semantic.mutedText
                        )
                        Text(
                            text = request.verificationCode,
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.ExtraBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        if (request.isFingerprintChanged && request.previousCertFingerprintShort != null) {
                            Text(
                                text = "${stringResource(R.string.tls_cert_fp_old_label)}: ${request.previousCertFingerprintShort}",
                                style = MaterialTheme.typography.labelSmall,
                                color = semantic.mutedText
                            )
                            request.peerCertFingerprintShort?.let { fp ->
                                Text(
                                    text = "${stringResource(R.string.tls_cert_fp_new_label)}: $fp",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        } else {
                            request.peerCertFingerprintShort?.let { fp ->
                                Text(
                                    text = "${stringResource(R.string.tls_cert_fingerprint_label)}: $fp",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = semantic.mutedText
                                )
                            }
                        }
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = onReject,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("receiver_reject_button"),
                    shape = MaterialTheme.shapes.medium
                ) {
                    Text(
                        text = stringResource(
                            if (request.requiresCodeVerification) R.string.tls_action_code_mismatch
                            else R.string.conn_action_reject
                        )
                    )
                }
                Button(
                    onClick = onApprove,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("receiver_approve_button"),
                    shape = MaterialTheme.shapes.medium
                ) {
                    Text(
                        text = stringResource(
                            if (request.requiresCodeVerification) R.string.tls_action_code_match
                            else R.string.conn_action_approve
                        )
                    )
                }
            }
        }
    }
}

@Composable
private fun ActiveSessionBannerCard(
    peerName: String,
    onOpenTransfer: () -> Unit
) {
    val semantic = ShareLishTheme.semanticColors

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("receiver_active_session_banner"),
        shape = MaterialTheme.shapes.large,
        color = semantic.connectedContainer,
        border = BorderStroke(1.dp, semantic.connected)
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.conn_state_connected),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = semantic.connected
                )
                Text(
                    text = peerName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            Button(
                onClick = onOpenTransfer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.testTag("receiver_open_active_session_button")
            ) {
                Text(text = stringResource(R.string.conn_action_open_session))
            }
        }
    }
}

@Composable
private fun NsdStatusCard(
    nsdState: NsdRegistrationState,
    serverState: TcpServerState,
    onStartReceiving: () -> Unit,
    onStopReceiving: () -> Unit,
    onRetry: () -> Unit
) {
    val semantic = ShareLishTheme.semanticColors

    val (accentColor, badgeContainer, titleText, descText) = when (nsdState) {
        is NsdRegistrationState.Inactive -> Quadruple(
            semantic.mutedText,
            semantic.subtleSurface,
            stringResource(R.string.receiver_nsd_inactive_title),
            stringResource(R.string.receiver_nsd_inactive_desc)
        )

        is NsdRegistrationState.Preparing -> Quadruple(
            MaterialTheme.colorScheme.primary,
            MaterialTheme.colorScheme.primaryContainer,
            stringResource(R.string.receiver_nsd_preparing_title),
            stringResource(R.string.receiver_nsd_preparing_desc, nsdState.requestedServiceName)
        )

        is NsdRegistrationState.Registered -> Quadruple(
            semantic.connected,
            semantic.connectedContainer,
            stringResource(R.string.receiver_nsd_ready_title),
            stringResource(R.string.receiver_nsd_ready_desc)
        )

        is NsdRegistrationState.NetworkUnavailable -> Quadruple(
            semantic.disconnected,
            semantic.disconnectedContainer,
            stringResource(R.string.receiver_nsd_network_lost_title),
            when (nsdState.reason) {
                NetworkUnavailableReason.DISCONNECTED ->
                    stringResource(R.string.receiver_nsd_network_lost_wifi_desc)
                NetworkUnavailableReason.NON_WIFI ->
                    stringResource(R.string.receiver_nsd_network_lost_non_wifi_desc)
            }
        )

        is NsdRegistrationState.Failed -> Quadruple(
            MaterialTheme.colorScheme.error,
            MaterialTheme.colorScheme.errorContainer,
            stringResource(R.string.receiver_nsd_failed_title),
            nsdState.detailMessage
        )
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("receiver_nsd_status_card"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, semantic.cardBorder)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = stringResource(R.string.receiver_nsd_section_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(badgeContainer),
                    contentAlignment = Alignment.Center
                ) {
                    when (nsdState) {
                        is NsdRegistrationState.Preparing -> CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.5.dp,
                            color = accentColor
                        )

                        is NsdRegistrationState.Registered -> Icon(
                            imageVector = Icons.Rounded.WifiTethering,
                            contentDescription = stringResource(R.string.cd_nsd_status_icon),
                            tint = accentColor,
                            modifier = Modifier.size(22.dp)
                        )

                        is NsdRegistrationState.NetworkUnavailable -> Icon(
                            imageVector = Icons.Rounded.WifiOff,
                            contentDescription = stringResource(R.string.cd_nsd_status_icon),
                            tint = accentColor,
                            modifier = Modifier.size(20.dp)
                        )

                        is NsdRegistrationState.Failed -> Icon(
                            imageVector = Icons.Rounded.ErrorOutline,
                            contentDescription = stringResource(R.string.cd_nsd_status_icon),
                            tint = accentColor,
                            modifier = Modifier.size(20.dp)
                        )

                        is NsdRegistrationState.Inactive -> Icon(
                            imageVector = Icons.Rounded.PortableWifiOff,
                            contentDescription = stringResource(R.string.cd_nsd_status_icon),
                            tint = accentColor,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = titleText,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = accentColor,
                        modifier = Modifier.testTag("receiver_nsd_status_title")
                    )
                    Text(
                        text = descText,
                        style = MaterialTheme.typography.bodySmall,
                        color = semantic.mutedText
                    )
                }
            }

            if (nsdState is NsdRegistrationState.Registered) {
                HorizontalDivider(color = semantic.cardBorder)
                if (nsdState.wasNameRenamed) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = semantic.disconnectedContainer
                    ) {
                        Text(
                            text = stringResource(
                                R.string.receiver_nsd_renamed_notice,
                                nsdState.registeredServiceName
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.disconnected,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
                NsdMetadataRow(
                    label = stringResource(R.string.receiver_nsd_meta_service_name),
                    value = nsdState.registeredServiceName
                )
                NsdMetadataRow(
                    label = stringResource(R.string.receiver_nsd_meta_service_type),
                    value = nsdState.serviceType
                )
                NsdMetadataRow(
                    label = stringResource(R.string.receiver_tcp_server_label),
                    value = when (serverState) {
                        is TcpServerState.Listening -> stringResource(R.string.receiver_tcp_server_listening)
                        is TcpServerState.Starting -> stringResource(R.string.receiver_tcp_server_starting)
                        is TcpServerState.Failed -> stringResource(R.string.receiver_tcp_server_failed)
                        is TcpServerState.Stopped -> stringResource(R.string.receiver_tcp_server_stopped)
                    }
                )
                NsdMetadataRow(
                    label = stringResource(R.string.receiver_nsd_meta_protocol),
                    value = "v${nsdState.protocolVersion}"
                )
                NsdMetadataRow(
                    label = stringResource(R.string.receiver_nsd_meta_device_id),
                    value = nsdState.anonymousDeviceId
                )
            }

            if (nsdState is NsdRegistrationState.Failed) {
                Text(
                    text = stringResource(R.string.receiver_nsd_failed_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = semantic.mutedText
                )
            }

            when (nsdState) {
                is NsdRegistrationState.Inactive -> {
                    Button(
                        onClick = onStartReceiving,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("receiver_start_nsd_button"),
                        shape = MaterialTheme.shapes.medium
                    ) {
                        Text(text = stringResource(R.string.receiver_action_start))
                    }
                }

                is NsdRegistrationState.Preparing,
                is NsdRegistrationState.Registered,
                is NsdRegistrationState.NetworkUnavailable -> {
                    OutlinedButton(
                        onClick = onStopReceiving,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("receiver_stop_nsd_button"),
                        shape = MaterialTheme.shapes.medium
                    ) {
                        Text(text = stringResource(R.string.receiver_action_stop))
                    }
                }

                is NsdRegistrationState.Failed -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = onRetry,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("receiver_retry_nsd_button"),
                            shape = MaterialTheme.shapes.medium,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary
                            )
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = stringResource(R.string.receiver_action_retry),
                                modifier = Modifier.padding(start = 6.dp)
                            )
                        }
                        OutlinedButton(
                            onClick = onStopReceiving,
                            modifier = Modifier.testTag("receiver_stop_nsd_button"),
                            shape = MaterialTheme.shapes.medium
                        ) {
                            Text(text = stringResource(R.string.receiver_action_stop))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NsdMetadataRow(
    label: String,
    value: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = ShareLishTheme.semanticColors.mutedText
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

private data class Quadruple<A, B, C, D>(
    val first: A,
    val second: B,
    val third: C,
    val fourth: D
)
