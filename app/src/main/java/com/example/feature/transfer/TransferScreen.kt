package com.example.feature.transfer

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.common.ByteFormatter
import com.example.core.network.tcp.ConnectionFailureReason
import com.example.core.network.tcp.ConnectionState
import com.example.core.network.tcp.SessionRole
import com.example.core.transfer.DuplicateFilePolicy
import com.example.core.transfer.FilePickerIntents
import com.example.core.transfer.IncomingTransferOffer
import com.example.core.transfer.SelectedLocalFile
import com.example.core.transfer.TransferFileProgress
import com.example.core.transfer.TransferFileStatus
import com.example.core.transfer.TransferProgress
import com.example.core.transfer.FolderScanSummary
import com.example.core.transfer.TransferSessionState
import com.example.domain.model.FilePickerMode
import com.example.domain.model.StorageFolderOption
import com.example.domain.model.TransferDirection
import com.example.ui.components.FolderSelectionCard
import com.example.ui.theme.ShareLishTheme

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransferScreen(
    uiState: TransferUiState,
    onBack: () -> Unit,
    onApproveIncomingConnection: (String) -> Unit,
    onRejectIncomingConnection: (String) -> Unit,
    onConfirmVerificationCode: (String) -> Unit = onApproveIncomingConnection,
    onRejectVerificationCode: (String) -> Unit = onRejectIncomingConnection,
    onUrisPicked: (List<android.net.Uri>) -> Unit,
    onRemoveSelectedFile: (String) -> Unit,
    onClearSelectedFiles: () -> Unit,
    onStartSendingFiles: () -> Unit,
    onSelectDuplicatePolicy: (DuplicateFilePolicy) -> Unit,
    onApproveIncomingTransfer: (String) -> Unit,
    onRejectIncomingTransfer: (String) -> Unit,
    onCancelTransfer: () -> Unit,
    onResetTransferState: () -> Unit,
    onCancelOrDisconnect: () -> Unit,
    onReturnHome: () -> Unit,
    folderSummary: FolderScanSummary? = null,
    isScanningFolder: Boolean = false,
    folderErrorMessage: String? = null,
    folderStatusMessage: String? = null,
    onFolderTreeUriPicked: (android.net.Uri) -> Unit = {},
    onEnqueueFolder: () -> Unit = {},
    onClearFolder: () -> Unit = {},
    onOpenQueue: () -> Unit = {},
    filePickerMode: FilePickerMode = FilePickerMode.SYSTEM_DOCUMENT_PICKER,
    storageLocationLabel: String = StorageFolderOption.DOWNLOADS.relativeDisplayPath,
    modifier: Modifier = Modifier
) {
    val semantic = ShareLishTheme.semanticColors
    val connectionState = uiState.connectionState
    val transferState = uiState.transferState
    val chooserTitle = stringResource(R.string.transfer_picker_chooser_title)

    // Zero-permission Android Storage Access Framework picker accepting ALL file formats (*/*).
    val safMultiPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            onUrisPicked(uris)
        }
    }

    // Optional Android app chooser allowing users to select an installed file explorer app.
    val fileChooserLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { activityResult ->
        if (activityResult.resultCode == android.app.Activity.RESULT_OK) {
            val uris = FilePickerIntents.extractUrisFromResult(activityResult.data)
            if (uris.isNotEmpty()) {
                onUrisPicked(uris)
            }
        }
    }

    val launchFilePicker: () -> Unit = {
        if (filePickerMode == FilePickerMode.APP_CHOOSER) {
            try {
                fileChooserLauncher.launch(
                    FilePickerIntents.buildFileExplorerChooserIntent(chooserTitle)
                )
            } catch (_: android.content.ActivityNotFoundException) {
                safMultiPicker.launch(arrayOf("*/*"))
            } catch (_: SecurityException) {
                safMultiPicker.launch(arrayOf("*/*"))
            }
        } else {
            safMultiPicker.launch(arrayOf("*/*"))
        }
    }

    val context = androidx.compose.ui.platform.LocalContext.current
    val pendingNotificationAction = androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf<(() -> Unit)?>(null)
    }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Continue transfer even if POST_NOTIFICATIONS is denied (system permits FGS execution).
        val action = pendingNotificationAction.value
        pendingNotificationAction.value = null
        action?.invoke()
    }
    val runWithOptionalNotificationPermission: (() -> Unit) -> Unit = { action ->
        val permission = com.example.core.security.PermissionPolicy.optionalNotificationPermission()
        val alreadyGranted = permission == null ||
            androidx.core.content.ContextCompat.checkSelfPermission(
                context,
                permission
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (alreadyGranted) {
            action()
        } else {
            pendingNotificationAction.value = action
            notificationPermissionLauncher.launch(permission)
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                ),
                title = {
                    Text(
                        text = stringResource(R.string.transfer_title),
                        style = MaterialTheme.typography.titleLarge
                    )
                },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("transfer_back_button")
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
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 14.dp),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 540.dp)
                    .fillMaxWidth()
                    .testTag("transfer_screen"),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                val isHandshakeInProgress = connectionState is ConnectionState.Connecting ||
                    connectionState is ConnectionState.SecuringTls ||
                    connectionState is ConnectionState.AwaitingApproval ||
                    connectionState is ConnectionState.AwaitingCodeVerification
                val showTerminalTransfer = !isHandshakeInProgress &&
                    shouldShowTerminalTransfer(transferState, connectionState)

                when {
                    // 0. Active connection handshake/SAS verification MUST always stay visible
                    // so a previous peer's terminal transfer card can never mask a new peer.
                    isHandshakeInProgress -> {
                        ConnectionFallbackSection(
                            state = connectionState,
                            onApproveIncoming = onApproveIncomingConnection,
                            onRejectIncoming = onRejectIncomingConnection,
                            onConfirmVerificationCode = onConfirmVerificationCode,
                            onRejectVerificationCode = onRejectVerificationCode,
                            onCancelOrDisconnect = onCancelOrDisconnect
                        )
                    }

                    // 1. Live active / matching terminal file transfer states take priority
                    transferState is TransferSessionState.PreparingManifest -> {
                        LoadingStatusBlock(
                            title = stringResource(R.string.transfer_manifest_preparing),
                            description = "${transferState.fileCount} file • ${ByteFormatter.format(transferState.totalBytes)}"
                        )
                    }

                    uiState.incomingOffer != null -> {
                        IncomingManifestApprovalCard(
                            offer = uiState.incomingOffer,
                            selectedPolicy = uiState.selectedDuplicatePolicy,
                            onSelectPolicy = onSelectDuplicatePolicy,
                            onApprove = {
                                val id = uiState.incomingOffer.manifest.transferId
                                runWithOptionalNotificationPermission { onApproveIncomingTransfer(id) }
                            },
                            onReject = { onRejectIncomingTransfer(uiState.incomingOffer.manifest.transferId) }
                        )
                    }

                    transferState is TransferSessionState.AwaitingManifestApproval && !transferState.isIncoming -> {
                        LoadingStatusBlock(
                            title = stringResource(R.string.transfer_manifest_outgoing_title),
                            description = stringResource(
                                R.string.transfer_manifest_outgoing_desc,
                                transferState.peerName,
                                transferState.manifest.fileCount,
                                ByteFormatter.format(transferState.manifest.totalBytes)
                            )
                        )
                        OutlinedButton(
                            onClick = onCancelTransfer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("transfer_cancel_button"),
                            shape = MaterialTheme.shapes.medium,
                            contentPadding = PaddingValues(vertical = 14.dp)
                        ) {
                            Text(text = stringResource(R.string.conn_action_cancel))
                        }
                    }

                    transferState is TransferSessionState.Transferring -> {
                        ActiveTransferProgressCard(
                            progress = transferState.progress,
                            isVerifying = false,
                            onCancel = onCancelTransfer
                        )
                    }

                    transferState is TransferSessionState.Verifying -> {
                        ActiveTransferProgressCard(
                            progress = transferState.progress,
                            isVerifying = true,
                            onCancel = onCancelTransfer
                        )
                    }

                    showTerminalTransfer && transferState is TransferSessionState.Completed -> {
                        CompletedTransferCard(
                            state = transferState,
                            storageLocationLabel = storageLocationLabel,
                            canSendAgain = connectionState is ConnectionState.Connected &&
                                connectionState.session.role == SessionRole.SENDER,
                            onSendAgain = {
                                onResetTransferState()
                                launchFilePicker()
                            }
                        )
                    }

                    showTerminalTransfer && transferState is TransferSessionState.Rejected -> {
                        TerminalTransferCard(
                            icon = Icons.Rounded.Block,
                            accentColor = semantic.disconnected,
                            containerColor = semantic.disconnectedContainer,
                            title = stringResource(R.string.transfer_rejected_title),
                            message = transferState.reason,
                            showCleanupNote = false,
                            onReset = onResetTransferState
                        )
                    }

                    showTerminalTransfer && transferState is TransferSessionState.Cancelled -> {
                        TerminalTransferCard(
                            icon = Icons.Rounded.Cancel,
                            accentColor = semantic.mutedText,
                            containerColor = semantic.subtleSurface,
                            title = stringResource(R.string.transfer_cancelled_title),
                            message = "${transferState.reason} (${transferState.completedFileCount}/${transferState.totalFileCount} file selesai)",
                            showCleanupNote = true,
                            onReset = onResetTransferState
                        )
                    }

                    showTerminalTransfer && transferState is TransferSessionState.Failed -> {
                        TerminalTransferCard(
                            icon = Icons.Rounded.ErrorOutline,
                            accentColor = MaterialTheme.colorScheme.error,
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            title = stringResource(R.string.transfer_failed_title),
                            message = transferState.message,
                            showCleanupNote = true,
                            onReset = onResetTransferState
                        )
                    }

                    // 2. Otherwise show authenticated Stage 3A session & Stage 3B SAF file picker
                    connectionState is ConnectionState.Connected -> {
                        val session = connectionState.session
                        HonestSecurityBanner(
                            isTlsEncrypted = session.isTlsEncrypted,
                            tlsProtocol = session.tlsProtocol
                        )

                        if (session.role == SessionRole.SENDER) {
                            SenderFileSelectionCard(
                                peerName = session.peerDisplayName,
                                selectedFiles = uiState.selectedFiles,
                                onPickFiles = launchFilePicker,
                                onRemoveFile = onRemoveSelectedFile,
                                onClearFiles = onClearSelectedFiles,
                                onSendFiles = {
                                    runWithOptionalNotificationPermission(onStartSendingFiles)
                                }
                            )
                            FolderSelectionCard(
                                folderSummary = folderSummary,
                                isScanning = isScanningFolder,
                                errorMessage = folderErrorMessage,
                                statusMessage = folderStatusMessage,
                                onTreeUriPicked = onFolderTreeUriPicked,
                                onEnqueueFolder = {
                                    runWithOptionalNotificationPermission(onEnqueueFolder)
                                },
                                onClearFolder = onClearFolder,
                                onOpenQueue = onOpenQueue
                            )
                        } else {
                            ReceiverWaitingForManifestCard(peerName = session.peerDisplayName)
                        }

                        SessionDetailsCompactCard(
                            peerName = session.peerDisplayName,
                            role = session.role,
                            protocolVersion = session.protocolVersion,
                            fingerprint = session.sessionTokenFingerprint,
                            tlsProtocol = session.tlsProtocol,
                            peerCertFingerprintShort = session.peerCertFingerprintShort
                        )

                        Button(
                            onClick = onCancelOrDisconnect,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("transfer_disconnect_button"),
                            shape = MaterialTheme.shapes.medium,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError
                            ),
                            contentPadding = PaddingValues(vertical = 14.dp)
                        ) {
                            Text(text = stringResource(R.string.conn_action_disconnect))
                        }
                    }

                    else -> {
                        ConnectionFallbackSection(
                            state = connectionState,
                            onApproveIncoming = onApproveIncomingConnection,
                            onRejectIncoming = onRejectIncomingConnection,
                            onConfirmVerificationCode = onConfirmVerificationCode,
                            onRejectVerificationCode = onRejectVerificationCode,
                            onCancelOrDisconnect = onCancelOrDisconnect
                        )
                    }
                }

                Button(
                    onClick = onReturnHome,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("transfer_return_home_button"),
                    shape = MaterialTheme.shapes.medium,
                    contentPadding = PaddingValues(vertical = 14.dp)
                ) {
                    Text(text = stringResource(R.string.transfer_back_home))
                }
            }
        }
    }
}

@Composable
private fun HonestSecurityBanner(
    isTlsEncrypted: Boolean,
    tlsProtocol: String?
) {
    val semantic = ShareLishTheme.semanticColors
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("transfer_security_banner"),
        shape = RoundedCornerShape(12.dp),
        color = if (isTlsEncrypted) semantic.connectedContainer else MaterialTheme.colorScheme.primaryContainer
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = if (isTlsEncrypted) Icons.Rounded.VerifiedUser else Icons.Rounded.Info,
                contentDescription = stringResource(R.string.cd_security_notice_icon),
                tint = if (isTlsEncrypted) semantic.connected else MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = if (isTlsEncrypted) {
                    stringResource(R.string.tls_banner_encrypted, tlsProtocol ?: "TLS")
                } else {
                    stringResource(R.string.transfer_tls_honest_note)
                },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun SenderFileSelectionCard(
    peerName: String,
    selectedFiles: List<SelectedLocalFile>,
    onPickFiles: () -> Unit,
    onRemoveFile: (String) -> Unit,
    onClearFiles: () -> Unit,
    onSendFiles: () -> Unit
) {
    val semantic = ShareLishTheme.semanticColors
    val totalBytes = selectedFiles.sumOf { it.sizeBytes }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("transfer_sender_picker_card"),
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
                    text = if (selectedFiles.isEmpty()) {
                        peerName
                    } else {
                        stringResource(
                            R.string.transfer_selected_header,
                            selectedFiles.size,
                            ByteFormatter.format(totalBytes)
                        )
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                if (selectedFiles.isNotEmpty()) {
                    TextButton(
                        onClick = onClearFiles,
                        modifier = Modifier.testTag("transfer_clear_files_button")
                    ) {
                        Text(text = stringResource(R.string.transfer_clear_files))
                    }
                }
            }

            if (selectedFiles.isEmpty()) {
                Text(
                    text = stringResource(R.string.transfer_selected_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = semantic.mutedText
                )
            } else {
                selectedFiles.forEach { file ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("selected_file_row_${file.fileId}"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.InsertDriveFile,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = file.displayName,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${ByteFormatter.format(file.sizeBytes)} • ${file.mimeType}",
                                style = MaterialTheme.typography.labelSmall,
                                color = semantic.mutedText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        IconButton(
                            onClick = { onRemoveFile(file.fileId) },
                            modifier = Modifier.testTag("remove_file_${file.fileId}")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = stringResource(R.string.cd_remove_selected_file),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = onPickFiles,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("transfer_pick_files_button"),
                    shape = MaterialTheme.shapes.medium,
                    contentPadding = PaddingValues(vertical = 12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AttachFile,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = stringResource(
                            if (selectedFiles.isEmpty()) R.string.transfer_pick_files else R.string.transfer_add_more_files
                        ),
                        modifier = Modifier.padding(start = 6.dp)
                    )
                }

                if (selectedFiles.isNotEmpty()) {
                    Button(
                        onClick = onSendFiles,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("transfer_send_files_button"),
                        shape = MaterialTheme.shapes.medium,
                        contentPadding = PaddingValues(vertical = 12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.Send,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = stringResource(R.string.transfer_send_now, selectedFiles.size),
                            modifier = Modifier.padding(start = 6.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ReceiverWaitingForManifestCard(peerName: String) {
    val semantic = ShareLishTheme.semanticColors
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("transfer_receiver_waiting_card"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, semantic.cardBorder)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(28.dp),
                strokeWidth = 2.5.dp,
                color = MaterialTheme.colorScheme.primary
            )
            Text(
                text = stringResource(R.string.transfer_receiver_waiting_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = stringResource(R.string.transfer_receiver_waiting_desc),
                style = MaterialTheme.typography.bodySmall,
                color = semantic.mutedText,
                textAlign = TextAlign.Center
            )
            Text(
                text = peerName,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

@Composable
private fun IncomingManifestApprovalCard(
    offer: IncomingTransferOffer,
    selectedPolicy: DuplicateFilePolicy,
    onSelectPolicy: (DuplicateFilePolicy) -> Unit,
    onApprove: () -> Unit,
    onReject: () -> Unit
) {
    val semantic = ShareLishTheme.semanticColors
    val manifest = offer.manifest

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("transfer_manifest_approval_card"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.primaryContainer,
        border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = stringResource(R.string.transfer_manifest_incoming_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
            Text(
                text = stringResource(
                    R.string.transfer_manifest_incoming_desc,
                    offer.peerName,
                    manifest.fileCount,
                    ByteFormatter.format(manifest.totalBytes)
                ),
                style = MaterialTheme.typography.bodySmall,
                color = semantic.mutedText
            )

            offer.availableStorageBytes?.let { free ->
                Text(
                    text = if (offer.hasSufficientStorage) {
                        stringResource(R.string.transfer_storage_ok, ByteFormatter.format(free))
                    } else {
                        stringResource(R.string.transfer_storage_insufficient, ByteFormatter.format(free))
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = if (offer.hasSufficientStorage) semantic.connected else MaterialTheme.colorScheme.error
                )
            }

            HorizontalDivider(color = semantic.cardBorder)

            manifest.files.take(10).forEach { file ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = file.fileName,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 8.dp)
                    )
                    Text(
                        text = ByteFormatter.format(file.sizeBytes),
                        style = MaterialTheme.typography.labelSmall,
                        color = semantic.mutedText
                    )
                }
            }
            if (manifest.files.size > 10) {
                Text(
                    text = "+${manifest.files.size - 10} file lainnya",
                    style = MaterialTheme.typography.labelSmall,
                    color = semantic.mutedText
                )
            }

            Text(
                text = stringResource(R.string.transfer_dup_policy_title),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                DuplicateFilePolicy.entries.forEach { policy ->
                    FilterChip(
                        selected = selectedPolicy == policy,
                        onClick = { onSelectPolicy(policy) },
                        label = {
                            Text(
                                text = stringResource(
                                    when (policy) {
                                        DuplicateFilePolicy.AUTO_RENAME -> R.string.transfer_dup_rename
                                        DuplicateFilePolicy.SKIP -> R.string.transfer_dup_skip
                                        DuplicateFilePolicy.OVERWRITE_EXPLICIT -> R.string.transfer_dup_overwrite
                                    }
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1
                            )
                        },
                        modifier = Modifier.testTag("dup_policy_${policy.name.lowercase()}")
                    )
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
                        .testTag("transfer_manifest_reject_button"),
                    shape = MaterialTheme.shapes.medium
                ) {
                    Text(text = stringResource(R.string.conn_action_reject))
                }
                Button(
                    onClick = onApprove,
                    enabled = offer.hasSufficientStorage,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("transfer_manifest_approve_button"),
                    shape = MaterialTheme.shapes.medium
                ) {
                    Text(text = stringResource(R.string.conn_action_approve))
                }
            }
        }
    }
}

@Composable
private fun ActiveTransferProgressCard(
    progress: TransferProgress,
    isVerifying: Boolean,
    onCancel: () -> Unit
) {
    val semantic = ShareLishTheme.semanticColors

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("transfer_live_progress_card"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, semantic.cardBorder)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = stringResource(
                    when {
                        isVerifying -> R.string.transfer_progress_verifying
                        progress.direction == TransferDirection.SENT -> R.string.transfer_progress_sending
                        else -> R.string.transfer_progress_receiving
                    }
                ),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )

            Text(
                text = "${stringResource(R.string.transfer_progress_file_counter, progress.currentFileIndex + 1, progress.totalFileCount)} • ${progress.currentFileName}",
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            LinearProgressIndicator(
                progress = { progress.overallFraction },
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(50))
                    .testTag("transfer_progress_bar")
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "${ByteFormatter.format(progress.totalBytesTransferred)} / ${ByteFormatter.format(progress.totalBytes)}",
                    style = MaterialTheme.typography.labelLarge
                )
                Text(
                    text = "${progress.overallPercent}%",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(R.string.transfer_progress_speed, progress.speedMegabytesPerSecond),
                    style = MaterialTheme.typography.bodySmall,
                    color = semantic.mutedText
                )
                Text(
                    text = formatEta(progress.estimatedSecondsRemaining),
                    style = MaterialTheme.typography.bodySmall,
                    color = semantic.mutedText
                )
            }

            Text(
                text = stringResource(R.string.transfer_background_notice),
                style = MaterialTheme.typography.labelSmall,
                color = semantic.mutedText
            )

            HorizontalDivider(color = semantic.cardBorder)

            progress.files.forEach { file ->
                FileProgressItemRow(file = file)
            }

            OutlinedButton(
                onClick = onCancel,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("transfer_cancel_button"),
                shape = MaterialTheme.shapes.medium,
                contentPadding = PaddingValues(vertical = 12.dp)
            ) {
                Text(text = stringResource(R.string.conn_action_cancel))
            }
        }
    }
}

@Composable
private fun CompletedTransferCard(
    state: TransferSessionState.Completed,
    storageLocationLabel: String,
    canSendAgain: Boolean,
    onSendAgain: () -> Unit
) {
    val semantic = ShareLishTheme.semanticColors
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("transfer_completed_card"),
        shape = MaterialTheme.shapes.large,
        color = semantic.connectedContainer,
        border = BorderStroke(1.dp, semantic.connected)
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(
                imageVector = Icons.Rounded.CheckCircle,
                contentDescription = null,
                tint = semantic.connected,
                modifier = Modifier.size(44.dp)
            )
            Text(
                text = stringResource(
                    if (state.direction == TransferDirection.SENT) {
                        R.string.transfer_completed_sent_title
                    } else {
                        R.string.transfer_completed_received_title
                    }
                ),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = semantic.connected,
                textAlign = TextAlign.Center
            )
            Text(
                text = stringResource(
                    R.string.transfer_completed_summary,
                    state.files.size,
                    ByteFormatter.format(state.totalBytes),
                    state.durationMillis / 1000.0
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (state.direction == TransferDirection.RECEIVED) {
                Text(
                    text = stringResource(
                        R.string.transfer_completed_saved_location,
                        storageLocationLabel
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    color = semantic.connected,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.testTag("transfer_saved_location_label")
                )
            }

            HorizontalDivider(color = semantic.cardBorder)

            state.files.forEach { file ->
                Column(modifier = Modifier.fillMaxWidth()) {
                    FileProgressItemRow(file = file)
                    if (file.verifiedSha256.isNotBlank()) {
                        Text(
                            text = "SHA-256: ${file.verifiedSha256.take(16)}…",
                            style = MaterialTheme.typography.labelSmall,
                            color = semantic.mutedText
                        )
                    }
                }
            }

            Text(
                text = stringResource(R.string.transfer_completed_no_auto_open),
                style = MaterialTheme.typography.labelSmall,
                color = semantic.mutedText,
                textAlign = TextAlign.Center
            )

            if (canSendAgain) {
                OutlinedButton(
                    onClick = onSendAgain,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("transfer_send_again_button"),
                    shape = MaterialTheme.shapes.medium
                ) {
                    Text(text = stringResource(R.string.transfer_send_again))
                }
            }
        }
    }
}

@Composable
private fun TerminalTransferCard(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    accentColor: Color,
    containerColor: Color,
    title: String,
    message: String,
    showCleanupNote: Boolean,
    onReset: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = containerColor
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = accentColor,
                modifier = Modifier.size(40.dp)
            )
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = accentColor,
                textAlign = TextAlign.Center
            )
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )
            if (showCleanupNote) {
                Text(
                    text = stringResource(R.string.transfer_cleanup_notice),
                    style = MaterialTheme.typography.labelSmall,
                    color = ShareLishTheme.semanticColors.mutedText,
                    textAlign = TextAlign.Center
                )
            }
            OutlinedButton(
                onClick = onReset,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.testTag("transfer_reset_button")
            ) {
                Text(text = stringResource(R.string.receiver_action_retry))
            }
        }
    }
}

@Composable
private fun FileProgressItemRow(file: TransferFileProgress) {
    val semantic = ShareLishTheme.semanticColors
    val (statusRes, statusColor) = when (file.status) {
        TransferFileStatus.PENDING -> R.string.transfer_file_status_pending to semantic.mutedText
        TransferFileStatus.TRANSFERRING -> R.string.transfer_file_status_active to MaterialTheme.colorScheme.primary
        TransferFileStatus.VERIFYING -> R.string.transfer_file_status_verifying to MaterialTheme.colorScheme.primary
        TransferFileStatus.VERIFIED_COMPLETED -> R.string.transfer_file_status_verified to semantic.connected
        TransferFileStatus.SKIPPED -> R.string.transfer_file_status_skipped to semantic.mutedText
        TransferFileStatus.FAILED -> R.string.transfer_file_status_failed to MaterialTheme.colorScheme.error
        TransferFileStatus.CANCELLED -> R.string.transfer_file_status_cancelled to semantic.mutedText
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = file.savedDisplayName,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .padding(end = 8.dp)
        )
        Text(
            text = stringResource(statusRes),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = statusColor
        )
    }
}

@Composable
private fun LoadingStatusBlock(title: String, description: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(38.dp),
            strokeWidth = 3.dp,
            color = MaterialTheme.colorScheme.primary
        )
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
        Text(
            text = description,
            style = MaterialTheme.typography.bodyMedium,
            color = ShareLishTheme.semanticColors.mutedText,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun SessionDetailsCompactCard(
    peerName: String,
    role: SessionRole,
    protocolVersion: Int,
    fingerprint: String,
    tlsProtocol: String? = null,
    peerCertFingerprintShort: String? = null
) {
    val semantic = ShareLishTheme.semanticColors
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("transfer_session_details_card"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, semantic.cardBorder)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SessionMetaRow(label = stringResource(R.string.conn_meta_peer), value = peerName)
            SessionMetaRow(
                label = stringResource(R.string.conn_meta_role),
                value = stringResource(
                    if (role == SessionRole.SENDER) R.string.conn_meta_role_sender else R.string.conn_meta_role_receiver
                )
            )
            SessionMetaRow(label = stringResource(R.string.conn_meta_protocol), value = "v$protocolVersion")
            if (tlsProtocol != null) {
                SessionMetaRow(label = stringResource(R.string.tls_meta_protocol), value = tlsProtocol)
            }
            if (peerCertFingerprintShort != null) {
                SessionMetaRow(label = stringResource(R.string.tls_meta_cert_fp), value = peerCertFingerprintShort)
            }
            SessionMetaRow(label = stringResource(R.string.conn_meta_fingerprint), value = fingerprint)
        }
    }
}

@Composable
private fun ConnectionFallbackSection(
    state: ConnectionState,
    onApproveIncoming: (String) -> Unit,
    onRejectIncoming: (String) -> Unit,
    onConfirmVerificationCode: (String) -> Unit,
    onRejectVerificationCode: (String) -> Unit,
    onCancelOrDisconnect: () -> Unit
) {
    val semantic = ShareLishTheme.semanticColors
    if (state is ConnectionState.AwaitingCodeVerification) {
        VerificationCodeApprovalCard(
            state = state,
            onConfirm = { onConfirmVerificationCode(state.sessionId) },
            onReject = { onRejectVerificationCode(state.sessionId) }
        )
        return
    }

    val (icon, accent, container, title, desc, loading) = when (state) {
        is ConnectionState.Idle -> FallbackVisual(
            Icons.Rounded.SwapHoriz, MaterialTheme.colorScheme.primary,
            MaterialTheme.colorScheme.primaryContainer,
            stringResource(R.string.conn_state_idle),
            stringResource(R.string.transfer_selected_empty), false
        )
        is ConnectionState.Connecting -> FallbackVisual(
            Icons.Rounded.SwapHoriz, MaterialTheme.colorScheme.primary,
            MaterialTheme.colorScheme.primaryContainer,
            stringResource(R.string.conn_state_connecting),
            stringResource(R.string.conn_connecting_desc, state.peerName), true
        )
        is ConnectionState.SecuringTls -> FallbackVisual(
            Icons.Rounded.VerifiedUser, MaterialTheme.colorScheme.primary,
            MaterialTheme.colorScheme.primaryContainer,
            stringResource(R.string.tls_state_securing),
            stringResource(R.string.tls_state_securing_desc, state.peerName), true
        )
        is ConnectionState.AwaitingApproval -> FallbackVisual(
            Icons.Rounded.SwapHoriz, MaterialTheme.colorScheme.primary,
            MaterialTheme.colorScheme.primaryContainer,
            stringResource(
                if (state.isIncoming) R.string.conn_state_awaiting_approval_receiver
                else R.string.conn_state_awaiting_approval_sender
            ),
            stringResource(
                if (state.isIncoming) R.string.conn_awaiting_receiver_desc
                else R.string.conn_awaiting_sender_desc,
                state.peerName
            ),
            !state.isIncoming
        )
        is ConnectionState.AwaitingCodeVerification -> return
        is ConnectionState.Rejected -> FallbackVisual(
            Icons.Rounded.Block, semantic.disconnected, semantic.disconnectedContainer,
            stringResource(R.string.conn_state_rejected),
            stringResource(R.string.conn_rejected_desc, state.peerName, state.reason), false
        )
        is ConnectionState.Failed -> FallbackVisual(
            Icons.Rounded.ErrorOutline, MaterialTheme.colorScheme.error,
            MaterialTheme.colorScheme.errorContainer,
            stringResource(R.string.conn_state_failed),
            stringResource(R.string.conn_failed_desc, state.peerName, stringResource(failureReasonStringRes(state.reason))),
            false
        )
        is ConnectionState.Disconnected -> FallbackVisual(
            Icons.Rounded.LinkOff, semantic.mutedText, semantic.subtleSurface,
            stringResource(R.string.conn_state_disconnected),
            stringResource(R.string.conn_disconnected_desc, state.peerName, state.reason), false
        )
        is ConnectionState.Cancelled -> FallbackVisual(
            Icons.Rounded.Cancel, semantic.mutedText, semantic.subtleSurface,
            stringResource(R.string.conn_state_cancelled),
            stringResource(R.string.conn_cancelled_desc, state.peerName), false
        )
        is ConnectionState.Connected -> return
    }

    Surface(shape = CircleShape, color = container) {
        Box(modifier = Modifier.padding(22.dp), contentAlignment = Alignment.Center) {
            if (loading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(38.dp),
                    strokeWidth = 3.dp,
                    color = accent
                )
            } else {
                Icon(
                    imageVector = icon,
                    contentDescription = stringResource(R.string.cd_connection_status_icon),
                    tint = accent,
                    modifier = Modifier.size(40.dp)
                )
            }
        }
    }

    Text(
        text = title,
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.Bold,
        color = accent,
        textAlign = TextAlign.Center,
        modifier = Modifier.testTag("transfer_status_title")
    )
    Text(
        text = desc,
        style = MaterialTheme.typography.bodyMedium,
        color = semantic.mutedText,
        textAlign = TextAlign.Center
    )

    if (state is ConnectionState.AwaitingApproval && state.isIncoming) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            OutlinedButton(
                onClick = { onRejectIncoming(state.sessionId) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("transfer_reject_button"),
                shape = MaterialTheme.shapes.medium,
                contentPadding = PaddingValues(vertical = 14.dp)
            ) {
                Text(text = stringResource(R.string.conn_action_reject))
            }
            Button(
                onClick = { onApproveIncoming(state.sessionId) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("transfer_approve_button"),
                shape = MaterialTheme.shapes.medium,
                contentPadding = PaddingValues(vertical = 14.dp)
            ) {
                Text(text = stringResource(R.string.conn_action_approve))
            }
        }
    } else if (state is ConnectionState.Connecting ||
        state is ConnectionState.SecuringTls ||
        state is ConnectionState.AwaitingApproval
    ) {
        OutlinedButton(
            onClick = onCancelOrDisconnect,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("transfer_cancel_button"),
            shape = MaterialTheme.shapes.medium,
            contentPadding = PaddingValues(vertical = 14.dp)
        ) {
            Text(text = stringResource(R.string.conn_action_cancel))
        }
    }
}

@Composable
private fun VerificationCodeApprovalCard(
    state: ConnectionState.AwaitingCodeVerification,
    onConfirm: () -> Unit,
    onReject: () -> Unit
) {
    val semantic = ShareLishTheme.semanticColors
    val borderColor = if (state.isFingerprintChanged) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.primary
    }
    val containerColor = if (state.isFingerprintChanged) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.primaryContainer
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("transfer_code_verification_card"),
        shape = MaterialTheme.shapes.large,
        color = containerColor,
        border = BorderStroke(1.5.dp, borderColor)
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.VerifiedUser,
                contentDescription = stringResource(R.string.cd_security_notice_icon),
                tint = if (state.isFingerprintChanged) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(36.dp)
            )
            Text(
                text = stringResource(
                    if (state.isFingerprintChanged) R.string.receiver_incoming_fingerprint_changed_title
                    else R.string.tls_state_awaiting_code
                ),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = if (state.isFingerprintChanged) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onPrimaryContainer,
                textAlign = TextAlign.Center,
                modifier = Modifier.testTag("transfer_status_title")
            )
            Text(
                text = stringResource(R.string.tls_state_awaiting_code_desc, state.peerName),
                style = MaterialTheme.typography.bodySmall,
                color = semantic.mutedText,
                textAlign = TextAlign.Center
            )
            if (state.isFingerprintChanged) {
                Text(
                    text = stringResource(R.string.tls_fingerprint_changed_warning),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center
                )
            }
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("transfer_verification_code_box"),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surface
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = stringResource(R.string.tls_code_label),
                        style = MaterialTheme.typography.labelSmall,
                        color = semantic.mutedText
                    )
                    Text(
                        text = state.verificationCode,
                        style = MaterialTheme.typography.headlineLarge,
                        fontWeight = FontWeight.ExtraBold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.testTag("transfer_verification_code_text")
                    )
                    Text(
                        text = "${stringResource(R.string.tls_meta_protocol)}: ${state.tlsProtocol}",
                        style = MaterialTheme.typography.labelSmall,
                        color = semantic.connected
                    )
                    if (state.isFingerprintChanged && state.previousCertFingerprintShort != null) {
                        Text(
                            text = "${stringResource(R.string.tls_cert_fp_old_label)}: ${state.previousCertFingerprintShort}",
                            style = MaterialTheme.typography.labelSmall,
                            color = semantic.mutedText,
                            textAlign = TextAlign.Center
                        )
                        Text(
                            text = "${stringResource(R.string.tls_cert_fp_new_label)}: ${state.peerCertFingerprintShort}",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.error,
                            textAlign = TextAlign.Center
                        )
                    } else {
                        Text(
                            text = "${stringResource(R.string.tls_cert_fingerprint_label)}: ${state.peerCertFingerprintShort}",
                            style = MaterialTheme.typography.labelSmall,
                            color = semantic.mutedText,
                            textAlign = TextAlign.Center
                        )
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
                        .testTag("transfer_code_reject_button"),
                    shape = MaterialTheme.shapes.medium,
                    contentPadding = PaddingValues(vertical = 12.dp)
                ) {
                    Text(text = stringResource(R.string.tls_action_code_mismatch))
                }
                Button(
                    onClick = onConfirm,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("transfer_code_confirm_button"),
                    shape = MaterialTheme.shapes.medium,
                    contentPadding = PaddingValues(vertical = 12.dp)
                ) {
                    Text(text = stringResource(R.string.tls_action_code_match))
                }
            }
        }
    }
}

private data class FallbackVisual(
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val accent: Color,
    val container: Color,
    val title: String,
    val desc: String,
    val loading: Boolean
)

@Composable
private fun formatEta(seconds: Long?): String {
    return when {
        seconds == null -> stringResource(R.string.transfer_progress_eta_calc)
        seconds < 60 -> stringResource(R.string.transfer_progress_eta_sec, seconds)
        else -> stringResource(R.string.transfer_progress_eta_min, seconds / 60, seconds % 60)
    }
}

private fun failureReasonStringRes(reason: ConnectionFailureReason): Int = when (reason) {
    ConnectionFailureReason.CONNECTION_REFUSED -> R.string.conn_failure_refused
    ConnectionFailureReason.TIMEOUT -> R.string.conn_failure_timeout
    ConnectionFailureReason.HOST_UNREACHABLE -> R.string.conn_failure_unreachable
    ConnectionFailureReason.PROTOCOL_INCOMPATIBLE -> R.string.conn_failure_protocol
    ConnectionFailureReason.AUTH_FAILED -> R.string.conn_failure_auth
    ConnectionFailureReason.DUPLICATE_SESSION -> R.string.conn_failure_duplicate
    ConnectionFailureReason.RATE_LIMITED -> R.string.conn_failure_rate_limited
    ConnectionFailureReason.SERVER_FULL -> R.string.conn_failure_server_full
    ConnectionFailureReason.SERVER_BIND_FAILED -> R.string.conn_failure_bind
    ConnectionFailureReason.NETWORK_UNAVAILABLE -> R.string.conn_failure_network
    ConnectionFailureReason.IO_ERROR -> R.string.conn_failure_io
    ConnectionFailureReason.TLS_HANDSHAKE_FAILED -> R.string.conn_failure_tls_handshake
    ConnectionFailureReason.CERTIFICATE_INVALID -> R.string.conn_failure_cert_invalid
    ConnectionFailureReason.CERTIFICATE_EXPIRED -> R.string.conn_failure_cert_expired
    ConnectionFailureReason.UNTRUSTED_PEER -> R.string.conn_failure_untrusted_peer
    ConnectionFailureReason.FINGERPRINT_CHANGED -> R.string.conn_failure_fingerprint_changed
    ConnectionFailureReason.VERIFICATION_REJECTED -> R.string.conn_failure_verification_rejected
    ConnectionFailureReason.SESSION_REPLAY -> R.string.conn_failure_session_replay
}

private fun shouldShowTerminalTransfer(
    transferState: TransferSessionState,
    connectionState: ConnectionState
): Boolean {
    val tPeer = when (transferState) {
        is TransferSessionState.Completed -> transferState.peerName
        is TransferSessionState.Rejected -> transferState.peerName
        is TransferSessionState.Cancelled -> transferState.peerName
        is TransferSessionState.Failed -> transferState.peerName
        else -> return false
    }
    if (tPeer.isBlank()) return true
    val cPeer = when (connectionState) {
        is ConnectionState.Connecting -> connectionState.peerName
        is ConnectionState.SecuringTls -> connectionState.peerName
        is ConnectionState.AwaitingApproval -> connectionState.peerName
        is ConnectionState.AwaitingCodeVerification -> connectionState.peerName
        is ConnectionState.Connected -> connectionState.session.peerDisplayName
        is ConnectionState.Rejected -> connectionState.peerName
        is ConnectionState.Failed -> connectionState.peerName
        is ConnectionState.Disconnected -> connectionState.peerName
        is ConnectionState.Cancelled -> connectionState.peerName
        ConnectionState.Idle -> return true
    }
    return tPeer == cPeer
}

@Composable
private fun SessionMetaRow(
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
