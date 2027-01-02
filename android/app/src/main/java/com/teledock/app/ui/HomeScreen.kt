package com.teledock.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.teledock.app.R
import com.teledock.app.data.ConnectionState
import com.teledock.app.data.FeatureStates
import com.teledock.app.data.PairedPc
import com.teledock.app.data.Transport

/**
 * Android Home. Content starts at the top; no app name or logo in the header.
 */
@Composable
fun HomeScreen(
    connection: ConnectionState,
    // Read only inside the connection card, so a fresh pong every 2s does
    // not recompose the whole screen.
    latencyMs: State<Long?>,
    pairedPc: PairedPc?,
    features: FeatureStates,
    onPairClick: () -> Unit,
    onReconnectClick: () -> Unit = {},
    onKeyboardClick: () -> Unit = {},
    modifier: Modifier = Modifier
) {

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        ConnectionCard(connection, latencyMs, pairedPc, onPairClick, onReconnectClick)
        FeatureBlock(
            icon = Icons.Filled.Keyboard,
            name = stringResource(R.string.feature_keyboard),
            on = features.keyboard,
            connected = connection is ConnectionState.Connected,
            onClick = onKeyboardClick
        )
        FeatureBlock(
            icon = Icons.Filled.Mic,
            name = stringResource(R.string.feature_microphone),
            on = features.microphone,
            connected = connection is ConnectionState.Connected
        )
        FeatureBlock(
            icon = Icons.Filled.Videocam,
            name = stringResource(R.string.feature_webcam),
            on = features.webcam,
            connected = connection is ConnectionState.Connected
        )
    }
}

@Composable
private fun ConnectionCard(
    connection: ConnectionState,
    latencyMs: State<Long?>,
    pairedPc: PairedPc?,
    onPairClick: () -> Unit,
    onReconnectClick: () -> Unit
) {
    TdCard {
        Column(Modifier.padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TdStatusDot(active = connection is ConnectionState.Connected)
                Spacer(Modifier.width(12.dp))
                Text(
                    text = when (connection) {
                        is ConnectionState.Connected ->
                            stringResource(R.string.home_connected_to, connection.pcName)
                        ConnectionState.Connecting -> stringResource(R.string.home_connecting)
                        ConnectionState.Disconnected -> stringResource(R.string.home_not_connected)
                    },
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            val latency by latencyMs
            val detail = when (connection) {
                is ConnectionState.Connected -> transportLabel(connection.transport) +
                    (latency?.let { " · $it ms" } ?: "")
                else -> pairedPc?.name ?: stringResource(R.string.home_pair_hint)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (connection is ConnectionState.Disconnected) {
                Spacer(Modifier.height(16.dp))
                if (pairedPc != null) {
                    TdPrimaryButton(
                        text = stringResource(R.string.home_reconnect),
                        onClick = onReconnectClick
                    )
                } else {
                    TdPrimaryButton(
                        text = stringResource(R.string.home_pair_button),
                        onClick = onPairClick
                    )
                }
            }
        }
    }
}

@Composable
private fun transportLabel(transport: Transport): String = stringResource(
    when (transport) {
        Transport.WIFI -> R.string.transport_wifi
        Transport.BLUETOOTH -> R.string.transport_bluetooth
        Transport.USB -> R.string.transport_usb
    }
)

@Composable
private fun FeatureBlock(
    icon: ImageVector,
    name: String,
    on: Boolean,
    connected: Boolean,
    onClick: (() -> Unit)? = null
) {
    TdCard(
        modifier = if (onClick != null) {
            Modifier.clickable(onClick = onClick)
        } else {
            Modifier
        }
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TdIconSquare(icon = icon, contentDescription = name, active = connected && on)
                Spacer(Modifier.width(14.dp))
                Text(
                    text = name,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                TdSwitch(checked = connected && on, onCheckedChange = null)
            }
            Spacer(Modifier.height(14.dp))
            // Status band, same on all three blocks.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TdStatusDot(active = connected && on)
                Spacer(Modifier.width(10.dp))
                Text(
                    text = when {
                        !connected -> stringResource(R.string.feature_unavailable)
                        on -> stringResource(R.string.feature_on)
                        else -> stringResource(R.string.feature_off)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
