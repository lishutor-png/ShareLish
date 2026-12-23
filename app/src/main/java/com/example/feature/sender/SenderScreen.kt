package com.example.feature.sender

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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.network.nsd.DiscoveredDevice
import com.example.core.network.nsd.NetworkUnavailableReason
import com.example.core.network.nsd.NsdDiscoveryState
import com.example.core.network.tcp.ConnectionState
import com.example.ui.components.NetworkStatusCard
import com.example.ui.components.StageNoticeCard
import com.example.ui.theme.ShareLishTheme

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SenderScreen(
    uiState: SenderUiState,
    onBack: () -> Unit,
    onStartDiscovery: () -> Unit,
    onRefreshDiscovery: () -> Unit,
    onStopDiscovery: () -> Unit,
    onConnectToDevice: (DiscoveredDevice) -> Unit,
    onOpenDevices: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    // Start discovery when entering SenderScreen and release resources when leaving.
    DisposableEffect(Unit) {
        onStartDiscovery()
        onDispose {
            onStopDiscovery()
        }
    }

    val isDiscovering = uiState.discoveryState is NsdDiscoveryState.Discovering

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
                            text = stringResource(R.string.sender_title),
                            style = MaterialTheme.typography.titleLarge
                        )
                        Text(
                            text = stringResource(R.string.sender_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = ShareLishTheme.semanticColors.mutedText
                        )
                    }
                },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("sender_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.action_back)
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = onRefreshDiscovery,
                        modifier = Modifier.testTag("sender_refresh_icon_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = stringResource(R.string.cd_refresh_discovery)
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
                    .testTag("sender_screen"),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                item {
                    DiscoveryStatusCard(
                        discoveryState = uiState.discoveryState,
                        deviceCount = uiState.discoveredDevices.size,
                        onRefresh = onRefreshDiscovery
                    )
                }

                if (uiState.discoveredDevices.isNotEmpty()) {
                    val isBusy = uiState.connectionState is ConnectionState.Connecting ||
                        uiState.connectionState is ConnectionState.SecuringTls ||
                        uiState.connectionState is ConnectionState.AwaitingApproval ||
                        uiState.connectionState is ConnectionState.AwaitingCodeVerification ||
                        uiState.connectionState is ConnectionState.Connected
                    items(
                        items = uiState.discoveredDevices,
                        key = { it.deviceId }
                    ) { device ->
                        DiscoveredDeviceCard(
                            device = device,
                            isConnectEnabled = device.isReadyToReceive && !isBusy,
                            isBusy = isBusy,
                            onConnectClick = { onConnectToDevice(device) }
                        )
                    }
                } else if (uiState.discoveryState is NsdDiscoveryState.Discovering) {
                    item {
                        EmptyDiscoveryCard()
                    }
                }

                item {
                    NetworkStatusCard(networkStatus = uiState.networkStatus)
                }

                item {
                    ReadinessChecklistCard(
                        title = stringResource(R.string.sender_checklist_title),
                        items = listOf(
                            ReadinessItem(
                                label = stringResource(R.string.sender_check_identity),
                                detail = uiState.deviceIdentity.displayName.ifBlank { "Perangkat Android" },
                                isReady = uiState.deviceIdentity.displayName.isNotBlank()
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
                                label = stringResource(R.string.sender_check_discovery_active),
                                detail = if (isDiscovering) {
                                    stringResource(R.string.sender_check_discovery_scanning)
                                } else {
                                    stringResource(R.string.sender_check_discovery_idle)
                                },
                                isReady = isDiscovering
                            ),
                            ReadinessItem(
                                label = stringResource(R.string.sender_check_transport_active),
                                detail = stringResource(R.string.sender_check_transport_ready),
                                isReady = true
                            )
                        )
                    )
                }

                item {
                    StageNoticeCard(
                        title = stringResource(R.string.sender_stage3a_notice_title),
                        description = stringResource(R.string.sender_stage3a_notice_desc)
                    )
                }

                item {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = onOpenDevices,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("sender_open_devices_button"),
                            shape = MaterialTheme.shapes.medium,
                            contentPadding = PaddingValues(vertical = 14.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Devices,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = stringResource(R.string.sender_open_devices),
                                modifier = Modifier.padding(start = 8.dp)
                            )
                        }

                        OutlinedButton(
                            onClick = onOpenSettings,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("sender_open_settings_button"),
                            shape = MaterialTheme.shapes.medium,
                            contentPadding = PaddingValues(vertical = 14.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Settings,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = stringResource(R.string.sender_open_settings),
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
private fun DiscoveryStatusCard(
    discoveryState: NsdDiscoveryState,
    deviceCount: Int,
    onRefresh: () -> Unit
) {
    val semantic = ShareLishTheme.semanticColors

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("sender_discovery_status_card"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, semantic.cardBorder)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.sender_discovery_section_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (deviceCount > 0) {
                        Text(
                            text = stringResource(R.string.sender_device_count, deviceCount),
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.connected
                        )
                    }
                }

                TextButton(
                    onClick = onRefresh,
                    modifier = Modifier.testTag("sender_refresh_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = stringResource(R.string.sender_action_refresh),
                        modifier = Modifier.padding(start = 4.dp)
                    )
                }
            }

            when (discoveryState) {
                is NsdDiscoveryState.Discovering -> {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(50))
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = if (discoveryState.activeResolveCount > 0) {
                                stringResource(
                                    R.string.sender_discovery_resolving,
                                    discoveryState.activeResolveCount
                                )
                            } else {
                                stringResource(R.string.sender_discovery_searching)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }

                is NsdDiscoveryState.NetworkUnavailable -> {
                    Row(
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(semantic.disconnectedContainer),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.WifiOff,
                                contentDescription = null,
                                tint = semantic.disconnected,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = stringResource(R.string.sender_discovery_offline_title),
                                style = MaterialTheme.typography.titleSmall,
                                color = semantic.disconnected
                            )
                            Text(
                                text = when (discoveryState.reason) {
                                    NetworkUnavailableReason.DISCONNECTED ->
                                        stringResource(R.string.sender_discovery_offline_desc)
                                    NetworkUnavailableReason.NON_WIFI ->
                                        stringResource(R.string.sender_discovery_non_wifi_desc)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = semantic.mutedText
                            )
                        }
                    }
                }

                is NsdDiscoveryState.Failed -> {
                    Row(
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.errorContainer),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ErrorOutline,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = stringResource(R.string.sender_discovery_failed_title),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.error
                            )
                            Text(
                                text = discoveryState.detailMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = semantic.mutedText
                            )
                            Text(
                                text = stringResource(R.string.receiver_nsd_failed_hint),
                                style = MaterialTheme.typography.labelSmall,
                                color = semantic.mutedText
                            )
                        }
                    }
                }

                is NsdDiscoveryState.Inactive -> {
                    Text(
                        text = stringResource(R.string.sender_discovery_inactive),
                        style = MaterialTheme.typography.bodySmall,
                        color = semantic.mutedText
                    )
                }
            }
        }
    }
}

/**
 * Displays discovered peer device identity and readiness WITHOUT exposing raw IP or port.
 * Connecting always requires explicit user tap and receiver approval (Stage 3A).
 */
@Composable
private fun DiscoveredDeviceCard(
    device: DiscoveredDevice,
    isConnectEnabled: Boolean,
    isBusy: Boolean,
    onConnectClick: () -> Unit
) {
    val semantic = ShareLishTheme.semanticColors

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("discovered_device_card_${device.deviceId}"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, semantic.cardBorder),
        tonalElevation = 1.dp
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(CircleShape)
                    .background(semantic.connectedContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.PhoneAndroid,
                    contentDescription = stringResource(R.string.cd_device_icon),
                    tint = semantic.connected,
                    modifier = Modifier.size(22.dp)
                )
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = device.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (device.isOnline) {
                        StatusPillSmall(
                            label = stringResource(R.string.sender_device_online),
                            containerColor = semantic.connectedContainer,
                            contentColor = semantic.connected
                        )
                    }
                    if (device.isReadyToReceive) {
                        StatusPillSmall(
                            label = stringResource(R.string.sender_device_ready),
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            Button(
                onClick = onConnectClick,
                enabled = isConnectEnabled,
                shape = MaterialTheme.shapes.medium,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                modifier = Modifier.testTag("connect_device_button_${device.deviceId}")
            ) {
                Text(
                    text = stringResource(
                        if (isBusy) R.string.sender_connect_busy else R.string.conn_action_connect
                    ),
                    style = MaterialTheme.typography.labelLarge
                )
            }
        }
    }
}

@Composable
private fun StatusPillSmall(
    label: String,
    containerColor: androidx.compose.ui.graphics.Color,
    contentColor: androidx.compose.ui.graphics.Color
) {
    Surface(
        shape = RoundedCornerShape(50),
        color = containerColor
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = contentColor,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

@Composable
private fun EmptyDiscoveryCard() {
    val semantic = ShareLishTheme.semanticColors

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("sender_discovery_empty_card"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, semantic.cardBorder)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Radar,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(26.dp)
                )
            }
            Text(
                text = stringResource(R.string.sender_discovery_empty_title),
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = stringResource(R.string.sender_discovery_empty_desc),
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
                color = semantic.mutedText
            )
        }
    }
}

internal data class ReadinessItem(
    val label: String,
    val detail: String,
    val isReady: Boolean
)

@Composable
internal fun ReadinessChecklistCard(
    title: String,
    items: List<ReadinessItem>,
    modifier: Modifier = Modifier
) {
    val semantic = ShareLishTheme.semanticColors

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, semantic.cardBorder)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )

            items.forEach { item ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Surface(
                        shape = CircleShape,
                        color = if (item.isReady) {
                            semantic.connectedContainer
                        } else {
                            MaterialTheme.colorScheme.primaryContainer
                        }
                    ) {
                        Icon(
                            imageVector = if (item.isReady) {
                                Icons.Rounded.CheckCircle
                            } else {
                                Icons.Rounded.Schedule
                            },
                            contentDescription = null,
                            tint = if (item.isReady) {
                                semantic.connected
                            } else {
                                semantic.mutedText
                            },
                            modifier = Modifier
                                .padding(6.dp)
                                .size(18.dp)
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = item.label,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = item.detail,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (item.isReady) semantic.connected else semantic.mutedText
                        )
                    }
                }
            }
        }
    }
}
