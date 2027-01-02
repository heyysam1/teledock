package com.teledock.app

import com.teledock.app.voice.ProvisionalText
import com.teledock.app.voice.VoiceCatalog
import com.teledock.app.voice.VoiceTranscript
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** TinyASR catalog resolution, transcript events, provisional editing. */
class VoiceTest {

    private val catalogJson = """
        [
          {"languages":["bn"],"model":"https://example.test/models/bn.tzf.gz","version":9},
          {"languages":["bn"],"model":"https://example.test/models/bn-v11.tzf.gz","version":11},
          {"languages":["en","ru","uk"],"model":"https://example.test/models/en-ru-uk.tzf.gz","version":10},
          {"languages":["silero-vad"],"model":"https://example.test/models/silero_vad.onnx.gz","version":10},
          {"languages":["tinylid"],"model":"https://example.test/models/tinylid.bin.gz","version":10},
          {"languages":["fr"],"model":"http://insecure.test/fr.tzf.gz","version":10},
          {"broken":true}
        ]
    """.trimIndent()

    @Test
    fun resolvePicksHighestVersionNotAboveLibrary() {
        val entries = VoiceCatalog.parse(catalogJson)
        val resolved = VoiceCatalog.resolve(entries, libVersion = 10)
        assertEquals(
            setOf("bn", "en", "silero-vad", "tinylid"),
            resolved.keys
        )
        // bn v11 needs a newer library: the v9 pack wins at lib 10.
        assertEquals("bn.tzf", resolved.getValue("bn").fileName)
        assertEquals("en-ru-uk.tzf", resolved.getValue("en").fileName)
        assertEquals(
            "silero_vad.onnx", resolved.getValue("silero-vad").fileName
        )
        assertEquals("tinylid.bin", resolved.getValue("tinylid").fileName)
    }

    @Test
    fun resolveAtNewerLibraryTakesNewerPack() {
        val resolved = VoiceCatalog.resolve(
            VoiceCatalog.parse(catalogJson), libVersion = 11
        )
        assertEquals("bn-v11.tzf", resolved.getValue("bn").fileName)
    }

    @Test
    fun parseSkipsInsecureAndBrokenEntries() {
        val entries = VoiceCatalog.parse(catalogJson)
        assertTrue(entries.none { it.modelUrl.startsWith("http://") })
        assertEquals(5, entries.size)
        assertEquals(emptyList<VoiceCatalog.Entry>(), VoiceCatalog.parse("nope"))
        assertEquals(emptyList<VoiceCatalog.Entry>(), VoiceCatalog.parse("{}"))
    }

    @Test
    fun sharedPackDownloadsOnce() {
        val entries = VoiceCatalog.parse(
            """
            [
              {"languages":["bn","en"],"model":"https://example.test/bn-en.tzf.gz","version":10},
              {"languages":["silero-vad"],"model":"https://example.test/silero_vad.onnx.gz","version":10},
              {"languages":["tinylid"],"model":"https://example.test/tinylid.bin.gz","version":10}
            ]
            """.trimIndent()
        )
        val resolved = VoiceCatalog.resolve(entries, libVersion = 10)
        assertEquals(3, VoiceCatalog.filesToDownload(resolved).size)
    }

    @Test
    fun transcriptCommitPartialReplace() {
        var pair = "" to ""
        pair = VoiceTranscript.applyEvents(
            pair.first, pair.second,
            """[{"type":"partial","open":[{"text":"আমি"}],"tail":[{"text":"এখন"}]}]"""
        )
        assertEquals("আমি এখন", VoiceTranscript.displayText(pair.first, pair.second))
        pair = VoiceTranscript.applyEvents(
            pair.first, pair.second,
            """[{"type":"commit","words":[{"text":"আমি"},{"text":"এখন"},{"text":"লিখছি"},{"text":"।","join":true}]},
                {"type":"partial","open":[{"text":"লম্বা"}],"tail":[]}]"""
        )
        assertEquals(
            "আমি এখন লিখছি। লম্বা",
            VoiceTranscript.displayText(pair.first, pair.second)
        )
        pair = VoiceTranscript.applyEvents(
            pair.first, pair.second,
            """[{"type":"replace","words":[{"text":"আমি"},{"text":"এখন"},{"text":"লিখছি।"}]}]"""
        )
        assertEquals(
            "আমি এখন লিখছি।",
            VoiceTranscript.displayText(pair.first, pair.second)
        )
    }

    @Test
    fun transcriptIgnoresEouAndMalformed() {
        val pair = VoiceTranscript.applyEvents(
            "আগের", "খোলা",
            """[{"type":"eou","p":0.9},{"type":"future","words":[]}]"""
        )
        assertEquals("আগের" to "খোলা", pair)
        assertEquals(
            "আগের" to "খোলা",
            VoiceTranscript.applyEvents("আগের", "খোলা", "not json")
        )
    }

    @Test
    fun provisionalReplacesSegmentAtAnchor() {
        var result = ProvisionalText.apply("Hello ", 6, 0, "", "আমি")
        assertEquals("Hello আমি", result.text)
        result = ProvisionalText.apply(
            result.text, result.anchor, result.length, "আমি", "আমি এখন"
        )
        assertEquals("Hello আমি এখন", result.text)
        assertEquals(6, result.anchor)
    }

    @Test
    fun provisionalAppendsAfterUserEdit() {
        // User changed the segment meanwhile: never overwrite their edit.
        val result = ProvisionalText.apply(
            "Hello edited", 6, 3, "আমি", "আমি এখন"
        )
        assertEquals("Hello edited আমি এখন", result.text)
    }
}
