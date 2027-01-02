package com.teledock.app.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.sqrt

/**
 * Voice dictation pipeline: phone mic -> TinyASR on the phone -> text
 * into the keyboard box (and from there to the PC through the normal
 * Live diff / Compose send). Audio never leaves the phone.
 *
 * Mic: AudioRecord, 16 kHz mono PCM16, converted to float [-1, 1],
 * which is the only input TinyASR takes. A live session streams
 * partials; committed + provisional text is reported on every event.
 *
 * Auto language: the session starts in the last used language (Bengali
 * first time) so partials appear immediately, tinylid checks the
 * buffered audio at 2 s and 5 s, and a confident different answer
 * restarts the session in that language and replays the buffer
 * (upstream INTEGRATION.md guidance; thresholds from its table).
 */
class VoiceDictation(context: Context) {

    sealed interface State {
        /** Native library not in this build: dictation cannot run. */
        data object NativeMissing : State
        /** Packs not downloaded yet. */
        data object NeedsModels : State
        data class Downloading(val fileName: String, val percent: Int?) :
            State
        data object Ready : State
        data class Recording(
            val language: VoiceLanguage,
            val detectedCode: String?,
            val elapsedMs: Long,
            val level: Float
        ) : State
        data object Finishing : State
        data class Failed(val reason: String) : State
    }

    private val store = VoiceModelStore(context)
    private val prefs = context.getSharedPreferences(
        "tele-dock-voice", Context.MODE_PRIVATE
    )
    private val scope = CoroutineScope(Dispatchers.Main + Job())

    private val _state = MutableStateFlow<State>(initialState())
    val state: StateFlow<State> = _state

    /** Called on the main thread with committed+provisional text. */
    var onText: ((String) -> Unit)? = null
    /** Called on the main thread once, with the final text. */
    var onFinalText: ((String) -> Unit)? = null

    private var recordJob: Job? = null
    @Volatile private var stopRequested = false

    private fun initialState(): State = when {
        !TinyAsrNative.available -> State.NativeMissing
        !store.isReady() -> State.NeedsModels
        else -> State.Ready
    }

    fun refreshState() {
        if (recordJob?.isActive == true) return
        _state.value = initialState()
    }

    fun downloadModels() {
        if (recordJob?.isActive == true) return
        scope.launch {
            store.downloadAll { download ->
                _state.value = when (download) {
                    is VoiceModelStore.DownloadState.Running ->
                        State.Downloading(
                            download.fileName, download.percent
                        )
                    is VoiceModelStore.DownloadState.Done ->
                        initialState()
                    is VoiceModelStore.DownloadState.Failed ->
                        State.Failed("download")
                    VoiceModelStore.DownloadState.Idle -> initialState()
                }
            }
        }
    }

    fun deleteModels() {
        if (recordJob?.isActive == true) return
        store.deleteAll()
        refreshState()
    }

    fun installedBytes(): Long = store.installedBytes()

    /**
     * Start recording in [language]. Caller must already hold
     * RECORD_AUDIO. No-op unless Ready.
     */
    fun start(language: VoiceLanguage) {
        if (_state.value != State.Ready) return
        stopRequested = false
        recordJob = scope.launch(Dispatchers.IO) {
            runSession(language)
        }
    }

    fun stop() {
        stopRequested = true
    }

    @SuppressLint("MissingPermission") // checked by the UI before start()
    private suspend fun runSession(language: VoiceLanguage) {
        val vad = store.fileFor("silero-vad")
        val lid = store.fileFor("tinylid")
        var code = language.code ?: lastCode()
        var modelFile = store.fileFor(code)
        if (vad == null || modelFile == null) {
            _state.value = State.NeedsModels
            return
        }
        val error = arrayOf("")
        var model = TinyAsrNative.loadModel(
            modelFile.absolutePath, vad.absolutePath,
            threads = Runtime.getRuntime().availableProcessors()
                .coerceIn(1, 4),
            error = error
        )
        if (model == 0L) {
            _state.value = State.Failed("model_load")
            return
        }
        var session = TinyAsrNative.sessionNew(model, code, error)
        if (session == 0L) {
            TinyAsrNative.freeModel(model)
            _state.value = State.Failed("model_load")
            return
        }

        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(SAMPLE_RATE)
            )
        } catch (e: Exception) {
            null
        }
        if (recorder == null ||
            recorder.state != AudioRecord.STATE_INITIALIZED
        ) {
            recorder?.release()
            TinyAsrNative.sessionFree(session)
            TinyAsrNative.freeModel(model)
            _state.value = State.Failed("microphone")
            return
        }

        var committed = ""
        var provisional = ""
        var lastEmitted: String? = null
        suspend fun emit(final: Boolean = false) {
            val text = VoiceTranscript.displayText(committed, provisional)
            if (!final && text == lastEmitted) return
            lastEmitted = text
            withContext(Dispatchers.Main) {
                if (final) onFinalText?.invoke(text) else onText?.invoke(text)
            }
        }
        fun fold(eventsJson: String) {
            val (done, open) = VoiceTranscript.applyEvents(
                committed, provisional, eventsJson
            )
            committed = done
            provisional = open
        }

        // Buffered PCM lets Auto replay from the start after a language
        // switch. 16 kHz float is 64 KB/s; the cap is a safety stop.
        val buffer = ArrayList<FloatArray>()
        var bufferedSamples = 0L
        val startedAt = System.currentTimeMillis()
        var detectedCode: String? = language.code
        var nextDetectAtMs = 2_000L
        _state.value = State.Recording(language, detectedCode, 0L, 0f)

        try {
            recorder.startRecording()
            val chunk = ShortArray(SAMPLE_RATE / 10) // 100 ms
            while (!stopRequested) {
                val read = recorder.read(chunk, 0, chunk.size)
                if (read <= 0) {
                    if (read < 0) break else continue
                }
                val pcm = FloatArray(read) { chunk[it] / 32768f }
                buffer.add(pcm)
                bufferedSamples += read
                if (bufferedSamples > MAX_SAMPLES) break
                fold(TinyAsrNative.sessionPush(session, pcm))
                emit()
                val elapsed = System.currentTimeMillis() - startedAt
                _state.value = State.Recording(
                    language, detectedCode, elapsed, levelOf(pcm)
                )
                // Auto: tinylid at 2 s, then 5 s, on the buffer so far.
                if (language == VoiceLanguage.AUTO && lid != null &&
                    elapsed >= nextDetectAtMs
                ) {
                    nextDetectAtMs = if (elapsed < 5_000) 5_000 else Long.MAX_VALUE
                    val probability = FloatArray(1)
                    val heard = TinyAsrNative.detectLanguage(
                        lid.absolutePath, vad.absolutePath,
                        flatten(buffer), "bn,en", probability
                    )
                    val threshold = if (elapsed < 5_000) 0.75f else 0.6f
                    if (heard != null && heard != code &&
                        probability[0] >= threshold
                    ) {
                        val newModelFile = store.fileFor(heard)
                        if (newModelFile != null) {
                            val newModel = TinyAsrNative.loadModel(
                                newModelFile.absolutePath,
                                vad.absolutePath,
                                threads = Runtime.getRuntime()
                                    .availableProcessors().coerceIn(1, 4),
                                error = error
                            )
                            // Only swap after the new session exists:
                            // a failed switch keeps the old session and
                            // its text instead of clearing the box.
                            val newSession = if (newModel != 0L) {
                                TinyAsrNative.sessionNew(
                                    newModel, heard, error
                                )
                            } else {
                                0L
                            }
                            if (newSession != 0L) {
                                TinyAsrNative.sessionFree(session)
                                TinyAsrNative.freeModel(model)
                                model = newModel
                                session = newSession
                                code = heard
                                detectedCode = heard
                                committed = ""
                                provisional = ""
                                run {
                                    for (part in buffer) {
                                        fold(
                                            TinyAsrNative.sessionPush(
                                                session, part
                                            )
                                        )
                                    }
                                    emit()
                                }
                            } else if (newModel != 0L) {
                                TinyAsrNative.freeModel(newModel)
                            }
                        }
                    } else if (heard != null &&
                        probability[0] >= threshold
                    ) {
                        detectedCode = heard
                    }
                }
            }
        } catch (e: Exception) {
            _state.value = State.Failed("microphone")
        } finally {
            runCatching { recorder.stop() }
            recorder.release()
        }

        if (session != 0L) {
            _state.value = State.Finishing
            runCatching { fold(TinyAsrNative.sessionFinish(session)) }
            TinyAsrNative.sessionFree(session)
        }
        TinyAsrNative.freeModel(model)
        // Remember a confidently used language as the next Auto fallback.
        if (language != VoiceLanguage.AUTO || detectedCode != null) {
            prefs.edit().putString("last_code", code).apply()
        }
        emit(final = true)
        _state.value = initialState()
    }

    private fun lastCode(): String =
        prefs.getString("last_code", "bn")?.takeIf { it == "bn" || it == "en" }
            ?: "bn"

    private fun flatten(buffer: List<FloatArray>): FloatArray {
        val out = FloatArray(buffer.sumOf { it.size })
        var offset = 0
        for (part in buffer) {
            part.copyInto(out, offset)
            offset += part.size
        }
        return out
    }

    private fun levelOf(pcm: FloatArray): Float {
        if (pcm.isEmpty()) return 0f
        var sum = 0.0
        for (sample in pcm) sum += sample * sample
        return sqrt(sum / pcm.size).toFloat().coerceIn(0f, 1f)
    }

    private companion object {
        const val SAMPLE_RATE = 16_000
        // 15 minutes of dictation; long writing, bounded memory.
        const val MAX_SAMPLES = SAMPLE_RATE * 60L * 15L
    }
}
