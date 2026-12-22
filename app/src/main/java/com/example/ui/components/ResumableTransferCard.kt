package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.PauseCircleOutline
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.common.ByteFormatter
import com.example.core.transfer.ActiveTransferJournal
import com.example.core.transfer.TransferResumeStatus
import com.example.ui.theme.ShareLishTheme

@Composable
fun ResumableTransferCard(
    journal: ActiveTransferJournal,
    onResume: (String) -> Unit,
    onDeleteConfirmed: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val semantic = ShareLishTheme.semanticColors
    var showDeleteConfirm by remember(journal.transferId) { mutableStateOf(false) }

    val statusText = when (journal.status) {
        TransferResumeStatus.WAITING_RECONNECT,
        TransferResumeStatus.ACTIVE -> stringResource(R.string.resume_status_waiting_reconnect)
        TransferResumeStatus.CHECKING_FILES -> stringResource(R.string.resume_status_checking_files)
        TransferResumeStatus.VERIFYING_CHUNKS -> stringResource(R.string.resume_status_verifying_chunks)
        TransferResumeStatus.RESUMING -> stringResource(R.string.resume_status_resuming)
        TransferResumeStatus.VERIFYING_FINAL -> stringResource(R.string.resume_status_verifying_final)
        TransferResumeStatus.COMPLETED -> stringResource(R.string.resume_status_completed)
        TransferResumeStatus.INVALID -> stringResource(R.string.resume_status_invalid)
        TransferResumeStatus.FAILED,
        TransferResumeStatus.CANCELLED -> stringResource(R.string.resume_status_failed)
    }

    val titleLabel = journal.currentFileName.ifBlank {
        journal.files.firstOrNull()?.sanitizedFileName ?: "${journal.totalFileCount} file"
    }
    val verifiedPercent = journal.verifiedProgressPercent.coerceIn(0, 99)
    val verifiedBytes = journal.verifiedBytes

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("resumable_transfer_card_${journal.transferId}"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PauseCircleOutline,
                        contentDescription = statusText,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = titleLabel,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${journal.peerName.ifBlank { "Perangkat lain" }} • $statusText",
                        style = MaterialTheme.typography.bodySmall,
                        color = semantic.mutedText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            LinearProgressIndicator(
                progress = { (verifiedPercent / 100f).coerceIn(0f, 0.99f) },
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surface
            )

            Text(
                text = stringResource(
                    R.string.resume_verified_progress,
                    verifiedPercent,
                    ByteFormatter.format(verifiedBytes),
                    ByteFormatter.format(journal.totalBytes)
                ),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Text(
                text = stringResource(R.string.resume_wifi_hint),
                style = MaterialTheme.typography.bodySmall,
                color = semantic.mutedText
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = { onResume(journal.transferId) },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("resume_continue_button_${journal.transferId}"),
                    shape = MaterialTheme.shapes.medium
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = stringResource(R.string.resume_action_continue),
                        modifier = Modifier.padding(start = 4.dp)
                    )
                }
                OutlinedButton(
                    onClick = { showDeleteConfirm = true },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("resume_delete_button_${journal.transferId}"),
                    shape = MaterialTheme.shapes.medium
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = stringResource(R.string.resume_action_delete),
                        modifier = Modifier.padding(start = 4.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text(text = stringResource(R.string.resume_delete_dialog_title)) },
            text = {
                Text(text = stringResource(R.string.resume_delete_dialog_desc, titleLabel))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirm = false
                        onDeleteConfirmed(journal.transferId)
                    },
                    modifier = Modifier.testTag("resume_delete_confirm_button")
                ) {
                    Text(
                        text = stringResource(R.string.resume_delete_confirm),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text(text = stringResource(R.string.settings_action_cancel))
                }
            }
        )
    }
}
