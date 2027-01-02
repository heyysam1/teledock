package com.teledock.app.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.teledock.app.R
import com.teledock.app.ui.theme.TdColors
import com.teledock.app.voice.VoiceDictation
import com.teledock.app.voice.VoiceLanguage

/**
 * Voice dictation bar on the keyboard screen: big mic button, language
 * choice (Auto / বাংলা / English), and one status line. Transcribed
 * text is reported through [onDictationText] as it grows (partials
 * included) and once more as final through [onDictationFinal]; the
 * keyboard screen folds it into the text box, so Live mode streams it
 * to the PC and Compose mode holds it for Send, like typed text.
 */
@Composable
fun VoiceBar(
    onDictationText: (String) -> Unit,
    onDictationFinal: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val dictation = remember { VoiceDictation(context) }
    val state by dictation.state.collectAsStateWithLifecycle()
    var language by remember { mutableStateOf(VoiceLanguage.AUTO) }
    var micDenied by remember { mutableStateOf(false) }

    // Latest callbacks: dictation reports from a background pipeline,
    // and a stale lambda would fold text into an old box state.
    val latestText = androidx.compose.runtime.rememberUpdatedState(
        onDictationText
    )
    val latestFinal = androidx.compose.runtime.rememberUpdatedState(
        onDictationFinal
    )
    LaunchedEffect(dictation) {
        dictation.onText = { latestText.value(it) }
        dictation.onFinalText = { latestFinal.value(it) }
        dictation.refreshState()
    }
    DisposableEffect(dictation) {
        onDispose { dictation.stop() }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        micDenied = !granted
        if (granted) dictation.start(language)
    }

    fun toggleRecording() {
        when (state) {
            is VoiceDictation.State.Recording -> dictation.stop()
            VoiceDictation.State.Ready -> {
                val granted = ContextCompat.checkSelfPermission(
                    context, Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (granted) {
                    micDenied = false
                    dictation.start(language)
                } else {
                    permissionLauncher.launch(
                        Manifest.permission.RECORD_AUDIO
                    )
                }
            }
            else -> Unit
        }
    }

    val recording = state as? VoiceDictation.State.Recording
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Mic button: accent-filled while recording (tap to stop),
            // neutral card otherwise. Disabled states stay visible but
            // inert; the status line says why.
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(
                        if (recording != null) TdColors.Accent
                        else MaterialTheme.colorScheme.surface
                    )
                    .border(
                        1.dp,
                        if (recording != null) TdColors.Accent
                        else MaterialTheme.colorScheme.outline,
                        CircleShape
                    )
                    .clickable { toggleRecording() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (recording != null) {
                        Icons.Filled.Stop
                    } else {
                        Icons.Filled.Mic
                    },
                    contentDescription = stringResource(
                        if (recording != null) R.string.voice_stop
                        else R.string.voice_dictate
                    ),
                    tint = if (recording != null) {
                        MaterialTheme.colorScheme.onPrimary
                    } else {
                        TdColors.Accent
                    },
                    modifier = Modifier.size(26.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(
                        if (recording != null) R.string.voice_stop
                        else R.string.voice_dictate
                    ),
                    style = TextStyle(
                        fontSize = 15.sp, fontWeight = FontWeight.SemiBold
                    ),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = voiceStatusText(state, micDenied),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (recording != null) {
                        TdColors.Accent
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
            // Level dots while recording: filled count follows the mic.
            if (recording != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    val filled = (recording.level * 5)
                        .toInt().coerceIn(1, 5)
                    repeat(5) { index ->
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(
                                    if (index < filled) TdColors.Accent
                                    else MaterialTheme.colorScheme
                                        .surfaceVariant
                                )
                        )
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Language choice: Auto detects Bengali vs English on the
            // phone (tinylid); the other two pin the language.
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surface)
                    .border(
                        1.dp, MaterialTheme.colorScheme.outline, CircleShape
                    )
                    .padding(4.dp)
            ) {
                VoiceLanguageOption(
                    label = stringResource(R.string.voice_auto),
                    selected = language == VoiceLanguage.AUTO,
                    modifier = Modifier.weight(1f)
                ) { language = VoiceLanguage.AUTO }
                VoiceLanguageOption(
                    label = stringResource(R.string.voice_bengali),
                    selected = language == VoiceLanguage.BENGALI,
                    modifier = Modifier.weight(1f)
                ) { language = VoiceLanguage.BENGALI }
                VoiceLanguageOption(
                    label = stringResource(R.string.voice_english),
                    selected = language == VoiceLanguage.ENGLISH,
                    modifier = Modifier.weight(1f)
                ) { language = VoiceLanguage.ENGLISH }
            }
            if (state == VoiceDictation.State.NeedsModels ||
                state is VoiceDictation.State.Failed
            ) {
                Box(
                    modifier = Modifier
                        .height(40.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surface)
                        .border(
                            1.dp, MaterialTheme.colorScheme.outline,
                            CircleShape
                        )
                        .clickable { dictation.downloadModels() }
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.voice_download),
                        style = TextStyle(
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        ),
                        color = TdColors.Accent
                    )
                }
            }
        }
        Spacer(Modifier.height(0.dp))
    }
}

@Composable
private fun voiceStatusText(
    state: VoiceDictation.State,
    micDenied: Boolean
): String {
    if (micDenied) return stringResource(R.string.voice_mic_needed)
    return when (state) {
        VoiceDictation.State.NativeMissing ->
            stringResource(R.string.voice_native_missing)
        VoiceDictation.State.NeedsModels ->
            stringResource(R.string.voice_hint)
        is VoiceDictation.State.Downloading -> stringResource(
            R.string.voice_downloading,
            state.fileName,
            state.percent ?: 0
        )
        VoiceDictation.State.Ready ->
            stringResource(R.string.voice_hint)
        is VoiceDictation.State.Recording -> {
            val seconds = state.elapsedMs / 1000
            val clock = "%d:%02d".format(seconds / 60, seconds % 60)
            val detected = when (state.detectedCode) {
                "bn" -> stringResource(R.string.voice_detected_bn)
                "en" -> stringResource(R.string.voice_detected_en)
                else -> null
            }
            stringResource(R.string.voice_listening, clock) +
                if (detected != null) " · $detected" else ""
        }
        VoiceDictation.State.Finishing ->
            stringResource(R.string.voice_finishing)
        is VoiceDictation.State.Failed ->
            if (state.reason == "download") {
                stringResource(R.string.voice_download_failed)
            } else {
                stringResource(R.string.voice_failed)
            }
    }
}

@Composable
private fun VoiceLanguageOption(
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
            .padding(vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = TextStyle(
                fontSize = 13.sp, fontWeight = FontWeight.SemiBold
            ),
            color = if (selected) MaterialTheme.colorScheme.onPrimary
            else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
