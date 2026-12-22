package com.example.feature.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForwardIos
import androidx.compose.material.icons.automirrored.rounded.CallReceived
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.components.NetworkStatusCard
import com.example.ui.components.ShareLishBrandHeader
import com.example.ui.theme.ShareLishTheme

import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.PauseCircleOutline
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import com.example.core.common.ByteFormatter
import com.example.core.transfer.TransferFileStatus
import com.example.core.transfer.TransferSessionState
import com.example.core.transfer.isActive
import com.example.domain.model.TransferDirection
import com.example.domain.model.TransferState
import com.example.domain.model.TransferSummary
import com.example.ui.components.ResumableTransferCard

@Composable
fun HomeScreen(
    uiState: HomeUiState,
    onNavigateToSender: () -> Unit,
    onNavigateToReceiver: () -> Unit,
    onNavigateToHistory: () -> Unit,
    onNavigateToSettings: () -> Unit,
    onNavigateToDevices: () -> Unit,
    onOpenActiveTransfer: () -> Unit = onNavigateToSender,
    onCancelActiveTransfer: () -> Unit = {},
    onResumeTransfer: (String) -> Unit = {},
    onDeleteResumableTransfer: (String) -> Unit = {},
    onResumeFeedbackShown: () -> Unit = {},
    queueActiveCount: Int = 0,
    queueWaitingCount: Int = 0,
    onNavigateToQueue: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val semantic = ShareLishTheme.semanticColors

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                        MaterialTheme.colorScheme.background,
                        MaterialTheme.colorScheme.background
                    )
                )
            ),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 680.dp)
                .testTag("home_screen_list"),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            item {
                ShareLishBrandHeader(showStageBadge = true)
            }

            item {
                DeviceIdentityCard(
                    displayName = uiState.deviceIdentity.displayName.ifBlank { "Perangkat Android" },
                    isCustomName = uiState.deviceIdentity.isCustomName,
                    onClick = onNavigateToSettings
                )
            }

            item {
                NetworkStatusCard(
                    networkStatus = uiState.networkStatus,
                    modifier = Modifier.testTag("home_network_status_card")
                )
            }

            if (uiState.activeTransferState.isActive) {
                item {
                    ActiveTransferBannerCard(
                        transferState = uiState.activeTransferState,
                        onOpenDetail = onOpenActiveTransfer,
                        onCancel = onCancelActiveTransfer
                    )
                }
            }

            if (uiState.resumableTransfers.isNotEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.resume_section_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                }
                items(
                    items = uiState.resumableTransfers,
                    key = { "resumable_${it.transferId}" }
                ) { journal ->
                    ResumableTransferCard(
                        journal = journal,
                        onResume = onResumeTransfer,
                        onDeleteConfirmed = onDeleteResumableTransfer
                    )
                }
            }

            uiState.resumeFeedback?.let { feedback ->
                item {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = feedback,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = onResumeFeedbackShown) {
                                Text(text = "OK")
                            }
                        }
                    }
                }
            }

            item {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = stringResource(R.string.home_actions_section_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        PrimaryActionTile(
                            title = stringResource(R.string.action_send_file),
                            subtitle = stringResource(R.string.action_send_subtitle),
                            icon = Icons.AutoMirrored.Rounded.Send,
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                            subtitleColor = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.9f),
                            iconBgColor = Color.White.copy(alpha = 0.18f),
                            onClick = onNavigateToSender,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("home_send_file_button")
                        )

                        PrimaryActionTile(
                            title = stringResource(R.string.action_receive_file),
                            subtitle = stringResource(R.string.action_receive_subtitle),
                            icon = Icons.AutoMirrored.Rounded.CallReceived,
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            subtitleColor = semantic.mutedText,
                            iconBgColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            onClick = onNavigateToReceiver,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("home_receive_file_button")
                        )
                    }
                }
            }

            item {
                LastTransferSummaryCard(
                    lastTransfer = uiState.lastTransfer,
                    onViewHistory = onNavigateToHistory
                )
            }

            item {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.large)
                        .clickable(onClick = onNavigateToQueue)
                        .testTag("home_queue_shortcut_card"),
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, semantic.cardBorder)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(42.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.primaryContainer),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Sync,
                                contentDescription = stringResource(R.string.cd_queue_icon),
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.queue_shortcut_title),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = if (queueActiveCount > 0 || queueWaitingCount > 0) {
                                    stringResource(
                                        R.string.queue_shortcut_counts,
                                        queueActiveCount,
                                        queueWaitingCount
                                    )
                                } else {
                                    stringResource(R.string.queue_shortcut_idle)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = semantic.mutedText
                            )
                        }
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowForwardIos,
                            contentDescription = null,
                            tint = semantic.mutedText,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }

            item {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.large)
                        .clickable(onClick = onNavigateToDevices)
                        .testTag("home_devices_shortcut_card"),
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, semantic.cardBorder)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(42.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.primaryContainer),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Devices,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.home_discovery_shortcut),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = stringResource(R.string.home_discovery_shortcut_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = semantic.mutedText
                            )
                        }
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowForwardIos,
                            contentDescription = null,
                            tint = semantic.mutedText,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }

            item {
                Spacer(modifier = Modifier.height(8.dp))
            }
        }
    }
}

@Composable
private fun DeviceIdentityCard(
    displayName: String,
    isCustomName: Boolean,
    onClick: () -> Unit
) {
    val semantic = ShareLishTheme.semanticColors

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .clickable(onClick = onClick)
            .testTag("home_device_identity_card"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, semantic.cardBorder),
        tonalElevation = 1.dp
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.PhoneAndroid,
                    contentDescription = stringResource(R.string.cd_device_icon),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp)
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.home_device_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = semantic.mutedText
                    )
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = MaterialTheme.colorScheme.primaryContainer
                    ) {
                        Text(
                            text = if (isCustomName) {
                                stringResource(R.string.home_device_custom_tag)
                            } else {
                                stringResource(R.string.home_device_default_tag)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
                Text(
                    text = displayName,
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = stringResource(R.string.home_device_edit_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = semantic.mutedText
                )
            }

            Icon(
                imageVector = Icons.Rounded.Tune,
                contentDescription = stringResource(R.string.settings_action_edit_name),
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
private fun PrimaryActionTile(
    title: String,
    subtitle: String,
    icon: ImageVector,
    containerColor: Color,
    contentColor: Color,
    subtitleColor: Color,
    iconBgColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    border: BorderStroke? = null
) {
    Surface(
        modifier = modifier
            .height(148.dp)
            .clip(MaterialTheme.shapes.extraLarge)
            .clickable(onClick = onClick),
        shape = MaterialTheme.shapes.extraLarge,
        color = containerColor,
        border = border
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(iconBgColor),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = title,
                    tint = contentColor,
                    modifier = Modifier.size(22.dp)
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = contentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = subtitleColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun ActiveTransferBannerCard(
    transferState: TransferSessionState,
    onOpenDetail: () -> Unit,
    onCancel: () -> Unit
) {
    val semantic = ShareLishTheme.semanticColors
    val title: String
    val subtitle: String
    val progressFraction: Float?

    when (transferState) {
        is TransferSessionState.Transferring -> {
            val p = transferState.progress
            val peer = p.peerName.ifBlank { "Perangkat lain" }
            val completed = p.files.count {
                it.status == TransferFileStatus.VERIFIED_COMPLETED || it.status == TransferFileStatus.SKIPPED
            }
            title = if (p.direction == TransferDirection.SENT) {
                stringResource(R.string.home_active_transfer_sending, peer)
            } else {
                stringResource(R.string.home_active_transfer_receiving, peer)
            }
            subtitle = "${p.overallPercent}% • $completed/${p.totalFileCount} file • ${p.currentFileName}"
            progressFraction = p.overallFraction
        }
        is TransferSessionState.Verifying -> {
            val p = transferState.progress
            val peer = p.peerName.ifBlank { "Perangkat lain" }
            title = stringResource(R.string.home_active_transfer_verifying, peer)
            subtitle = p.currentFileName.ifBlank { stringResource(R.string.home_active_transfer_title) }
            progressFraction = null
        }
        is TransferSessionState.PreparingManifest -> {
            title = stringResource(R.string.home_active_transfer_preparing)
            subtitle = "${transferState.fileCount} file • ${ByteFormatter.format(transferState.totalBytes)}"
            progressFraction = null
        }
        is TransferSessionState.AwaitingManifestApproval -> {
            val peer = transferState.peerName.ifBlank { "Perangkat lain" }
            title = stringResource(R.string.home_active_transfer_waiting, peer)
            subtitle = "${transferState.manifest.fileCount} file • ${ByteFormatter.format(transferState.manifest.totalBytes)}"
            progressFraction = null
        }
        else -> return
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("home_active_transfer_banner"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.primaryContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f))
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Sync,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = semantic.mutedText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (progressFraction != null) {
                LinearProgressIndicator(
                    progress = { progressFraction.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surface
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surface
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = onOpenDetail,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("home_active_transfer_open_button"),
                    shape = MaterialTheme.shapes.medium
                ) {
                    Text(text = stringResource(R.string.home_active_transfer_open))
                }
                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("home_active_transfer_cancel_button"),
                    shape = MaterialTheme.shapes.medium
                ) {
                    Text(text = stringResource(R.string.home_active_transfer_cancel))
                }
            }
        }
    }
}

@Composable
private fun LastTransferSummaryCard(
    lastTransfer: TransferSummary?,
    onViewHistory: () -> Unit
) {
    val semantic = ShareLishTheme.semanticColors

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("home_last_transfer_card"),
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
                Text(
                    text = stringResource(R.string.home_last_transfer_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                TextButton(
                    onClick = onViewHistory,
                    modifier = Modifier.testTag("home_view_history_button")
                ) {
                    Text(
                        text = stringResource(R.string.home_view_history),
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }

            if (lastTransfer == null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.medium)
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primaryContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.History,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = stringResource(R.string.home_last_transfer_empty_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = stringResource(R.string.home_last_transfer_empty_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.mutedText
                        )
                    }
                }
            } else {
                val (statusIcon, statusColor, statusLabel) = when (lastTransfer.state) {
                    TransferState.COMPLETED -> Triple(
                        Icons.Rounded.CheckCircle,
                        semantic.connected,
                        stringResource(R.string.history_status_completed)
                    )
                    TransferState.RESUMABLE -> Triple(
                        Icons.Rounded.PauseCircleOutline,
                        MaterialTheme.colorScheme.primary,
                        stringResource(R.string.history_status_resumable)
                    )
                    TransferState.CANCELLED -> Triple(
                        Icons.Rounded.Cancel,
                        semantic.mutedText,
                        stringResource(R.string.history_status_cancelled)
                    )
                    else -> Triple(
                        Icons.Rounded.ErrorOutline,
                        semantic.disconnected,
                        stringResource(R.string.history_status_failed)
                    )
                }
                val directionText = if (lastTransfer.direction == TransferDirection.SENT) {
                    stringResource(R.string.history_direction_sent, lastTransfer.peerDeviceName)
                } else {
                    stringResource(R.string.history_direction_received, lastTransfer.peerDeviceName)
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.medium)
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(statusColor.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = statusIcon,
                            contentDescription = statusLabel,
                            tint = statusColor,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = lastTransfer.fileName,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "$directionText • $statusLabel",
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.mutedText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (lastTransfer.totalBytes > 0L) {
                        Text(
                            text = ByteFormatter.format(lastTransfer.totalBytes),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }
    }
}
