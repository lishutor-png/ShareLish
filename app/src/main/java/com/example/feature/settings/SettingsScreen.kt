package com.example.feature.settings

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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BrightnessAuto
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Security
import android.content.Intent
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.core.diagnostics.ShareLishDiagnostics
import kotlinx.coroutines.launch
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.BuildConfig
import com.example.R
import com.example.core.common.AppError
import com.example.domain.model.FilePickerMode
import com.example.domain.model.StorageFolderOption
import com.example.domain.model.ThemeMode
import com.example.domain.usecase.DeviceNameValidator
import com.example.ui.components.ShareLishLogoMark
import com.example.ui.theme.ShareLishTheme

@Composable
fun SettingsScreen(
    uiState: SettingsUiState,
    onEditNameClick: () -> Unit,
    onDismissNameDialog: () -> Unit,
    onDraftNameChanged: (String) -> Unit,
    onSaveDeviceName: () -> Unit,
    onResetDeviceName: () -> Unit,
    onSelectThemeMode: (ThemeMode) -> Unit,
    onSelectStorageFolder: (StorageFolderOption) -> Unit,
    onFeedbackShown: () -> Unit,
    onOpenTrustedDevices: () -> Unit = {},
    onSelectFilePickerMode: (FilePickerMode) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    val diagnosticCount by ShareLishDiagnostics.eventCount.collectAsStateWithLifecycle()
    val hasSavedCrash by ShareLishDiagnostics.hasSavedCrash.collectAsStateWithLifecycle()
    val semantic = ShareLishTheme.semanticColors

    LaunchedEffect(uiState.feedback) {
        val message = when (uiState.feedback) {
            SettingsFeedback.NameSaved -> context.getString(R.string.settings_device_name_saved)
            SettingsFeedback.NameReset -> context.getString(R.string.settings_device_name_reset)
            SettingsFeedback.SaveFailed -> context.getString(R.string.error_settings_save_failed)
            null -> null
        }
        if (message != null) {
            snackbarHostState.showSnackbar(message)
            onFeedbackShown()
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = Color.Transparent,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) }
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
                    .testTag("settings_screen_list"),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp)
            ) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = stringResource(R.string.settings_title),
                            style = MaterialTheme.typography.headlineMedium,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Text(
                            text = stringResource(R.string.settings_subtitle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = semantic.mutedText
                        )
                    }
                }

                // Device Identity Section
                item {
                    SettingsSectionCard(title = stringResource(R.string.settings_device_section)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(46.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primaryContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.PhoneAndroid,
                                    contentDescription = stringResource(R.string.cd_device_icon),
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = uiState.deviceIdentity.displayName.ifBlank { "Perangkat Android" },
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.testTag("settings_current_device_name")
                                )
                                Text(
                                    text = stringResource(
                                        R.string.settings_device_model_info,
                                        uiState.deviceIdentity.defaultModelName.ifBlank { "Android" }
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = semantic.mutedText
                                )
                            }
                        }

                        Text(
                            text = stringResource(R.string.settings_device_name_helper),
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.mutedText
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                onClick = onEditNameClick,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("settings_edit_device_name_button"),
                                shape = MaterialTheme.shapes.medium
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Edit,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = stringResource(R.string.settings_action_edit_name),
                                    modifier = Modifier.padding(start = 6.dp)
                                )
                            }

                            if (uiState.deviceIdentity.isCustomName) {
                                OutlinedButton(
                                    onClick = onResetDeviceName,
                                    modifier = Modifier.testTag("settings_reset_device_name_button"),
                                    shape = MaterialTheme.shapes.medium
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.RestartAlt,
                                        contentDescription = stringResource(R.string.settings_action_reset_name),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                // Trusted Devices Registry Entry (Stage 4D)
                item {
                    SettingsSectionCard(title = stringResource(R.string.trusted_devices_entry_title)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.small)
                                .clickable(onClick = onOpenTrustedDevices)
                                .padding(vertical = 4.dp)
                                .testTag("settings_open_trusted_devices_button"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                                    .background(semantic.connectedContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.VerifiedUser,
                                    contentDescription = stringResource(R.string.cd_trusted_device_icon),
                                    tint = semantic.connected,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.trusted_devices_entry_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = stringResource(R.string.trusted_devices_entry_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = semantic.mutedText
                                )
                            }
                            OutlinedButton(
                                onClick = onOpenTrustedDevices,
                                shape = MaterialTheme.shapes.medium,
                                modifier = Modifier.testTag("settings_trusted_devices_manage_button")
                            ) {
                                Text(text = stringResource(R.string.trusted_devices_entry_action))
                            }
                        }
                    }
                }

                // Theme Mode Section
                item {
                    SettingsSectionCard(title = stringResource(R.string.settings_theme_section)) {
                        ThemeOptionRow(
                            title = stringResource(R.string.settings_theme_system),
                            subtitle = stringResource(R.string.settings_theme_system_desc),
                            icon = Icons.Rounded.BrightnessAuto,
                            selected = uiState.themeMode == ThemeMode.SYSTEM,
                            onClick = { onSelectThemeMode(ThemeMode.SYSTEM) },
                            tag = "settings_theme_system"
                        )
                        HorizontalDivider(color = semantic.cardBorder)
                        ThemeOptionRow(
                            title = stringResource(R.string.settings_theme_light),
                            subtitle = stringResource(R.string.settings_theme_light_desc),
                            icon = Icons.Rounded.LightMode,
                            selected = uiState.themeMode == ThemeMode.LIGHT,
                            onClick = { onSelectThemeMode(ThemeMode.LIGHT) },
                            tag = "settings_theme_light"
                        )
                        HorizontalDivider(color = semantic.cardBorder)
                        ThemeOptionRow(
                            title = stringResource(R.string.settings_theme_dark),
                            subtitle = stringResource(R.string.settings_theme_dark_desc),
                            icon = Icons.Rounded.DarkMode,
                            selected = uiState.themeMode == ThemeMode.DARK,
                            onClick = { onSelectThemeMode(ThemeMode.DARK) },
                            tag = "settings_theme_dark"
                        )
                    }
                }

                // Storage Folder Section
                item {
                    SettingsSectionCard(title = stringResource(R.string.settings_storage_section)) {
                        Text(
                            text = stringResource(R.string.settings_storage_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.mutedText
                        )
                        StorageFolderOption.entries.forEachIndexed { index, option ->
                            if (index > 0) {
                                HorizontalDivider(color = semantic.cardBorder)
                            }
                            StorageOptionRow(
                                option = option,
                                selected = uiState.storageFolder == option,
                                onClick = { onSelectStorageFolder(option) }
                            )
                        }
                    }
                }

                // File Picker Behavior Section
                item {
                    SettingsSectionCard(title = stringResource(R.string.settings_file_picker_section)) {
                        Text(
                            text = stringResource(R.string.settings_file_picker_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.mutedText
                        )
                        FilePickerOptionRow(
                            mode = FilePickerMode.SYSTEM_DOCUMENT_PICKER,
                            title = stringResource(R.string.settings_file_picker_saf_title),
                            subtitle = stringResource(R.string.settings_file_picker_saf_desc),
                            selected = uiState.filePickerMode == FilePickerMode.SYSTEM_DOCUMENT_PICKER,
                            onClick = { onSelectFilePickerMode(FilePickerMode.SYSTEM_DOCUMENT_PICKER) }
                        )
                        HorizontalDivider(color = semantic.cardBorder)
                        FilePickerOptionRow(
                            mode = FilePickerMode.APP_CHOOSER,
                            title = stringResource(R.string.settings_file_picker_chooser_title),
                            subtitle = stringResource(R.string.settings_file_picker_chooser_desc),
                            selected = uiState.filePickerMode == FilePickerMode.APP_CHOOSER,
                            onClick = { onSelectFilePickerMode(FilePickerMode.APP_CHOOSER) }
                        )
                    }
                }

                // Permissions Strategy Section
                item {
                    SettingsSectionCard(title = stringResource(R.string.settings_permissions_section)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Security,
                                contentDescription = null,
                                tint = semantic.connected,
                                modifier = Modifier.size(20.dp)
                            )
                            Text(
                                text = stringResource(R.string.settings_permissions_summary),
                                style = MaterialTheme.typography.bodySmall,
                                color = semantic.mutedText
                            )
                        }
                        HorizontalDivider(color = semantic.cardBorder)
                        PermissionInfoRow(
                            name = "INTERNET",
                            description = stringResource(R.string.settings_perm_internet_desc),
                            badge = stringResource(R.string.settings_perm_status_install),
                            isFuture = false
                        )
                        PermissionInfoRow(
                            name = "ACCESS_NETWORK_STATE",
                            description = stringResource(R.string.settings_perm_network_state_desc),
                            badge = stringResource(R.string.settings_perm_status_install),
                            isFuture = false
                        )
                        PermissionInfoRow(
                            name = "ACCESS_WIFI_STATE",
                            description = stringResource(R.string.settings_perm_wifi_state_desc),
                            badge = stringResource(R.string.settings_perm_status_install),
                            isFuture = false
                        )
                        PermissionInfoRow(
                            name = "CHANGE_WIFI_MULTICAST_STATE",
                            description = stringResource(R.string.settings_perm_multicast_desc),
                            badge = stringResource(R.string.settings_perm_status_install),
                            isFuture = false
                        )
                        PermissionInfoRow(
                            name = "NEARBY_WIFI_DEVICES",
                            description = stringResource(R.string.settings_perm_nearby_desc),
                            badge = stringResource(R.string.settings_perm_status_future),
                            isFuture = true
                        )
                    }
                }

                // About Card
                item {
                    SettingsSectionCard(title = stringResource(R.string.settings_about_section)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            ShareLishLogoMark(size = 44.dp)
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.app_name),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = stringResource(R.string.app_tagline),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = stringResource(R.string.settings_version_label, BuildConfig.VERSION_NAME),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = semantic.mutedText
                                )
                            }
                        }
                        Text(
                            text = stringResource(R.string.settings_about_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.mutedText
                        )
                    }
                }

                // Debug-only Diagnostics Export (Stage 5A - completely hidden in release builds)
                if (BuildConfig.DEBUG) {
                    item {
                        SettingsSectionCard(title = stringResource(R.string.settings_diagnostics_title)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.BugReport,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp)
                                )
                                Text(
                                    text = stringResource(R.string.settings_diagnostics_count, diagnosticCount),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.testTag("settings_diagnostics_count")
                                )
                            }
                            Text(
                                text = stringResource(R.string.settings_diagnostics_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = semantic.mutedText
                            )
                            if (hasSavedCrash) {
                                Text(
                                    text = stringResource(R.string.settings_diagnostics_saved_crash),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.testTag("settings_diagnostics_saved_crash_banner")
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Button(
                                    onClick = {
                                        val report = ShareLishDiagnostics.exportReport()
                                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                            type = "text/plain"
                                            putExtra(Intent.EXTRA_SUBJECT, "ShareLish Diagnostic Report")
                                            putExtra(Intent.EXTRA_TEXT, report)
                                        }
                                        val chooser = Intent.createChooser(
                                            shareIntent,
                                            context.getString(R.string.settings_diagnostics_share_title)
                                        )
                                        runCatching {
                                            context.startActivity(chooser)
                                        }.onFailure {
                                            coroutineScope.launch {
                                                snackbarHostState.showSnackbar(
                                                    context.getString(R.string.settings_diagnostics_share_unavailable)
                                                )
                                            }
                                        }
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("settings_diagnostics_export_button"),
                                    shape = MaterialTheme.shapes.medium
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Share,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Text(
                                        text = stringResource(R.string.settings_diagnostics_export),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(start = 6.dp)
                                    )
                                }
                                OutlinedButton(
                                    onClick = {
                                        ShareLishDiagnostics.clear()
                                        coroutineScope.launch {
                                            snackbarHostState.showSnackbar(
                                                context.getString(R.string.settings_diagnostics_cleared)
                                            )
                                        }
                                    },
                                    enabled = diagnosticCount > 0 || hasSavedCrash,
                                    modifier = Modifier.testTag("settings_diagnostics_clear_button"),
                                    shape = MaterialTheme.shapes.medium
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.DeleteOutline,
                                        contentDescription = stringResource(R.string.settings_diagnostics_clear),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                item {
                    Spacer(modifier = Modifier.height(8.dp))
                }
            }
        }
    }

    if (uiState.isNameDialogOpen) {
        val errorText = when (val error = uiState.nameValidationError) {
            AppError.DeviceNameEmpty -> stringResource(R.string.error_device_name_empty)
            is AppError.DeviceNameTooLong -> stringResource(R.string.error_device_name_too_long, error.maxLength)
            AppError.DeviceNameInvalidCharacters -> stringResource(R.string.error_device_name_invalid_chars)
            is AppError.StorageWriteFailed -> stringResource(R.string.error_settings_save_failed)
            null -> null
        }

        AlertDialog(
            onDismissRequest = onDismissNameDialog,
            title = {
                Text(text = stringResource(R.string.settings_device_name_dialog_title))
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = uiState.draftDeviceName,
                        onValueChange = onDraftNameChanged,
                        singleLine = true,
                        label = { Text(stringResource(R.string.settings_device_name_label)) },
                        placeholder = { Text(stringResource(R.string.settings_device_name_placeholder)) },
                        isError = errorText != null,
                        supportingText = {
                            if (errorText != null) {
                                Text(text = errorText)
                            } else {
                                Text(
                                    text = "${uiState.draftDeviceName.trim().length}/${DeviceNameValidator.DEFAULT_MAX_LENGTH}"
                                )
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("settings_device_name_input")
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = onSaveDeviceName,
                    enabled = !uiState.isSaving && errorText == null && uiState.draftDeviceName.isNotBlank(),
                    modifier = Modifier.testTag("settings_device_name_save_button")
                ) {
                    Text(text = stringResource(R.string.settings_action_save))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = onDismissNameDialog,
                    modifier = Modifier.testTag("settings_device_name_cancel_button")
                ) {
                    Text(text = stringResource(R.string.settings_action_cancel))
                }
            }
        )
    }
}

@Composable
private fun SettingsSectionCard(
    title: String,
    content: @Composable () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, ShareLishTheme.semanticColors.cardBorder)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary
            )
            content()
        }
    }
}

@Composable
private fun ThemeOptionRow(
    title: String,
    subtitle: String,
    icon: ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    tag: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp)
            .testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (selected) MaterialTheme.colorScheme.primary else ShareLishTheme.semanticColors.mutedText,
            modifier = Modifier.size(22.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = ShareLishTheme.semanticColors.mutedText
            )
        }
        RadioButton(selected = selected, onClick = onClick)
    }
}

@Composable
private fun StorageOptionRow(
    option: StorageFolderOption,
    selected: Boolean,
    onClick: () -> Unit
) {
    val titleRes = when (option) {
        StorageFolderOption.DOWNLOADS -> R.string.storage_downloads_title
        StorageFolderOption.DOCUMENTS -> R.string.storage_documents_title
        StorageFolderOption.APP_SPECIFIC -> R.string.storage_app_title
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp)
            .testTag("settings_storage_${option.storageKey}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            imageVector = Icons.Rounded.Folder,
            contentDescription = null,
            tint = if (selected) MaterialTheme.colorScheme.primary else ShareLishTheme.semanticColors.mutedText,
            modifier = Modifier.size(22.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(titleRes),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = option.relativeDisplayPath,
                style = MaterialTheme.typography.bodySmall,
                color = ShareLishTheme.semanticColors.mutedText
            )
        }
        RadioButton(selected = selected, onClick = onClick)
    }
}

@Composable
private fun FilePickerOptionRow(
    mode: FilePickerMode,
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp)
            .testTag("settings_picker_${mode.storageKey}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            imageVector = if (mode == FilePickerMode.APP_CHOOSER) {
                Icons.Rounded.FolderOpen
            } else {
                Icons.Rounded.Folder
            },
            contentDescription = null,
            tint = if (selected) MaterialTheme.colorScheme.primary else ShareLishTheme.semanticColors.mutedText,
            modifier = Modifier.size(22.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = ShareLishTheme.semanticColors.mutedText
            )
        }
        RadioButton(selected = selected, onClick = onClick)
    }
}

@Composable
private fun PermissionInfoRow(
    name: String,
    description: String,
    badge: String,
    isFuture: Boolean
) {
    val semantic = ShareLishTheme.semanticColors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = name,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = semantic.mutedText
            )
        }
        Surface(
            shape = RoundedCornerShape(50),
            color = if (isFuture) MaterialTheme.colorScheme.primaryContainer else semantic.connectedContainer
        ) {
            Text(
                text = badge,
                style = MaterialTheme.typography.labelSmall,
                color = if (isFuture) MaterialTheme.colorScheme.primary else semantic.connected,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }
    }
}
