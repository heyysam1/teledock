package com.teledock.app.voice

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Pure TinyASR model-catalog logic (no Android imports, unit-tested).
 *
 * TinyASR (Telegram, Apache 2.0) ships one INT4 pack per language group
 * (~30-38 MiB gzipped) plus helpers: `silero-vad` (always required) and
 * `tinylid` (~4 MiB, spoken-language detection for Auto). The downloadable
 * list is models.json on Hugging Face; each entry is
 * {"languages":[...], "model":"https://…/x.tzf.gz", "version":N} where
 * version is the lowest tinyasr_version() allowed to use the file.
 * Resolution follows upstream INTEGRATION.md: per code, the entry with
 * the highest version that is <= the library version wins; newer entries
 * are ignored completely. Codes compare ignoring case, '_' == '-'.
 */
object VoiceCatalog {

    const val MODELS_JSON_URL =
        "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models.json"

    /** Codes Tele Dock needs: the two dictation languages + helpers. */
    val NEEDED_CODES = listOf("bn", "en", "silero-vad", "tinylid")

    data class Entry(
        val languages: List<String>,
        val modelUrl: String,
        val version: Int
    ) {
        /** Unpacked file name, e.g. bn.tzf from …/bn.tzf.gz. */
        val fileName: String
            get() = modelUrl.substringAfterLast('/')
                .substringBefore('?')
                .removeSuffix(".gz")
    }

    private fun norm(code: String): String =
        code.lowercase().replace('_', '-')

    /** Parse models.json; malformed entries are skipped, never fatal. */
    fun parse(jsonText: String): List<Entry> {
        val root = runCatching { Json.parseToJsonElement(jsonText) }
            .getOrNull() ?: return emptyList()
        val array: JsonArray = when (root) {
            is JsonArray -> root
            is JsonObject -> root["models"]?.let {
                runCatching { it.jsonArray }.getOrNull()
            } ?: return emptyList()
            else -> return emptyList()
        }
        return array.mapNotNull { element ->
            val obj = runCatching { element.jsonObject }.getOrNull()
                ?: return@mapNotNull null
            val languages = obj["languages"]?.let {
                runCatching { it.jsonArray }.getOrNull()
            }?.mapNotNull { it.jsonPrimitive.contentOrNull }
                ?.filter { it.isNotBlank() }
                ?: return@mapNotNull null
            val model = obj["model"]?.jsonPrimitive?.contentOrNull
                ?: return@mapNotNull null
            if (!model.startsWith("https://")) return@mapNotNull null
            val version = obj["version"]?.jsonPrimitive?.intOrNull ?: 0
            if (languages.isEmpty()) null
            else Entry(languages, model, version)
        }
    }

    /**
     * Resolve [codes] against [entries] for a library at [libVersion].
     * Same version: the first entry in file order wins (upstream rule).
     * Codes with no usable entry are absent from the result.
     */
    fun resolve(
        entries: List<Entry>,
        libVersion: Int,
        codes: List<String> = NEEDED_CODES
    ): Map<String, Entry> {
        val best = LinkedHashMap<String, Entry>()
        for (entry in entries) {
            if (entry.version > libVersion) continue
            for (code in entry.languages) {
                val key = norm(code)
                val current = best[key]
                if (current == null || entry.version > current.version) {
                    best[key] = entry
                }
            }
        }
        return codes.mapNotNull { code ->
            best[norm(code)]?.let { norm(code) to it }
        }.toMap()
    }

    /**
     * Distinct files to download for [resolved]: one pack can cover both
     * bn and en after a regrouping, and it must be fetched only once.
     */
    fun filesToDownload(resolved: Map<String, Entry>): List<Entry> =
        resolved.values.distinctBy { it.fileName }
}

/** Dictation language choice shown next to the mic button. */
enum class VoiceLanguage(val code: String?) {
    AUTO(null),   // tinylid decides between bn/en
    BENGALI("bn"),
    ENGLISH("en")
}

/**
 * One TinyASR live-session event batch (JSON array from
 * tinyasr_session_push / _finish). commit: words are final. partial:
 * open+tail replace the previous partial. replace: whole text replaced
 * (tinypar at the end). eou: end-of-utterance probability, display only.
 */
object VoiceTranscript {

    data class Word(val text: String, val join: Boolean)

    /** Join words: a space between words unless "join": true. */
    fun joinWords(words: List<Word>): String {
        val out = StringBuilder()
        for (word in words) {
            if (out.isNotEmpty() && !word.join) out.append(' ')
            out.append(word.text)
        }
        return out.toString()
    }

    private fun wordsOf(obj: JsonObject, key: String): List<Word> {
        val array = obj[key]?.let {
            runCatching { it.jsonArray }.getOrNull()
        } ?: return emptyList()
        return array.mapNotNull { element ->
            val word = runCatching { element.jsonObject }.getOrNull()
                ?: return@mapNotNull null
            val text = word["text"]?.jsonPrimitive?.contentOrNull
                ?: return@mapNotNull null
            val join = word["join"]?.jsonPrimitive?.contentOrNull == "true"
            Word(text, join)
        }
    }

    /**
     * Fold one event batch into (committed, provisional) text.
     * Returns the new pair; unknown events and malformed JSON keep the
     * previous pair, so a bad batch never eats dictated text.
     */
    fun applyEvents(
        committed: String,
        provisional: String,
        eventsJson: String
    ): Pair<String, String> {
        val root = runCatching { Json.parseToJsonElement(eventsJson) }
            .getOrNull() ?: return committed to provisional
        val array = runCatching { root.jsonArray }.getOrNull()
            ?: return committed to provisional
        var done = committed
        var open = provisional
        for (element in array) {
            val event = runCatching { element.jsonObject }.getOrNull()
                ?: continue
            when (event["type"]?.jsonPrimitive?.contentOrNull) {
                "commit" -> {
                    val words = joinWords(wordsOf(event, "words"))
                    if (words.isNotEmpty()) {
                        done = if (done.isEmpty()) words
                        else "$done $words"
                    }
                    open = ""
                }
                "partial" -> {
                    val openWords = joinWords(wordsOf(event, "open"))
                    val tailWords = joinWords(wordsOf(event, "tail"))
                    open = listOf(openWords, tailWords)
                        .filter { it.isNotEmpty() }
                        .joinToString(" ")
                }
                "replace" -> {
                    done = joinWords(wordsOf(event, "words"))
                    open = ""
                }
                else -> Unit // eou and anything newer: display only
            }
        }
        return done to open
    }

    /** Full text to show in the box: committed + provisional. */
    fun displayText(committed: String, provisional: String): String =
        listOf(committed, provisional)
            .filter { it.isNotEmpty() }
            .joinToString(" ")
}

/**
 * Provisional-segment editing for the keyboard box: dictation inserts at
 * [anchor] and each partial replaces the previous provisional segment, so
 * the Live diff streams revisions to the PC exactly like voice typing
 * from the phone keyboard already does. If the user edited the segment
 * meanwhile (it no longer matches), the new text is appended at the end
 * instead of overwriting their edit.
 */
object ProvisionalText {

    data class Result(val text: String, val anchor: Int, val length: Int)

    fun apply(
        text: String,
        anchor: Int,
        previousLength: Int,
        previous: String,
        next: String
    ): Result {
        val safeAnchor = anchor.coerceIn(0, text.length)
        val segmentMatches = previousLength == previous.length &&
            safeAnchor + previousLength <= text.length &&
            text.regionMatches(safeAnchor, previous, 0, previous.length)
        return if (segmentMatches) {
            Result(
                text.replaceRange(
                    safeAnchor, safeAnchor + previousLength, next
                ),
                safeAnchor,
                next.length
            )
        } else {
            val separator = if (text.isEmpty() || next.isEmpty() ||
                text.endsWith(" ") || text.endsWith("\n")
            ) "" else " "
            val appended = text + separator + next
            Result(appended, text.length + separator.length, next.length)
        }
    }
}
