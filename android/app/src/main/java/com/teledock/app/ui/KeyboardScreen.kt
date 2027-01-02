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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.automirrored.filled.KeyboardReturn
import androidx.compose.material.icons.automirrored.filled.KeyboardTab
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.activity.compose.BackHandler
import com.teledock.app.R
import com.teledock.app.data.ConnectionState
import com.teledock.app.data.KeyboardMode
import com.teledock.app.data.ThemeMode
import com.teledock.app.data.Transport
import com.teledock.app.protocol.KeyboardDiff
import com.teledock.app.voice.ProvisionalText
import com.teledock.app.ui.theme.TdColors
import com.teledock.app.ui.theme.TdShape
import com.teledock.app.ui.theme.TeleDockTheme

/** Android Keyboard. */
@Composable
fun KeyboardScreen(
    connection: ConnectionState,
    // Read only inside the header pill, so a fresh pong every 2s does not
    // recompose the whole keyboard screen.
    latencyMs: State<Long?>,
    mode: KeyboardMode,
    text: String,
    errorCode: String?,
    onTextChange: (String) -> Unit,
    onModeChange: (KeyboardMode) -> Unit,
    onSend: () -> Unit,
    onKey: (String) -> Unit,
    onBack: () -> Unit,
    awaitingResync: Boolean = false,
    onResync: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    var previewOpen by remember { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }
    val connected = connection as? ConnectionState.Connected

    // TextFieldValue keeps IME composition/selection intact (Avro staged
    // input). Hoisted to the screen so Clear All and the Enter/Backspace/
    // Tab buttons act on the selection/cursor instead of always at the end
    // of the text (select + Backspace used to delete the last character).
    var fieldValue by remember {
        mutableStateOf(TextFieldValue(text, TextRange(text.length)))
    }
    if (fieldValue.text != text) {
        // External change (compose sent, desktop Clear All / mirror edit):
        // keep the selection where it still fits instead of jumping to the
        // end and dropping an active selection.
        fieldValue = TextFieldValue(
            text,
            TextRange(
                fieldValue.selection.min.coerceAtMost(text.length),
                fieldValue.selection.max.coerceAtMost(text.length)
            )
        )
    }
    fun applyFieldValue(newValue: TextFieldValue) {
        fieldValue = newValue
        if (newValue.text != text) onTextChange(newValue.text)
    }
    // Voice dictation segment: partials replace the previous
    // provisional text at the anchor, so the Live diff streams each
    // revision to the PC; the final text stays in the box like typed
    // text. Reads fieldValue (not the text parameter) so rapid
    // partials always fold into the current box.
    var dictationAnchor by remember { mutableStateOf(-1) }
    var dictationPrevious by remember { mutableStateOf("") }
    fun applyDictation(next: String, final: Boolean) {
        if (dictationAnchor < 0) {
            dictationAnchor = fieldValue.selection.min
            dictationPrevious = ""
        }
        val result = ProvisionalText.apply(
            text = fieldValue.text,
            anchor = dictationAnchor,
            previousLength = dictationPrevious.length,
            previous = dictationPrevious,
            next = next
        )
        dictationAnchor = result.anchor
        dictationPrevious = next
        applyFieldValue(
            TextFieldValue(
                result.text,
                TextRange(result.anchor + result.length)
            )
        )
        if (final) {
            dictationAnchor = -1
            dictationPrevious = ""
        }
    }
    fun clearAll() {
        // Live: onTextChange("") diffs old -> "" into backspaces, so the
        // PC text is deleted too. Compose: nothing was sent yet.
        applyFieldValue(TextFieldValue("", TextRange(0)))
        focusRequester.requestFocus()
    }
    fun pressKey(key: String) {
        val selStart = fieldValue.selection.min
        val selEnd = fieldValue.selection.max
        when (key) {
            "backspace" -> {
                if (selStart != selEnd) {
                    applyFieldValue(
                        TextFieldValue(
                            text.removeRange(selStart, selEnd),
                            TextRange(selStart)
                        )
                    )
                } else if (selStart > 0) {
                    val before = graphemeStartBefore(text, selStart)
                    applyFieldValue(
                        TextFieldValue(
                            text.removeRange(before, selStart),
                            TextRange(before)
                        )
                    )
                } else if (text.isEmpty()) {
                    // Empty box: direct key to the PC (owed-key path in
                    // App.kt), as before. Cursor at the start of non-empty
                    // text deletes nothing.
                    onKey(key)
                }
            }
            "enter", "tab" -> {
                val insert = if (key == "enter") "\n" else "\t"
                applyFieldValue(
                    TextFieldValue(
                        text.replaceRange(selStart, selEnd, insert),
                        TextRange(selStart + insert.length)
                    )
                )
            }
            else -> onKey(key)
        }
    }

    // Full-page preview (not a dialog/window): it replaces the keyboard
    // screen, and system back closes the preview first, not the keyboard.
    BackHandler(enabled = previewOpen) { previewOpen = false }
    if (previewOpen) {
        KeyboardPreviewPage(text = text, modifier = modifier) {
            previewOpen = false
        }
        return
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TdBackButton(onClick = onBack)
            Spacer(Modifier.width(8.dp))
            KeyboardHeaderPill(connected = connected, latencyMs = latencyMs)
            Spacer(Modifier.weight(1f))
            IconButton(
                onClick = { previewOpen = true },
                modifier = Modifier.size(40.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.OpenInFull,
                    contentDescription = stringResource(R.string.keyboard_preview),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        // Fixed-size text box; tap opens the keyboard (never auto-open).
        // No clickable on the box and no verticalScroll on the field: both
        // competed with the field's own long-press/selection gestures, so
        // text could not be selected and the Copy/Paste toolbar never
        // appeared. BasicTextField scrolls internally (cursor stays
        // visible in long text); the Final-pass pointer listener only
        // requests focus on tap, including on the padding ring, and never
        // consumes a gesture.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(246.dp)
                .clip(RoundedCornerShape(TdShape.CardRadius))
                .background(MaterialTheme.colorScheme.surface)
                .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(TdShape.CardRadius))
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Final)
                            if (event.changes.any { it.changedToDown() }) {
                                focusRequester.requestFocus()
                            }
                        }
                    }
                }
                .padding(16.dp)
        ) {
            BasicTextField(
                value = fieldValue,
                onValueChange = { newValue -> applyFieldValue(newValue) },
                modifier = Modifier
                    .fillMaxSize()
                    .focusRequester(focusRequester),
                textStyle = TextStyle(
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 17.sp,
                    lineHeight = 26.sp
                ),
                cursorBrush = SolidColor(TdColors.Accent)
            )
        }

        // Clear All: empties the box; in Live mode the diff deletes the
        // text on the PC too.
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End
        ) {
            Box(
                modifier = Modifier
                    .height(40.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surface)
                    .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape)
                    .clickable(enabled = text.isNotEmpty()) { clearAll() }
                    .padding(horizontal = 16.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.keyboard_clear_all),
                    style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                    color = if (text.isNotEmpty()) TdColors.Accent
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        errorCode?.let { code ->
            Text(
                text = stringResource(
                    when (code) {
                        "keyboard_busy" -> R.string.keyboard_error_busy
                        "keyboard_not_claimed" -> R.string.keyboard_error_not_claimed
                        "keyboard_off" -> R.string.keyboard_error_off
                        "keyboard_blocked_app" -> R.string.keyboard_error_blocked_app
                        "elevated_window" -> R.string.keyboard_error_elevated
                        "inject_failed_partial" -> R.string.keyboard_error_partial
                        "not_sent" -> R.string.keyboard_error_not_sent
                        else -> R.string.keyboard_error_inject_failed
                    }
                ),
                style = MaterialTheme.typography.bodySmall,
                color = TdColors.Accent
            )
        }

        if (awaitingResync) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.keyboard_error_not_sent),
                    style = MaterialTheme.typography.bodySmall,
                    color = TdColors.Accent,
                    modifier = Modifier.weight(1f)
                )
                TdPrimaryButton(
                    text = stringResource(R.string.keyboard_resync),
                    onClick = onResync,
                    enabled = connected != null,
                    modifier = Modifier.height(44.dp)
                )
            }
        }

        // Mode toggle; Send exists only in Compose.
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surface)
                    .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape)
                    .padding(4.dp)
            ) {
                ModeOption(
                    label = stringResource(R.string.keyboard_mode_live),
                    selected = mode == KeyboardMode.LIVE,
                    modifier = Modifier.weight(1f)
                ) { onModeChange(KeyboardMode.LIVE) }
                ModeOption(
                    label = stringResource(R.string.keyboard_mode_compose),
                    selected = mode == KeyboardMode.COMPOSE,
                    modifier = Modifier.weight(1f)
                ) { onModeChange(KeyboardMode.COMPOSE) }
            }
            if (mode == KeyboardMode.COMPOSE) {
                TdPrimaryButton(
                    text = stringResource(R.string.keyboard_send),
                    onClick = onSend,
                    enabled = connected != null && text.isNotEmpty(),
                    modifier = Modifier.height(48.dp)
                )
            }
        }

        // Voice dictation (TinyASR on the phone): long writing by
        // speaking; text lands in the box above and goes to the PC
        // through the same Live/Compose path as typed text.
        VoiceBar(
            onDictationText = { applyDictation(it, final = false) },
            onDictationFinal = { applyDictation(it, final = true) }
        )

        Spacer(Modifier.weight(1f))

        // Large filled key buttons.
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            KeyButton(
                icon = Icons.AutoMirrored.Filled.KeyboardReturn,
                label = stringResource(R.string.keyboard_enter),
                modifier = Modifier.weight(1f)
            ) { pressKey("enter") }
            KeyButton(
                icon = Icons.AutoMirrored.Filled.Backspace,
                label = stringResource(R.string.keyboard_backspace),
                modifier = Modifier.weight(1f)
            ) { pressKey("backspace") }
            KeyButton(
                icon = Icons.AutoMirrored.Filled.KeyboardTab,
                label = stringResource(R.string.keyboard_tab),
                modifier = Modifier.weight(1f)
            ) { pressKey("tab") }
        }
    }
}

/**
 * Full-page preview of the Live Input text: back arrow + title, then the
 * whole page for the text. Selectable so it can be copied from; the text
 * stays live (it follows typing synced from the PC).
 */
@Composable
private fun KeyboardPreviewPage(
    text: String,
    modifier: Modifier = Modifier,
    onClose: () -> Unit
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TdBackButton(onClick = onClose)
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.keyboard_preview),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(TdShape.CardRadius))
                .background(MaterialTheme.colorScheme.surface)
                .border(
                    1.dp, MaterialTheme.colorScheme.outline,
                    RoundedCornerShape(TdShape.CardRadius)
                )
                .padding(20.dp)
        ) {
            SelectionContainer {
                Text(
                    text = text,
                    style = TextStyle(
                        color = MaterialTheme.colorScheme.onSurface,
                        fontSize = 18.sp,
                        lineHeight = 28.sp
                    ),
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                )
            }
        }
    }
}

/**
 * Start offset of the grapheme cluster ending at or before [offset].
 * The phone box's Backspace button deletes the visible cluster; the
 * Live diff translates that into edit-unit backspaces for the PC.
 */
private fun graphemeStartBefore(text: String, offset: Int): Int {
    var pos = 0
    for (cluster in KeyboardDiff.graphemes(text)) {
        val end = pos + cluster.length
        if (end >= offset) return pos
        pos = end
    }
    return pos
}

@Composable
private fun ModeOption(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .clip(CircleShape)
            .background(if (selected) TdColors.Accent else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
            color = if (selected) MaterialTheme.colorScheme.onPrimary
            else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun KeyButton(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Column(
        modifier = modifier
            .height(72.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(26.dp)
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}


/** Header pill: real PC name, transport, measured ms. */
@Composable
private fun KeyboardHeaderPill(
    connected: ConnectionState.Connected?,
    latencyMs: State<Long?>
) {
    val latency by latencyMs
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surface)
            .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TdStatusDot(active = connected != null)
        Spacer(Modifier.width(8.dp))
        Text(
            text = if (connected != null) {
                buildString {
                    append(connected.pcName)
                    append(" · ")
                    append(
                        stringResource(
                            when (connected.transport) {
                                Transport.WIFI -> R.string.transport_wifi
                                Transport.BLUETOOTH -> R.string.transport_bluetooth
                                Transport.USB -> R.string.transport_usb
                            }
                        )
                    )
                    latency?.let { append(" · $it ms") }
                }
            } else {
                stringResource(R.string.keyboard_not_connected)
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Preview(showBackground = true, widthDp = 400, heightDp = 800)
@Composable
private fun KeyboardScreenDarkPreview() {
    TeleDockTheme(themeMode = ThemeMode.DARK) {
        KeyboardScreen(
            connection = ConnectionState.Connected("DESKTOP-PC", Transport.WIFI),
            latencyMs = remember { mutableStateOf(12L) },
            mode = KeyboardMode.LIVE,
            text = "আমি এখন লিখছি",
            errorCode = null,
            onTextChange = {},
            onModeChange = {},
            onSend = {},
            onKey = {},
            onBack = {}
        )
    }
}

@Preview(showBackground = true, widthDp = 400, heightDp = 800)
@Composable
private fun KeyboardScreenLightComposePreview() {
    TeleDockTheme(themeMode = ThemeMode.LIGHT) {
        KeyboardScreen(
            connection = ConnectionState.Connected("DESKTOP-PC", Transport.USB),
            latencyMs = remember { mutableStateOf(4L) },
            mode = KeyboardMode.COMPOSE,
            text = "",
            errorCode = null,
            onTextChange = {},
            onModeChange = {},
            onSend = {},
            onKey = {},
            onBack = {}
        )
    }
}

@Preview(showBackground = true, widthDp = 400, heightDp = 800)
@Composable
private fun KeyboardPreviewPageDarkPreview() {
    TeleDockTheme(themeMode = ThemeMode.DARK) {
        KeyboardPreviewPage(
            text = "আমি এখন লিখছি\n\nFull page preview",
            onClose = {}
        )
    }
}
