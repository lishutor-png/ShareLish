package com.example.feature.queue

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.common.ByteFormatter
import com.example.core.queue.TransferQueueDirection
import com.example.core.queue.TransferQueueItem
import com.example.core.queue.TransferQueueJobType
import com.example.core.queue.TransferQueueStatus
import com.example.ui.theme.ShareLishTheme

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransferQueueScreen(
    uiState: TransferQueueUiState,
    onBack: () -> Unit,
    onSelectFilter: (QueueFilter) -> Unit,
    onPauseJob: (String) -> Unit,
    onResumeJob: (String) -> Unit,
    onRetryJob: (String) -> Unit,
    onCancelJob: (String) -> Unit,
    onRequestDelete: (TransferQueueItem) -> Unit,
    onDismissDeleteDialog: () -> Unit,
    onConfirmDelete: () -> Unit,
    onClearCompleted: () -> Unit,
    onFeedbackShown: () -> Unit,
    modifier: Modifier = Modifier
) {
    val semantic = ShareLishTheme.semanticColors

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .testTag("transfer_queue_screen"),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.queue_title),
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = stringResource(R.string.queue_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.mutedText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("queue_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.action_back)
                        )
                    }
                },
                actions = {
                    if (uiState.completedCount > 0) {
                        IconButton(
                            onClick = onClearCompleted,
                            modifier = Modifier.testTag("queue_clear_completed_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.DeleteSweep,
                                contentDescription = stringResource(R.string.cd_clear_completed_queue)
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 680.dp)
            ) {
                if (uiState.corruptionRecovered) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f)
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.WarningAmber,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error
                            )
                            Text(
                                text = stringResource(R.string.queue_corruption_notice),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                }

                uiState.feedbackMessage?.let { msg ->
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = onFeedbackShown) {
                                Text("OK")
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    QueueFilter.entries.forEach { filter ->
                        FilterChip(
                            selected = uiState.selectedFilter == filter,
                            onClick = { onSelectFilter(filter) },
                            label = { Text(text = stringResource(filter.labelResId())) },
                            modifier = Modifier.testTag("queue_filter_${filter.name.lowercase()}")
                        )
                    }
                }

                if (uiState.filteredItems.isEmpty()) {
                    QueueEmptyState(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp)
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("queue_items_list"),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(
                            items = uiState.filteredItems,
                            key = { it.transferId }
                        ) { item ->
                            QueueJobCard(
                                item = item,
                                onPause = { onPauseJob(item.transferId) },
                                onResume = { onResumeJob(item.transferId) },
                                onRetry = { onRetryJob(item.transferId) },
                                onCancel = { onCancelJob(item.transferId) },
                                onDelete = { onRequestDelete(item) }
                            )
                        }
                    }
                }
            }
        }
    }

    uiState.pendingDeleteItem?.let { item ->
        AlertDialog(
            onDismissRequest = onDismissDeleteDialog,
            title = { Text(text = stringResource(R.string.queue_delete_dialog_title)) },
            text = {
                Text(text = stringResource(R.string.queue_delete_dialog_desc, item.jobName))
            },
            confirmButton = {
                Button(
                    onClick = onConfirmDelete,
                    modifier = Modifier.testTag("queue_confirm_delete_button")
                ) {
                    Text(text = stringResource(R.string.queue_delete_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissDeleteDialog) {
                    Text(text = stringResource(R.string.transfer_folder_clear))
                }
            }
        )
    }
}

@Composable
private fun QueueJobCard(
    item: TransferQueueItem,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onRetry: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit
) {
    val semantic = ShareLishTheme.semanticColors
    val isFolder = item.type == TransferQueueJobType.FOLDER
    val progressFloat = (item.progressPercent / 100f).coerceIn(0f, 1f)

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("queue_item_${item.transferId}"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, semantic.cardBorder)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.size(44.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (isFolder) Icons.Rounded.Folder else Icons.AutoMirrored.Rounded.InsertDriveFile,
                            contentDescription = stringResource(R.string.cd_queue_icon),
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.jobName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val dirLabel = stringResource(
                        if (item.direction == TransferQueueDirection.SEND) R.string.queue_direction_send else R.string.queue_direction_receive
                    )
                    val typeLabel = stringResource(
                        if (isFolder) R.string.queue_type_folder else R.string.queue_type_files
                    )
                    val peerSuffix = if (item.peerDisplayName.isNotBlank()) " • ${item.peerDisplayName}" else ""
                    Text(
                        text = "$dirLabel $typeLabel$peerSuffix",
                        style = MaterialTheme.typography.bodySmall,
                        color = semantic.mutedText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                StatusBadge(status = item.status)
            }

            if (item.totalItems > 0 || item.totalSizeBytes > 0L) {
                LinearProgressIndicator(
                    progress = { progressFloat },
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(
                            R.string.queue_items_progress,
                            item.completedItems,
                            item.totalItems,
                            item.progressPercent
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = semantic.mutedText
                    )
                    if (item.totalSizeBytes > 0L) {
                        Text(
                            text = "${ByteFormatter.format(item.verifiedBytes)} / ${ByteFormatter.format(item.totalSizeBytes)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = semantic.mutedText
                        )
                    }
                }
            }

            if (item.pauseRequestedAfterCurrentFile) {
                Text(
                    text = stringResource(R.string.queue_pause_requested),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            item.errorMessage?.let { err ->
                Text(
                    text = err,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (item.status == TransferQueueStatus.FAILED) {
                        MaterialTheme.colorScheme.error
                    } else {
                        semantic.mutedText
                    }
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if ((item.status.isActive || item.status == TransferQueueStatus.QUEUED) &&
                    !item.pauseRequestedAfterCurrentFile
                ) {
                    OutlinedButton(
                        onClick = onPause,
                        modifier = Modifier.testTag("queue_pause_${item.transferId}")
                    ) {
                        Icon(Icons.Rounded.Pause, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.size(4.dp))
                        Text(text = stringResource(R.string.queue_action_pause))
                    }
                }

                if (item.status == TransferQueueStatus.PAUSED || item.status == TransferQueueStatus.RESUMABLE) {
                    Button(
                        onClick = onResume,
                        modifier = Modifier.testTag("queue_resume_${item.transferId}")
                    ) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.size(4.dp))
                        Text(text = stringResource(R.string.queue_action_resume))
                    }
                }

                if ((item.status == TransferQueueStatus.FAILED || item.status == TransferQueueStatus.CANCELLED) &&
                    item.canRetry
                ) {
                    OutlinedButton(
                        onClick = onRetry,
                        modifier = Modifier.testTag("queue_retry_${item.transferId}")
                    ) {
                        Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.size(4.dp))
                        Text(text = stringResource(R.string.queue_action_retry))
                    }
                }

                if (!item.status.isTerminal) {
                    TextButton(
                        onClick = onCancel,
                        modifier = Modifier.testTag("queue_cancel_${item.transferId}")
                    ) {
                        Text(
                            text = stringResource(R.string.queue_action_cancel),
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }

                if (!item.status.isActive) {
                    IconButton(
                        onClick = onDelete,
                        modifier = Modifier.testTag("queue_delete_${item.transferId}")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = stringResource(R.string.queue_action_delete),
                            tint = semantic.mutedText
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusBadge(status: TransferQueueStatus) {
    val (container, content) = when (status) {
        TransferQueueStatus.COMPLETED -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.primary
        TransferQueueStatus.FAILED -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.error
        TransferQueueStatus.TRANSFERRING,
        TransferQueueStatus.VERIFYING,
        TransferQueueStatus.PREPARING -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.surfaceContainerHighest to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = container
    ) {
        Text(
            text = stringResource(status.labelResId()),
            style = MaterialTheme.typography.labelSmall,
            color = content,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun QueueEmptyState(modifier: Modifier = Modifier) {
    val semantic = ShareLishTheme.semanticColors
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = Icons.Rounded.Folder,
            contentDescription = null,
            tint = semantic.mutedText,
            modifier = Modifier.size(48.dp)
        )
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.queue_empty_title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = stringResource(R.string.queue_empty_desc),
            style = MaterialTheme.typography.bodySmall,
            color = semantic.mutedText
        )
    }
}

private fun QueueFilter.labelResId(): Int = when (this) {
    QueueFilter.ALL -> R.string.queue_filter_all
    QueueFilter.ACTIVE -> R.string.queue_filter_active
    QueueFilter.WAITING -> R.string.queue_filter_waiting
    QueueFilter.RESUMABLE -> R.string.queue_filter_resumable
    QueueFilter.COMPLETED -> R.string.queue_filter_completed
    QueueFilter.FAILED -> R.string.queue_filter_failed
}

private fun TransferQueueStatus.labelResId(): Int = when (this) {
    TransferQueueStatus.QUEUED -> R.string.queue_status_queued
    TransferQueueStatus.PREPARING -> R.string.queue_status_preparing
    TransferQueueStatus.WAITING_FOR_CONNECTION -> R.string.queue_status_waiting_connection
    TransferQueueStatus.WAITING_FOR_APPROVAL -> R.string.queue_status_waiting_approval
    TransferQueueStatus.TRANSFERRING -> R.string.queue_status_transferring
    TransferQueueStatus.PAUSED -> R.string.queue_status_paused
    TransferQueueStatus.RESUMABLE -> R.string.queue_status_resumable
    TransferQueueStatus.VERIFYING -> R.string.queue_status_verifying
    TransferQueueStatus.COMPLETED -> R.string.queue_status_completed
    TransferQueueStatus.FAILED -> R.string.queue_status_failed
    TransferQueueStatus.CANCELLED -> R.string.queue_status_cancelled
}
