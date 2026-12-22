package com.example.feature.trusted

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.GppMaybe
import androidx.compose.material.icons.rounded.PhonelinkLock
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.security.StoredPeerTrustStatus
import com.example.core.security.TrustedPeerRecord
import com.example.ui.theme.ShareLishTheme
import java.text.DateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrustedDevicesScreen(
    uiState: TrustedDevicesUiState,
    onBack: () -> Unit,
    onSelectPeer: (TrustedPeerRecord) -> Unit,
    onDismissDetail: () -> Unit,
    onOpenRenameDialog: (TrustedPeerRecord) -> Unit,
    onDraftLabelChanged: (String) -> Unit,
    onDismissRenameDialog: () -> Unit,
    onSaveLocalLabel: () -> Unit,
    onRequestRevokePeer: (TrustedPeerRecord) -> Unit,
    onDismissRevokeDialog: () -> Unit,
    onConfirmRevokePeer: () -> Unit,
    onRequestClearAll: () -> Unit,
    onDismissClearAllDialog: () -> Unit,
    onConfirmClearAll: () -> Unit,
    onFeedbackShown: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val semantic = ShareLishTheme.semanticColors
    val dateFormat = remember {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, Locale.getDefault())
    }

    LaunchedEffect(uiState.feedback) {
        val message = when (val fb = uiState.feedback) {
            TrustedDevicesFeedback.LabelSaved ->
                context.getString(R.string.trusted_devices_feedback_label_saved)
            TrustedDevicesFeedback.LabelCleared ->
                context.getString(R.string.trusted_devices_feedback_label_cleared)
            is TrustedDevicesFeedback.PeerRevoked ->
                if (fb.disconnectedActiveSession) {
                    context.getString(R.string.trusted_devices_feedback_revoked_disconnected)
                } else {
                    context.getString(R.string.trusted_devices_feedback_revoked)
                }
            is TrustedDevicesFeedback.AllCleared ->
                if (fb.disconnectedActiveSession) {
                    context.getString(R.string.trusted_devices_feedback_cleared_disconnected)
                } else {
                    context.getString(R.string.trusted_devices_feedback_cleared)
                }
            null -> null
        }
        if (message != null) {
            snackbarHostState.showSnackbar(message)
            onFeedbackShown()
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                ),
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.trusted_devices_title),
                            style = MaterialTheme.typography.titleLarge
                        )
                        Text(
                            text = stringResource(R.string.trusted_devices_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.mutedText
                        )
                    }
                },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("trusted_devices_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.action_back)
                        )
                    }
                },
                actions = {
                    if (uiState.peers.isNotEmpty()) {
                        IconButton(
                            onClick = onRequestClearAll,
                            enabled = !uiState.isBusy,
                            modifier = Modifier.testTag("trusted_devices_clear_all_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.DeleteSweep,
                                contentDescription = stringResource(R.string.cd_clear_all_trusted),
                                tint = MaterialTheme.colorScheme.error
                            )
                        }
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
                    .testTag("trusted_devices_list"),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                item {
                    SecuritySummaryCard(
                        totalCount = uiState.peers.size,
                        needsReverificationCount = uiState.needsReverificationCount
                    )
                }

                if (uiState.peers.isEmpty()) {
                    item {
                        EmptyTrustedDevicesCard()
                    }
                } else {
                    items(
                        items = uiState.peers,
                        key = { it.peerDeviceId }
                    ) { peer ->
                        TrustedPeerCard(
                            peer = peer,
                            isActiveSession = uiState.activePeerDeviceId == peer.peerDeviceId,
                            dateFormat = dateFormat,
                            onClick = { onSelectPeer(peer) }
                        )
                    }
                }

                item {
                    Spacer(modifier = Modifier.height(12.dp))
                }
            }
        }
    }

    // Device identity detail dialog
    uiState.selectedPeer?.let { peer ->
        TrustedPeerDetailDialog(
            peer = peer,
            isActiveSession = uiState.activePeerDeviceId == peer.peerDeviceId,
            dateFormat = dateFormat,
            onDismiss = onDismissDetail,
            onRenameClick = { onOpenRenameDialog(peer) },
            onRevokeClick = { onRequestRevokePeer(peer) }
        )
    }

    // Rename local label dialog
    uiState.renameTargetPeer?.let { peer ->
        AlertDialog(
            onDismissRequest = onDismissRenameDialog,
            title = { Text(text = stringResource(R.string.trusted_devices_rename_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = uiState.draftLabel,
                        onValueChange = onDraftLabelChanged,
                        singleLine = true,
                        label = { Text(stringResource(R.string.trusted_devices_rename_hint)) },
                        placeholder = { Text(peer.displayName) },
                        supportingText = {
                            Text("${uiState.draftLabel.length}/${TrustedPeerRecord.MAX_LABEL_LENGTH}")
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("trusted_rename_input")
                    )
                    Text(
                        text = stringResource(R.string.trusted_devices_rename_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = semantic.mutedText
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = onSaveLocalLabel,
                    enabled = !uiState.isBusy,
                    modifier = Modifier.testTag("trusted_rename_save_button")
                ) {
                    Text(stringResource(R.string.trusted_devices_rename_save))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = onDismissRenameDialog,
                    modifier = Modifier.testTag("trusted_rename_cancel_button")
                ) {
                    Text(stringResource(R.string.settings_action_cancel))
                }
            }
        )
    }

    // Revoke single device confirmation dialog
    uiState.revokeTargetPeer?.let { peer ->
        val isActive = uiState.activePeerDeviceId == peer.peerDeviceId
        AlertDialog(
            onDismissRequest = onDismissRevokeDialog,
            title = { Text(text = stringResource(R.string.trusted_devices_revoke_title)) },
            text = {
                Text(
                    text = if (isActive) {
                        stringResource(R.string.trusted_devices_revoke_desc_active, peer.effectiveDisplayName)
                    } else {
                        stringResource(R.string.trusted_devices_revoke_desc, peer.effectiveDisplayName)
                    },
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                Button(
                    onClick = onConfirmRevokePeer,
                    enabled = !uiState.isBusy,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    modifier = Modifier.testTag("trusted_revoke_confirm_button")
                ) {
                    Text(stringResource(R.string.trusted_devices_revoke_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = onDismissRevokeDialog,
                    modifier = Modifier.testTag("trusted_revoke_cancel_button")
                ) {
                    Text(stringResource(R.string.settings_action_cancel))
                }
            }
        )
    }

    // Clear all trusted devices confirmation dialog
    if (uiState.showClearAllDialog) {
        AlertDialog(
            onDismissRequest = onDismissClearAllDialog,
            title = { Text(text = stringResource(R.string.trusted_devices_clear_all_title)) },
            text = {
                Text(
                    text = stringResource(R.string.trusted_devices_clear_all_desc, uiState.peers.size),
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                Button(
                    onClick = onConfirmClearAll,
                    enabled = !uiState.isBusy,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    modifier = Modifier.testTag("trusted_clear_all_confirm_button")
                ) {
                    Text(stringResource(R.string.trusted_devices_clear_all_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = onDismissClearAllDialog,
                    modifier = Modifier.testTag("trusted_clear_all_cancel_button")
                ) {
                    Text(stringResource(R.string.settings_action_cancel))
                }
            }
        )
    }
}

@Composable
private fun SecuritySummaryCard(
    totalCount: Int,
    needsReverificationCount: Int
) {
    val semantic = ShareLishTheme.semanticColors
    Surface(
        modifier = Modifier.fillMaxWidth(),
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
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Shield,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.trusted_devices_summary_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = stringResource(R.string.trusted_devices_summary_count, totalCount),
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.mutedText
                        )
                        if (needsReverificationCount > 0) {
                            Text(
                                text = "• ${stringResource(R.string.trusted_devices_summary_reverify, needsReverificationCount)}",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }
            Text(
                text = stringResource(R.string.trusted_devices_summary_note),
                style = MaterialTheme.typography.bodySmall,
                color = semantic.mutedText
            )
        }
    }
}

@Composable
private fun EmptyTrustedDevicesCard() {
    val semantic = ShareLishTheme.semanticColors
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("trusted_devices_empty_card"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, semantic.cardBorder)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.PhonelinkLock,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(28.dp)
                )
            }
            Text(
                text = stringResource(R.string.trusted_devices_empty_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )
            Text(
                text = stringResource(R.string.trusted_devices_empty_desc),
                style = MaterialTheme.typography.bodySmall,
                color = semantic.mutedText,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun TrustedPeerCard(
    peer: TrustedPeerRecord,
    isActiveSession: Boolean,
    dateFormat: DateFormat,
    onClick: () -> Unit
) {
    val semantic = ShareLishTheme.semanticColors
    val needsReverify = peer.status == StoredPeerTrustStatus.NEEDS_REVERIFICATION
    val borderColor = if (needsReverify) MaterialTheme.colorScheme.error else semantic.cardBorder
    val iconContainer = if (needsReverify) MaterialTheme.colorScheme.errorContainer else semantic.connectedContainer
    val iconTint = if (needsReverify) MaterialTheme.colorScheme.error else semantic.connected

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .clickable(onClick = onClick)
            .testTag("trusted_peer_card_${peer.peerDeviceId}"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(if (needsReverify) 1.5.dp else 1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(iconContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (needsReverify) Icons.Rounded.GppMaybe else Icons.Rounded.VerifiedUser,
                        contentDescription = stringResource(R.string.cd_trusted_device_icon),
                        tint = iconTint,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = peer.effectiveDisplayName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (peer.hasCustomLabel) {
                        Text(
                            text = stringResource(R.string.trusted_devices_reported_name, peer.displayName),
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.mutedText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TrustStatusBadge(needsReverify = needsReverify)
                        if (isActiveSession) {
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = MaterialTheme.colorScheme.primaryContainer
                            ) {
                                Text(
                                    text = stringResource(R.string.trusted_devices_active_badge),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                }
            }

            HorizontalDivider(color = semantic.cardBorder)

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Fingerprint,
                    contentDescription = null,
                    tint = semantic.mutedText,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = peer.shortFingerprint,
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "• ${peer.shortDeviceId}",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = semantic.mutedText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(
                        R.string.trusted_devices_first_trusted,
                        formatTimestamp(dateFormat, peer.trustedAtMillis)
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = semantic.mutedText
                )
                Text(
                    text = stringResource(
                        R.string.trusted_devices_last_connected,
                        formatTimestamp(dateFormat, peer.lastConnectedAtMillis)
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = semantic.mutedText
                )
            }
        }
    }
}

@Composable
private fun TrustStatusBadge(needsReverify: Boolean) {
    val semantic = ShareLishTheme.semanticColors
    Surface(
        shape = RoundedCornerShape(50),
        color = if (needsReverify) MaterialTheme.colorScheme.errorContainer else semantic.connectedContainer
    ) {
        Text(
            text = stringResource(
                if (needsReverify) R.string.trusted_devices_status_reverify
                else R.string.trusted_devices_status_trusted
            ),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = if (needsReverify) MaterialTheme.colorScheme.error else semantic.connected,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
        )
    }
}

@Composable
private fun TrustedPeerDetailDialog(
    peer: TrustedPeerRecord,
    isActiveSession: Boolean,
    dateFormat: DateFormat,
    onDismiss: () -> Unit,
    onRenameClick: () -> Unit,
    onRevokeClick: () -> Unit
) {
    val semantic = ShareLishTheme.semanticColors
    val needsReverify = peer.status == StoredPeerTrustStatus.NEEDS_REVERIFICATION

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.trusted_devices_detail_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    TrustStatusBadge(needsReverify = needsReverify)
                    if (isActiveSession) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.primaryContainer
                        ) {
                            Text(
                                text = stringResource(R.string.trusted_devices_active_badge),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                        }
                    }
                }

                if (needsReverify) {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.errorContainer
                    ) {
                        Text(
                            text = stringResource(R.string.trusted_devices_detail_reverify_warning),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }

                DetailRow(
                    label = stringResource(R.string.trusted_devices_detail_local_label),
                    value = peer.localLabel.ifBlank { stringResource(R.string.trusted_devices_detail_local_label_empty) }
                )
                DetailRow(
                    label = stringResource(R.string.trusted_devices_detail_peer_name),
                    value = peer.displayName
                )
                DetailRow(
                    label = stringResource(R.string.trusted_devices_detail_device_id),
                    value = peer.peerDeviceId,
                    monospace = true
                )
                DetailRow(
                    label = stringResource(R.string.trusted_devices_detail_fingerprint),
                    value = peer.formattedFullFingerprint,
                    monospace = true
                )
                peer.formattedPendingFullFingerprint?.let { newFp ->
                    DetailRow(
                        label = stringResource(R.string.trusted_devices_detail_new_fingerprint),
                        value = newFp,
                        monospace = true,
                        highlightError = true
                    )
                }
                DetailRow(
                    label = stringResource(R.string.trusted_devices_detail_first_trusted),
                    value = formatTimestamp(dateFormat, peer.trustedAtMillis)
                )
                DetailRow(
                    label = stringResource(R.string.trusted_devices_detail_last_connected),
                    value = formatTimestamp(dateFormat, peer.lastConnectedAtMillis)
                )

                HorizontalDivider(color = semantic.cardBorder)

                OutlinedButton(
                    onClick = onRenameClick,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("trusted_detail_rename_button"),
                    shape = MaterialTheme.shapes.medium
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Edit,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = stringResource(R.string.trusted_devices_action_rename),
                        modifier = Modifier.padding(start = 6.dp)
                    )
                }

                OutlinedButton(
                    onClick = onRevokeClick,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("trusted_detail_revoke_button"),
                    shape = MaterialTheme.shapes.medium,
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    ),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = stringResource(R.string.trusted_devices_action_revoke),
                        modifier = Modifier.padding(start = 6.dp)
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("trusted_detail_close_button")
            ) {
                Text(stringResource(R.string.trusted_devices_action_close))
            }
        }
    )
}

@Composable
private fun DetailRow(
    label: String,
    value: String,
    monospace: Boolean = false,
    highlightError: Boolean = false
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (highlightError) MaterialTheme.colorScheme.error else ShareLishTheme.semanticColors.mutedText
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
            color = if (highlightError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
        )
    }
}

private fun formatTimestamp(format: DateFormat, millis: Long): String {
    if (millis <= 0L) return "-"
    return format.format(Date(millis))
}
