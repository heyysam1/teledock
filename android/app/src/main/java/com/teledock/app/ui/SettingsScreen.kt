package com.teledock.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.Vibration
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.teledock.app.BuildConfig
import com.teledock.app.R
import com.teledock.app.data.AppLanguage
import com.teledock.app.data.KeyboardMode
import com.teledock.app.data.NewlineBehavior
import com.teledock.app.data.PairedPc
import com.teledock.app.data.Settings
import com.teledock.app.data.ThemeMode
import com.teledock.app.data.Transport
import com.teledock.app.data.UpdateCheck
import com.teledock.app.data.UpdateDownloadState
import com.teledock.app.data.UpdateUiStatus
import com.teledock.app.data.updateUiStatus
import com.teledock.app.ui.theme.TdColors
import java.text.DateFormat
import java.util.Date

/**
 * Android Settings: My PC, Permissions, Connection priority, Theme, Language
 * (15), Auto-reconnect, Notifications, Haptic feedback, About, Reset.
 */
@Composable
fun SettingsScreen(
    settings: Settings,
    pairedPc: PairedPc?,
    updateResult: UpdateCheck.Result? = null,
    updateChecking: Boolean = false,
    onCheckUpdates: () -> Unit = {},
    onOpenUpdate: () -> Unit = {},
    updateDownloadState: UpdateDownloadState = UpdateDownloadState.IDLE,
    updateDownloadProgress: Int? = null,
    onSettingsChange: (Settings) -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var showLanguages by remember { mutableStateOf(false) }
    var showResetConfirm by remember { mutableStateOf(false) }
    var permissionTick by remember { mutableIntStateOf(0) }

    fun granted(permission: String): Boolean {
        @Suppress("UNUSED_EXPRESSION") permissionTick // re-read after a request returns
        return ContextCompat.checkSelfPermission(context, permission) ==
            PackageManager.PERMISSION_GRANTED
    }

    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { permissionTick++ }
    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        permissionTick++
        onSettingsChange(settings.copy(notifications = isGranted))
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            text = stringResource(R.string.settings_title),
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface
        )

        // My PC
        TdCard {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TdIconSquare(icon = Icons.Filled.Computer, contentDescription = null)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_my_pc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = pairedPc?.name ?: stringResource(R.string.settings_no_pc),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        pairedPc?.lastConnectedAt?.let { last ->
                            Text(
                                text = stringResource(
                                    R.string.settings_last_connected,
                                    DateFormat.getDateTimeInstance(
                                        DateFormat.MEDIUM, DateFormat.SHORT
                                    ).format(Date(last))
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    TdStatusDot(active = false)
                }
            }
        }

        // Permissions
        SectionLabel(stringResource(R.string.settings_permissions))
        TdCard {
            Column {
                TdSettingRow(
                    icon = Icons.Filled.CameraAlt,
                    label = stringResource(R.string.permission_camera),
                    onClick = { cameraLauncher.launch(Manifest.permission.CAMERA) }
                ) {
                    PermissionState(granted(Manifest.permission.CAMERA))
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                TdSettingRow(
                    icon = Icons.Filled.Notifications,
                    label = stringResource(R.string.permission_notifications),
                    onClick = {
                        if (Build.VERSION.SDK_INT >= 33) {
                            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }
                ) {
                    PermissionState(
                        Build.VERSION.SDK_INT < 33 ||
                            granted(Manifest.permission.POST_NOTIFICATIONS)
                    )
                }
            }
        }

        // Connection priority (default Wi-Fi, USB, Bluetooth; reorderable)
        SectionLabel(stringResource(R.string.settings_connection_priority))
        TdCard {
            Column(Modifier.padding(vertical = 6.dp)) {
                settings.connectionPriority.forEachIndexed { index, transport ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TdIconSquare(icon = transportIcon(transport), contentDescription = null)
                        Spacer(Modifier.width(14.dp))
                        Text(
                            text = transportName(transport),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            onClick = {
                                onSettingsChange(
                                    settings.copy(
                                        connectionPriority = settings.connectionPriority
                                            .moved(index, index - 1)
                                    )
                                )
                            },
                            enabled = index > 0,
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                Icons.Filled.KeyboardArrowUp,
                                contentDescription = stringResource(R.string.settings_move_up)
                            )
                        }
                        IconButton(
                            onClick = {
                                onSettingsChange(
                                    settings.copy(
                                        connectionPriority = settings.connectionPriority
                                            .moved(index, index + 1)
                                    )
                                )
                            },
                            enabled = index < settings.connectionPriority.lastIndex,
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                Icons.Filled.KeyboardArrowDown,
                                contentDescription = stringResource(R.string.settings_move_down)
                            )
                        }
                    }
                }
            }
        }

        // Theme + language
        TdCard {
            Column {
                TdSettingRow(
                    icon = if (settings.theme == ThemeMode.DARK) {
                        Icons.Filled.DarkMode
                    } else {
                        Icons.Filled.LightMode
                    },
                    label = stringResource(R.string.settings_theme)
                ) {
                    ThemeSegmented(
                        theme = settings.theme,
                        onSelect = { onSettingsChange(settings.copy(theme = it)) }
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                TdSettingRow(
                    icon = Icons.Filled.Language,
                    label = stringResource(R.string.settings_language),
                    onClick = { showLanguages = true }
                ) {
                    Text(
                        text = settings.language.nativeName,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Keyboard: mode, newline behaviour, paste option.
        SectionLabel(stringResource(R.string.settings_keyboard))
        TdCard {
            Column {
                TdSettingRow(
                    icon = Icons.Filled.Keyboard,
                    label = stringResource(R.string.settings_keyboard_mode)
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(
                            KeyboardMode.LIVE to R.string.keyboard_mode_live,
                            KeyboardMode.COMPOSE to R.string.keyboard_mode_compose
                        ).forEach { (mode, labelRes) ->
                            val selected = settings.keyboardMode == mode
                            Box(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(
                                        if (selected) TdColors.Accent
                                        else MaterialTheme.colorScheme.surfaceVariant
                                    )
                                    .clickable {
                                        onSettingsChange(settings.copy(keyboardMode = mode))
                                    }
                                    .padding(horizontal = 14.dp, vertical = 8.dp)
                            ) {
                                Text(
                                    text = stringResource(labelRes),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (selected) MaterialTheme.colorScheme.onPrimary
                                    else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                TdSettingRow(
                    icon = Icons.Filled.Keyboard,
                    label = stringResource(R.string.settings_newline)
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(
                            NewlineBehavior.ENTER to R.string.newline_enter,
                            NewlineBehavior.SHIFT_ENTER to R.string.newline_shift_enter
                        ).forEach { (behavior, labelRes) ->
                            val selected = settings.newlineBehavior == behavior
                            Box(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(
                                        if (selected) TdColors.Accent
                                        else MaterialTheme.colorScheme.surfaceVariant
                                    )
                                    .clickable {
                                        onSettingsChange(
                                            settings.copy(newlineBehavior = behavior)
                                        )
                                    }
                                    .padding(horizontal = 12.dp, vertical = 8.dp)
                            ) {
                                Text(
                                    text = stringResource(labelRes),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (selected) MaterialTheme.colorScheme.onPrimary
                                    else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                TdSettingRow(
                    icon = Icons.Filled.Keyboard,
                    label = stringResource(R.string.settings_paste_long)
                ) {
                    TdSwitch(settings.keyboardPasteLongText) {
                        onSettingsChange(settings.copy(keyboardPasteLongText = it))
                    }
                }
            }
        }

        // Toggles
        TdCard {
            Column {
                TdSettingRow(
                    icon = Icons.Filled.Refresh,
                    label = stringResource(R.string.settings_auto_reconnect)
                ) {
                    TdSwitch(settings.autoReconnect) {
                        onSettingsChange(settings.copy(autoReconnect = it))
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                TdSettingRow(
                    icon = Icons.Filled.Notifications,
                    label = stringResource(R.string.settings_notifications)
                ) {
                    TdSwitch(settings.notifications) { enabled ->
                        if (enabled && Build.VERSION.SDK_INT >= 33 &&
                            !granted(Manifest.permission.POST_NOTIFICATIONS)
                        ) {
                            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            onSettingsChange(settings.copy(notifications = enabled))
                        }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                TdSettingRow(
                    icon = Icons.Filled.Vibration,
                    label = stringResource(R.string.settings_haptic)
                ) {
                    TdSwitch(settings.hapticFeedback) {
                        onSettingsChange(settings.copy(hapticFeedback = it))
                    }
                }
            }
        }

        // About + reset
        TdCard {
            Column {
                TdSettingRow(
                    icon = Icons.Filled.Info,
                    label = stringResource(R.string.settings_about)
                ) {
                    Text(
                        text = stringResource(R.string.settings_version, BuildConfig.VERSION_NAME),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                // Update: check row, then the status as its own
                // full-width wrapped line, then a full-width download
                // button. The status used to sit in the row's trailing
                // slot, where its long failed / permission text
                // squeezed the label into a narrow column and broke
                // the card layout.
                val updateStatus = updateUiStatus(
                    checking = updateChecking,
                    result = updateResult,
                    downloadState = updateDownloadState
                )
                val downloading =
                    updateStatus == UpdateUiStatus.DOWNLOADING
                TdSettingRow(
                    icon = Icons.Filled.Refresh,
                    label = stringResource(R.string.settings_check_updates),
                    onClick = if (updateChecking || downloading) {
                        null
                    } else {
                        onCheckUpdates
                    }
                ) {
                    if (updateChecking) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp
                        )
                    }
                }
                val statusText = when (updateStatus) {
                    UpdateUiStatus.DOWNLOADING ->
                        if (updateDownloadProgress != null) {
                            stringResource(
                                R.string.update_downloading,
                                updateDownloadProgress
                            )
                        } else {
                            stringResource(
                                R.string.update_downloading_indeterminate
                            )
                        }
                    UpdateUiStatus.DOWNLOAD_FAILED ->
                        stringResource(R.string.update_install_failed)
                    UpdateUiStatus.NEEDS_PERMISSION ->
                        stringResource(R.string.update_allow_install)
                    UpdateUiStatus.CHECKING ->
                        stringResource(R.string.settings_checking_updates)
                    UpdateUiStatus.AVAILABLE ->
                        stringResource(
                            R.string.update_available,
                            updateResult?.version.orEmpty()
                        )
                    UpdateUiStatus.UP_TO_DATE ->
                        stringResource(R.string.settings_up_to_date)
                    UpdateUiStatus.CHECK_FAILED ->
                        stringResource(R.string.settings_update_failed)
                    UpdateUiStatus.NONE -> null
                }
                if (statusText != null) {
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(
                            horizontal = 16.dp, vertical = 4.dp
                        )
                    )
                }
                if (downloading) {
                    if (updateDownloadProgress != null) {
                        LinearProgressIndicator(
                            progress = {
                                updateDownloadProgress / 100f
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    horizontal = 16.dp, vertical = 8.dp
                                )
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    horizontal = 16.dp, vertical = 8.dp
                                )
                        )
                    }
                }
                if (updateResult?.status ==
                    UpdateCheck.Status.AVAILABLE
                ) {
                    TdPrimaryButton(
                        text = when {
                            downloading &&
                                updateDownloadProgress != null ->
                                stringResource(
                                    R.string.update_downloading,
                                    updateDownloadProgress
                                )
                            downloading -> stringResource(
                                R.string
                                    .update_downloading_indeterminate
                            )
                            updateStatus ==
                                UpdateUiStatus.DOWNLOAD_FAILED ||
                                updateStatus ==
                                UpdateUiStatus.NEEDS_PERMISSION ->
                                stringResource(R.string.update_retry)
                            else -> stringResource(
                                R.string.update_download
                            )
                        },
                        onClick = onOpenUpdate,
                        // Disabled (visibly) while a download or check
                        // runs, instead of a tap that silently does
                        // nothing.
                        enabled = !downloading && !updateChecking,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                horizontal = 16.dp, vertical = 12.dp
                            )
                            .heightIn(min = 48.dp)
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                TdSettingRow(
                    icon = Icons.Filled.RestartAlt,
                    label = stringResource(R.string.settings_reset),
                    onClick = { showResetConfirm = true }
                ) { }
            }
        }
        Spacer(Modifier.height(4.dp))
    }

    if (showLanguages) {
        LanguageDialog(
            current = settings.language,
            onSelect = { language ->
                showLanguages = false
                onSettingsChange(settings.copy(language = language))
            },
            onDismiss = { showLanguages = false }
        )
    }

    if (showResetConfirm) {
        AlertDialog(
            onDismissRequest = { showResetConfirm = false },
            title = { Text(stringResource(R.string.settings_reset_confirm_title)) },
            text = { Text(stringResource(R.string.settings_reset_confirm_body)) },
            confirmButton = {
                TextButton(onClick = {
                    showResetConfirm = false
                    onReset()
                }) { Text(stringResource(R.string.action_reset)) }
            },
            dismissButton = {
                TextButton(onClick = { showResetConfirm = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

@Composable
private fun SectionLabel(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            imageVector = Icons.Filled.SwapVert,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp)
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = text.uppercase(),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun PermissionState(granted: Boolean) {
    Text(
        text = stringResource(
            if (granted) R.string.permission_granted else R.string.permission_not_granted
        ),
        style = MaterialTheme.typography.bodySmall,
        color = if (granted) MaterialTheme.colorScheme.onSurface
        else MaterialTheme.colorScheme.onSurfaceVariant
    )
}

/** Pill segmented control; active option is a solid accent pill. */
@Composable
private fun ThemeSegmented(theme: ThemeMode, onSelect: (ThemeMode) -> Unit) {
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(4.dp)
    ) {
        ThemeOption(
            label = stringResource(R.string.theme_dark),
            selected = theme == ThemeMode.DARK,
            onClick = { onSelect(ThemeMode.DARK) }
        )
        ThemeOption(
            label = stringResource(R.string.theme_light),
            selected = theme == ThemeMode.LIGHT,
            onClick = { onSelect(ThemeMode.LIGHT) }
        )
    }
}

@Composable
private fun ThemeOption(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(if (selected) TdColors.Accent else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun LanguageDialog(
    current: AppLanguage,
    onSelect: (AppLanguage) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_language)) },
        text = {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
            ) {
                AppLanguage.entries.forEach { language ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(
                                if (language == current) {
                                    MaterialTheme.colorScheme.surfaceVariant
                                } else {
                                    Color.Transparent
                                }
                            )
                            .clickable { onSelect(language) }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = language.nativeName,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        if (language == current) TdStatusDot(active = true)
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        }
    )
}

private fun transportIcon(transport: Transport): ImageVector = when (transport) {
    Transport.WIFI -> Icons.Filled.Wifi
    Transport.USB -> Icons.Filled.Usb
    Transport.BLUETOOTH -> Icons.Filled.Bluetooth
}

@Composable
private fun transportName(transport: Transport): String = stringResource(
    when (transport) {
        Transport.WIFI -> R.string.transport_wifi
        Transport.USB -> R.string.transport_usb
        Transport.BLUETOOTH -> R.string.transport_bluetooth
    }
)

private fun <T> List<T>.moved(from: Int, to: Int): List<T> {
    if (to !in indices || from == to) return this
    return toMutableList().apply { add(to, removeAt(from)) }
}
