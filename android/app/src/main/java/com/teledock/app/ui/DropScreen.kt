package com.teledock.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.teledock.app.R
import com.teledock.app.data.ConnectionState
import com.teledock.app.data.PairedPc
import com.teledock.app.data.ThemeMode
import com.teledock.app.ui.theme.TdColors
import com.teledock.app.ui.theme.TeleDockTheme

private enum class DropMicMode { DICTATE, VOICE }

/**
 * Drop: chat window shell (design/drop). The chat stays honestly empty
 * until Drop messages exist; composer, mic popup, image viewer and delete
 * options are in place so the feature can land behind them.
 */
@Composable
fun DropScreen(
    connection: ConnectionState,
    pairedPc: PairedPc?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    var draft by remember { mutableStateOf("") }
    var micOpen by remember { mutableStateOf(false) }
    var micMode by remember { mutableStateOf(DropMicMode.VOICE) }
    var viewerOpen by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    var deleteOpen by remember { mutableStateOf(false) }

    Box(modifier = modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            // Header: back, Drop, peer name with live dot when connected.
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onBack),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.action_back),
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Text(
                    text = stringResource(R.string.drop_title),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.weight(1f))
                val connected = connection as? ConnectionState.Connected
                if (connected != null) {
                    TdStatusDot(active = true)
                    Spacer(Modifier.width(7.dp))
                    Text(
                        text = connected.pcName,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Text(
                        text = pairedPc?.name
                            ?: stringResource(R.string.settings_no_pc),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.width(8.dp))
            }

            // Empty chat.
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Box(
                    Modifier
                        .size(72.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Send,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(34.dp)
                    )
                }
                Spacer(Modifier.height(16.dp))
                Text(
                    text = stringResource(R.string.drop_empty_title),
                    style = MaterialTheme.typography.titleMedium.copy(fontSize = 17.sp),
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.drop_empty_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }

            // Mic popup: dictate / voice note, above the composer.
            if (micOpen) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    Row(
                        Modifier
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.surface)
                            .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape)
                            .padding(6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        DropMicChoice(
                            selected = micMode == DropMicMode.DICTATE,
                            contentDescription = stringResource(R.string.drop_dictate),
                            onClick = { micMode = DropMicMode.DICTATE }
                        ) { tint ->
                            Box(contentAlignment = Alignment.BottomEnd) {
                                Icon(
                                    imageVector = Icons.Filled.Description,
                                    contentDescription = null,
                                    tint = tint,
                                    modifier = Modifier.size(22.dp)
                                )
                                Icon(
                                    imageVector = Icons.Filled.Mic,
                                    contentDescription = null,
                                    tint = tint,
                                    modifier = Modifier.size(12.dp)
                                )
                            }
                        }
                        DropMicChoice(
                            selected = micMode == DropMicMode.VOICE,
                            contentDescription = stringResource(R.string.drop_voice_note),
                            onClick = { micMode = DropMicMode.VOICE }
                        ) { tint ->
                            Icon(
                                imageVector = Icons.Filled.GraphicEq,
                                contentDescription = null,
                                tint = tint,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
            }

            // Composer: attach, message, mic, send.
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                DropCircleButton(
                    icon = Icons.Filled.Add,
                    contentDescription = stringResource(R.string.drop_attach),
                    // Shell only: nothing is attached yet.
                    onClick = { micOpen = false }
                )
                Box(
                    Modifier
                        .weight(1f)
                        .height(48.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surface)
                        .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape)
                        .padding(horizontal = 18.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    if (draft.isEmpty()) {
                        Text(
                            text = stringResource(R.string.drop_message_hint),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    BasicTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                            color = MaterialTheme.colorScheme.onSurface
                        ),
                        cursorBrush = SolidColor(TdColors.Accent),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                DropCircleButton(
                    icon = Icons.Filled.Mic,
                    contentDescription = stringResource(R.string.drop_voice),
                    onClick = { micOpen = !micOpen }
                )
                Box(
                    Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(TdColors.Accent)
                        // Shell only: no sample bubble in place of a real
                        // message; the draft stays as typed.
                        .clickable { micOpen = false },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.ArrowUpward,
                        contentDescription = stringResource(R.string.drop_send),
                        tint = TdColors.DarkText,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
        }

        if (viewerOpen) {
            DropImageViewer(
                onClose = { viewerOpen = false },
                onDelete = {
                    viewerOpen = false
                    deleteOpen = true
                }
            )
        }
        if (menuOpen) {
            DropPressMenu(
                onDismiss = { menuOpen = false },
                onDelete = {
                    menuOpen = false
                    deleteOpen = true
                }
            )
        }
        if (deleteOpen) {
            DropDeleteDialog(onDismiss = { deleteOpen = false })
        }
    }
}

@Composable
private fun DropCircleButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit
) {
    Box(
        Modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surface)
            .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(22.dp)
        )
    }
}

@Composable
private fun DropMicChoice(
    selected: Boolean,
    contentDescription: String,
    onClick: () -> Unit,
    content: @Composable (Color) -> Unit
) {
    Box(
        Modifier
            .size(46.dp)
            .clip(CircleShape)
            .background(
                if (selected) TdColors.Accent
                else MaterialTheme.colorScheme.surfaceVariant
            )
            .clickable(onClick = onClick)
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center
    ) {
        Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
            content(
                if (selected) TdColors.DarkText
                else MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

/** Full-screen image viewer shell: close, more menu, Share. */
@Composable
fun DropImageViewer(onClose: () -> Unit, onDelete: () -> Unit) {
    var menuOpen by remember { mutableStateOf(true) }
    Box(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                DropCircleButton(
                    icon = Icons.Filled.Close,
                    contentDescription = stringResource(R.string.drop_close),
                    onClick = onClose
                )
                Spacer(Modifier.weight(1f))
                DropCircleButton(
                    icon = Icons.Filled.MoreHoriz,
                    contentDescription = stringResource(R.string.drop_more),
                    onClick = { menuOpen = !menuOpen }
                )
                Box(
                    Modifier
                        .height(48.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.onSurface)
                        .clickable { menuOpen = false }
                        .padding(horizontal = 22.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.drop_share),
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontWeight = FontWeight.SemiBold, fontSize = 15.sp
                        ),
                        color = MaterialTheme.colorScheme.background
                    )
                }
            }
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    Modifier
                        .size(72.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.Image,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(36.dp)
                    )
                }
            }
        }
        if (menuOpen) {
            DropMenuCard(
                rows = listOf(
                    Triple(Icons.Filled.Download, R.string.drop_save, false),
                    Triple(Icons.Filled.ContentCopy, R.string.drop_copy, false),
                    Triple(Icons.Filled.Delete, R.string.drop_delete, true)
                ),
                onRow = { danger ->
                    menuOpen = false
                    if (danger) onDelete()
                },
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 76.dp, end = 16.dp)
            )
        }
    }
}

/** Press-and-hold menu shell: Download, Copy, Share, Delete. */
@Composable
fun DropPressMenu(onDismiss: () -> Unit, onDelete: () -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        DropMenuCard(
            rows = listOf(
                Triple(Icons.Filled.Download, R.string.drop_download, false),
                Triple(Icons.Filled.ContentCopy, R.string.drop_copy, false),
                Triple(Icons.Filled.Share, R.string.drop_share, false),
                Triple(Icons.Filled.Delete, R.string.drop_delete, true)
            ),
            onRow = { danger ->
                if (danger) onDelete() else onDismiss()
            },
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun DropMenuCard(
    rows: List<Triple<ImageVector, Int, Boolean>>,
    onRow: (danger: Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .width(230.dp)
            .border(
                1.dp, MaterialTheme.colorScheme.outline,
                RoundedCornerShape(24.dp)
            ),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surface
    ) {
        Column(Modifier.padding(8.dp)) {
            rows.forEachIndexed { index, (icon, labelRes, danger) ->
                if (index > 0) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(MaterialTheme.colorScheme.outline)
                    )
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .clickable { onRow(danger) }
                        .padding(horizontal = 14.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    val tint = if (danger) TdColors.Accent
                    else MaterialTheme.colorScheme.onSurface
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = tint,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = stringResource(labelRes),
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontWeight = FontWeight.SemiBold, fontSize = 15.sp
                        ),
                        color = tint
                    )
                }
            }
        }
    }
}

/** Delete options: for me, for everyone, cancel. */
@Composable
fun DropDeleteDialog(onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .border(
                    1.dp, MaterialTheme.colorScheme.outline,
                    RoundedCornerShape(24.dp)
                ),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface
        ) {
            Column(
                Modifier.padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = stringResource(R.string.drop_delete_title),
                    style = MaterialTheme.typography.titleMedium.copy(fontSize = 17.sp),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .clip(CircleShape)
                        .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape)
                        .clickable(onClick = onDismiss),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.drop_delete_for_me),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .clip(CircleShape)
                        .background(TdColors.Accent)
                        .clickable(onClick = onDismiss),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.drop_delete_for_everyone),
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontWeight = FontWeight.SemiBold
                        ),
                        color = TdColors.DarkText
                    )
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onDismiss),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.action_cancel),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Preview(widthDp = 390, heightDp = 760)
@Composable
private fun DropScreenPreview() {
    TeleDockTheme(ThemeMode.DARK) {
        Surface(color = MaterialTheme.colorScheme.background) {
            DropScreen(
                connection = ConnectionState.Connected(
                    "My PC", com.teledock.app.data.Transport.WIFI
                ),
                pairedPc = null,
                onBack = {}
            )
        }
    }
}

@Preview(widthDp = 390, heightDp = 760)
@Composable
private fun DropViewerPreview() {
    TeleDockTheme(ThemeMode.DARK) {
        DropImageViewer(onClose = {}, onDelete = {})
    }
}

@Preview(widthDp = 390, heightDp = 480)
@Composable
private fun DropDeletePreview() {
    TeleDockTheme(ThemeMode.DARK) {
        Surface(color = MaterialTheme.colorScheme.background) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                DropDeleteDialog(onDismiss = {})
            }
        }
    }
}
