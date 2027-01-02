package com.teledock.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.teledock.app.R
import com.teledock.app.ui.theme.TdColors
import com.teledock.app.ui.theme.TdShape

/** Flat card, 24dp radius, hairline border. No shadow, no gradient. */
@Composable
fun TdCard(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(TdShape.CardRadius)),
        shape = RoundedCornerShape(TdShape.CardRadius),
        color = MaterialTheme.colorScheme.surface,
        content = content
    )
}

/**
 * Filled icon in a 12dp-radius square, as in the design blocks. An active
 * feature gets the accent-soft square with an accent icon (reference home
 * screens); everything else stays neutral.
 */
@Composable
fun TdIconSquare(
    icon: ImageVector,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    active: Boolean = false
) {
    Box(
        modifier = modifier
            .size(44.dp)
            .clip(RoundedCornerShape(TdShape.IconSquareRadius))
            .background(
                if (active) MaterialTheme.colorScheme.primaryContainer
                else MaterialTheme.colorScheme.surfaceVariant
            ),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (active) MaterialTheme.colorScheme.onPrimaryContainer
            else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(24.dp)
        )
    }
}

/** Pill primary button, solid accent. */
@Composable
fun TdPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        shape = CircleShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = TdColors.Accent,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
            disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant
        )
    ) {
        Text(text = text, style = MaterialTheme.typography.bodyMedium)
    }
}

/** Pill toggle; accent when on. */
@Composable
fun TdSwitch(checked: Boolean, onCheckedChange: ((Boolean) -> Unit)?) {
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        colors = SwitchDefaults.colors(
            // Reference toggle knob: white in light mode, near-black in
            // dark mode; the card surface colour is exactly that pair.
            checkedThumbColor = MaterialTheme.colorScheme.surface,
            checkedTrackColor = TdColors.Accent,
            checkedBorderColor = TdColors.Accent,
            uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
            uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
            uncheckedBorderColor = MaterialTheme.colorScheme.outline
        )
    )
}

/** Small minimal back button (Android screens, ). */
@Composable
fun TdBackButton(onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.size(36.dp)) {
        Icon(
            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
            contentDescription = stringResource(R.string.action_back),
            tint = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(20.dp)
        )
    }
}

/** Status dot: accent when live/connected, secondary otherwise. */
@Composable
fun TdStatusDot(active: Boolean) {
    Box(
        modifier = Modifier
            .size(10.dp)
            .clip(CircleShape)
            .background(
                if (active) TdColors.Accent else MaterialTheme.colorScheme.onSurfaceVariant
            )
    )
}

/** Settings row: label left, control right. */
@Composable
fun TdSettingRow(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    trailing: @Composable () -> Unit
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TdIconSquare(icon = icon, contentDescription = null)
        Spacer(Modifier.width(14.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
        trailing()
    }
}

/**
 * Connection pill: Wi-Fi, Bluetooth, USB in that order, solid accent thumb
 * sliding to the displayed path.
 */
@androidx.compose.runtime.Composable
fun TdConnectionPill(
    active: com.teledock.app.data.Transport?,
    modifier: Modifier = Modifier
) {
    var display by androidx.compose.runtime.remember(active) {
        androidx.compose.runtime.mutableStateOf(active)
    }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val labels = mapOf(
        com.teledock.app.data.Transport.WIFI to R.string.transport_wifi,
        com.teledock.app.data.Transport.BLUETOOTH to R.string.transport_bluetooth,
        com.teledock.app.data.Transport.USB to R.string.transport_usb
    )
    val icons = mapOf(
        com.teledock.app.data.Transport.WIFI to
            androidx.compose.material.icons.Icons.Filled.Wifi,
        com.teledock.app.data.Transport.BLUETOOTH to
            androidx.compose.material.icons.Icons.Filled.Bluetooth,
        com.teledock.app.data.Transport.USB to
            androidx.compose.material.icons.Icons.Filled.Usb
    )
    val order = com.teledock.app.protocol.TransportClassify.PILL_ORDER
    val index = order.indexOf(display)
    androidx.compose.foundation.layout.BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surface)
            .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape)
            .padding(4.dp)
    ) {
        if (index >= 0) {
            val fraction by androidx.compose.animation.core.animateFloatAsState(
                targetValue = index.toFloat(),
                animationSpec = androidx.compose.animation.core.tween(180),
                label = "pill"
            )
            val thumbWidth = (maxWidth - 8.dp) / order.size
            Box(
                Modifier
                    .width(thumbWidth)
                    .align(Alignment.CenterStart)
                    .offset(x = thumbWidth * fraction)
                    .clip(CircleShape)
                    .background(TdColors.Accent)
                    .padding(vertical = 20.dp)
            )
        }
        Row(Modifier.fillMaxWidth()) {
            order.forEach { transport ->
                val selected = display == transport
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(CircleShape)
                        .clickable {
                            val decision =
                                com.teledock.app.protocol.TransportClassify
                                    .pillTap(active, transport)
                            display = decision.display
                            if (decision.revert) {
                                scope.launch {
                                    kotlinx.coroutines.delay(380)
                                    display = active
                                }
                            }
                        }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = icons.getValue(transport),
                            contentDescription = null,
                            tint = if (selected) MaterialTheme.colorScheme.onPrimary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(17.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = stringResource(labels.getValue(transport)),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (selected) MaterialTheme.colorScheme.onPrimary
                            else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

/**
 * Dismissible "new version" banner under the top of the screen. Never
 * modal, never forced: Download installs in-app, the close button
 * hides it for that version.
 *
 * Column layout on purpose: the status text (long in the failed /
 * permission states, longer still in Bangla or at large font sizes)
 * gets the full width and wraps, and the button sits full-width
 * below it. The old single Row squeezed the text between the button
 * and the close icon until the banner broke apart.
 */
@Composable
fun UpdateBanner(
    version: String,
    onDownload: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    downloadState: com.teledock.app.data.UpdateDownloadState =
        com.teledock.app.data.UpdateDownloadState.IDLE,
    progress: Int? = null
) {
    val downloading =
        downloadState == com.teledock.app.data.UpdateDownloadState.DOWNLOADING
    val bannerText = when (downloadState) {
        com.teledock.app.data.UpdateDownloadState.DOWNLOADING ->
            if (progress != null) {
                stringResource(R.string.update_downloading, progress)
            } else {
                stringResource(R.string.update_downloading_indeterminate)
            }
        com.teledock.app.data.UpdateDownloadState.FAILED ->
            stringResource(R.string.update_install_failed)
        com.teledock.app.data.UpdateDownloadState.NEEDS_PERMISSION ->
            stringResource(R.string.update_allow_install)
        com.teledock.app.data.UpdateDownloadState.IDLE ->
            stringResource(R.string.update_available, version)
    }
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 12.dp)
            .border(
                1.dp,
                MaterialTheme.colorScheme.outline,
                RoundedCornerShape(TdShape.CardRadius)
            ),
        shape = RoundedCornerShape(TdShape.CardRadius),
        color = MaterialTheme.colorScheme.primaryContainer
    ) {
        Column(
            modifier = Modifier.padding(
                start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp
            )
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = bannerText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                if (downloading) {
                    // Same 48dp slot the close button takes, so the
                    // banner height does not jump when a download
                    // starts or ends.
                    Spacer(Modifier.size(48.dp))
                } else {
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = androidx.compose.material.icons
                                .Icons.Filled.Close,
                            contentDescription = stringResource(
                                R.string.update_dismiss
                            ),
                            tint = MaterialTheme.colorScheme
                                .onSurfaceVariant
                        )
                    }
                }
            }
            if (downloading) {
                if (progress != null) {
                    LinearProgressIndicator(
                        progress = { progress / 100f },
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Spacer(Modifier.height(12.dp))
            }
            TdPrimaryButton(
                text = when {
                    downloading && progress != null -> "$progress%"
                    downloading -> stringResource(
                        R.string.update_downloading_indeterminate
                    )
                    downloadState ==
                        com.teledock.app.data.UpdateDownloadState.IDLE ->
                        stringResource(R.string.update_download)
                    else -> stringResource(R.string.update_retry)
                },
                onClick = onDownload,
                enabled = !downloading,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
            )
        }
    }
}

@androidx.compose.ui.tooling.preview.Preview(
    widthDp = 320, showBackground = true
)
@Composable
private fun UpdateBannerFailedPreview() {
    com.teledock.app.ui.theme.TeleDockTheme(
        themeMode = com.teledock.app.data.ThemeMode.DARK
    ) {
        UpdateBanner(
            version = "0.1.4",
            onDownload = {},
            onDismiss = {},
            downloadState =
                com.teledock.app.data.UpdateDownloadState.FAILED
        )
    }
}

@androidx.compose.ui.tooling.preview.Preview(
    widthDp = 320, showBackground = true
)
@Composable
private fun UpdateBannerDownloadingPreview() {
    com.teledock.app.ui.theme.TeleDockTheme(
        themeMode = com.teledock.app.data.ThemeMode.DARK
    ) {
        UpdateBanner(
            version = "0.1.4",
            onDownload = {},
            onDismiss = {},
            downloadState =
                com.teledock.app.data.UpdateDownloadState.DOWNLOADING,
            progress = 42
        )
    }
}
