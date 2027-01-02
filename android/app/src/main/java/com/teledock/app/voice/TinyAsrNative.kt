package com.teledock.app.voice

/**
 * JNI bridge to TinyASR (Telegram, Apache 2.0), built from
 * github.com/dkaraush/tinyasr with:
 *   cargo build --release --features c-api --target aarch64-linux-android
 * and linked into libteledock_voice.so by src/main/cpp/CMakeLists.txt.
 *
 * The native library is only packaged when a prebuilt libtinyasr.a is
 * present at build time (see android/app/build.gradle.kts and
 * tools/build-tinyasr-android.sh). Until then [available] is false and
 * the UI says so plainly instead of pretending to transcribe.
 */
object TinyAsrNative {

    val available: Boolean = try {
        System.loadLibrary("teledock_voice")
        true
    } catch (e: UnsatisfiedLinkError) {
        false
    } catch (e: SecurityException) {
        false
    }

    /** tinyasr_version(): gates which models.json entries may be used. */
    external fun version(): Int

    /**
     * Load one unpacked .tzf pack + unpacked silero_vad.onnx.
     * Returns an opaque handle, or 0 with [error] filled.
     */
    external fun loadModel(
        modelPath: String,
        vadPath: String,
        threads: Int,
        error: Array<String>
    ): Long

    external fun freeModel(handle: Long)

    /** Start a live session in exactly one language ("bn" / "en"). */
    external fun sessionNew(
        modelHandle: Long,
        language: String,
        error: Array<String>
    ): Long

    /**
     * Push mono 16 kHz float PCM in [-1, 1]. Returns the JSON event
     * array (commit/partial/replace/eou), possibly "[]".
     */
    external fun sessionPush(sessionHandle: Long, pcm: FloatArray): String

    /** Flush at end of recording; returns the final JSON event array. */
    external fun sessionFinish(sessionHandle: Long): String

    external fun sessionFree(sessionHandle: Long)

    /**
     * tinylid spoken-language detection over recorded PCM, limited to
     * [candidates] (comma separated, e.g. "bn,en"). Returns the chosen
     * code, or null when no speech was heard. [probability] receives
     * the detector confidence.
     */
    external fun detectLanguage(
        lidPath: String,
        vadPath: String,
        pcm: FloatArray,
        candidates: String,
        probability: FloatArray
    ): String?
}
