package com.example.ui.components

import androidx.compose.animation.animateColorAsState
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.network.ConnectivityStatus
import com.example.core.network.NetworkStatus
import com.example.ui.theme.ShareLishTheme

@Composable
fun NetworkStatusCard(
    networkStatus: NetworkStatus,
    modifier: Modifier = Modifier
) {
    val semantic = ShareLishTheme.semanticColors
    val wifiConnected = networkStatus.isWifiConnected
    val localAvailable = networkStatus.isLocalNetworkAvailable

    val statusDescription = when (networkStatus.connectivityStatus) {
        ConnectivityStatus.CONNECTED_WIFI -> stringResource(R.string.home_network_ready_desc)
        ConnectivityStatus.CONNECTED_OTHER -> stringResource(R.string.home_network_non_wifi_desc)
        ConnectivityStatus.DISCONNECTED -> stringResource(R.string.home_network_offline_desc)
    }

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
                text = stringResource(R.string.home_network_section_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                StatusIndicatorPill(
                    label = stringResource(R.string.home_wifi_label),
                    value = if (wifiConnected) {
                        stringResource(R.string.status_connected)
                    } else {
                        stringResource(R.string.status_disconnected)
                    },
                    icon = if (wifiConnected) Icons.Rounded.Wifi else Icons.Rounded.WifiOff,
                    iconDescription = stringResource(R.string.cd_wifi_status_icon),
                    isPositive = wifiConnected,
                    modifier = Modifier.weight(1f)
                )

                StatusIndicatorPill(
                    label = stringResource(R.string.home_local_network_label),
                    value = if (localAvailable) {
                        stringResource(R.string.status_local_ready)
                    } else {
                        stringResource(R.string.status_local_unavailable)
                    },
                    icon = Icons.Rounded.Hub,
                    iconDescription = stringResource(R.string.cd_local_network_icon),
                    isPositive = localAvailable,
                    modifier = Modifier.weight(1f)
                )
            }

            Text(
                text = statusDescription,
                style = MaterialTheme.typography.bodySmall,
                color = semantic.mutedText
            )
        }
    }
}

@Composable
fun StatusIndicatorPill(
    label: String,
    value: String,
    icon: ImageVector,
    iconDescription: String,
    isPositive: Boolean,
    modifier: Modifier = Modifier
) {
    val semantic = ShareLishTheme.semanticColors
    val containerColor by animateColorAsState(
        targetValue = if (isPositive) semantic.connectedContainer else semantic.disconnectedContainer,
        label = "status_container_color"
    )
    val contentColor by animateColorAsState(
        targetValue = if (isPositive) semantic.connected else semantic.disconnected,
        label = "status_content_color"
    )

    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = containerColor
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(contentColor.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = iconDescription,
                    tint = contentColor,
                    modifier = Modifier.size(18.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = contentColor.copy(alpha = 0.85f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = value,
                    style = MaterialTheme.typography.labelLarge,
                    color = contentColor,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
fun StageNoticeCard(
    title: String,
    description: String,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.primaryContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top
        ) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Info,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = ShareLishTheme.semanticColors.mutedText
                )
            }
        }
    }
}
