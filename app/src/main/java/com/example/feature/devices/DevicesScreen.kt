package com.example.feature.devices

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.ui.text.font.FontWeight
import com.example.R
import com.example.feature.sender.ReadinessChecklistCard
import com.example.feature.sender.ReadinessItem
import com.example.ui.components.NetworkStatusCard
import com.example.ui.components.StageNoticeCard
import com.example.ui.theme.ShareLishTheme

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DevicesScreen(
    uiState: DevicesUiState,
    onBack: () -> Unit,
    onOpenTrustedDevices: () -> Unit = {},
    modifier: Modifier = Modifier
) {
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
                            text = stringResource(R.string.devices_title),
                            style = MaterialTheme.typography.titleLarge
                        )
                        Text(
                            text = stringResource(R.string.devices_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = ShareLishTheme.semanticColors.mutedText
                        )
                    }
                },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("devices_back_button")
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
                    .testTag("devices_screen"),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                item {
                    StageNoticeCard(
                        title = stringResource(R.string.devices_stage3c_title),
                        description = stringResource(R.string.devices_stage3c_desc)
                    )
                }

                item {
                    NetworkStatusCard(networkStatus = uiState.networkStatus)
                }

                item {
                    Button(
                        onClick = onOpenTrustedDevices,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("devices_open_trusted_button"),
                        shape = MaterialTheme.shapes.medium
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.VerifiedUser,
                            contentDescription = null
                        )
                        Text(
                            text = stringResource(R.string.trusted_devices_title),
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(start = 8.dp)
                        )
                    }
                }

                item {
                    ReadinessChecklistCard(
                        title = stringResource(R.string.devices_architecture_title),
                        items = listOf(
                            ReadinessItem(
                                label = stringResource(R.string.devices_layer_network),
                                detail = stringResource(R.string.devices_layer_ready),
                                isReady = true
                            ),
                            ReadinessItem(
                                label = stringResource(R.string.devices_layer_nsd_advertise),
                                detail = stringResource(R.string.devices_layer_ready),
                                isReady = true
                            ),
                            ReadinessItem(
                                label = stringResource(R.string.devices_layer_nsd_discovery),
                                detail = stringResource(R.string.devices_layer_ready),
                                isReady = true
                            ),
                            ReadinessItem(
                                label = stringResource(R.string.devices_layer_tcp_active),
                                detail = stringResource(R.string.devices_layer_ready),
                                isReady = true
                            ),
                            ReadinessItem(
                                label = stringResource(R.string.devices_layer_streaming_active),
                                detail = stringResource(R.string.devices_layer_ready),
                                isReady = true
                            ),
                            ReadinessItem(
                                label = stringResource(R.string.devices_layer_tls_active),
                                detail = stringResource(R.string.devices_layer_ready),
                                isReady = true
                            ),
                            ReadinessItem(
                                label = stringResource(R.string.devices_layer_future_stage),
                                detail = stringResource(R.string.devices_layer_ready),
                                isReady = true
                            )
                        )
                    )
                }
            }
        }
    }
}
