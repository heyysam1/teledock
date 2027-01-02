package com.teledock.app

import com.teledock.app.protocol.EditPayload
import com.teledock.app.protocol.EnvelopeCodec
import com.teledock.app.protocol.KeyPayload
import com.teledock.app.protocol.BatchAction
import com.teledock.app.protocol.ComposeSendTracker
import com.teledock.app.protocol.DirectKeyAccumulator
import com.teledock.app.protocol.KeyboardFlushCoordinator
import com.teledock.app.protocol.QueuedKeyboardBatch
import com.teledock.app.protocol.batchAction
import com.teledock.app.protocol.claimOwedBefore
import com.teledock.app.protocol.KeyboardDiff
import com.teledock.app.protocol.RateLimiter
import com.teledock.app.protocol.KeyboardMessage
import com.teledock.app.protocol.KeyboardSendGate
import com.teledock.app.protocol.KeyboardSender
import com.teledock.app.protocol.KeyboardSetTextPayload
import com.teledock.app.protocol.MessageType
import com.teledock.app.protocol.TextInsertPayload
import com.teledock.app.protocol.envelopeOf
import com.teledock.app.protocol.payloadAs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * (Keyboard WiFi) unit tests: edit-unit diff, sender state machine,
 * canonical payloads.
 */
class KeyboardTest {

    /**
     * The target app (Chrome textbox / Windows edit): one Backspace
     * deletes exactly one code point, never a whole grapheme cluster.
     * This is the model the diff must satisfy; the old grapheme diff
     * turned টা -> টাই into backspace + টাই, which landed as টটাই.
     */
    private fun applyEdit(old: String, edit: KeyboardDiff.Edit): String {
        var result = old
        repeat(edit.backspaces) {
            if (result.isNotEmpty()) {
                val cp = result.codePointBefore(result.length)
                result = result.dropLast(Character.charCount(cp))
            }
        }
        return result + edit.text
    }

    private fun typeStepsTargetApp(steps: List<String>): String {
        var field = ""
        var prev = ""
        for (step in steps) {
            field = applyEdit(field, KeyboardDiff.diff(prev, step))
            assertEquals("step $prev -> $step", step, field)
            prev = step
        }
        return field
    }

    @Test
    fun bengaliConjunctsAndVowelSignsAreOneCluster() {
        assertEquals(listOf("ক্ষ"), KeyboardDiff.graphemes("ক্ষ"))
        assertEquals(listOf("স্ত্রী"), KeyboardDiff.graphemes("স্ত্রী"))
        assertEquals(listOf("আ", "মি"), KeyboardDiff.graphemes("আমি"))
        assertEquals(listOf("বাং", "লা"), KeyboardDiff.graphemes("বাংলা"))
        assertEquals(
            listOf("কে", "ম", "ন", " ", "আ", "ছো"),
            KeyboardDiff.graphemes("কেমন আছো")
        )
    }

    @Test
    fun zwjZwnjAndEmojiSequencesStayTogether() {
        assertEquals(1, KeyboardDiff.graphemeCount("র\u200Dয"))
        assertEquals(
            listOf("ক\u200C", "ষ"),
            KeyboardDiff.graphemes("ক\u200Cষ")
        )
        assertEquals(1, KeyboardDiff.graphemeCount("👨‍👩‍👧‍👦"))
        assertEquals(1, KeyboardDiff.graphemeCount("🇧🇩"))
        assertEquals(1, KeyboardDiff.graphemeCount("👍🏽"))
    }

    @Test
    fun diffAppendAndAvroStages() {
        val append = KeyboardDiff.diff("আমি", "আমি ভালো")
        assertEquals(0, append.backspaces)
        assertEquals(" ভালো", append.text)

        var pc = ""
        var prev = ""
        for (step in listOf("আ", "আম", "আমি")) {
            pc = applyEdit(pc, KeyboardDiff.diff(prev, step))
            assertEquals(step, pc)
            prev = step
        }
        // ক -> ক্ষ is a plain insert of virama + ষ; a backspace would
        // delete ক itself in the target app.
        val conjunct = KeyboardDiff.diff("ক", "ক্ষ")
        assertEquals(0, conjunct.backspaces)
        assertEquals("্ষ", conjunct.text)
        assertEquals("ক্ষ", applyEdit("ক", conjunct))
        assertEquals("ক্ষ", applyEdit("ক্", KeyboardDiff.diff("ক্", "ক্ষ")))
    }

    @Test
    fun diffAutocorrectVoiceAndCursorMiddle() {
        assertEquals(
            "আমি ভালো আছি",
            applyEdit("ami valo achi", KeyboardDiff.diff("ami valo achi", "আমি ভালো আছি"))
        )
        val old = "আমি স্কুলে যাই"
        val new = "আমি কলেজে যাই"
        assertEquals(new, applyEdit(old, KeyboardDiff.diff(old, new)))
        val middle = KeyboardDiff.diff("abcd", "abXcd")
        assertEquals(2, middle.backspaces)
        assertEquals("Xcd", middle.text)
        assertEquals("abXcd", applyEdit("abcd", middle))
    }

    @Test
    fun diffDeletionClearAndEmoji() {
        assertEquals(1, KeyboardDiff.diff("আমি", "আম").backspaces)
        val clear = KeyboardDiff.diff("hello", "")
        assertEquals(5, clear.backspaces)
        assertEquals("", applyEdit("hello", clear))
        assertTrue(KeyboardDiff.diff("same", "same").isNoop)
        val emoji = KeyboardDiff.diff("hi 👍", "hi 👍🏽")
        assertEquals(1, emoji.backspaces)
        assertEquals("hi 👍🏽", applyEdit("hi 👍", emoji))
    }

    @Test
    fun editUnitsSplitCodePointsButJoinEmoji() {
        assertEquals(listOf("ট", "া"), KeyboardDiff.editUnits("টা"))
        assertEquals(listOf("ক", "্", "ষ"), KeyboardDiff.editUnits("ক্ষ"))
        assertEquals(listOf("আ", "ম", "ি"), KeyboardDiff.editUnits("আমি"))
        assertEquals(listOf("👍🏽"), KeyboardDiff.editUnits("👍🏽"))
        assertEquals(listOf("❤️"), KeyboardDiff.editUnits("❤️"))
        assertEquals(
            listOf("👨‍👩‍👧‍👦"),
            KeyboardDiff.editUnits("👨‍👩‍👧‍👦")
        )
        assertEquals(
            listOf("🇧🇩", "🇮🇳"),
            KeyboardDiff.editUnits("🇧🇩🇮🇳")
        )
        assertEquals(listOf("a", "👍", "b"), KeyboardDiff.editUnits("a👍b"))
        // Applying a backspace count pops edit units, not clusters.
        assertEquals("আমি ক্", KeyboardDiff.dropLastEditUnits("আমি ক্ষ", 1))
        assertEquals("hi ", KeyboardDiff.dropLastEditUnits("hi 👍🏽", 1))
    }

    @Test
    fun typingInTargetAppNeverDuplicates() {
        // Sami's real test: the old grapheme diff landed টটাইপ here.
        assertEquals(
            "টাইপ",
            typeStepsTargetApp(listOf("ট", "টা", "টাই", "টাইপ"))
        )
        // টা -> টাই is insert-only now.
        val tai = KeyboardDiff.diff("টা", "টাই")
        assertEquals(0, tai.backspaces)
        assertEquals("ই", tai.text)
        assertEquals("ক্ষ", typeStepsTargetApp(listOf("ক", "ক্", "ক্ষ")))
        assertEquals(
            "লিখলে",
            typeStepsTargetApp(listOf("লি", "লিখ", "লিখলে"))
        )
        assertEquals("করে", typeStepsTargetApp(listOf("ক", "কর", "করে")))
        // Voice revision: the tail word is replaced mid-stream.
        assertEquals(
            "আমি বাজারে যাব কাল",
            typeStepsTargetApp(
                listOf(
                    "আমি বাজারে",
                    "আমি বাজারে যাবো",
                    "আমি বাজারে যাব",
                    "আমি বাজারে যাব কাল"
                )
            )
        )
        // Deleting back through vowel signs, one code point per press.
        assertEquals(
            "",
            typeStepsTargetApp(listOf("টাইপ", "টাই", "টা", "ট", ""))
        )
        // Emoji modifier change is one backspace + the new emoji.
        val emoji = KeyboardDiff.diff("👍", "👍🏽")
        assertEquals(1, emoji.backspaces)
        assertEquals("👍🏽", emoji.text)
        assertEquals("👍🏽", applyEdit("👍", emoji))
    }

    @Test
    fun diffSelectionDeleteAndPasteReplace() {
        // Select a middle word and press Backspace/Delete.
        val old = "আমি স্কুলে যাই"
        val deleted = "আমি যাই"
        assertEquals(deleted, applyEdit(old, KeyboardDiff.diff(old, deleted)))
        // Paste over the selection.
        val pasted = "আমি কলেজে যাই"
        assertEquals(pasted, applyEdit(old, KeyboardDiff.diff(old, pasted)))
        // Select all + delete is Clear All: one backspace per edit unit
        // (code point), not per grapheme cluster.
        val clear = KeyboardDiff.diff(old, "")
        assertEquals(KeyboardDiff.editUnits(old).size, clear.backspaces)
        assertEquals("", applyEdit(old, clear))
    }

    @Test
    fun senderClearAllLiveDeletesOnPc() {
        val sender = KeyboardSender()
        sender.onLiveTextChanged("আমি ভালো")
        sender.trackSent(2, "আমি ভালো")
        sender.onAck(2)
        val messages = sender.onLiveTextChanged("")
        assertEquals(1, messages.size)
        val edit = (messages[0] as KeyboardMessage.Edit).payload
        assertEquals(
            EditPayload(KeyboardDiff.editUnits("আমি ভালো").size, ""),
            edit
        )
        // Typing again after Clear All appends from empty.
        sender.trackSent(3, "")
        sender.onAck(3)
        val next = sender.onLiveTextChanged("নতুন")
        assertEquals(
            EditPayload(0, "নতুন"),
            (next[0] as KeyboardMessage.Edit).payload
        )
    }

    @Test
    fun keyboardSetTextWireVector() {
        // Desktop-encoded Clear All / mirror edit.
        val rustSetText = EnvelopeCodec.decode(
            """{"v":1,"type":"keyboard_set_text","seq":7,"ts":1798723957000,"payload":{"text":""}}"""
                .toByteArray()
        )
        assertEquals(MessageType.KEYBOARD_SET_TEXT, rustSetText.messageType)
        assertEquals(
            KeyboardSetTextPayload(""),
            rustSetText.payloadAs<KeyboardSetTextPayload>()
        )
        val encoded = EnvelopeCodec.decode(
            EnvelopeCodec.encode(
                envelopeOf(
                    MessageType.KEYBOARD_SET_TEXT, seq = 8,
                    payload = KeyboardSetTextPayload("আমি যাই")
                )
            )
        )
        assertEquals(
            "আমি যাই",
            encoded.payloadAs<KeyboardSetTextPayload>().text
        )
    }

    @Test
    fun chunkingNeverSplitsClusters() {
        val text = "ক্ষ".repeat(10)
        val chunks = KeyboardDiff.chunkText(text, 3)
        assertEquals(4, chunks.size)
        assertEquals(text, chunks.joinToString(""))
        assertTrue(chunks.all { KeyboardDiff.graphemeCount(it) <= 3 })
        assertTrue(KeyboardDiff.chunkText("").isEmpty())
        val long = KeyboardDiff.chunkText("আ".repeat(4500))
        assertEquals(3, long.size)
        assertEquals(500, KeyboardDiff.graphemeCount(long[2]))
    }

    @Test
    fun senderLiveFlowAndAckTracking() {
        val sender = KeyboardSender()
        val first = sender.onLiveTextChanged("আমি")
        assertEquals(1, first.size)
        val edit = (first[0] as KeyboardMessage.Edit).payload
        assertEquals(EditPayload(0, "আমি"), edit)
        sender.trackSent(2, "আমি")
        sender.trackSent(3, "আমি")
        sender.onAck(2)
        assertEquals(2L, sender.lastAckedSeq)
        assertEquals(1, sender.unackedCount())
        sender.onAck(3)
        assertEquals(0, sender.unackedCount())
        // No change -> no message.
        assertTrue(sender.onLiveTextChanged("আমি").isEmpty())
    }

    @Test
    fun senderReconnectNeverResendsRetainedText() {
        val sender = KeyboardSender()
        sender.onLiveTextChanged("পুরনো লেখা")
        sender.trackSent(2, "পুরনো লেখা")
        sender.onAck(2)
        sender.onDisconnect("পুরনো লেখা")
        assertEquals(0, sender.unackedCount())
        assertFalse(sender.awaitingResync)
        sender.onReconnect("পুরনো লেখা")
        // Same retained (acked) text: nothing to send.
        assertTrue(sender.onLiveTextChanged("পুরনো লেখা").isEmpty())
        // Only the new edit goes out.
        val messages = sender.onLiveTextChanged("পুরনো লেখা নতুন")
        assertEquals(1, messages.size)
        assertEquals(
            EditPayload(0, " নতুন"),
            (messages[0] as KeyboardMessage.Edit).payload
        )
    }

    @Test
    fun senderUnackedDisconnectNeedsExplicitResync() {
        val sender = KeyboardSender()
        sender.onLiveTextChanged("আমি")
        sender.trackSent(2, "আমি")
        sender.onAck(2)
        sender.onLiveTextChanged("আমি ভালো")
        sender.trackSent(3, "আমি ভালো")
        // Disconnect before ack: explicit not-sent state, no replay.
        sender.onDisconnect("আমি ভালো")
        assertTrue(sender.awaitingResync)
        sender.onReconnect("আমি ভালো")
        assertTrue(sender.onLiveTextChanged("আমি ভালো আছি").isEmpty())
        // User Resync sends only the unconfirmed diff.
        val messages = sender.resyncMessages("আমি ভালো আছি")
        assertEquals(1, messages.size)
        assertEquals(
            EditPayload(0, " ভালো আছি"),
            (messages[0] as KeyboardMessage.Edit).payload
        )
        assertFalse(sender.awaitingResync)
    }

    @Test
    fun senderRejectionRollsBackToAckedBaseline() {
        val sender = KeyboardSender()
        sender.onLiveTextChanged("আমি")
        sender.trackSent(2, "আমি")
        sender.onAck(2)
        sender.onLiveTextChanged("আমি ভালো")
        sender.trackSent(3, "আমি ভালো")
        sender.onRejected(3)
        assertTrue(sender.awaitingResync)
        assertEquals("আমি", sender.baseline)
        // Next edit re-sends the rejected portion, no silent divergence.
        val messages = sender.onLiveTextChanged("আমি ভালো আছি")
        assertEquals(
            EditPayload(0, " ভালো আছি"),
            (messages[0] as KeyboardMessage.Edit).payload
        )
    }

    @Test
    fun senderChunksHugeBackspaces() {
        val sender = KeyboardSender()
        val big = "আ".repeat(4500)
        sender.resetBaseline(big)
        val messages = sender.onLiveTextChanged("")
        assertEquals(3, messages.size)
        val counts = messages.map { (it as KeyboardMessage.Edit).payload.backspaces }
        assertEquals(listOf(2000, 2000, 500), counts)
        assertTrue(counts.all { it <= 2000 })
    }

    @Test
    fun liveGateRateStaysUnderRateLimit() {
        // Continuous changes every 10ms for 10s, key presses mixed in, plus a
        // ping every 2s: flushes must stay <=1/60ms and the total under the
        // 200 msg/10s session rate limit.
        val scheduler = com.teledock.app.protocol.LiveFlushScheduler()
        var flushes = 0
        var timerAt: Long? = null
        var lastFlush = Long.MIN_VALUE / 2
        var now = 0L
        while (now <= 10_000) {
            if (timerAt != null && now >= timerAt!!) {
                when (val d = scheduler.onTimer(now)) {
                    is com.teledock.app.protocol.LiveFlushScheduler.Decision.FlushNow -> {
                        assertTrue(now - lastFlush >= 60)
                        lastFlush = now
                        flushes++
                        timerAt = null
                    }
                    is com.teledock.app.protocol.LiveFlushScheduler.Decision.Schedule ->
                        timerAt = now + d.delayMs
                    else -> timerAt = null
                }
            }
            // A text change (or key button) every 10ms.
            when (val d = scheduler.onChange(now)) {
                is com.teledock.app.protocol.LiveFlushScheduler.Decision.FlushNow -> {
                    assertTrue(now - lastFlush >= 60)
                    lastFlush = now
                    flushes++
                }
                is com.teledock.app.protocol.LiveFlushScheduler.Decision.Schedule ->
                    if (timerAt == null) timerAt = now + d.delayMs
                else -> Unit
            }
            now += 10
        }
        val pings = 5
        assertTrue("flushes=$flushes", flushes <= 168)
        assertTrue(flushes + pings < 200)
    }

    @Test
    fun senderComposeChunksAndKeyButtons() {
        val sender = KeyboardSender()
        val messages = sender.composeMessages("আ".repeat(4500))
        assertEquals(3, messages.size)
        assertTrue(messages.all { it is KeyboardMessage.Insert })
        assertTrue(sender.composeMessages("").isEmpty())

        assertEquals("আমি\n", sender.applyKeyToLocalText("আমি", "enter"))
        assertEquals("আমি\t", sender.applyKeyToLocalText("আমি", "tab"))
        // The phone box button deletes the visible cluster (মি); the
        // Live diff turns that into 2 edit-unit backspaces for the PC.
        assertEquals("আ", sender.applyKeyToLocalText("আমি", "backspace"))
        // Empty box: Backspace must go to the PC as a direct key.
        assertNull(sender.applyKeyToLocalText("", "backspace"))
        assertEquals(
            KeyboardMessage.Key(KeyPayload("backspace", 1)),
            sender.keyMessage("backspace")
        )
    }

    @Test
    fun senderHugeLivePasteChunks() {
        val sender = KeyboardSender()
        val messages = sender.onLiveTextChanged("আ".repeat(4500))
        assertEquals(3, messages.size)
        assertTrue(messages[0] is KeyboardMessage.Edit)
        assertTrue(messages.drop(1).all { it is KeyboardMessage.Insert })
        for (message in messages) {
            val text = when (message) {
                is KeyboardMessage.Edit -> message.payload.text
                is KeyboardMessage.Insert -> message.payload.text
                is KeyboardMessage.Key -> ""
            }
            assertTrue(KeyboardDiff.graphemeCount(text) <= 2000)
        }
    }

    @Test
    fun sendGateCoalesces() {
        val gate = KeyboardSendGate(minIntervalMs = 60)
        assertTrue(gate.tryAcquire(1000))
        assertFalse(gate.tryAcquire(1030))
        assertEquals(30L, gate.waitMs(1030))
        assertTrue(gate.tryAcquire(1060))
    }

    @Test
    fun leadingEdgeFlushImmediateBurstCoalescesToLatest() {
        // No trailing debounce: the first change after a pause goes out
        // at once (realtime feel, no word-end wait), and a burst inside
        // the 60ms window becomes one trailing flush of the latest box.
        val scheduler = com.teledock.app.protocol.LiveFlushScheduler()
        assertEquals(
            com.teledock.app.protocol.LiveFlushScheduler.Decision.FlushNow,
            scheduler.onChange(1000)
        )
        assertEquals(
            com.teledock.app.protocol.LiveFlushScheduler.Decision
                .Schedule(50),
            scheduler.onChange(1010)
        )
        assertEquals(
            com.teledock.app.protocol.LiveFlushScheduler.Decision
                .AlreadyScheduled,
            scheduler.onChange(1030)
        )
        assertEquals(
            com.teledock.app.protocol.LiveFlushScheduler.Decision.FlushNow,
            scheduler.onTimer(1060)
        )

        // While that first batch is unacked, mid-word states generate
        // nothing; on settle only the latest state is diffed and sent,
        // so টা / টাই never reach the PC as separate edits.
        val sender = KeyboardSender()
        val coordinator =
            KeyboardFlushCoordinator(sender, DirectKeyAccumulator())
        val first = coordinator.flush(liveMode = true, currentText = "ট")
        assertEquals(1, first.size)
        sender.trackSent(1, first[0])
        assertTrue(
            coordinator.flush(liveMode = true, currentText = "টা")
                .isEmpty()
        )
        assertTrue(
            coordinator.flush(liveMode = true, currentText = "টাইপ")
                .isEmpty()
        )
        sender.onAck(1, "টাইপ")
        val settled = coordinator.onSettled(
            liveMode = true, currentText = "টাইপ"
        )
        assertEquals(1, settled.size)
        val edit = (settled[0] as KeyboardMessage.Edit).payload
        assertEquals(EditPayload(0, "াইপ"), edit)
        assertEquals(
            "টাইপ",
            applyEdit("ট", KeyboardDiff.Edit(edit.backspaces, edit.text))
        )
    }

    @Test
    fun canonicalKeyboardPayloadsAndRustVectors() {
        val insert = envelopeOf(
            MessageType.TEXT_INSERT, seq = 4,
            payload = TextInsertPayload("আমি ভালো আছি")
        )
        val decodedInsert = EnvelopeCodec.decode(EnvelopeCodec.encode(insert))
        assertEquals(MessageType.TEXT_INSERT, decodedInsert.messageType)
        assertEquals(
            "আমি ভালো আছি",
            decodedInsert.payloadAs<TextInsertPayload>().text
        )

        // Rust-encoded vectors (tests/cross_impl_vectors.json rust_*).
        val rustKey = EnvelopeCodec.decode(
            """{"v":1,"type":"key","seq":5,"ts":1798723957000,"payload":{"count":3,"key":"backspace"}}"""
                .toByteArray()
        )
        assertEquals(MessageType.KEY, rustKey.messageType)
        assertEquals(KeyPayload("backspace", 3), rustKey.payloadAs<KeyPayload>())

        val rustEdit = EnvelopeCodec.decode(
            """{"v":1,"type":"edit","seq":6,"ts":1798723957000,"payload":{"backspaces":2,"text":"ক্ষ"}}"""
                .toByteArray()
        )
        assertEquals(EditPayload(2, "ক্ষ"), rustEdit.payloadAs<EditPayload>())

        val rustInsert = EnvelopeCodec.decode(
            """{"v":1,"type":"text_insert","seq":4,"ts":1798723957000,"payload":{"text":"আমি ভালো আছি"}}"""
                .toByteArray()
        )
        assertEquals(
            "আমি ভালো আছি",
            rustInsert.payloadAs<TextInsertPayload>().text
        )

        // Validation limits match the Rust receiver.
        assertTrue(TextInsertPayload("আ".repeat(2000)).validate())
        assertFalse(TextInsertPayload("আ".repeat(2001)).validate())
        assertFalse(KeyPayload("space", 1).validate())
        assertFalse(KeyPayload("enter", 0).validate())
        assertFalse(EditPayload(2001, "").validate())
    }

    @Test
    fun rapidDirectKeysAccumulateCounts() {
        // Five Backspace presses inside one coalesce window must arrive as
        // count 5, not collapse into one key.
        val keys = DirectKeyAccumulator()
        repeat(5) { keys.add("backspace") }
        keys.add("enter")
        repeat(2) { keys.add("backspace") }
        val messages = keys.drain()
        assertEquals(3, messages.size)
        assertEquals(
            KeyPayload("backspace", 5),
            (messages[0] as KeyboardMessage.Key).payload
        )
        assertEquals(
            KeyPayload("enter", 1),
            (messages[1] as KeyboardMessage.Key).payload
        )
        assertEquals(
            KeyPayload("backspace", 2),
            (messages[2] as KeyboardMessage.Key).payload
        )
        assertTrue(keys.isEmpty())
        assertTrue(keys.drain().isEmpty())
    }

    @Test
    fun sendFailureRollsBaselineBackAndResyncResends() {
        val sender = KeyboardSender()
        val first = sender.onLiveTextChanged("আমি")
        sender.trackSent(2, first[0])
        sender.onAck(2, "আমি")
        // Next batch cannot be sent (no session / rate limit).
        sender.onLiveTextChanged("আমি ভালো")
        sender.onSendFailed()
        assertEquals("আমি", sender.baseline)
        assertEquals("আমি", sender.ackedBaseline)
        assertTrue(sender.awaitingResync)
        assertTrue(sender.needsReclaim)
        // Resync sends exactly the unsent remainder, once.
        val resync = sender.resyncMessages("আমি ভালো")
        assertEquals(1, resync.size)
        assertEquals(
            EditPayload(0, " ভালো"),
            (resync[0] as KeyboardMessage.Edit).payload
        )
    }

    @Test
    fun partialRejectionAdvancesAckedByAppliedPartOnly() {
        val sender = KeyboardSender()
        val messages = sender.onLiveTextChanged("আমি ভালো")
        sender.trackSent(2, messages[0])
        // PC typed "আমি" then failed: only " ভালো" may be resent.
        sender.onRejected(2, appliedText = "আমি")
        assertEquals("আমি", sender.ackedBaseline)
        assertEquals("আমি", sender.baseline)
        assertTrue(sender.needsReclaim)
        val next = sender.onLiveTextChanged("আমি ভালো আছি")
        assertEquals(
            EditPayload(0, " ভালো আছি"),
            (next[0] as KeyboardMessage.Edit).payload
        )
        // Partial edit: backspaces applied, text not.
        val sender2 = KeyboardSender()
        sender2.resetBaseline("আমি ভালো")
        val edit = sender2.onLiveTextChanged("আমি খারাপ")
        sender2.trackSent(2, edit[0])
        sender2.onRejected(
            2,
            appliedBackspaces = (edit[0] as KeyboardMessage.Edit).payload.backspaces
        )
        assertEquals("আমি ", sender2.ackedBaseline)
        val resync = sender2.resyncMessages("আমি খারাপ")
        assertEquals(
            EditPayload(0, "খারাপ"),
            (resync[0] as KeyboardMessage.Edit).payload
        )
        // Partial direct key: remaining count is owed back.
        val sender3 = KeyboardSender()
        val key = sender3.keyMessage("backspace", 5)
        sender3.trackSent(2, key)
        val resend = sender3.onRejected(2, appliedKeys = 2)
        assertEquals(1, resend.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (resend[0] as KeyboardMessage.Key).payload
        )
    }

    @Test
    fun chunkedFlushAcksChunkByChunk() {
        // Ack of part 1 must not confirm the whole 4500-cluster flush; a
        // failure after it resyncs only the rest.
        val sender = KeyboardSender()
        val messages = sender.onLiveTextChanged("আ".repeat(4500))
        assertEquals(3, messages.size)
        messages.forEachIndexed { i, message -> sender.trackSent(2L + i, message) }
        sender.onAck(2, "আ".repeat(4500))
        assertEquals(2000, KeyboardDiff.graphemeCount(sender.ackedBaseline))
        sender.onRejected(3)
        assertEquals(2000, KeyboardDiff.graphemeCount(sender.ackedBaseline))
        // The last chunk orphaned by the rejection is a broken-chain fragment
        // in this generation: Resync blocks beside it like pending text until
        // its own outcome settles.
        assertTrue(sender.resyncMessages("আ".repeat(4500)).isEmpty())
        sender.onRejected(4)
        val resync = sender.resyncMessages("আ".repeat(4500))
        val resent = resync.sumOf { message ->
            when (message) {
                is KeyboardMessage.Edit ->
                    KeyboardDiff.graphemeCount(message.payload.text)
                is KeyboardMessage.Insert ->
                    KeyboardDiff.graphemeCount(message.payload.text)
                is KeyboardMessage.Key -> 0
            }
        }
        assertEquals(2500, resent)
    }

    @Test
    fun outboundRateGateCountsEveryMessageType() {
        // One budget for keyboard, compose, resync, settings, feature,
        // ping/pong, hello: the 201st message inside 10s is rejected whatever
        // its type, and a multi-message flush spends one slot per message.
        val gate = RateLimiter()
        val types = MessageType.entries
        var now = 100_000L
        repeat(200) { i ->
            val type = types[i % types.size]
            assertTrue("$type #$i", gate.allow(now))
            now += 10
        }
        assertFalse(gate.allow(now))
        assertTrue(gate.waitMs(now) > 0)
        // After the window slides, sending resumes.
        assertTrue(gate.allow(100_000L + 10_000L))
        // Compose flush of 3 chunks = 3 slots, not 1.
        val composeGate = RateLimiter(maxMessages = 3, windowMs = 10_000)
        val chunks = KeyboardSender().composeMessages("আ".repeat(4500))
        assertEquals(3, chunks.size)
        chunks.forEach { assertTrue(composeGate.allow(0)) }
        assertFalse(composeGate.allow(0))
    }

    @Test
    fun staleRejectionDoesNotEatResyncPending() {
        // "abc" lands only "a" (partial rejection), resync sends "bc", and a
        // stale repeat of the first rejection arrives while the resync is
        // still pending.
        val sender = KeyboardSender()
        val first = sender.onLiveTextChanged("abc")
        sender.trackSent(2, first[0])
        sender.onRejected(2, appliedText = "a")
        assertEquals("a", sender.ackedBaseline)
        val resync = sender.resyncMessages("abc")
        assertEquals(
            EditPayload(0, "bc"),
            (resync[0] as KeyboardMessage.Edit).payload
        )
        sender.trackSent(3, resync[0])
        // Stale duplicate of the seq-2 rejection, mid-resync.
        val resend = sender.onRejected(2, appliedText = "a")
        assertTrue(resend.isEmpty())
        assertEquals(1, sender.unackedCount())
        assertEquals("abc", sender.baseline)
        sender.onAck(3, "abc")
        assertEquals("abc", sender.ackedBaseline)
        val next = sender.onLiveTextChanged("abcd")
        assertEquals(1, next.size)
        assertEquals(
            EditPayload(0, "d"),
            (next[0] as KeyboardMessage.Edit).payload
        )
    }

    @Test
    fun staleRejectionAfterAckIgnoredAndNewSessionSeqsApply() {
        val sender = KeyboardSender()
        val first = sender.onLiveTextChanged("abc")
        sender.trackSent(5, first[0])
        sender.onAck(5, "abc")
        // Rejection for an already-acked seq: ignored, no rollback.
        sender.onRejected(5)
        assertEquals("abc", sender.baseline)
        assertEquals("abc", sender.ackedBaseline)
        assertFalse(sender.awaitingResync)
        // Rejection for a seq that was never pending, nothing applied and no
        // captured identity: indistinguishable from an unregistered direct
        // key (round 22).
        sender.onRejected(9)
        assertEquals("abc", sender.baseline)
        assertEquals("abc", sender.ackedBaseline)
        assertTrue(sender.awaitingResync)
        assertTrue(sender.onLiveTextChanged("abcd").isEmpty())
        sender.onSendFailed()
        // New session: seqs restart, so a legit low-seq rejection must apply
        // again (lastAckedSeq was reset on disconnect).
        sender.onDisconnect("abc")
        sender.onReconnect("abc")
        val edit = sender.onLiveTextChanged("abcd")
        sender.trackSent(2, edit[0])
        sender.onRejected(2)
        assertTrue(sender.awaitingResync)
        assertEquals("abc", sender.baseline)
    }

    @Test
    fun claimOwedGoesOutOnEmptyBatchButNotReleaseOnly() {
        // Screen opened / reconnected while open: empty batch, the claim
        // itself must reach the wire.
        val empty = QueuedKeyboardBatch(emptyList())
        assertTrue(claimOwedBefore(empty, claimNeeded = true, needsReclaim = false))
        assertTrue(claimOwedBefore(empty, claimNeeded = false, needsReclaim = true))
        assertFalse(claimOwedBefore(empty, claimNeeded = false, needsReclaim = false))
        // Leaving the screen: release-only must not re-claim first.
        val releaseOnly = QueuedKeyboardBatch(
            emptyList(), featureStates = listOf(false)
        )
        assertFalse(
            claimOwedBefore(releaseOnly, claimNeeded = true, needsReclaim = true)
        )
        // Mode switch carries its own release+claim: no extra claim.
        val modeSwitch = QueuedKeyboardBatch(
            emptyList(), featureStates = listOf(false, true)
        )
        assertFalse(
            claimOwedBefore(modeSwitch, claimNeeded = true, needsReclaim = false)
        )
        // Messages with a claim owed: claim first, as before.
        val edit = QueuedKeyboardBatch(
            listOf(KeyboardMessage.Edit(EditPayload(0, "x"), "x"))
        )
        assertTrue(claimOwedBefore(edit, claimNeeded = false, needsReclaim = true))
    }

    @Test
    fun staleGenerationBatchFailsInsteadOfReplaying() {
        val edit = QueuedKeyboardBatch(
            listOf(KeyboardMessage.Edit(EditPayload(0, "x"), "x")),
            sessionGeneration = 1
        )
        assertEquals(BatchAction.SEND, batchAction(edit, 1, hasSession = true))
        // Session changed after enqueue: fail, never replay.
        assertEquals(
            BatchAction.FAIL_NOT_SENT, batchAction(edit, 2, hasSession = true)
        )
        assertEquals(
            BatchAction.FAIL_NOT_SENT, batchAction(edit, 1, hasSession = false)
        )
        // Claim/release-only batches drop quietly either way.
        val claimOnly = QueuedKeyboardBatch(emptyList(), sessionGeneration = 1)
        assertEquals(BatchAction.DROP, batchAction(claimOnly, 2, hasSession = true))
        assertEquals(BatchAction.DROP, batchAction(claimOnly, 1, hasSession = false))
        assertEquals(BatchAction.SEND, batchAction(claimOnly, 1, hasSession = true))
    }

    @Test
    fun composePartialSendFailureNeverClearsBox() {
        // Sent, part 2 send fails: part 1's ack must not clear the box and
        // lose the unsent tail.
        val tracker = ComposeSendTracker()
        tracker.begin("আমি ভালো আছি")
        tracker.trackSent(5)
        tracker.cancel() // send failure part-way through the batch
        assertFalse(tracker.onAck(5, "আমি ভালো আছি"))
        // Full send + all acks clears exactly once.
        tracker.begin("hello")
        tracker.trackSent(6)
        tracker.trackSent(7)
        assertFalse(tracker.markFullySent("hello"))
        assertFalse(tracker.onAck(6, "hello"))
        assertTrue(tracker.onAck(7, "hello"))
        assertFalse(tracker.onAck(7, "hello"))
        // Box edited after Send: never clear the new text.
        tracker.begin("hello")
        tracker.trackSent(8)
        assertFalse(tracker.markFullySent("hello!"))
        assertFalse(tracker.onAck(8, "hello!"))
    }

    @Test
    fun composeRejectionCancelsPendingClear() {
        val tracker = ComposeSendTracker()
        tracker.begin("hello world")
        tracker.trackSent(5)
        tracker.trackSent(6)
        assertFalse(tracker.markFullySent("hello world"))
        assertFalse(tracker.onAck(5, "hello world"))
        tracker.onRejected(6)
        // A later unrelated ack must not clear the box either.
        assertFalse(tracker.onAck(9, "hello world"))
        // A stale rejection for another seq does not cancel.
        tracker.begin("again")
        tracker.trackSent(10)
        tracker.onRejected(6)
        assertFalse(tracker.markFullySent("again"))
        assertTrue(tracker.onAck(10, "again"))
        // Ack racing ahead of trackSent still clears when fully sent.
        tracker.begin("race")
        assertFalse(tracker.onAck(11, "race"))
        tracker.trackSent(11)
        assertTrue(tracker.markFullySent("race"))
    }

    @Test
    fun composeModeFlushSendsDirectKeyButNoLiveDiff() {
        // Compose box holds text; direct Backspace (empty-box path
        // accumulates the key) must flush the key only — the box text must
        // not leak out as a Live diff.
        val sender = KeyboardSender()
        val keys = DirectKeyAccumulator()
        val coordinator = KeyboardFlushCoordinator(sender, keys)
        keys.add("backspace")
        keys.add("backspace")
        val composeFlush = coordinator.flush(liveMode = false, currentText = "খসড়া")
        assertEquals(1, composeFlush.size)
        assertEquals(
            KeyPayload("backspace", 2),
            (composeFlush[0] as KeyboardMessage.Key).payload
        )
        assertEquals("", sender.baseline)
        // Live mode: direct key plus the diff, in that order.
        keys.add("backspace")
        val liveFlush = coordinator.flush(liveMode = true, currentText = "খসড়া")
        assertEquals(2, liveFlush.size)
        assertTrue(liveFlush[0] is KeyboardMessage.Key)
        assertEquals(
            EditPayload(0, "খসড়া"),
            (liveFlush[1] as KeyboardMessage.Edit).payload
        )
    }

    @Test
    fun rapidBengaliVoicePartialsCoalesceToLatestState() {
        // Fast voice typing: the recognizer revises the box many times
        // before the PC finishes injecting the first partial. Only the
        // first state and then the latest state may be generated; every
        // intermediate partial (conjuncts included) is dropped, and the
        // baseline must not run ahead of the acked (injected) text.
        val sender = KeyboardSender()
        val coordinator =
            KeyboardFlushCoordinator(sender, DirectKeyAccumulator())
        var pcField = ""
        fun applyToPc(messages: List<KeyboardMessage>) {
            for (message in messages) {
                when (message) {
                    is KeyboardMessage.Edit -> pcField = applyEdit(
                        pcField,
                        KeyboardDiff.Edit(
                            message.payload.backspaces,
                            message.payload.text
                        )
                    )
                    is KeyboardMessage.Insert ->
                        pcField += message.payload.text
                    is KeyboardMessage.Key -> Unit
                }
            }
        }

        val first = coordinator.flush(
            liveMode = true, currentText = "আমি স্কুলে"
        )
        assertEquals(1, first.size)
        sender.trackSent(1, first[0])
        applyToPc(first)
        assertEquals("আমি স্কুলে", sender.baseline)
        assertEquals("", sender.ackedBaseline)

        // Rapid partials + revisions while seq 1 is still unacked: nothing
        // is generated and the baseline stays on the in-flight state.
        val partials = listOf(
            "আমি স্কুলে যাবো",
            "আমি স্কুলে যাব",
            "আমি কলেজে যাব",
            "আমি কলেজে স্ত্রীকে",
            "আমি কলেজে স্ত্রীকে ক্ষমা",
            "আমি কলেজে স্ত্রীকে ক্ষমা চাইবো"
        )
        for (partial in partials) {
            assertTrue(
                "partial must coalesce, not generate: $partial",
                coordinator.flush(
                    liveMode = true, currentText = partial
                ).isEmpty()
            )
            assertEquals("আমি স্কুলে", sender.baseline)
        }

        // Injection of the first state finishes and acks: exactly one diff
        // from the acked text to the latest box state goes out.
        sender.onAck(1, partials.last())
        assertEquals("আমি স্কুলে", sender.ackedBaseline)
        val settled = coordinator.onSettled(
            liveMode = true, currentText = partials.last()
        )
        assertEquals(1, settled.size)
        val edit = (settled[0] as KeyboardMessage.Edit).payload
        assertEquals(
            KeyboardDiff.diff("আমি স্কুলে", partials.last()).backspaces,
            edit.backspaces
        )
        assertEquals(partials.last(), settled[0].resultingText)
        sender.trackSent(2, settled[0])
        applyToPc(settled)
        assertEquals(partials.last(), pcField)

        // Acking the coalesced diff settles clean: no further flush, and
        // the next change generates immediately again.
        sender.onAck(2, partials.last())
        assertTrue(
            coordinator.onSettled(
                liveMode = true, currentText = partials.last()
            ).isEmpty()
        )
        assertEquals(partials.last(), sender.ackedBaseline)
        assertFalse(sender.awaitingResync)
        val next = coordinator.flush(
            liveMode = true, currentText = partials.last() + "।"
        )
        assertEquals(1, next.size)
    }

    @Test
    fun probeAckBeforeTrackSentThenRejectionNoDuplicate() {
        // P-A: the ack for "abc" arrives on the reader thread before the
        // queue consumer tracks the send.
        val sender = KeyboardSender()
        val first = sender.onLiveTextChanged("abc")
        sender.onAck(2, "abc")
        sender.trackSent(2, first[0])
        assertEquals("abc", sender.ackedBaseline)
        assertEquals(0, sender.unackedCount())
        assertFalse(sender.awaitingResync)
        // A duplicate rejection for the acked seq is ignored.
        sender.onRejected(2, appliedText = "a")
        assertEquals("abc", sender.ackedBaseline)
        assertFalse(sender.awaitingResync)
        // The next edit is rejected: rollback lands on "abc", and resync
        // sends only "d", never "abcd" again.
        val next = sender.onLiveTextChanged("abcd")
        sender.trackSent(3, next[0])
        sender.onRejected(3)
        assertEquals("abc", sender.baseline)
        assertEquals("abc", sender.ackedBaseline)
        val resync = sender.resyncMessages("abcd")
        assertEquals(1, resync.size)
        assertEquals(
            EditPayload(0, "d"),
            (resync[0] as KeyboardMessage.Edit).payload
        )
    }

    @Test
    fun probeRejectionBeforeTrackSentAppliesOnTrack() {
        // P-B: the rejection for "abc" (only "a" landed) arrives before
        // trackSent.
        val sender = KeyboardSender()
        val first = sender.onLiveTextChanged("abc")
        val early = sender.onRejected(2, appliedText = "a")
        assertTrue(early.isEmpty())
        sender.trackSent(2, first[0])
        assertEquals("a", sender.ackedBaseline)
        assertEquals("a", sender.baseline)
        assertTrue(sender.awaitingResync)
        assertTrue(sender.needsReclaim)
        assertEquals(0, sender.unackedCount())
        // Resync sends exactly the unapplied remainder.
        val resync = sender.resyncMessages("abc")
        assertEquals(1, resync.size)
        assertEquals(
            EditPayload(0, "bc"),
            (resync[0] as KeyboardMessage.Edit).payload
        )
        // Early partial direct key: trackSent returns the keys still owed,
        // same as a rejection after tracking.
        val keySender = KeyboardSender()
        val key = keySender.keyMessage("backspace", 5)
        keySender.onRejected(2, appliedKeys = 2)
        val resend = keySender.trackSent(2, key)
        assertEquals(1, resend.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (resend[0] as KeyboardMessage.Key).payload
        )
        assertTrue(keySender.needsReclaim)
        // Session boundary before trackSent: the applied part is folded into
        // the acked baseline, the old seq is forgotten (the new session
        // reuses it), resync sends only "bc".
        val dropped = KeyboardSender()
        dropped.onLiveTextChanged("abc")
        dropped.onRejected(2, appliedText = "a")
        dropped.onDisconnect("abc")
        assertEquals("a", dropped.ackedBaseline)
        assertTrue(dropped.awaitingResync)
        dropped.onReconnect("abc")
        val droppedResync = dropped.resyncMessages("abc")
        assertEquals(
            EditPayload(0, "bc"),
            (droppedResync[0] as KeyboardMessage.Edit).payload
        )
    }

    @Test
    fun composeRejectionBeforeTrackSentCancelsClear() {
        // Same race in the compose tracker: rejection first, then trackSent.
        val tracker = ComposeSendTracker()
        tracker.begin("hello")
        tracker.onRejected(11)
        tracker.trackSent(11)
        assertFalse(tracker.markFullySent("hello"))
        assertFalse(tracker.onAck(12, "hello"))
    }

    @Test
    fun sessionReplaceWithoutDisconnectBecomesResyncNotPending() {
        val sender = KeyboardSender()
        val first = sender.onLiveTextChanged("abc")
        sender.trackSent(5, first[0])
        // New session starts before any disconnect was processed.
        sender.onReconnect("abc")
        assertEquals(0, sender.unackedCount())
        assertTrue(sender.awaitingResync)
        assertEquals("", sender.ackedBaseline)
        // A new-session ack cannot confirm the old edit.
        sender.onAck(5, "abc")
        assertEquals("", sender.ackedBaseline)
        val resync = sender.resyncMessages("abc")
        assertEquals(
            EditPayload(0, "abc"),
            (resync[0] as KeyboardMessage.Edit).payload
        )
    }

    @Test
    fun probeEarlyAckSurvivesDisconnectUntilLateTrack() {
        // Probe A: ack before trackSent, disconnect in between, late
        // trackSent, reconnect.
        val sender = KeyboardSender()
        sender.onReconnect("", sessionGeneration = 1)
        val epoch = sender.currentEpoch()
        val first = sender.onLiveTextChanged("abc")
        sender.onAck(2, "abc", sessionGeneration = 1)
        sender.onDisconnect("abc", sessionGeneration = 2)
        val owed = sender.trackSent(
            2, first[0], sessionGeneration = 1, epoch = epoch,
            currentText = "abc"
        )
        assertTrue(owed.isEmpty())
        assertEquals("abc", sender.ackedBaseline)
        assertEquals(0, sender.unackedCount())
        assertTrue(sender.onReconnect("abc", sessionGeneration = 3).isEmpty())
        assertFalse(sender.awaitingResync)
        assertTrue(sender.resyncMessages("abc").isEmpty())
        val next = sender.onLiveTextChanged("abcd")
        assertEquals(
            EditPayload(0, "d"),
            (next[0] as KeyboardMessage.Edit).payload
        )
        // Same race, late track only after the reconnect.
        val late = KeyboardSender()
        late.onReconnect("", sessionGeneration = 1)
        val lateEpoch = late.currentEpoch()
        val lateFirst = late.onLiveTextChanged("abc")
        late.onAck(2, "abc", sessionGeneration = 1)
        late.onDisconnect("abc", sessionGeneration = 2)
        late.onReconnect("abc", sessionGeneration = 3)
        late.trackSent(
            2, lateFirst[0], sessionGeneration = 1, epoch = lateEpoch,
            currentText = "abc"
        )
        assertEquals("abc", late.ackedBaseline)
        assertEquals(0, late.unackedCount())
        assertFalse(late.awaitingResync)
        assertTrue(late.resyncMessages("abc").isEmpty())
    }

    @Test
    fun probeEarlyKeyRejectionSurvivesDisconnectUntilLateTrack() {
        // Probe B: backspace x5, rejection with appliedKeys=2 before
        // trackSent, disconnect, late trackSent, reconnect.
        val sender = KeyboardSender()
        sender.onReconnect("", sessionGeneration = 1)
        val epoch = sender.currentEpoch()
        val key = sender.keyMessage("backspace", 5)
        sender.onRejected(2, appliedKeys = 2, sessionGeneration = 1)
        sender.onDisconnect("", sessionGeneration = 2)
        val owedAtTrack = sender.trackSent(
            2, key, sessionGeneration = 1, epoch = epoch
        )
        assertEquals(1, owedAtTrack.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (owedAtTrack[0] as KeyboardMessage.Key).payload
        )
        assertEquals(0, sender.unackedCount())
        // The track-time surfacing went to the dead session generation, so
        // reconnect surfaces the owed keys again for the new session; once
        // that resend is tracked, no later reconnect surfaces them a third
        // time.
        val owedAtReconnect = sender.onReconnect("", sessionGeneration = 3)
        assertEquals(1, owedAtReconnect.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (owedAtReconnect[0] as KeyboardMessage.Key).payload
        )
        sender.trackSent(
            2, owedAtReconnect[0], sessionGeneration = 3,
            epoch = sender.currentEpoch()
        )
        assertEquals(1, sender.unackedCount())
        sender.onAck(2, "", sessionGeneration = 3)
        assertTrue(sender.onReconnect("", sessionGeneration = 4).isEmpty())
        // Same race, late track only after the reconnect: the owed keys
        // surface at track time for the live session.
        val late = KeyboardSender()
        late.onReconnect("", sessionGeneration = 1)
        val lateEpoch = late.currentEpoch()
        val lateKey = late.keyMessage("backspace", 5)
        late.onRejected(2, appliedKeys = 2, sessionGeneration = 1)
        late.onDisconnect("", sessionGeneration = 2)
        assertTrue(late.onReconnect("", sessionGeneration = 3).isEmpty())
        val lateOwed = late.trackSent(
            2, lateKey, sessionGeneration = 1, epoch = lateEpoch
        )
        assertEquals(1, lateOwed.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (lateOwed[0] as KeyboardMessage.Key).payload
        )
        assertEquals(0, late.unackedCount())
        // Owed keys known before a disconnect (rejection after tracking) also
        // survive it and surface on reconnect.
        val known = KeyboardSender()
        known.onReconnect("", sessionGeneration = 1)
        val knownKey = known.keyMessage("backspace", 5)
        known.trackSent(
            2, knownKey, sessionGeneration = 1,
            epoch = known.currentEpoch()
        )
        val immediate = known.onRejected(
            2, appliedKeys = 2, sessionGeneration = 1
        )
        assertEquals(1, immediate.size)
        known.onDisconnect("", sessionGeneration = 2)
        val resurfaced = known.onReconnect("", sessionGeneration = 3)
        assertEquals(1, resurfaced.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (resurfaced[0] as KeyboardMessage.Key).payload
        )
    }

    @Test
    fun outOfOrderTrackNeverRegressesAckedBaseline() {
        // Later seq tracked and acked first; the earlier seq tracked
        // afterwards must not pull the acked baseline back and duplicate text
        // on the next edit / resync.
        val sender = KeyboardSender()
        val first = sender.onLiveTextChanged("abcd")
        sender.trackSent(3, first[0])
        sender.onAck(3, "abcd")
        sender.trackSent(2, "abc")
        assertEquals("abcd", sender.ackedBaseline)
        assertEquals(0, sender.unackedCount())
        val next = sender.onLiveTextChanged("abcde")
        assertEquals(
            EditPayload(0, "e"),
            (next[0] as KeyboardMessage.Edit).payload
        )
        // Acks arriving out of order likewise never regress it.
        val ackOrder = KeyboardSender()
        ackOrder.onLiveTextChanged("abcd")
        ackOrder.trackSent(2, "abc")
        ackOrder.trackSent(3, "abcd")
        ackOrder.onAck(3, "abcd")
        ackOrder.onAck(2, "abc")
        assertEquals("abcd", ackOrder.ackedBaseline)
        assertEquals(0, ackOrder.unackedCount())
    }

    @Test
    fun resetBaselineAccountsEarlyPartialRejection() {
        // Early rejection (only "a" landed) then a mode-switch reset: the
        // reset must not declare "abc" acked and clear the partial info, or
        // "bc" silently never reaches the PC.
        val sender = KeyboardSender()
        val first = sender.onLiveTextChanged("abc")
        val epoch = sender.currentEpoch()
        sender.onRejected(2, appliedText = "a")
        sender.resetBaseline("abc")
        assertEquals("a", sender.ackedBaseline)
        assertEquals("a", sender.baseline)
        assertTrue(sender.awaitingResync)
        // Late track of the pre-reset message: no false pending, acked
        // baseline stays at the folded partial state.
        sender.trackSent(2, first[0], epoch = epoch, currentText = "abc")
        assertEquals(0, sender.unackedCount())
        assertEquals("a", sender.ackedBaseline)
        val resync = sender.resyncMessages("abc")
        assertEquals(1, resync.size)
        assertEquals(
            EditPayload(0, "bc"),
            (resync[0] as KeyboardMessage.Edit).payload
        )
        // Early partial key rejection across a reset: the owed keys surface
        // at the late track, never pending.
        val keySender = KeyboardSender()
        val key = keySender.keyMessage("backspace", 5)
        val keyEpoch = keySender.currentEpoch()
        keySender.onRejected(2, appliedKeys = 2)
        keySender.resetBaseline("")
        val owed = keySender.trackSent(2, key, epoch = keyEpoch)
        assertEquals(1, owed.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (owed[0] as KeyboardMessage.Key).payload
        )
        assertEquals(0, keySender.unackedCount())
        // Pending (tracked) partial rejection arriving after the reset
        // likewise overrides the declared baseline.
        val pending = KeyboardSender()
        val pendingFirst = pending.onLiveTextChanged("abc")
        pending.trackSent(2, pendingFirst[0])
        pending.resetBaseline("abc")
        pending.onRejected(2, appliedText = "a")
        assertEquals("a", pending.ackedBaseline)
        assertTrue(pending.awaitingResync)
        val pendingResync = pending.resyncMessages("abc")
        assertEquals(
            EditPayload(0, "bc"),
            (pendingResync[0] as KeyboardMessage.Edit).payload
        )
    }

    @Test
    fun sessionReplaceLateTrackAndAckUseOldGeneration() {
        // Session replaced without a disconnect, early ack first: the late
        // old-generation track reconciles instead of becoming false pending
        // in the new session.
        val sender = KeyboardSender()
        sender.onReconnect("", sessionGeneration = 1)
        val epoch = sender.currentEpoch()
        val first = sender.onLiveTextChanged("abc")
        sender.onAck(2, "abc", sessionGeneration = 1)
        sender.onReconnect("abc", sessionGeneration = 2)
        sender.trackSent(
            2, first[0], sessionGeneration = 1, epoch = epoch,
            currentText = "abc"
        )
        assertEquals("abc", sender.ackedBaseline)
        assertEquals(0, sender.unackedCount())
        assertFalse(sender.awaitingResync)
        assertTrue(sender.resyncMessages("abc").isEmpty())
        // Tracked pending, session replaced: a new-session ack with the same
        // seq must not confirm the old edit, but the old session's own late
        // ack still reconciles it.
        val replaced = KeyboardSender()
        replaced.onReconnect("", sessionGeneration = 1)
        val replacedFirst = replaced.onLiveTextChanged("abc")
        replaced.trackSent(
            2, replacedFirst[0], sessionGeneration = 1,
            epoch = replaced.currentEpoch()
        )
        replaced.onReconnect("abc", sessionGeneration = 2)
        assertTrue(replaced.awaitingResync)
        replaced.onAck(2, "abc", sessionGeneration = 2)
        assertEquals("", replaced.ackedBaseline)
        assertTrue(replaced.awaitingResync)
        replaced.onAck(2, "abc", sessionGeneration = 1)
        assertEquals("abc", replaced.ackedBaseline)
        assertFalse(replaced.awaitingResync)
        assertTrue(replaced.resyncMessages("abc").isEmpty())
        // Early key rejection, session replaced before track: owed keys
        // surface at the late old-generation track.
        val keySender = KeyboardSender()
        keySender.onReconnect("", sessionGeneration = 1)
        val keyEpoch = keySender.currentEpoch()
        val key = keySender.keyMessage("backspace", 5)
        keySender.onRejected(2, appliedKeys = 2, sessionGeneration = 1)
        assertTrue(keySender.onReconnect("", sessionGeneration = 2).isEmpty())
        val owed = keySender.trackSent(
            2, key, sessionGeneration = 1, epoch = keyEpoch
        )
        assertEquals(1, owed.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (owed[0] as KeyboardMessage.Key).payload
        )
        assertEquals(0, keySender.unackedCount())
    }

    @Test
    fun composeTrackerIgnoresReplacedSessionSeqs() {
        // Seqs restart per session: an old session's late ack or trackSent
        // must never clear a new session's compose box.
        val tracker = ComposeSendTracker()
        tracker.begin("old", sessionGeneration = 1)
        tracker.trackSent(5, sessionGeneration = 1)
        tracker.resetForNewSession(sessionGeneration = 2)
        tracker.begin("new", sessionGeneration = 2)
        tracker.trackSent(5, sessionGeneration = 2)
        assertFalse(tracker.markFullySent("new", sessionGeneration = 2))
        assertFalse(tracker.onAck(5, "new", sessionGeneration = 1))
        assertTrue(tracker.onAck(5, "new", sessionGeneration = 2))
        // Late track from the replaced session: no pending, no clear.
        val late = ComposeSendTracker()
        late.begin("old", sessionGeneration = 1)
        late.resetForNewSession(sessionGeneration = 2)
        late.trackSent(5, sessionGeneration = 1)
        assertFalse(late.markFullySent("old", sessionGeneration = 1))
        assertFalse(late.onAck(5, "old", sessionGeneration = 2))
    }

    @Test
    fun probeSequencesWithoutTagsReconcileRetainedOutcomes() {
        // The round 5 probes as plain call sequences: even an untagged late
        // trackSent matches the retained outcome for its seq instead of
        // becoming false pending.
        val ackSender = KeyboardSender()
        val first = ackSender.onLiveTextChanged("abc")
        ackSender.onAck(2)
        ackSender.onDisconnect("abc")
        ackSender.trackSent(2, first[0])
        ackSender.onReconnect("abc")
        assertEquals("abc", ackSender.ackedBaseline)
        assertEquals(0, ackSender.unackedCount())
        assertFalse(ackSender.awaitingResync)
        assertTrue(ackSender.resyncMessages("abc").isEmpty())

        val keySender = KeyboardSender()
        val key = keySender.keyMessage("backspace", 5)
        keySender.onRejected(2, appliedKeys = 2)
        keySender.onDisconnect("")
        val owedAtTrack = keySender.trackSent(2, key)
        assertEquals(1, owedAtTrack.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (owedAtTrack[0] as KeyboardMessage.Key).payload
        )
        val owedAtReconnect = keySender.onReconnect("")
        assertEquals(1, owedAtReconnect.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (owedAtReconnect[0] as KeyboardMessage.Key).payload
        )
        assertEquals(0, keySender.unackedCount())
    }

    @Test
    fun owedKeysSurfaceOncePerGenerationAndOrphansSupersede() {
        // Owed keys deferred (screen closed at reconnect) drain exactly once
        // for the session, via Resync if tapped.
        val sender = KeyboardSender()
        sender.onReconnect("", sessionGeneration = 1)
        val epoch = sender.currentEpoch()
        val key = sender.keyMessage("backspace", 5)
        sender.onRejected(2, appliedKeys = 2, sessionGeneration = 1)
        sender.onDisconnect("", sessionGeneration = 2)
        sender.trackSent(2, key, sessionGeneration = 1, epoch = epoch)
        val owed = sender.onReconnect("", sessionGeneration = 3)
        assertEquals(1, owed.size)
        sender.deferOwedKeys()
        val resync = sender.resyncMessages("")
        assertEquals(1, resync.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (resync[0] as KeyboardMessage.Key).payload
        )
        assertTrue(sender.drainOwedKeys().isEmpty())
        // An orphan beside a confirmed resync landing retains awaiting across
        // reconnects until its own outcome settles it (round 47: the resync
        // ack must not tombstone it false-clean).
        val replaced = KeyboardSender()
        replaced.onReconnect("", sessionGeneration = 1)
        val first = replaced.onLiveTextChanged("abc")
        replaced.trackSent(
            2, first[0], sessionGeneration = 1,
            epoch = replaced.currentEpoch()
        )
        replaced.onDisconnect("abc", sessionGeneration = 2)
        replaced.onReconnect("abc", sessionGeneration = 3)
        assertTrue(replaced.awaitingResync)
        val resyncEdit = replaced.resyncMessages("abc")
        replaced.trackSent(
            2, resyncEdit[0], sessionGeneration = 3,
            epoch = replaced.currentEpoch()
        )
        replaced.onAck(2, "abc", sessionGeneration = 3)
        assertTrue(replaced.awaitingResync)
        replaced.onDisconnect("abc", sessionGeneration = 4)
        replaced.onReconnect("abc", sessionGeneration = 5)
        assertTrue(replaced.awaitingResync)
        assertEquals("abc", replaced.ackedBaseline)
        replaced.onRejected(
            2, sessionGeneration = 1, currentText = "abc"
        )
        assertFalse(replaced.awaitingResync)
        replaced.onDisconnect("abc", sessionGeneration = 6)
        replaced.onReconnect("abc", sessionGeneration = 7)
        assertFalse(replaced.awaitingResync)
        assertEquals("abc", replaced.ackedBaseline)
    }

    @Test
    fun probeRejectedTextSurvivesDisconnectReconnectResync() {
        // "abc" acked, "abcd" rejected (baseline rolled back to acked, resync
        // armed), then a disconnect must not declare the retained box acked
        // or "d" is silently lost and Resync sends nothing.
        val sender = KeyboardSender()
        sender.onReconnect("", sessionGeneration = 1)
        val first = sender.onLiveTextChanged("abc")
        sender.trackSent(
            2, first[0], sessionGeneration = 1,
            epoch = sender.currentEpoch()
        )
        sender.onAck(2, "abc", sessionGeneration = 1)
        val next = sender.onLiveTextChanged("abcd")
        sender.trackSent(
            3, next[0], sessionGeneration = 1,
            epoch = sender.currentEpoch()
        )
        sender.onRejected(3, sessionGeneration = 1)
        assertTrue(sender.awaitingResync)
        assertEquals("abc", sender.ackedBaseline)
        sender.onDisconnect("abcd", sessionGeneration = 2)
        assertTrue(sender.awaitingResync)
        assertEquals("abc", sender.ackedBaseline)
        sender.onReconnect("abcd", sessionGeneration = 3)
        assertTrue(sender.awaitingResync)
        // Retained text still waits for the user's Resync tap.
        assertTrue(sender.onLiveTextChanged("abcd").isEmpty())
        val resync = sender.resyncMessages("abcd")
        assertEquals(1, resync.size)
        assertEquals(
            EditPayload(0, "d"),
            (resync[0] as KeyboardMessage.Edit).payload
        )
        sender.trackSent(
            2, resync[0], sessionGeneration = 3,
            epoch = sender.currentEpoch()
        )
        sender.onAck(2, "abcd", sessionGeneration = 3)
        assertFalse(sender.awaitingResync)
        assertEquals("abcd", sender.ackedBaseline)

        // Same loss via an offline send failure, then a double disconnect
        // with no reconnect in between.
        val failed = KeyboardSender()
        failed.onReconnect("", sessionGeneration = 1)
        val failedFirst = failed.onLiveTextChanged("abc")
        failed.trackSent(
            2, failedFirst[0], sessionGeneration = 1,
            epoch = failed.currentEpoch()
        )
        failed.onAck(2, "abc", sessionGeneration = 1)
        failed.onLiveTextChanged("abcd")
        failed.onSendFailed(sessionGeneration = 1)
        assertTrue(failed.awaitingResync)
        failed.onDisconnect("abcd", sessionGeneration = 2)
        failed.onDisconnect("abcd", sessionGeneration = 3)
        assertTrue(failed.awaitingResync)
        assertEquals("abc", failed.ackedBaseline)
        failed.onReconnect("abcd", sessionGeneration = 4)
        assertTrue(failed.awaitingResync)
        val failedResync = failed.resyncMessages("abcd")
        assertEquals(1, failedResync.size)
        assertEquals(
            EditPayload(0, "d"),
            (failedResync[0] as KeyboardMessage.Edit).payload
        )

        // Chunked flush, first chunk acked, tail chunk ("ef") rejected: the
        // owed tail survives disconnect/reconnect.
        val chunked = KeyboardSender()
        chunked.onReconnect("", sessionGeneration = 1)
        val big = "a".repeat(2000)
        val chunks = chunked.onLiveTextChanged(big + "ef")
        assertEquals(2, chunks.size)
        chunked.trackSent(
            2, chunks[0], sessionGeneration = 1,
            epoch = chunked.currentEpoch()
        )
        chunked.onAck(2, big + "ef", sessionGeneration = 1)
        assertEquals(big, chunked.ackedBaseline)
        chunked.trackSent(
            3, chunks[1], sessionGeneration = 1,
            epoch = chunked.currentEpoch()
        )
        chunked.onRejected(3, sessionGeneration = 1)
        assertTrue(chunked.awaitingResync)
        chunked.onDisconnect(big + "ef", sessionGeneration = 2)
        assertTrue(chunked.awaitingResync)
        assertEquals(big, chunked.ackedBaseline)
        chunked.onReconnect(big + "ef", sessionGeneration = 3)
        assertTrue(chunked.awaitingResync)
        val chunkResync = chunked.resyncMessages(big + "ef")
        assertEquals(1, chunkResync.size)
        assertEquals(
            EditPayload(0, "ef"),
            (chunkResync[0] as KeyboardMessage.Edit).payload
        )
    }

    @Test
    fun probeUnknownOutcomeOwedKeyReconnectNotClean() {
        // An owed-key resend is tracked, then the connection drops before its
        // ack.
        val sender = KeyboardSender()
        sender.onReconnect("", sessionGeneration = 1)
        val key = sender.keyMessage("backspace", 5)
        sender.trackSent(
            2, key, sessionGeneration = 1,
            epoch = sender.currentEpoch()
        )
        sender.onRejected(2, appliedKeys = 2, sessionGeneration = 1)
        sender.onDisconnect("", sessionGeneration = 2)
        val owed = sender.onReconnect("", sessionGeneration = 3)
        assertEquals(1, owed.size)
        sender.trackSent(
            2, owed[0], sessionGeneration = 3,
            epoch = sender.currentEpoch()
        )
        sender.onDisconnect("", sessionGeneration = 4)
        assertTrue(sender.awaitingResync)
        val resurfaced = sender.onReconnect("", sessionGeneration = 5)
        assertTrue(resurfaced.isEmpty())
        assertTrue(sender.awaitingResync)
        // The old session's late ack settles the unknown outcome.
        sender.onAck(2, "", sessionGeneration = 3)
        assertFalse(sender.awaitingResync)

        val rejected = KeyboardSender()
        rejected.onReconnect("", sessionGeneration = 1)
        val rejectedKey = rejected.keyMessage("backspace", 5)
        rejected.trackSent(
            2, rejectedKey, sessionGeneration = 1,
            epoch = rejected.currentEpoch()
        )
        rejected.onRejected(2, appliedKeys = 2, sessionGeneration = 1)
        rejected.onDisconnect("", sessionGeneration = 2)
        val rejectedOwed = rejected.onReconnect("", sessionGeneration = 3)
        rejected.trackSent(
            2, rejectedOwed[0], sessionGeneration = 3,
            epoch = rejected.currentEpoch()
        )
        rejected.onDisconnect("", sessionGeneration = 4)
        assertTrue(rejected.onReconnect("", sessionGeneration = 5).isEmpty())
        assertTrue(rejected.awaitingResync)
        val resend = rejected.onRejected(
            2, appliedKeys = 0, sessionGeneration = 3
        )
        assertEquals(1, resend.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (resend[0] as KeyboardMessage.Key).payload
        )
    }

    @Test
    fun probeLateTrackAfterResetDoesNotRegressAcked() {
        // "abcd" acked before trackSent, a mode-switch reset declares it,
        // "abcde" lands and acks, then the pre-reset message tracks late.
        val sender = KeyboardSender()
        sender.onReconnect("", sessionGeneration = 1)
        val first = sender.onLiveTextChanged("abc")
        sender.trackSent(
            2, first[0], sessionGeneration = 1,
            epoch = sender.currentEpoch()
        )
        sender.onAck(2, "abc", sessionGeneration = 1)
        val oldEpoch = sender.currentEpoch()
        val next = sender.onLiveTextChanged("abcd")
        sender.onAck(3, "abcd", sessionGeneration = 1)
        sender.resetBaseline("abcd")
        val afterReset = sender.onLiveTextChanged("abcde")
        assertEquals(
            EditPayload(0, "e"),
            (afterReset[0] as KeyboardMessage.Edit).payload
        )
        sender.trackSent(
            4, afterReset[0], sessionGeneration = 1,
            epoch = sender.currentEpoch()
        )
        sender.onAck(4, "abcde", sessionGeneration = 1)
        assertEquals("abcde", sender.ackedBaseline)
        sender.trackSent(
            3, next[0], sessionGeneration = 1, epoch = oldEpoch,
            currentText = "abcde"
        )
        assertEquals("abcde", sender.ackedBaseline)
        assertEquals(0, sender.unackedCount())
        assertFalse(sender.awaitingResync)
        val following = sender.onLiveTextChanged("abcdef")
        assertEquals(
            EditPayload(0, "f"),
            (following[0] as KeyboardMessage.Edit).payload
        )
    }

    @Test
    fun probeDuplicateRejectionAfterTwoBoundariesDoesNotRecreateOwed() {
        // A duplicate rejection (and duplicate late track) arriving after two
        // session boundaries must not recreate owed keys that were already
        // resent and acked, however old its generation is.
        val sender = KeyboardSender()
        sender.onReconnect("", sessionGeneration = 1)
        val oldEpoch = sender.currentEpoch()
        val key = sender.keyMessage("backspace", 5)
        sender.trackSent(2, key, sessionGeneration = 1, epoch = oldEpoch)
        sender.onRejected(2, appliedKeys = 2, sessionGeneration = 1)
        sender.onDisconnect("", sessionGeneration = 2)
        val owed = sender.onReconnect("", sessionGeneration = 3)
        assertEquals(1, owed.size)
        sender.trackSent(
            2, owed[0], sessionGeneration = 3,
            epoch = sender.currentEpoch()
        )
        sender.onAck(2, "", sessionGeneration = 3)
        assertFalse(sender.awaitingResync)
        val duplicate = sender.onRejected(
            2, appliedKeys = 2, sessionGeneration = 1
        )
        assertTrue(duplicate.isEmpty())
        assertFalse(sender.awaitingResync)
        val duplicateTrack = sender.trackSent(
            2, key, sessionGeneration = 1, epoch = oldEpoch
        )
        assertTrue(duplicateTrack.isEmpty())
        sender.onDisconnect("", sessionGeneration = 4)
        assertTrue(sender.onReconnect("", sessionGeneration = 5).isEmpty())
        assertFalse(sender.awaitingResync)

        // Text variant: a duplicate partial rejection must not re-fold its
        // applied part over the confirmed resync.
        val text = KeyboardSender()
        text.onReconnect("", sessionGeneration = 1)
        val first = text.onLiveTextChanged("abc")
        text.trackSent(
            2, first[0], sessionGeneration = 1,
            epoch = text.currentEpoch()
        )
        text.onRejected(2, appliedText = "a", sessionGeneration = 1)
        assertEquals("a", text.ackedBaseline)
        text.onDisconnect("abc", sessionGeneration = 2)
        text.onReconnect("abc", sessionGeneration = 3)
        val resync = text.resyncMessages("abc")
        text.trackSent(
            2, resync[0], sessionGeneration = 3,
            epoch = text.currentEpoch()
        )
        text.onAck(2, "abc", sessionGeneration = 3)
        assertFalse(text.awaitingResync)
        val textDuplicate = text.onRejected(
            2, appliedText = "a", sessionGeneration = 1
        )
        assertTrue(textDuplicate.isEmpty())
        assertEquals("abc", text.ackedBaseline)
        assertFalse(text.awaitingResync)
        text.onDisconnect("abc", sessionGeneration = 4)
        text.onReconnect("abc", sessionGeneration = 5)
        assertFalse(text.awaitingResync)
        assertTrue(text.resyncMessages("abc").isEmpty())
    }

    @Test
    fun probeOwedKeyResendClaimCheckPreventsDuplicate() {
        // An owed-key resend is sent but its trackSent lands after a
        // disconnect+reconnect, which surfaces the same debt into a second
        // queued batch.
        val sender = KeyboardSender()
        sender.onReconnect("", sessionGeneration = 1)
        val key = sender.keyMessage("backspace", 5)
        sender.trackSent(
            2, key, sessionGeneration = 1,
            epoch = sender.currentEpoch()
        )
        sender.onRejected(2, appliedKeys = 2, sessionGeneration = 1)
        sender.onDisconnect("", sessionGeneration = 2)
        val firstCopy = sender.onReconnect("", sessionGeneration = 3)
        assertEquals(1, firstCopy.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (firstCopy[0] as KeyboardMessage.Key).payload
        )
        val firstEpoch = sender.currentEpoch()
        // Consumer claims and sends the first copy; trackSent is delayed past
        // the disconnect+reconnect, which surfaces the debt again into a
        // second queued batch.
        assertTrue(sender.claimOwedForSend(firstCopy[0]))
        sender.onDisconnect("", sessionGeneration = 4)
        val secondCopy = sender.onReconnect("", sessionGeneration = 5)
        assertEquals(1, secondCopy.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (secondCopy[0] as KeyboardMessage.Key).payload
        )
        // While the first copy is in flight the second copy must not send,
        // and after the late trackSent discharges the debt it must not send
        // either.
        assertFalse(sender.claimOwedForSend(secondCopy[0]))
        sender.trackSent(
            2, firstCopy[0], sessionGeneration = 3, epoch = firstEpoch
        )
        assertFalse(sender.claimOwedForSend(secondCopy[0]))
        assertTrue(sender.drainOwedKeys().isEmpty())
        // Tracked as an orphan of the dead generation, never as pending a
        // new-session ack could falsely confirm.
        assertEquals(0, sender.unackedCount())
        // The first copy's own late ack settles everything clean; no owed
        // keys resurface on a later reconnect.
        sender.onAck(2, "", sessionGeneration = 3)
        assertFalse(sender.awaitingResync)
        sender.onDisconnect("", sessionGeneration = 6)
        assertTrue(sender.onReconnect("", sessionGeneration = 7).isEmpty())
        assertFalse(sender.awaitingResync)
        // A fresh press of the same key is not an owed copy and always
        // claims.
        assertTrue(
            sender.claimOwedForSend(sender.keyMessage("backspace", 3))
        )

        // A claimed copy whose send fails releases the claim, so the debt's
        // next surfacing can claim and send it.
        val failed = KeyboardSender()
        failed.onReconnect("", sessionGeneration = 1)
        val failedKey = failed.keyMessage("backspace", 5)
        failed.trackSent(
            2, failedKey, sessionGeneration = 1,
            epoch = failed.currentEpoch()
        )
        val owedCopy = failed.onRejected(
            2, appliedKeys = 2, sessionGeneration = 1
        )
        assertEquals(1, owedCopy.size)
        assertTrue(failed.claimOwedForSend(owedCopy[0]))
        failed.releaseOwedClaim(owedCopy[0])
        // Released debt resurfaces on the next drain, same generation,
        // instead of staying surfaced-but-unsent.
        assertEquals(1, failed.drainOwedKeys().size)
        failed.onDisconnect("", sessionGeneration = 2)
        val resurfaced = failed.onReconnect("", sessionGeneration = 3)
        assertEquals(1, resurfaced.size)
        assertTrue(failed.claimOwedForSend(resurfaced[0]))
        failed.trackSent(
            2, resurfaced[0], sessionGeneration = 3,
            epoch = failed.currentEpoch()
        )
        failed.onAck(2, "", sessionGeneration = 3)
        failed.onDisconnect("", sessionGeneration = 4)
        assertTrue(failed.onReconnect("", sessionGeneration = 5).isEmpty())
        assertFalse(failed.awaitingResync)
    }

    @Test
    fun probeEarlyRejectionTrackDischargesOwedDebt() {
        // An owed-key resend whose rejection races ahead of trackSent.
        for (applied in listOf(0, 1, 3)) {
            for (folded in listOf(false, true)) {
                val sender = KeyboardSender()
                sender.onReconnect("", sessionGeneration = 1)
                val epoch = sender.currentEpoch()
                val key = sender.keyMessage("backspace", 5)
                sender.trackSent(
                    2, key, sessionGeneration = 1, epoch = epoch
                )
                val owedCopy = sender.onRejected(
                    2, appliedKeys = 2, sessionGeneration = 1
                )
                assertEquals(1, owedCopy.size)
                // Resend goes out; its rejection beats trackSent.
                sender.onRejected(
                    3, appliedKeys = applied, sessionGeneration = 1
                )
                var reconnectCopy: List<KeyboardMessage> = emptyList()
                if (folded) {
                    // Boundary folds the early rejection before the late
                    // track; reconnect surfaces the old debt again in the
                    // meantime.
                    sender.onDisconnect("", sessionGeneration = 2)
                    reconnectCopy =
                        sender.onReconnect("", sessionGeneration = 3)
                    assertEquals(1, reconnectCopy.size)
                }
                val resend = sender.trackSent(
                    3, owedCopy[0], sessionGeneration = 1, epoch = epoch
                )
                val remaining = 3 - applied
                if (remaining > 0) {
                    assertEquals(1, resend.size)
                    assertEquals(
                        KeyPayload("backspace", remaining),
                        (resend[0] as KeyboardMessage.Key).payload
                    )
                } else {
                    assertTrue(resend.isEmpty())
                }
                // Neither the tracked copy nor a copy surfaced before the
                // late track may claim the old debt.
                assertFalse(sender.claimOwedForSend(owedCopy[0]))
                if (reconnectCopy.isNotEmpty()) {
                    assertFalse(
                        sender.claimOwedForSend(reconnectCopy[0])
                    )
                }
                // Exactly the remainder surfaces on the next reconnect, never
                // old debt plus remainder.
                val nextGen = if (folded) 4L else 2L
                sender.onDisconnect("", sessionGeneration = nextGen)
                val surfaced = sender.onReconnect(
                    "", sessionGeneration = nextGen + 1
                )
                if (remaining > 0) {
                    assertEquals(1, surfaced.size)
                    assertEquals(
                        KeyPayload("backspace", remaining),
                        (surfaced[0] as KeyboardMessage.Key).payload
                    )
                } else {
                    assertTrue(surfaced.isEmpty())
                }
            }
        }
    }

    @Test
    fun probePreClaimBatchFailureResurfacesOwedCopy() {
        // The feature_state claim send fails before any message is claimed.
        val sender = KeyboardSender()
        sender.onReconnect("", sessionGeneration = 1)
        val key = sender.keyMessage("backspace", 5)
        sender.trackSent(
            2, key, sessionGeneration = 1,
            epoch = sender.currentEpoch()
        )
        val owedCopy = sender.onRejected(
            2, appliedKeys = 2, sessionGeneration = 1
        )
        assertEquals(1, owedCopy.size)
        // Batch fails at the pre-claim feature_state send: the owed copy was
        // never claimed.
        sender.onSendFailed(
            sessionGeneration = 1, failedMessages = owedCopy
        )
        assertTrue(sender.awaitingResync)
        // Resync must carry the owed keys again, not come back empty and
        // clean.
        val resync = sender.resyncMessages("")
        assertEquals(1, resync.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (resync[0] as KeyboardMessage.Key).payload
        )
        assertTrue(sender.claimOwedForSend(resync[0]))
        sender.trackSent(
            3, resync[0], sessionGeneration = 1,
            epoch = sender.currentEpoch()
        )
        sender.onAck(3, "", sessionGeneration = 1)
        assertFalse(sender.awaitingResync)

        // A stale batch failing after a reconnect must not unsurface or
        // invalidate the copy surfaced for the new generation, nor roll the
        // new session back.
        val stale = KeyboardSender()
        stale.onReconnect("", sessionGeneration = 1)
        val staleKey = stale.keyMessage("backspace", 5)
        stale.trackSent(
            2, staleKey, sessionGeneration = 1,
            epoch = stale.currentEpoch()
        )
        val staleCopy = stale.onRejected(
            2, appliedKeys = 2, sessionGeneration = 1
        )
        stale.onDisconnect("", sessionGeneration = 2)
        val freshCopy = stale.onReconnect("", sessionGeneration = 3)
        assertEquals(1, freshCopy.size)
        stale.onSendFailed(
            sessionGeneration = 1, failedMessages = staleCopy
        )
        assertTrue(stale.claimOwedForSend(freshCopy[0]))

        // Releasing a claimed old copy after the debt resurfaced clears only
        // its claim; the fresh copy stays claimable.
        val claimed = KeyboardSender()
        claimed.onReconnect("", sessionGeneration = 1)
        val claimedKey = claimed.keyMessage("backspace", 5)
        claimed.trackSent(
            2, claimedKey, sessionGeneration = 1,
            epoch = claimed.currentEpoch()
        )
        val claimedCopy = claimed.onRejected(
            2, appliedKeys = 2, sessionGeneration = 1
        )
        assertTrue(claimed.claimOwedForSend(claimedCopy[0]))
        claimed.onDisconnect("", sessionGeneration = 2)
        val resurfaced = claimed.onReconnect("", sessionGeneration = 3)
        assertEquals(1, resurfaced.size)
        claimed.releaseOwedClaim(claimedCopy[0])
        assertTrue(claimed.claimOwedForSend(resurfaced[0]))
    }

    @Test
    fun probeUnknownOutcomeOrphanKeySurvivesDeclaredCleanPaths() {
        // A tracked direct key drops with the connection, outcome unknown.
        fun orphanKeySender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val key = sender.keyMessage("backspace", 3)
            sender.trackSent(
                2, key, sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onDisconnect("", sessionGeneration = 2)
            assertTrue(
                sender.onReconnect("", sessionGeneration = 3).isEmpty()
            )
            assertTrue(sender.awaitingResync)
            return sender
        }

        // Resync tap: nothing replays, still awaiting, and a later
        // disconnect/reconnect does not declare it clean.
        val resync = orphanKeySender()
        assertTrue(resync.resyncMessages("").isEmpty())
        assertTrue(resync.awaitingResync)
        resync.onDisconnect("", sessionGeneration = 4)
        assertTrue(resync.onReconnect("", sessionGeneration = 5).isEmpty())
        assertTrue(resync.awaitingResync)
        resync.onAck(2, "", sessionGeneration = 1)
        assertFalse(resync.awaitingResync)

        // Resync tap, then its own late rejection re-owes it.
        val rejected = orphanKeySender()
        assertTrue(rejected.resyncMessages("").isEmpty())
        assertTrue(rejected.awaitingResync)
        val reOwed = rejected.onRejected(
            2, appliedKeys = 1, sessionGeneration = 1
        )
        assertEquals(1, reOwed.size)
        assertEquals(
            KeyPayload("backspace", 2),
            (reOwed[0] as KeyboardMessage.Key).payload
        )
        assertTrue(rejected.awaitingResync)

        // Mode-switch resetBaseline must not declare it clean (declared epoch
        // does not supersede an orphan key), whether the key is already
        // orphaned or still pending at the reset.
        val reset = orphanKeySender()
        reset.resetBaseline("")
        assertTrue(reset.awaitingResync)
        reset.onDisconnect("", sessionGeneration = 4)
        assertTrue(reset.onReconnect("", sessionGeneration = 5).isEmpty())
        assertTrue(reset.awaitingResync)
        reset.onAck(2, "", sessionGeneration = 1)
        assertFalse(reset.awaitingResync)

        val pendingAtReset = KeyboardSender()
        pendingAtReset.onReconnect("", sessionGeneration = 1)
        val pendingKey = pendingAtReset.keyMessage("backspace", 3)
        pendingAtReset.trackSent(
            2, pendingKey, sessionGeneration = 1,
            epoch = pendingAtReset.currentEpoch()
        )
        pendingAtReset.resetBaseline("")
        assertTrue(pendingAtReset.awaitingResync)
        pendingAtReset.onDisconnect("", sessionGeneration = 2)
        assertTrue(
            pendingAtReset.onReconnect("", sessionGeneration = 3)
                .isEmpty()
        )
        assertTrue(pendingAtReset.awaitingResync)
        pendingAtReset.onAck(2, "", sessionGeneration = 1)
        assertFalse(pendingAtReset.awaitingResync)

        // Unrelated edit ack: the edit confirms, the orphan key is neither
        // superseded nor declared clean.
        val unrelated = orphanKeySender()
        assertTrue(unrelated.resyncMessages("").isEmpty())
        val edit = unrelated.onLiveTextChanged("x")
        assertEquals(1, edit.size)
        assertTrue(unrelated.awaitingResync)
        unrelated.trackSent(
            2, edit[0], sessionGeneration = 3,
            epoch = unrelated.currentEpoch()
        )
        unrelated.onAck(2, "x", sessionGeneration = 3)
        assertEquals("x", unrelated.ackedBaseline)
        assertTrue(unrelated.awaitingResync)
        unrelated.onDisconnect("x", sessionGeneration = 4)
        assertTrue(
            unrelated.onReconnect("x", sessionGeneration = 5).isEmpty()
        )
        assertTrue(unrelated.awaitingResync)
        assertEquals("x", unrelated.ackedBaseline)
        // Its own late ack settles it without regressing text.
        unrelated.onAck(2, "x", sessionGeneration = 1)
        assertFalse(unrelated.awaitingResync)
        assertEquals("x", unrelated.ackedBaseline)

        // Late track after a reconnect: the generated key crossed the
        // boundary untracked, so the reconnect itself must not declare clean
        // (round 17), and the late track keeps awaiting armed until its ack.
        val lateTrack = KeyboardSender()
        lateTrack.onReconnect("", sessionGeneration = 1)
        val lateEpoch = lateTrack.currentEpoch()
        val lateKey = lateTrack.keyMessage("backspace", 3)
        lateTrack.onDisconnect("", sessionGeneration = 2)
        assertTrue(
            lateTrack.onReconnect("", sessionGeneration = 3).isEmpty()
        )
        assertTrue(lateTrack.awaitingResync)
        lateTrack.trackSent(
            2, lateKey, sessionGeneration = 1, epoch = lateEpoch
        )
        assertTrue(lateTrack.awaitingResync)
        assertTrue(lateTrack.resyncMessages("").isEmpty())
        assertTrue(lateTrack.awaitingResync)
        lateTrack.onAck(2, "", sessionGeneration = 1)
        assertFalse(lateTrack.awaitingResync)
    }

    @Test
    fun probeCyclicTextChainGuardNeverRegressesAcked() {
        // Text cycles "a" -> "ab" -> "a".
        val sender = KeyboardSender()
        sender.onReconnect("", sessionGeneration = 1)
        val epoch = sender.currentEpoch()
        val first = sender.onLiveTextChanged("a")
        sender.trackSent(2, first[0], sessionGeneration = 1, epoch = epoch)
        sender.onAck(2, "a", sessionGeneration = 1)
        val cyclic = sender.onLiveTextChanged("ab")
        // Its ack races ahead of trackSent.
        sender.onAck(3, "ab", sessionGeneration = 1)
        val back = sender.onLiveTextChanged("a")
        sender.trackSent(4, back[0], sessionGeneration = 1, epoch = epoch)
        sender.onAck(4, "a", sessionGeneration = 1)
        assertEquals("a", sender.ackedBaseline)
        // Late track of the superseded cyclic message.
        sender.trackSent(
            3, cyclic[0], sessionGeneration = 1, epoch = epoch,
            currentText = "a"
        )
        assertEquals("a", sender.ackedBaseline)
        assertFalse(sender.awaitingResync)
        // The next edit diffs from the real acked "a".
        val next = sender.onLiveTextChanged("ab")
        assertEquals(
            EditPayload(0, "b"),
            (next[0] as KeyboardMessage.Edit).payload
        )
    }

    @Test
    fun probeSupersededOrphanTextLateRejectionDoesNotCorruptAcked() {
        // Revised round 47: an orphan text entry beside a confirmed resync
        // landing is not tombstoned by that ack; its late partial rejection
        // folds its applied part beside the declaration effect in wire order
        // ("a" +.
        val sender = KeyboardSender()
        sender.onReconnect("", sessionGeneration = 1)
        val orphanEpoch = sender.currentEpoch()
        val first = sender.onLiveTextChanged("abc")
        sender.trackSent(
            2, first[0], sessionGeneration = 1, epoch = orphanEpoch
        )
        sender.onDisconnect("abc", sessionGeneration = 2)
        sender.onReconnect("abc", sessionGeneration = 3)
        assertTrue(sender.awaitingResync)
        val resync = sender.resyncMessages("abc")
        sender.trackSent(
            2, resync[0], sessionGeneration = 3,
            epoch = sender.currentEpoch()
        )
        sender.onAck(2, "abc", sessionGeneration = 3)
        assertEquals("abc", sender.ackedBaseline)
        assertTrue(sender.awaitingResync)
        // Late partial rejection of the orphan, twice, plus a duplicate late
        // track: the applied part folds once, in wire order beside the
        // declaration, and duplicates stay resolved.
        repeat(2) {
            val duplicate = sender.onRejected(
                2, appliedText = "a", sessionGeneration = 1,
                currentText = "abc"
            )
            assertTrue(duplicate.isEmpty())
            assertEquals("aabc", sender.ackedBaseline)
            assertEquals("aabc", sender.baseline)
            assertTrue(sender.awaitingResync)
        }
        assertTrue(
            sender.trackSent(
                2, first[0], sessionGeneration = 1, epoch = orphanEpoch
            ).isEmpty()
        )
        assertEquals("aabc", sender.ackedBaseline)
        // The resolved record survives further boundaries too, and awaiting
        // retains over the duplicated character until Resync deletes it for
        // real.
        sender.onDisconnect("abc", sessionGeneration = 4)
        sender.onReconnect("abc", sessionGeneration = 5)
        assertTrue(sender.awaitingResync)
        assertTrue(
            sender.onRejected(
                2, appliedText = "a", sessionGeneration = 1,
                currentText = "abc"
            ).isEmpty()
        )
        assertEquals("aabc", sender.ackedBaseline)
        assertTrue(sender.awaitingResync)
        val fix = sender.resyncMessages("abc")
        assertEquals(1, fix.size)
        assertEquals(
            EditPayload(3, "bc"),
            (fix[0] as KeyboardMessage.Edit).payload
        )
        sender.trackSent(
            2, fix[0], sessionGeneration = 5,
            epoch = sender.currentEpoch()
        )
        sender.onAck(2, "abc", sessionGeneration = 5)
        assertEquals("abc", sender.ackedBaseline)
        assertFalse(sender.awaitingResync)
        // The next edit sends only the new character.
        val next = sender.onLiveTextChanged("abcd")
        assertEquals(1, next.size)
        assertEquals(
            EditPayload(0, "d"),
            (next[0] as KeyboardMessage.Edit).payload
        )

        // Compose variant: an orphan Insert beside the declaration landing
        // folds its applied part in wire order beside it, never appended over
        // the confirmed baseline.
        val compose = KeyboardSender()
        compose.onReconnect("", sessionGeneration = 1)
        val composeMessages = compose.composeMessages("abc")
        compose.trackSent(
            2, composeMessages[0], sessionGeneration = 1,
            epoch = compose.currentEpoch()
        )
        compose.onDisconnect("", sessionGeneration = 2)
        compose.onReconnect("abc", sessionGeneration = 3)
        val composeResync = compose.resyncMessages("abc")
        compose.trackSent(
            2, composeResync[0], sessionGeneration = 3,
            epoch = compose.currentEpoch()
        )
        compose.onAck(2, "abc", sessionGeneration = 3)
        assertEquals("abc", compose.ackedBaseline)
        assertTrue(compose.awaitingResync)
        assertTrue(
            compose.onRejected(
                2, appliedText = "a", sessionGeneration = 1,
                currentText = "abc"
            ).isEmpty()
        )
        assertEquals("aabc", compose.ackedBaseline)
        assertTrue(compose.awaitingResync)
        val composeFix = compose.resyncMessages("abc")
        compose.trackSent(
            3, composeFix[0], sessionGeneration = 3,
            epoch = compose.currentEpoch()
        )
        compose.onAck(3, "abc", sessionGeneration = 3)
        assertEquals("abc", compose.ackedBaseline)
        assertFalse(compose.awaitingResync)

        // Backspace variant: an orphan deletion beside the declaration
        // deletion folds its applied backspace in wire order beside it (both
        // deletions landed: "abc" -> "a"), awaiting until Resync restores the
        // box.
        val deletion = KeyboardSender()
        deletion.onReconnect("", sessionGeneration = 1)
        val typed = deletion.onLiveTextChanged("abc")
        deletion.trackSent(
            2, typed[0], sessionGeneration = 1,
            epoch = deletion.currentEpoch()
        )
        deletion.onAck(2, "abc", sessionGeneration = 1)
        val delete = deletion.onLiveTextChanged("ab")
        assertEquals(
            EditPayload(1, ""),
            (delete[0] as KeyboardMessage.Edit).payload
        )
        deletion.trackSent(
            3, delete[0], sessionGeneration = 1,
            epoch = deletion.currentEpoch()
        )
        deletion.onDisconnect("ab", sessionGeneration = 2)
        deletion.onReconnect("ab", sessionGeneration = 3)
        val deleteResync = deletion.resyncMessages("ab")
        assertEquals(
            EditPayload(1, ""),
            (deleteResync[0] as KeyboardMessage.Edit).payload
        )
        deletion.trackSent(
            2, deleteResync[0], sessionGeneration = 3,
            epoch = deletion.currentEpoch()
        )
        deletion.onAck(2, "ab", sessionGeneration = 3)
        assertEquals("ab", deletion.ackedBaseline)
        assertTrue(deletion.awaitingResync)
        assertTrue(
            deletion.onRejected(
                3, appliedBackspaces = 1, sessionGeneration = 1,
                currentText = "ab"
            ).isEmpty()
        )
        assertEquals("a", deletion.ackedBaseline)
        assertTrue(deletion.awaitingResync)
        val deletionFix = deletion.resyncMessages("ab")
        assertEquals(
            EditPayload(0, "b"),
            (deletionFix[0] as KeyboardMessage.Edit).payload
        )
        deletion.trackSent(
            3, deletionFix[0], sessionGeneration = 3,
            epoch = deletion.currentEpoch()
        )
        deletion.onAck(3, "ab", sessionGeneration = 3)
        assertEquals("ab", deletion.ackedBaseline)
        assertFalse(deletion.awaitingResync)
        val retype = deletion.onLiveTextChanged("abc")
        assertEquals(
            EditPayload(0, "c"),
            (retype[0] as KeyboardMessage.Edit).payload
        )

        // Fold variant: an early partial rejection folded at the disconnect
        // must not fold a second time when a duplicate of it arrives after
        // the resync confirmed the full text.
        val folded = KeyboardSender()
        folded.onReconnect("", sessionGeneration = 1)
        folded.onLiveTextChanged("abc")
        folded.onRejected(2, appliedText = "a", sessionGeneration = 1)
        folded.onDisconnect("abc", sessionGeneration = 2)
        assertEquals("a", folded.ackedBaseline)
        folded.onReconnect("abc", sessionGeneration = 3)
        val foldedResync = folded.resyncMessages("abc")
        assertEquals(
            EditPayload(0, "bc"),
            (foldedResync[0] as KeyboardMessage.Edit).payload
        )
        folded.trackSent(
            2, foldedResync[0], sessionGeneration = 3,
            epoch = folded.currentEpoch()
        )
        folded.onAck(2, "abc", sessionGeneration = 3)
        assertEquals("abc", folded.ackedBaseline)
        assertTrue(
            folded.onRejected(
                2, appliedText = "a", sessionGeneration = 1
            ).isEmpty()
        )
        assertEquals("abc", folded.ackedBaseline)
        assertFalse(folded.awaitingResync)

        // Untracked variant: the superseded edit was never tracked, so there
        // is no orphan entry to tombstone.
        val untracked = KeyboardSender()
        untracked.onReconnect("", sessionGeneration = 1)
        val untrackedFirst = untracked.onLiveTextChanged("abc")
        untracked.trackSent(
            2, untrackedFirst[0], sessionGeneration = 1,
            epoch = untracked.currentEpoch()
        )
        untracked.onAck(2, "abc", sessionGeneration = 1)
        // "abcd" goes out but its trackSent never lands.
        untracked.onLiveTextChanged("abcd")
        untracked.onDisconnect("abcd", sessionGeneration = 2)
        untracked.onReconnect("abcd", sessionGeneration = 3)
        val untrackedResync = untracked.resyncMessages("abcd")
        untracked.trackSent(
            2, untrackedResync[0], sessionGeneration = 3,
            epoch = untracked.currentEpoch()
        )
        untracked.onAck(2, "abcd", sessionGeneration = 3)
        assertEquals("abcd", untracked.ackedBaseline)
        untracked.onDisconnect("abcd", sessionGeneration = 4)
        untracked.onReconnect("abcd", sessionGeneration = 5)
        assertFalse(untracked.awaitingResync)
        assertTrue(
            untracked.onRejected(
                5, appliedText = "d", sessionGeneration = 1
            ).isEmpty()
        )
        assertEquals("abcd", untracked.ackedBaseline)
        assertFalse(untracked.awaitingResync)
    }

    @Test
    fun probeOwedKeyUnsentSurvivesUnrelatedAckAndReset() {
        // Direct keys still owed and unsent must keep the session awaiting.
        val sender = KeyboardSender()
        sender.onReconnect("x", sessionGeneration = 1)
        sender.resetBaseline("x")
        val key = sender.keyMessage("backspace", 5, currentText = "x")
        sender.trackSent(
            2, key, sessionGeneration = 1,
            epoch = sender.currentEpoch()
        )
        val owedCopy = sender.onRejected(
            2, appliedKeys = 2, sessionGeneration = 1
        )
        assertEquals(1, owedCopy.size)
        assertTrue(sender.awaitingResync)
        // The owed copy stays unsent; an unrelated edit lands and acks.
        val edit = sender.onLiveTextChanged("xy")
        val editMessage = edit.last()
        assertEquals(
            EditPayload(0, "y"),
            (editMessage as KeyboardMessage.Edit).payload
        )
        sender.trackSent(
            3, editMessage, sessionGeneration = 1,
            epoch = sender.currentEpoch()
        )
        sender.onAck(3, "xy", sessionGeneration = 1)
        assertEquals("xy", sender.ackedBaseline)
        assertTrue(sender.awaitingResync)
        // The debt itself was not lost: it surfaces again on the next session
        // generation.
        sender.onDisconnect("xy", sessionGeneration = 2)
        val resurfaced = sender.onReconnect("xy", sessionGeneration = 3)
        assertEquals(1, resurfaced.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (resurfaced[0] as KeyboardMessage.Key).payload
        )
        assertTrue(sender.awaitingResync)

        // Reset variant: a mode-switch reset declares the text baseline, but
        // unsent owed keys keep awaiting until they actually go out and ack.
        val reset = KeyboardSender()
        reset.onReconnect("", sessionGeneration = 1)
        val resetKey = reset.keyMessage("backspace", 5)
        reset.trackSent(
            2, resetKey, sessionGeneration = 1,
            epoch = reset.currentEpoch()
        )
        assertEquals(
            1,
            reset.onRejected(
                2, appliedKeys = 2, sessionGeneration = 1
            ).size
        )
        reset.resetBaseline("")
        assertTrue(reset.awaitingResync)
        reset.onDisconnect("", sessionGeneration = 2)
        val resetOwed = reset.onReconnect("", sessionGeneration = 3)
        assertEquals(1, resetOwed.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (resetOwed[0] as KeyboardMessage.Key).payload
        )
        assertTrue(reset.awaitingResync)
        reset.trackSent(
            2, resetOwed[0], sessionGeneration = 3,
            epoch = reset.currentEpoch()
        )
        reset.onAck(2, "", sessionGeneration = 3)
        assertFalse(reset.awaitingResync)

        // Reset declaring a text baseline over the debt, then an unrelated
        // ack: awaiting survives both.
        val declared = KeyboardSender()
        declared.onReconnect("", sessionGeneration = 1)
        val declaredKey = declared.keyMessage("backspace", 5)
        declared.trackSent(
            2, declaredKey, sessionGeneration = 1,
            epoch = declared.currentEpoch()
        )
        declared.onRejected(2, appliedKeys = 2, sessionGeneration = 1)
        declared.resetBaseline("x")
        assertEquals("x", declared.ackedBaseline)
        assertTrue(declared.awaitingResync)
        val declaredEdit = declared.onLiveTextChanged("xy")
        declared.trackSent(
            3, declaredEdit.last(), sessionGeneration = 1,
            epoch = declared.currentEpoch()
        )
        declared.onAck(3, "xy", sessionGeneration = 1)
        assertEquals("xy", declared.ackedBaseline)
        assertTrue(declared.awaitingResync)

        // Folded early-rejection variant: the debt only becomes known at the
        // late track, after a clean reconnect.
        val folded = KeyboardSender()
        folded.onReconnect("", sessionGeneration = 1)
        val foldedEpoch = folded.currentEpoch()
        val foldedKey = folded.keyMessage("backspace", 5)
        folded.onRejected(2, appliedKeys = 2, sessionGeneration = 1)
        folded.onDisconnect("", sessionGeneration = 2)
        folded.onReconnect("", sessionGeneration = 3)
        val foldedOwed = folded.trackSent(
            2, foldedKey, sessionGeneration = 1, epoch = foldedEpoch
        )
        assertEquals(1, foldedOwed.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (foldedOwed[0] as KeyboardMessage.Key).payload
        )
        assertTrue(folded.awaitingResync)
        folded.onDisconnect("", sessionGeneration = 4)
        val foldedResurfaced =
            folded.onReconnect("", sessionGeneration = 5)
        assertEquals(1, foldedResurfaced.size)
        folded.trackSent(
            2, foldedResurfaced[0], sessionGeneration = 5,
            epoch = folded.currentEpoch()
        )
        folded.onAck(2, "", sessionGeneration = 5)
        assertFalse(folded.awaitingResync)
    }

    @Test
    fun probeUnknownOrphanTextResyncNoopStaysAwaitingUntilOutcome() {
        // An unknown-outcome orphan text edit ("abcd" may or may not be on
        // the PC) with the box back at the acked "abc" made Resync a noop
        // that declared the session clean.
        fun orphanTextSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            val next = sender.onLiveTextChanged("abcd")
            sender.trackSent(
                3, next[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onDisconnect("abcd", sessionGeneration = 2)
            sender.onReconnect("abcd", sessionGeneration = 3)
            assertTrue(sender.awaitingResync)
            return sender
        }

        // Late ack variant: noop Resync stays awaiting, the late ack reveals
        // the PC really has "abcd", and the next Resync deletes the extra
        // character for real.
        val acked = orphanTextSender()
        assertTrue(acked.resyncMessages("abc").isEmpty())
        assertTrue(acked.awaitingResync)
        acked.onAck(3, "abc", sessionGeneration = 1)
        assertEquals("abcd", acked.ackedBaseline)
        assertTrue(acked.awaitingResync)
        val fix = acked.resyncMessages("abc")
        assertEquals(1, fix.size)
        assertEquals(
            EditPayload(1, ""),
            (fix[0] as KeyboardMessage.Edit).payload
        )
        acked.trackSent(
            2, fix[0], sessionGeneration = 3,
            epoch = acked.currentEpoch()
        )
        acked.onAck(2, "abc", sessionGeneration = 3)
        assertEquals("abc", acked.ackedBaseline)
        assertFalse(acked.awaitingResync)

        // Late rejection variant: the orphan's own rejection settles it
        // (nothing applied, PC still "abc"), and only then may a noop Resync
        // declare clean.
        val rejected = orphanTextSender()
        assertTrue(rejected.resyncMessages("abc").isEmpty())
        assertTrue(rejected.awaitingResync)
        // An unrelated ack confirming nothing does not settle the orphan
        // either.
        rejected.onAck(2, "abc", sessionGeneration = 3)
        assertEquals("abc", rejected.ackedBaseline)
        assertTrue(rejected.awaitingResync)
        assertTrue(
            rejected.onRejected(3, sessionGeneration = 1).isEmpty()
        )
        assertEquals("abc", rejected.ackedBaseline)
        assertTrue(rejected.resyncMessages("abc").isEmpty())
        assertFalse(rejected.awaitingResync)

        // Typing on after the noop Resync does not declare clean either while
        // the orphan outcome is unknown; the new edit's ack lands beside the
        // orphan (round 47: it must not tombstone it), awaiting retains.
        val typed = orphanTextSender()
        assertTrue(typed.resyncMessages("abc").isEmpty())
        assertTrue(typed.awaitingResync)
        val edit = typed.onLiveTextChanged("abcx")
        assertEquals(1, edit.size)
        assertEquals(
            EditPayload(0, "x"),
            (edit[0] as KeyboardMessage.Edit).payload
        )
        assertTrue(typed.awaitingResync)
        typed.trackSent(
            2, edit[0], sessionGeneration = 3,
            epoch = typed.currentEpoch()
        )
        typed.onAck(2, "abcx", sessionGeneration = 3)
        assertEquals("abcx", typed.ackedBaseline)
        assertTrue(typed.awaitingResync)
        // The orphan's late partial rejection folds its applied part in wire
        // order beside the Live landing, awaiting for the exact fix.
        assertTrue(
            typed.onRejected(
                3, appliedText = "d", sessionGeneration = 1,
                currentText = "abcx"
            ).isEmpty()
        )
        assertEquals("abcdx", typed.ackedBaseline)
        assertTrue(typed.awaitingResync)
        val typedFix = typed.resyncMessages("abcx")
        typed.trackSent(
            3, typedFix[0], sessionGeneration = 3,
            epoch = typed.currentEpoch()
        )
        typed.onAck(3, "abcx", sessionGeneration = 3)
        assertEquals("abcx", typed.ackedBaseline)
        assertFalse(typed.awaitingResync)

        // Late-track variant: the generated edit crossed the boundary
        // untracked with the box back at the acked text, so the reconnect
        // must not declare clean (round 17).
        val late = KeyboardSender()
        late.onReconnect("", sessionGeneration = 1)
        val lateFirst = late.onLiveTextChanged("abc")
        late.trackSent(
            2, lateFirst[0], sessionGeneration = 1,
            epoch = late.currentEpoch()
        )
        late.onAck(2, "abc", sessionGeneration = 1)
        val lateEpoch = late.currentEpoch()
        val lateEdit = late.onLiveTextChanged("abcd")
        late.onDisconnect("abcd", sessionGeneration = 2)
        late.onReconnect("abc", sessionGeneration = 3)
        assertTrue(late.awaitingResync)
        late.trackSent(
            3, lateEdit[0], sessionGeneration = 1, epoch = lateEpoch
        )
        assertTrue(late.awaitingResync)
        assertTrue(late.resyncMessages("abc").isEmpty())
        assertTrue(late.awaitingResync)
        late.onAck(3, "abc", sessionGeneration = 1)
        assertEquals("abcd", late.ackedBaseline)
        assertTrue(late.awaitingResync)
        val lateFix = late.resyncMessages("abc")
        assertEquals(
            EditPayload(1, ""),
            (lateFix[0] as KeyboardMessage.Edit).payload
        )
    }

    @Test
    fun probeKeyAckNeverMovesTextBaselineOrSupersedesOrphanText() {
        // AdvanceAcked treated a direct key like a text message, setting the
        // acked baseline to the key's captured resultingText, advancing the
        // acked order, and tombstoning older orphan text.
        fun orphanTextSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            val next = sender.onLiveTextChanged("abcd")
            sender.trackSent(
                3, next[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onDisconnect("abcd", sessionGeneration = 2)
            sender.onReconnect("abcd", sessionGeneration = 3)
            assertTrue(sender.awaitingResync)
            return sender
        }

        // Owed copy with stale resultingText: the debt was created at box
        // "x", the box then acked "xy", and the owed copy's ack must not
        // regress the baseline to "x" (the next edit would resend "y").
        val owed = KeyboardSender()
        owed.onReconnect("x", sessionGeneration = 1)
        owed.resetBaseline("x")
        val owedKey = owed.keyMessage("backspace", 5, currentText = "x")
        owed.trackSent(
            2, owedKey, sessionGeneration = 1,
            epoch = owed.currentEpoch()
        )
        val owedCopy = owed.onRejected(
            2, appliedKeys = 2, sessionGeneration = 1
        )
        assertEquals(1, owedCopy.size)
        assertEquals("x", owedCopy[0].resultingText)
        val owedEdit = owed.onLiveTextChanged("xy").last()
        owed.trackSent(
            3, owedEdit, sessionGeneration = 1,
            epoch = owed.currentEpoch()
        )
        owed.onAck(3, "xy", sessionGeneration = 1)
        assertEquals("xy", owed.ackedBaseline)
        assertTrue(owed.awaitingResync)
        assertTrue(owed.claimOwedForSend(owedCopy[0]))
        owed.trackSent(
            4, owedCopy[0], sessionGeneration = 1,
            epoch = owed.currentEpoch()
        )
        owed.onAck(4, "xy", sessionGeneration = 1)
        assertEquals("xy", owed.ackedBaseline)
        assertEquals("xy", owed.baseline)
        assertFalse(owed.awaitingResync)
        val owedNext = owed.onLiveTextChanged("xyz")
        assertEquals(
            EditPayload(0, "z"),
            (owedNext[0] as KeyboardMessage.Edit).payload
        )

        // Same owed copy, but its ack races ahead of trackSent and no box
        // text is known at the late track: the baseline still does not
        // regress, and the settled key clears awaiting through the guard
        // alone.
        val owedRaced = KeyboardSender()
        owedRaced.onReconnect("x", sessionGeneration = 1)
        owedRaced.resetBaseline("x")
        val racedKey =
            owedRaced.keyMessage("backspace", 5, currentText = "x")
        owedRaced.trackSent(
            2, racedKey, sessionGeneration = 1,
            epoch = owedRaced.currentEpoch()
        )
        val racedCopy = owedRaced.onRejected(
            2, appliedKeys = 2, sessionGeneration = 1
        )
        val racedEdit = owedRaced.onLiveTextChanged("xy").last()
        owedRaced.trackSent(
            3, racedEdit, sessionGeneration = 1,
            epoch = owedRaced.currentEpoch()
        )
        owedRaced.onAck(3, "xy", sessionGeneration = 1)
        assertTrue(owedRaced.awaitingResync)
        assertTrue(owedRaced.claimOwedForSend(racedCopy[0]))
        // Ack for seq 4 arrives before its trackSent.
        owedRaced.onAck(4, "xy", sessionGeneration = 1)
        assertEquals("xy", owedRaced.ackedBaseline)
        assertTrue(owedRaced.awaitingResync)
        owedRaced.trackSent(
            4, racedCopy[0], sessionGeneration = 1,
            epoch = owedRaced.currentEpoch()
        )
        assertEquals("xy", owedRaced.ackedBaseline)
        assertFalse(owedRaced.awaitingResync)

        // Fresh key with a stale captured box text, acked with no box text
        // known: no regression, clean through the guard.
        val fresh = KeyboardSender()
        fresh.onReconnect("xy", sessionGeneration = 1)
        fresh.resetBaseline("xy")
        val freshKey = fresh.keyMessage("enter", 1, currentText = "x")
        fresh.trackSent(
            2, freshKey, sessionGeneration = 1,
            epoch = fresh.currentEpoch()
        )
        fresh.onAck(2, sessionGeneration = 1)
        assertEquals("xy", fresh.ackedBaseline)
        assertEquals("xy", fresh.baseline)
        assertFalse(fresh.awaitingResync)

        // Key ack over an unknown-outcome orphan text edit: the orphan is not
        // tombstoned and the session is not declared clean; its late ack
        // still reveals "abcd".
        val orphan = orphanTextSender()
        assertTrue(orphan.resyncMessages("abc").isEmpty())
        assertTrue(orphan.awaitingResync)
        val orphanKey =
            orphan.keyMessage("backspace", 1, currentText = "abc")
        orphan.trackSent(
            2, orphanKey, sessionGeneration = 3,
            epoch = orphan.currentEpoch()
        )
        orphan.onAck(2, "abc", sessionGeneration = 3)
        assertEquals("abc", orphan.ackedBaseline)
        assertTrue(orphan.awaitingResync)
        orphan.onAck(3, "abc", sessionGeneration = 1)
        assertEquals("abcd", orphan.ackedBaseline)
        assertTrue(orphan.awaitingResync)
        val orphanFix = orphan.resyncMessages("abc")
        assertEquals(
            EditPayload(1, ""),
            (orphanFix[0] as KeyboardMessage.Edit).payload
        )
        orphan.trackSent(
            3, orphanFix[0], sessionGeneration = 3,
            epoch = orphan.currentEpoch()
        )
        orphan.onAck(3, "abc", sessionGeneration = 3)
        assertEquals("abc", orphan.ackedBaseline)
        assertFalse(orphan.awaitingResync)

        // Same, but the orphan's own late rejection settles it after the key
        // ack; only then does a noop Resync declare clean.
        val orphanRejected = orphanTextSender()
        assertTrue(orphanRejected.resyncMessages("abc").isEmpty())
        val rejectedKey = orphanRejected.keyMessage(
            "backspace", 1, currentText = "abc"
        )
        orphanRejected.trackSent(
            2, rejectedKey, sessionGeneration = 3,
            epoch = orphanRejected.currentEpoch()
        )
        orphanRejected.onAck(2, "abc", sessionGeneration = 3)
        assertTrue(orphanRejected.awaitingResync)
        assertTrue(
            orphanRejected.onRejected(3, sessionGeneration = 1)
                .isEmpty()
        )
        assertEquals("abc", orphanRejected.ackedBaseline)
        assertTrue(orphanRejected.resyncMessages("abc").isEmpty())
        assertFalse(orphanRejected.awaitingResync)

        // The key ack also does not advance the acked order: the orphan's
        // late partial rejection still folds its applied part over the
        // baseline instead of being superseded by the key.
        val orphanPartial = orphanTextSender()
        assertTrue(orphanPartial.resyncMessages("abc").isEmpty())
        val partialKey = orphanPartial.keyMessage(
            "backspace", 1, currentText = "abc"
        )
        orphanPartial.trackSent(
            2, partialKey, sessionGeneration = 3,
            epoch = orphanPartial.currentEpoch()
        )
        orphanPartial.onAck(2, "abc", sessionGeneration = 3)
        assertTrue(orphanPartial.awaitingResync)
        assertTrue(
            orphanPartial.onRejected(
                3, appliedText = "d", sessionGeneration = 1
            ).isEmpty()
        )
        assertEquals("abcd", orphanPartial.ackedBaseline)
        assertTrue(orphanPartial.awaitingResync)

        // Orphan key ack (the key itself crossed a boundary) over orphan text
        // from an older generation: neither settles the other.
        val orphanKeyAck = orphanTextSender()
        assertTrue(orphanKeyAck.resyncMessages("abc").isEmpty())
        val crossedKey = orphanKeyAck.keyMessage(
            "backspace", 1, currentText = "abc"
        )
        orphanKeyAck.trackSent(
            2, crossedKey, sessionGeneration = 3,
            epoch = orphanKeyAck.currentEpoch()
        )
        orphanKeyAck.onDisconnect("abc", sessionGeneration = 4)
        assertTrue(
            orphanKeyAck.onReconnect("abc", sessionGeneration = 5)
                .isEmpty()
        )
        assertTrue(orphanKeyAck.awaitingResync)
        orphanKeyAck.onAck(2, "abc", sessionGeneration = 3)
        assertEquals("abc", orphanKeyAck.ackedBaseline)
        assertTrue(orphanKeyAck.awaitingResync)
        orphanKeyAck.onAck(3, "abc", sessionGeneration = 1)
        assertEquals("abcd", orphanKeyAck.ackedBaseline)
        assertTrue(orphanKeyAck.awaitingResync)

        // Ack-raced key track over orphan text: the early ack confirms
        // nothing yet, the late track settles only the key, and the orphan
        // still reveals afterwards.
        val racedOrphan = orphanTextSender()
        assertTrue(racedOrphan.resyncMessages("abc").isEmpty())
        val racedOrphanKey = racedOrphan.keyMessage(
            "backspace", 1, currentText = "abc"
        )
        val racedOrphanEpoch = racedOrphan.currentEpoch()
        racedOrphan.onAck(2, "abc", sessionGeneration = 3)
        assertTrue(racedOrphan.awaitingResync)
        racedOrphan.trackSent(
            2, racedOrphanKey, sessionGeneration = 3,
            epoch = racedOrphanEpoch, currentText = "abc"
        )
        assertEquals("abc", racedOrphan.ackedBaseline)
        assertTrue(racedOrphan.awaitingResync)
        racedOrphan.onAck(3, "abc", sessionGeneration = 1)
        assertEquals("abcd", racedOrphan.ackedBaseline)
        assertTrue(racedOrphan.awaitingResync)

        // Mixed pending batch, text then trailing stale key, one ack covering
        // both: the baseline advances from the text entry, not the key's
        // captured "x".
        val mixed = KeyboardSender()
        mixed.onReconnect("x", sessionGeneration = 1)
        mixed.resetBaseline("x")
        val mixedEdit = mixed.onLiveTextChanged("xy")[0]
        mixed.trackSent(
            2, mixedEdit, sessionGeneration = 1,
            epoch = mixed.currentEpoch()
        )
        val mixedKey = mixed.keyMessage("enter", 1, currentText = "x")
        mixed.trackSent(
            3, mixedKey, sessionGeneration = 1,
            epoch = mixed.currentEpoch()
        )
        mixed.onAck(3, "xy", sessionGeneration = 1)
        assertEquals("xy", mixed.ackedBaseline)
        assertFalse(mixed.awaitingResync)

        // Mixed batch acked in two steps, key first then text and text first
        // then key: neither step regresses or declares clean early.
        val mixedSteps = KeyboardSender()
        mixedSteps.onReconnect("x", sessionGeneration = 1)
        mixedSteps.resetBaseline("x")
        val stepKey =
            mixedSteps.keyMessage("enter", 1, currentText = "x")
        mixedSteps.trackSent(
            2, stepKey, sessionGeneration = 1,
            epoch = mixedSteps.currentEpoch()
        )
        val stepEdit = mixedSteps.onLiveTextChanged("xy")[0]
        mixedSteps.trackSent(
            3, stepEdit, sessionGeneration = 1,
            epoch = mixedSteps.currentEpoch()
        )
        mixedSteps.onAck(2, "xy", sessionGeneration = 1)
        assertEquals("x", mixedSteps.ackedBaseline)
        mixedSteps.onAck(3, "xy", sessionGeneration = 1)
        assertEquals("xy", mixedSteps.ackedBaseline)
        assertFalse(mixedSteps.awaitingResync)

        // Mixed orphan chain, text then trailing stale key, acked together
        // from the old generation: the text reveals, the key does not pull it
        // back or clean it.
        val mixedOrphan = KeyboardSender()
        mixedOrphan.onReconnect("", sessionGeneration = 1)
        val moFirst = mixedOrphan.onLiveTextChanged("abc")
        mixedOrphan.trackSent(
            2, moFirst[0], sessionGeneration = 1,
            epoch = mixedOrphan.currentEpoch()
        )
        mixedOrphan.onAck(2, "abc", sessionGeneration = 1)
        val moNext = mixedOrphan.onLiveTextChanged("abcd")
        mixedOrphan.trackSent(
            3, moNext[0], sessionGeneration = 1,
            epoch = mixedOrphan.currentEpoch()
        )
        val moKey =
            mixedOrphan.keyMessage("enter", 1, currentText = "abc")
        mixedOrphan.trackSent(
            4, moKey, sessionGeneration = 1,
            epoch = mixedOrphan.currentEpoch()
        )
        mixedOrphan.onDisconnect("abcd", sessionGeneration = 2)
        mixedOrphan.onReconnect("abc", sessionGeneration = 3)
        assertTrue(mixedOrphan.awaitingResync)
        mixedOrphan.onAck(4, "abc", sessionGeneration = 1)
        assertEquals("abcd", mixedOrphan.ackedBaseline)
        assertTrue(mixedOrphan.awaitingResync)
        val moFix = mixedOrphan.resyncMessages("abc")
        assertEquals(
            EditPayload(1, ""),
            (moFix[0] as KeyboardMessage.Edit).payload
        )

        // Key ack while the box is ahead of the acked baseline: the guard
        // keeps awaiting armed for the unsent text.
        val boxAhead = KeyboardSender()
        boxAhead.onReconnect("abc", sessionGeneration = 1)
        boxAhead.resetBaseline("abc")
        val aheadKey =
            boxAhead.keyMessage("backspace", 5, currentText = "abc")
        boxAhead.trackSent(
            2, aheadKey, sessionGeneration = 1,
            epoch = boxAhead.currentEpoch()
        )
        val aheadCopy = boxAhead.onRejected(
            2, appliedKeys = 2, sessionGeneration = 1
        )
        assertEquals(1, aheadCopy.size)
        assertTrue(boxAhead.claimOwedForSend(aheadCopy[0]))
        boxAhead.trackSent(
            3, aheadCopy[0], sessionGeneration = 1,
            epoch = boxAhead.currentEpoch()
        )
        boxAhead.onAck(3, "abcx", sessionGeneration = 1)
        assertEquals("abc", boxAhead.ackedBaseline)
        assertTrue(boxAhead.awaitingResync)
        val aheadResync = boxAhead.resyncMessages("abcx")
        assertEquals(
            EditPayload(0, "x"),
            (aheadResync[0] as KeyboardMessage.Edit).payload
        )
    }

    @Test
    fun probeResetBaselineDivergentUnknownTextStaysAwaitingUntilReveal() {
        // ResetBaseline declared the box acked and superseded unknown-outcome
        // orphan or pending text with a declared epoch, declaring the session
        // clean even when the unknown chain ended away from the box.
        fun orphanTextSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            val next = sender.onLiveTextChanged("abcd")
            sender.trackSent(
                3, next[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onDisconnect("abcd", sessionGeneration = 2)
            sender.onReconnect("abcd", sessionGeneration = 3)
            assertTrue(sender.awaitingResync)
            return sender
        }

        // Orphan chain ending away from the box, late ack reveals: reset
        // keeps awaiting, a noop Resync does not clean it, the ack moves the
        // baseline to "abcd", and Resync then deletes the extra character for
        // real.
        val orphan = orphanTextSender()
        orphan.resetBaseline("abc")
        assertEquals("abc", orphan.ackedBaseline)
        assertTrue(orphan.awaitingResync)
        assertTrue(orphan.resyncMessages("abc").isEmpty())
        assertTrue(orphan.awaitingResync)
        orphan.onAck(3, "abc", sessionGeneration = 1)
        assertEquals("abcd", orphan.ackedBaseline)
        assertTrue(orphan.awaitingResync)
        val orphanFix = orphan.resyncMessages("abc")
        assertEquals(
            EditPayload(1, ""),
            (orphanFix[0] as KeyboardMessage.Edit).payload
        )
        orphan.trackSent(
            2, orphanFix[0], sessionGeneration = 3,
            epoch = orphan.currentEpoch()
        )
        orphan.onAck(2, "abc", sessionGeneration = 3)
        assertEquals("abc", orphan.ackedBaseline)
        assertFalse(orphan.awaitingResync)

        // Same reset, late rejection instead: nothing applied settles the
        // chain, and only then a noop Resync declares clean.
        val orphanRejected = orphanTextSender()
        orphanRejected.resetBaseline("abc")
        assertTrue(orphanRejected.awaitingResync)
        assertTrue(
            orphanRejected.onRejected(3, sessionGeneration = 1)
                .isEmpty()
        )
        assertEquals("abc", orphanRejected.ackedBaseline)
        assertTrue(orphanRejected.resyncMessages("abc").isEmpty())
        assertFalse(orphanRejected.awaitingResync)

        val orphanPartial = orphanTextSender()
        orphanPartial.resetBaseline("abc")
        assertTrue(orphanPartial.awaitingResync)
        assertTrue(
            orphanPartial.onRejected(
                3, appliedText = "d", sessionGeneration = 1
            ).isEmpty()
        )
        assertEquals("abcd", orphanPartial.ackedBaseline)
        assertTrue(orphanPartial.awaitingResync)
        val partialFix = orphanPartial.resyncMessages("abc")
        assertEquals(
            EditPayload(1, ""),
            (partialFix[0] as KeyboardMessage.Edit).payload
        )

        // Typing on after the divergent reset: the fresh edit's ack lands
        // beside the unknown chain (round 47: it must not tombstone it),
        // awaiting retains.
        val typed = orphanTextSender()
        typed.resetBaseline("abc")
        assertTrue(typed.awaitingResync)
        val typedEdit = typed.onLiveTextChanged("abcx")
        assertEquals(
            EditPayload(0, "x"),
            (typedEdit[0] as KeyboardMessage.Edit).payload
        )
        assertTrue(typed.awaitingResync)
        typed.trackSent(
            2, typedEdit[0], sessionGeneration = 3,
            epoch = typed.currentEpoch()
        )
        typed.onAck(2, "abcx", sessionGeneration = 3)
        assertEquals("abcx", typed.ackedBaseline)
        assertTrue(typed.awaitingResync)
        assertTrue(
            typed.onRejected(
                3, appliedText = "d", sessionGeneration = 1,
                currentText = "abcx"
            ).isEmpty()
        )
        assertEquals("abcdx", typed.ackedBaseline)
        assertTrue(typed.awaitingResync)
        val typedFix = typed.resyncMessages("abcx")
        typed.trackSent(
            3, typedFix[0], sessionGeneration = 3,
            epoch = typed.currentEpoch()
        )
        typed.onAck(3, "abcx", sessionGeneration = 3)
        assertEquals("abcx", typed.ackedBaseline)
        assertFalse(typed.awaitingResync)

        // A key ack after the divergent reset settles only the key (blocker 1
        // + 2): awaiting and the unknown chain survive until the chain's own
        // ack reveals it.
        val keyAfter = orphanTextSender()
        keyAfter.resetBaseline("abc")
        assertTrue(keyAfter.awaitingResync)
        val resetKey =
            keyAfter.keyMessage("backspace", 1, currentText = "abc")
        keyAfter.trackSent(
            2, resetKey, sessionGeneration = 3,
            epoch = keyAfter.currentEpoch()
        )
        keyAfter.onAck(2, "abc", sessionGeneration = 3)
        assertEquals("abc", keyAfter.ackedBaseline)
        assertTrue(keyAfter.awaitingResync)
        keyAfter.onAck(3, "abc", sessionGeneration = 1)
        assertEquals("abcd", keyAfter.ackedBaseline)
        assertTrue(keyAfter.awaitingResync)

        // Pending text at the reset (not yet orphaned), chain ending away
        // from the box: same awaiting + reveal.
        val pending = KeyboardSender()
        pending.onReconnect("", sessionGeneration = 1)
        val pendingFirst = pending.onLiveTextChanged("abc")
        pending.trackSent(
            2, pendingFirst[0], sessionGeneration = 1,
            epoch = pending.currentEpoch()
        )
        pending.onAck(2, "abc", sessionGeneration = 1)
        val pendingNext = pending.onLiveTextChanged("abcd")
        pending.trackSent(
            3, pendingNext[0], sessionGeneration = 1,
            epoch = pending.currentEpoch()
        )
        pending.resetBaseline("abc")
        assertEquals("abc", pending.ackedBaseline)
        assertTrue(pending.awaitingResync)
        assertTrue(pending.resyncMessages("abc").isEmpty())
        assertTrue(pending.awaitingResync)
        pending.onAck(3, "abc", sessionGeneration = 1)
        assertEquals("abcd", pending.ackedBaseline)
        assertTrue(pending.awaitingResync)
        val pendingFix = pending.resyncMessages("abc")
        assertEquals(
            EditPayload(1, ""),
            (pendingFix[0] as KeyboardMessage.Edit).payload
        )

        // Pending deletion chain ending away from the box (box retyped to
        // "abc", unknown deletion to "ab"): the late ack reveals "ab" and
        // Resync resends "c".
        val deletion = KeyboardSender()
        deletion.onReconnect("", sessionGeneration = 1)
        val deletionFirst = deletion.onLiveTextChanged("abc")
        deletion.trackSent(
            2, deletionFirst[0], sessionGeneration = 1,
            epoch = deletion.currentEpoch()
        )
        deletion.onAck(2, "abc", sessionGeneration = 1)
        val deletionNext = deletion.onLiveTextChanged("ab")
        deletion.trackSent(
            3, deletionNext[0], sessionGeneration = 1,
            epoch = deletion.currentEpoch()
        )
        deletion.resetBaseline("abc")
        assertTrue(deletion.awaitingResync)
        deletion.onAck(3, "abc", sessionGeneration = 1)
        assertEquals("ab", deletion.ackedBaseline)
        assertTrue(deletion.awaitingResync)
        val deletionFix = deletion.resyncMessages("abc")
        assertEquals(
            EditPayload(0, "c"),
            (deletionFix[0] as KeyboardMessage.Edit).payload
        )

        // Compose-clear reset to "" over a divergent orphan: awaiting
        // survives, the late ack reveals, and Resync deletes back to the
        // empty box.
        val compose = orphanTextSender()
        compose.resetBaseline("")
        assertEquals("", compose.ackedBaseline)
        assertTrue(compose.awaitingResync)
        compose.onAck(3, "", sessionGeneration = 1)
        assertEquals("abcd", compose.ackedBaseline)
        assertTrue(compose.awaitingResync)
        val composeFix = compose.resyncMessages("")
        assertEquals(
            EditPayload(4, ""),
            (composeFix[0] as KeyboardMessage.Edit).payload
        )

        // Orphan chain ending exactly at the box declares clean as before,
        // intermediate states included; the late acks reveal nothing the
        // declaration did not already say.
        val chainAtBox = KeyboardSender()
        chainAtBox.onReconnect("", sessionGeneration = 1)
        val chainFirst = chainAtBox.onLiveTextChanged("ab")
        chainAtBox.trackSent(
            2, chainFirst[0], sessionGeneration = 1,
            epoch = chainAtBox.currentEpoch()
        )
        val chainNext = chainAtBox.onLiveTextChanged("abc")
        chainAtBox.trackSent(
            3, chainNext[0], sessionGeneration = 1,
            epoch = chainAtBox.currentEpoch()
        )
        chainAtBox.onDisconnect("abc", sessionGeneration = 2)
        chainAtBox.onReconnect("abc", sessionGeneration = 3)
        assertTrue(chainAtBox.awaitingResync)
        chainAtBox.resetBaseline("abc")
        assertEquals("abc", chainAtBox.ackedBaseline)
        assertFalse(chainAtBox.awaitingResync)
        chainAtBox.onAck(3, "abc", sessionGeneration = 1)
        assertEquals("abc", chainAtBox.ackedBaseline)
        assertFalse(chainAtBox.awaitingResync)

        // Pending chain ending at the box likewise declares clean.
        val pendingAtBox = KeyboardSender()
        pendingAtBox.onReconnect("", sessionGeneration = 1)
        val pabFirst = pendingAtBox.onLiveTextChanged("abcd")
        pendingAtBox.trackSent(
            2, pabFirst[0], sessionGeneration = 1,
            epoch = pendingAtBox.currentEpoch()
        )
        pendingAtBox.resetBaseline("abcd")
        assertEquals("abcd", pendingAtBox.ackedBaseline)
        assertFalse(pendingAtBox.awaitingResync)
        pendingAtBox.onAck(2, "abcd", sessionGeneration = 1)
        assertEquals("abcd", pendingAtBox.ackedBaseline)
        assertFalse(pendingAtBox.awaitingResync)

        // A newer pending chain ending at the box beside the older divergent
        // orphan is a second independent chain ending at the same text: the
        // reset guards instead of declaring clean (both landing would put
        // "abcdd" on.
        val newerAtBox = orphanTextSender()
        val newerEdit = newerAtBox.resyncMessages("abcd")
        newerAtBox.trackSent(
            2, newerEdit[0], sessionGeneration = 3,
            epoch = newerAtBox.currentEpoch()
        )
        newerAtBox.resetBaseline("abcd")
        assertEquals("abcd", newerAtBox.ackedBaseline)
        assertTrue(newerAtBox.awaitingResync)
        assertTrue(newerAtBox.resyncMessages("abcd").isEmpty())
        newerAtBox.onAck(2, "abcd", sessionGeneration = 3)
        assertEquals("abcd", newerAtBox.ackedBaseline)
        assertTrue(newerAtBox.awaitingResync)
        newerAtBox.onAck(3, "abcd", sessionGeneration = 1)
        assertEquals("abcdd", newerAtBox.ackedBaseline)
        assertTrue(newerAtBox.awaitingResync)
        val newerFix = newerAtBox.resyncMessages("abcd")
        assertEquals(
            EditPayload(1, ""),
            (newerFix[0] as KeyboardMessage.Edit).payload
        )
        newerAtBox.trackSent(
            3, newerFix[0], sessionGeneration = 3,
            epoch = newerAtBox.currentEpoch()
        )
        newerAtBox.onAck(3, "abcd", sessionGeneration = 3)
        assertEquals("abcd", newerAtBox.ackedBaseline)
        assertFalse(newerAtBox.awaitingResync)

        // An orphan a previous declaration already superseded (chain ended at
        // the box then) does not resurrect awaiting at a later reset after
        // newer acked text.
        val superseded = KeyboardSender()
        superseded.onReconnect("", sessionGeneration = 1)
        val supFirst = superseded.onLiveTextChanged("abcd")
        superseded.trackSent(
            2, supFirst[0], sessionGeneration = 1,
            epoch = superseded.currentEpoch()
        )
        superseded.resetBaseline("abcd")
        assertFalse(superseded.awaitingResync)
        val supEdit = superseded.onLiveTextChanged("abcde")
        superseded.trackSent(
            3, supEdit[0], sessionGeneration = 1,
            epoch = superseded.currentEpoch()
        )
        superseded.onAck(3, "abcde", sessionGeneration = 1)
        assertEquals("abcde", superseded.ackedBaseline)
        superseded.resetBaseline("abcde")
        assertFalse(superseded.awaitingResync)
        superseded.onAck(2, "abcde", sessionGeneration = 1)
        assertEquals("abcde", superseded.ackedBaseline)
        assertFalse(superseded.awaitingResync)

        // Folded early rejection at the reset plus a divergent orphan chain:
        // the fold (a partial direct key, no text applied) does not declare
        // the chain superseded either, and its late ack still reveals.
        val folded = orphanTextSender()
        folded.onRejected(
            2, appliedKeys = 1, sessionGeneration = 3
        )
        folded.resetBaseline("abc")
        assertEquals("abc", folded.ackedBaseline)
        assertTrue(folded.awaitingResync)
        folded.onAck(3, "abc", sessionGeneration = 1)
        assertEquals("abcd", folded.ackedBaseline)
        assertTrue(folded.awaitingResync)
    }

    @Test
    fun probeRound10DeclarationValidityUntrackedAckEarlyPartialKey() {
        // A declaration superseding an unknown chain is valid only while the
        // chain ends at the box.
        fun declaredChainSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            val next = sender.onLiveTextChanged("abcd")
            sender.trackSent(
                3, next[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onDisconnect("abcd", sessionGeneration = 2)
            sender.onReconnect("abcd", sessionGeneration = 3)
            assertTrue(sender.awaitingResync)
            sender.resetBaseline("abcd")
            assertFalse(sender.awaitingResync)
            // Same box again: declaration still matches the chain end, still
            // clean.
            sender.resetBaseline("abcd")
            assertFalse(sender.awaitingResync)
            return sender
        }

        val secondReset = declaredChainSender()
        secondReset.resetBaseline("abc")
        assertTrue(secondReset.awaitingResync)
        assertTrue(secondReset.resyncMessages("abc").isEmpty())
        assertTrue(secondReset.awaitingResync)
        secondReset.onAck(3, "abc", sessionGeneration = 1)
        assertEquals("abcd", secondReset.ackedBaseline)
        assertTrue(secondReset.awaitingResync)
        val secondFix = secondReset.resyncMessages("abc")
        assertEquals(
            EditPayload(1, ""),
            (secondFix[0] as KeyboardMessage.Edit).payload
        )

        // Box moved ahead of the chain instead: late ack still reveals,
        // Resync sends only the extra character.
        val aheadReset = declaredChainSender()
        aheadReset.resetBaseline("abcde")
        assertTrue(aheadReset.awaitingResync)
        aheadReset.onAck(3, "abcde", sessionGeneration = 1)
        assertEquals("abcd", aheadReset.ackedBaseline)
        assertTrue(aheadReset.awaitingResync)
        val aheadFix = aheadReset.resyncMessages("abcde")
        assertEquals(
            EditPayload(0, "e"),
            (aheadFix[0] as KeyboardMessage.Edit).payload
        )

        // Blocker 2: an ack that raced ahead of trackSent means text landed
        // whose content the sender does not know yet.
        val untracked = KeyboardSender()
        untracked.onReconnect("", sessionGeneration = 1)
        val untrackedEpoch = untracked.currentEpoch()
        val untrackedFirst = untracked.onLiveTextChanged("abc")
        untracked.onAck(2, "abc", sessionGeneration = 1)
        untracked.resetBaseline("x")
        assertTrue(untracked.awaitingResync)
        untracked.trackSent(
            2, untrackedFirst[0], sessionGeneration = 1,
            epoch = untrackedEpoch, currentText = "x"
        )
        assertEquals("abc", untracked.ackedBaseline)
        assertTrue(untracked.awaitingResync)
        val untrackedFix = untracked.resyncMessages("x")
        assertEquals(
            EditPayload(3, "x"),
            (untrackedFix[0] as KeyboardMessage.Edit).payload
        )

        // Reset box happens to equal the landed text: awaiting until the late
        // track proves it, then clean.
        val untrackedSame = KeyboardSender()
        untrackedSame.onReconnect("", sessionGeneration = 1)
        val sameEpoch = untrackedSame.currentEpoch()
        val sameFirst = untrackedSame.onLiveTextChanged("abc")
        untrackedSame.onAck(2, "abc", sessionGeneration = 1)
        untrackedSame.resetBaseline("abc")
        assertTrue(untrackedSame.awaitingResync)
        untrackedSame.trackSent(
            2, sameFirst[0], sessionGeneration = 1,
            epoch = sameEpoch, currentText = "abc"
        )
        assertEquals("abc", untrackedSame.ackedBaseline)
        assertFalse(untrackedSame.awaitingResync)

        // Ack arriving only after the reset declared the box: the generated
        // message's outcome is unknown at the changed-box reset, so awaiting
        // is already armed (round 13: no interim false-clean before the ack).
        val ackAfterReset = KeyboardSender()
        ackAfterReset.onReconnect("", sessionGeneration = 1)
        val afterEpoch = ackAfterReset.currentEpoch()
        val afterFirst = ackAfterReset.onLiveTextChanged("abc")
        ackAfterReset.resetBaseline("x")
        assertTrue(ackAfterReset.awaitingResync)
        ackAfterReset.onAck(2, "x", sessionGeneration = 1)
        ackAfterReset.trackSent(
            2, afterFirst[0], sessionGeneration = 1,
            epoch = afterEpoch, currentText = "x"
        )
        assertEquals("abc", ackAfterReset.ackedBaseline)
        assertTrue(ackAfterReset.awaitingResync)

        // Untracked ack from an old generation, then reset: same reveal,
        // never declared away.
        val oldGenAck = KeyboardSender()
        oldGenAck.onReconnect("", sessionGeneration = 1)
        val oldEpoch = oldGenAck.currentEpoch()
        val oldFirst = oldGenAck.onLiveTextChanged("abc")
        oldGenAck.onDisconnect("abc", sessionGeneration = 2)
        oldGenAck.onReconnect("abc", sessionGeneration = 3)
        oldGenAck.onAck(2, "abc", sessionGeneration = 1)
        assertTrue(oldGenAck.awaitingResync)
        oldGenAck.resetBaseline("x")
        assertTrue(oldGenAck.awaitingResync)
        oldGenAck.trackSent(
            2, oldFirst[0], sessionGeneration = 1,
            epoch = oldEpoch, currentText = "x"
        )
        assertEquals("abc", oldGenAck.ackedBaseline)
        assertTrue(oldGenAck.awaitingResync)

        // Small: an early partial key rejection (2 of 5 applied, rejection
        // before trackSent) is known owed keys even though the remainder
        // count needs the message: no interim clean at receipt, reset,
        // disconnect.
        val earlyKey = KeyboardSender()
        earlyKey.onReconnect("", sessionGeneration = 1)
        val earlyEpoch = earlyKey.currentEpoch()
        val earlyKeyMessage = earlyKey.keyMessage("backspace", 5)
        earlyKey.onRejected(
            2, appliedKeys = 2, sessionGeneration = 1
        )
        assertTrue(earlyKey.awaitingResync)
        assertTrue(earlyKey.needsReclaim)
        earlyKey.resetBaseline("")
        assertTrue(earlyKey.awaitingResync)
        assertTrue(earlyKey.resyncMessages("").isEmpty())
        assertTrue(earlyKey.awaitingResync)
        val earlyOwed = earlyKey.trackSent(
            2, earlyKeyMessage, sessionGeneration = 1,
            epoch = earlyEpoch
        )
        assertEquals(1, earlyOwed.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (earlyOwed[0] as KeyboardMessage.Key).payload
        )
        assertTrue(earlyKey.awaitingResync)
        assertTrue(earlyKey.claimOwedForSend(earlyOwed[0]))
        earlyKey.trackSent(
            3, earlyOwed[0], sessionGeneration = 1,
            epoch = earlyKey.currentEpoch()
        )
        earlyKey.onAck(3, "", sessionGeneration = 1)
        assertFalse(earlyKey.awaitingResync)

        val earlyKeyDrop = KeyboardSender()
        earlyKeyDrop.onReconnect("", sessionGeneration = 1)
        val dropEpoch = earlyKeyDrop.currentEpoch()
        val dropKeyMessage = earlyKeyDrop.keyMessage("backspace", 5)
        earlyKeyDrop.onRejected(
            2, appliedKeys = 2, sessionGeneration = 1
        )
        assertTrue(earlyKeyDrop.awaitingResync)
        earlyKeyDrop.onDisconnect("", sessionGeneration = 2)
        assertTrue(earlyKeyDrop.awaitingResync)
        assertTrue(
            earlyKeyDrop.onReconnect("", sessionGeneration = 3)
                .isEmpty()
        )
        assertTrue(earlyKeyDrop.awaitingResync)
        assertTrue(earlyKeyDrop.resyncMessages("").isEmpty())
        assertTrue(earlyKeyDrop.awaitingResync)
        val dropOwed = earlyKeyDrop.trackSent(
            2, dropKeyMessage, sessionGeneration = 1,
            epoch = dropEpoch
        )
        assertEquals(1, dropOwed.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (dropOwed[0] as KeyboardMessage.Key).payload
        )
        assertTrue(earlyKeyDrop.awaitingResync)
        earlyKeyDrop.trackSent(
            2, dropOwed[0], sessionGeneration = 3,
            epoch = earlyKeyDrop.currentEpoch()
        )
        earlyKeyDrop.onAck(2, "", sessionGeneration = 3)
        assertFalse(earlyKeyDrop.awaitingResync)

        // Early partial text rejection likewise arms awaiting at receipt
        // instead of showing clean until the track.
        val earlyText = KeyboardSender()
        earlyText.onReconnect("", sessionGeneration = 1)
        val earlyTextFirst = earlyText.onLiveTextChanged("abc")
        earlyText.onRejected(
            2, appliedText = "a", sessionGeneration = 1
        )
        assertTrue(earlyText.awaitingResync)
        assertTrue(earlyText.needsReclaim)
        earlyText.trackSent(
            2, earlyTextFirst[0], sessionGeneration = 1,
            epoch = earlyText.currentEpoch()
        )
        assertEquals("a", earlyText.ackedBaseline)
        assertTrue(earlyText.awaitingResync)
    }

    @Test
    fun probeRound11LaterAckEarlyPartialUntrackedAckGuards() {
        // Blocker 1: a later-seq unrelated ack must not delete an early
        // partial rejection.
        val laterAck = KeyboardSender()
        laterAck.onReconnect("", sessionGeneration = 1)
        val laterEpoch = laterAck.currentEpoch()
        val laterKey = laterAck.keyMessage("backspace", 5)
        // The unrelated edit was generated (queued) before the rejection was
        // known; a diff generated after it now waits for the owed surfacing
        // (round 17).
        val laterEdit = laterAck.onLiveTextChanged("x")
        laterAck.onRejected(
            2, appliedKeys = 2, sessionGeneration = 1
        )
        assertTrue(laterAck.awaitingResync)
        laterAck.trackSent(
            3, laterEdit.last(), sessionGeneration = 1,
            epoch = laterAck.currentEpoch()
        )
        laterAck.onAck(3, "x", sessionGeneration = 1)
        assertEquals("x", laterAck.ackedBaseline)
        assertTrue(laterAck.awaitingResync)
        val laterOwed = laterAck.trackSent(
            2, laterKey, sessionGeneration = 1,
            epoch = laterEpoch, currentText = "x"
        )
        assertEquals(1, laterOwed.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (laterOwed[0] as KeyboardMessage.Key).payload
        )
        assertTrue(laterAck.awaitingResync)
        assertTrue(laterAck.claimOwedForSend(laterOwed[0]))
        laterAck.trackSent(
            4, laterOwed[0], sessionGeneration = 1,
            epoch = laterAck.currentEpoch()
        )
        laterAck.onAck(4, "x", sessionGeneration = 1)
        assertFalse(laterAck.awaitingResync)

        // Resync-ack variant: the Resync edit (generated before the rejection
        // was known, as above) goes out and acks, but the early partial key
        // rejection is not superseded by it.
        val resyncAck = KeyboardSender()
        resyncAck.onReconnect("", sessionGeneration = 1)
        val resyncEpoch = resyncAck.currentEpoch()
        val resyncKey = resyncAck.keyMessage("backspace", 5)
        val resyncEdit = resyncAck.resyncMessages("x")
        resyncAck.onRejected(
            2, appliedKeys = 2, sessionGeneration = 1
        )
        assertEquals(
            EditPayload(0, "x"),
            (resyncEdit.last() as KeyboardMessage.Edit).payload
        )
        assertTrue(resyncAck.awaitingResync)
        resyncAck.trackSent(
            3, resyncEdit.last(), sessionGeneration = 1,
            epoch = resyncAck.currentEpoch()
        )
        resyncAck.onAck(3, "x", sessionGeneration = 1)
        assertTrue(resyncAck.awaitingResync)
        val resyncOwed = resyncAck.trackSent(
            2, resyncKey, sessionGeneration = 1,
            epoch = resyncEpoch, currentText = "x"
        )
        assertEquals(
            KeyPayload("backspace", 3),
            (resyncOwed[0] as KeyboardMessage.Key).payload
        )

        // Same partial rejection arriving only after the later ack: still
        // recorded, owed keys still surface.
        val afterAck = KeyboardSender()
        afterAck.onReconnect("", sessionGeneration = 1)
        val afterEpoch = afterAck.currentEpoch()
        val afterKey = afterAck.keyMessage("backspace", 5)
        val afterEdit = afterAck.onLiveTextChanged("x")
        afterAck.trackSent(
            3, afterEdit.last(), sessionGeneration = 1,
            epoch = afterAck.currentEpoch()
        )
        afterAck.onAck(3, "x", sessionGeneration = 1)
        afterAck.onRejected(
            2, appliedKeys = 2, sessionGeneration = 1
        )
        assertTrue(afterAck.awaitingResync)
        val afterOwed = afterAck.trackSent(
            2, afterKey, sessionGeneration = 1,
            epoch = afterEpoch, currentText = "x"
        )
        assertEquals(
            KeyPayload("backspace", 3),
            (afterOwed[0] as KeyboardMessage.Key).payload
        )

        // Only a same-seq ack supersedes the early partial rejection: the
        // message landed after all, no owed keys, and Resync cannot duplicate
        // meanwhile.
        val sameSeq = KeyboardSender()
        sameSeq.onReconnect("", sessionGeneration = 1)
        val sameEpoch = sameSeq.currentEpoch()
        val sameKey = sameSeq.keyMessage("backspace", 5)
        sameSeq.onRejected(
            2, appliedKeys = 2, sessionGeneration = 1
        )
        sameSeq.onAck(2, "", sessionGeneration = 1)
        assertTrue(sameSeq.awaitingResync)
        assertTrue(sameSeq.resyncMessages("").isEmpty())
        assertTrue(sameSeq.awaitingResync)
        assertTrue(
            sameSeq.trackSent(
                2, sameKey, sessionGeneration = 1,
                epoch = sameEpoch, currentText = ""
            ).isEmpty()
        )
        assertFalse(sameSeq.awaitingResync)

        // Blocker 2: an early partial text rejection folds the applied part
        // and rolls the baseline back at receipt, so a fresh Live edit diffs
        // from the acked/applied state, not the rejected full text.
        val freshEdit = KeyboardSender()
        freshEdit.onReconnect("", sessionGeneration = 1)
        val freshEpoch = freshEdit.currentEpoch()
        val freshFirst = freshEdit.onLiveTextChanged("abc")
        freshEdit.onRejected(
            2, appliedText = "a", sessionGeneration = 1
        )
        assertEquals("a", freshEdit.ackedBaseline)
        assertEquals("a", freshEdit.baseline)
        assertTrue(freshEdit.awaitingResync)
        val freshNext = freshEdit.onLiveTextChanged("abcd")
        assertEquals(
            EditPayload(0, "bcd"),
            (freshNext.last() as KeyboardMessage.Edit).payload
        )
        assertTrue(freshEdit.awaitingResync)
        freshEdit.trackSent(
            3, freshNext.last(), sessionGeneration = 1,
            epoch = freshEdit.currentEpoch()
        )
        // Late track before the fresh edit acks: still awaiting, acked stays
        // at the applied part.
        assertTrue(
            freshEdit.trackSent(
                2, freshFirst[0], sessionGeneration = 1,
                epoch = freshEpoch, currentText = "abcd"
            ).isEmpty()
        )
        assertEquals("a", freshEdit.ackedBaseline)
        assertTrue(freshEdit.awaitingResync)
        freshEdit.onAck(3, "abcd", sessionGeneration = 1)
        assertEquals("abcd", freshEdit.ackedBaseline)
        assertFalse(freshEdit.awaitingResync)

        // Resync after an early partial text sends only the remainder; its
        // ack settles the text remainder, and the late track / a duplicate
        // rejection cannot duplicate or re-arm afterwards.
        val textResync = KeyboardSender()
        textResync.onReconnect("", sessionGeneration = 1)
        val textEpoch = textResync.currentEpoch()
        val textFirst = textResync.onLiveTextChanged("abc")
        textResync.onRejected(
            2, appliedText = "a", sessionGeneration = 1
        )
        val textFix = textResync.resyncMessages("abc")
        assertEquals(
            EditPayload(0, "bc"),
            (textFix.last() as KeyboardMessage.Edit).payload
        )
        textResync.trackSent(
            3, textFix.last(), sessionGeneration = 1,
            epoch = textResync.currentEpoch()
        )
        textResync.onAck(3, "abc", sessionGeneration = 1)
        assertFalse(textResync.awaitingResync)
        assertTrue(
            textResync.trackSent(
                2, textFirst[0], sessionGeneration = 1,
                epoch = textEpoch, currentText = "abc"
            ).isEmpty()
        )
        assertFalse(textResync.awaitingResync)
        assertTrue(
            textResync.onRejected(
                2, appliedText = "a", sessionGeneration = 1
            ).isEmpty()
        )
        assertEquals("abc", textResync.ackedBaseline)
        assertFalse(textResync.awaitingResync)

        // Partial backspaces fold the same way.
        val backPartial = KeyboardSender()
        backPartial.onReconnect("", sessionGeneration = 1)
        val backFirst = backPartial.onLiveTextChanged("abc")
        backPartial.trackSent(
            2, backFirst[0], sessionGeneration = 1,
            epoch = backPartial.currentEpoch()
        )
        backPartial.onAck(2, "abc", sessionGeneration = 1)
        backPartial.onLiveTextChanged("ax")
        backPartial.onRejected(
            3, appliedBackspaces = 2, sessionGeneration = 1
        )
        assertEquals("a", backPartial.ackedBaseline)
        assertEquals("a", backPartial.baseline)
        val backNext = backPartial.onLiveTextChanged("axy")
        assertEquals(
            EditPayload(0, "xy"),
            (backNext.last() as KeyboardMessage.Edit).payload
        )

        // Later pending chain entries orphan at the early rejection as
        // broken-chain fragments: a fresh diff beside them blocks like beside
        // pending text until their outcome settles.
        val chain = KeyboardSender()
        chain.onReconnect("", sessionGeneration = 1)
        val chainEpoch = chain.currentEpoch()
        val chainFirst = chain.onLiveTextChanged("abc")
        val chainNext = chain.onLiveTextChanged("abcd")
        chain.trackSent(
            3, chainNext[0], sessionGeneration = 1,
            epoch = chain.currentEpoch()
        )
        chain.onRejected(
            2, appliedText = "a", sessionGeneration = 1
        )
        assertEquals("a", chain.ackedBaseline)
        assertEquals("a", chain.baseline)
        assertTrue(chain.onLiveTextChanged("abcde").isEmpty())
        chain.onRejected(
            3, sessionGeneration = 1, currentText = "abcde"
        )
        val chainFresh = chain.onLiveTextChanged("abcde")
        assertEquals(
            EditPayload(0, "bcde"),
            (chainFresh.last() as KeyboardMessage.Edit).payload
        )
        chain.trackSent(
            4, chainFresh.last(), sessionGeneration = 1,
            epoch = chain.currentEpoch()
        )
        chain.onAck(4, "abcde", sessionGeneration = 1)
        assertEquals("abcde", chain.ackedBaseline)
        assertFalse(chain.awaitingResync)
        assertTrue(
            chain.trackSent(
                2, chainFirst[0], sessionGeneration = 1,
                epoch = chainEpoch, currentText = "abcde"
            ).isEmpty()
        )
        assertFalse(chain.awaitingResync)

        // Blocker 3: an untracked ack means text landed whose content is
        // unknown yet.
        val untracked = KeyboardSender()
        untracked.onReconnect("", sessionGeneration = 1)
        val untrackedEpoch = untracked.currentEpoch()
        val untrackedFirst = untracked.onLiveTextChanged("abc")
        untracked.onAck(2, "abc", sessionGeneration = 1)
        assertTrue(untracked.awaitingResync)
        assertEquals("", untracked.ackedBaseline)
        assertEquals("abc", untracked.baseline)
        assertTrue(untracked.resyncMessages("abc").isEmpty())
        assertTrue(untracked.awaitingResync)
        untracked.trackSent(
            2, untrackedFirst[0], sessionGeneration = 1,
            epoch = untrackedEpoch, currentText = "abc"
        )
        assertEquals("abc", untracked.ackedBaseline)
        assertFalse(untracked.awaitingResync)
        assertTrue(untracked.resyncMessages("abc").isEmpty())
        val untrackedNext = untracked.onLiveTextChanged("abcd")
        assertEquals(
            EditPayload(0, "d"),
            (untrackedNext[0] as KeyboardMessage.Edit).payload
        )

        // Same across a disconnect/reconnect and a reset: Resync stays
        // blocked until the reveal, then diffs exactly from the landed text.
        val dropped = KeyboardSender()
        dropped.onReconnect("", sessionGeneration = 1)
        val droppedEpoch = dropped.currentEpoch()
        val droppedFirst = dropped.onLiveTextChanged("abc")
        dropped.onAck(2, "abc", sessionGeneration = 1)
        dropped.onDisconnect("abc", sessionGeneration = 2)
        assertTrue(dropped.awaitingResync)
        assertTrue(
            dropped.onReconnect("abc", sessionGeneration = 3)
                .isEmpty()
        )
        assertTrue(dropped.awaitingResync)
        assertTrue(dropped.resyncMessages("abc").isEmpty())
        assertTrue(dropped.awaitingResync)
        dropped.trackSent(
            2, droppedFirst[0], sessionGeneration = 1,
            epoch = droppedEpoch, currentText = "abc"
        )
        assertEquals("abc", dropped.ackedBaseline)
        assertFalse(dropped.awaitingResync)

        val reset = KeyboardSender()
        reset.onReconnect("", sessionGeneration = 1)
        val resetEpoch = reset.currentEpoch()
        val resetFirst = reset.onLiveTextChanged("abc")
        reset.onAck(2, "abc", sessionGeneration = 1)
        reset.resetBaseline("x")
        assertTrue(reset.awaitingResync)
        assertTrue(reset.resyncMessages("x").isEmpty())
        assertTrue(reset.awaitingResync)
        reset.trackSent(
            2, resetFirst[0], sessionGeneration = 1,
            epoch = resetEpoch, currentText = "x"
        )
        assertEquals("abc", reset.ackedBaseline)
        assertTrue(reset.awaitingResync)
        val resetFix = reset.resyncMessages("x")
        assertEquals(
            EditPayload(3, "x"),
            (resetFix[0] as KeyboardMessage.Edit).payload
        )

        // An unrelated ack cannot bypass the untracked ack: no interim clean,
        // and the late track still reveals / settles even though its advance
        // is order-blocked by the unrelated ack.
        val unrelated = KeyboardSender()
        unrelated.onReconnect("", sessionGeneration = 1)
        val unrelatedEpoch = unrelated.currentEpoch()
        val unrelatedFirst = unrelated.onLiveTextChanged("abc")
        unrelated.onAck(2, "abc", sessionGeneration = 1)
        val unrelatedNext = unrelated.onLiveTextChanged("abcd")
        assertEquals(
            EditPayload(0, "d"),
            (unrelatedNext[0] as KeyboardMessage.Edit).payload
        )
        unrelated.trackSent(
            3, unrelatedNext[0], sessionGeneration = 1,
            epoch = unrelated.currentEpoch()
        )
        unrelated.onAck(3, "abcd", sessionGeneration = 1)
        assertEquals("abcd", unrelated.ackedBaseline)
        assertTrue(unrelated.awaitingResync)
        unrelated.trackSent(
            2, unrelatedFirst[0], sessionGeneration = 1,
            epoch = unrelatedEpoch, currentText = "abcd"
        )
        assertEquals("abcd", unrelated.ackedBaseline)
        assertFalse(unrelated.awaitingResync)

        // Order-blocked reveal without the box re-arms instead of declaring
        // clean on a guess; a noop Resync against the real box then clears
        // it.
        val noBox = KeyboardSender()
        noBox.onReconnect("", sessionGeneration = 1)
        val noBoxEpoch = noBox.currentEpoch()
        val noBoxFirst = noBox.onLiveTextChanged("abc")
        noBox.onAck(2, "abc", sessionGeneration = 1)
        val noBoxNext = noBox.onLiveTextChanged("abcd")
        noBox.trackSent(
            3, noBoxNext[0], sessionGeneration = 1,
            epoch = noBox.currentEpoch()
        )
        noBox.onAck(3, "abcd", sessionGeneration = 1)
        assertTrue(noBox.awaitingResync)
        noBox.trackSent(
            2, noBoxFirst[0], sessionGeneration = 1,
            epoch = noBoxEpoch
        )
        assertEquals("abcd", noBox.ackedBaseline)
        assertTrue(noBox.awaitingResync)
        assertTrue(noBox.resyncMessages("abcd").isEmpty())
        assertFalse(noBox.awaitingResync)

        // Compose untracked ack blocks Resync the same way.
        val compose = KeyboardSender()
        compose.onReconnect("", sessionGeneration = 1)
        val composeEpoch = compose.currentEpoch()
        val composeMessages = compose.composeMessages("abc")
        compose.onAck(2, "abc", sessionGeneration = 1)
        assertTrue(compose.awaitingResync)
        assertTrue(compose.resyncMessages("abc").isEmpty())
        assertTrue(compose.awaitingResync)
        compose.trackSent(
            2, composeMessages[0], sessionGeneration = 1,
            epoch = composeEpoch, currentText = "abc"
        )
        assertEquals("abc", compose.ackedBaseline)
        assertFalse(compose.awaitingResync)

        // Early partial keys survive a disconnect/reconnect after the later
        // ack, too: Resync cannot declare clean, owed keys surface at the
        // late track.
        val droppedKeys = KeyboardSender()
        droppedKeys.onReconnect("", sessionGeneration = 1)
        val droppedKeyEpoch = droppedKeys.currentEpoch()
        val droppedKey = droppedKeys.keyMessage("backspace", 5)
        // Edit generated before the rejection was known, as in the later-ack
        // scenario above.
        val droppedEdit = droppedKeys.onLiveTextChanged("x")
        droppedKeys.onRejected(
            2, appliedKeys = 2, sessionGeneration = 1
        )
        droppedKeys.trackSent(
            3, droppedEdit.last(), sessionGeneration = 1,
            epoch = droppedKeys.currentEpoch()
        )
        droppedKeys.onAck(3, "x", sessionGeneration = 1)
        droppedKeys.onDisconnect("x", sessionGeneration = 2)
        assertTrue(droppedKeys.awaitingResync)
        assertTrue(
            droppedKeys.onReconnect("x", sessionGeneration = 3)
                .isEmpty()
        )
        assertTrue(droppedKeys.awaitingResync)
        assertTrue(droppedKeys.resyncMessages("x").isEmpty())
        assertTrue(droppedKeys.awaitingResync)
        val droppedOwed = droppedKeys.trackSent(
            2, droppedKey, sessionGeneration = 1,
            epoch = droppedKeyEpoch, currentText = "x"
        )
        assertEquals(
            KeyPayload("backspace", 3),
            (droppedOwed[0] as KeyboardMessage.Key).payload
        )

        // A stale ack arriving after a later ack is not recorded, but its
        // late track still re-arms instead of leaving final clean divergence.
        val staleAck = KeyboardSender()
        staleAck.onReconnect("", sessionGeneration = 1)
        val staleEpoch = staleAck.currentEpoch()
        val staleFirst = staleAck.onLiveTextChanged("abc")
        val staleNext = staleAck.onLiveTextChanged("abcd")
        staleAck.trackSent(
            3, staleNext[0], sessionGeneration = 1,
            epoch = staleAck.currentEpoch()
        )
        staleAck.onAck(3, "abcd", sessionGeneration = 1)
        staleAck.onAck(2, "abcd", sessionGeneration = 1)
        staleAck.trackSent(
            2, staleFirst[0], sessionGeneration = 1,
            epoch = staleEpoch
        )
        assertEquals("abcd", staleAck.ackedBaseline)
        assertTrue(staleAck.awaitingResync)
        assertTrue(staleAck.resyncMessages("abcd").isEmpty())
        assertFalse(staleAck.awaitingResync)

        // Claim ack racing a generated edit, then the edit tracks pending:
        // Resync must not duplicate the in-flight text while its outcome is
        // unknown.
        val pendingResync = KeyboardSender()
        pendingResync.onReconnect("", sessionGeneration = 1)
        val pendingEdit = pendingResync.onLiveTextChanged("abc")
        pendingResync.onAck(2, "abc", sessionGeneration = 1)
        assertTrue(pendingResync.awaitingResync)
        assertTrue(pendingResync.resyncMessages("abc").isEmpty())
        pendingResync.trackSent(
            3, pendingEdit[0], sessionGeneration = 1,
            epoch = pendingResync.currentEpoch()
        )
        assertTrue(pendingResync.resyncMessages("abc").isEmpty())
        assertTrue(pendingResync.awaitingResync)
        pendingResync.onAck(3, "abc", sessionGeneration = 1)
        assertEquals("abc", pendingResync.ackedBaseline)
        assertFalse(pendingResync.awaitingResync)

        // A claim/feature ack with no keyboard message still untracked
        // confirms nothing and blocks nothing.
        val claimAck = KeyboardSender()
        claimAck.onReconnect("", sessionGeneration = 1)
        claimAck.onAck(2, "", sessionGeneration = 1)
        assertFalse(claimAck.awaitingResync)
        val claimEdit = claimAck.onLiveTextChanged("abc")
        assertEquals(
            EditPayload(0, "abc"),
            (claimEdit[0] as KeyboardMessage.Edit).payload
        )
    }

    @Test
    fun probeRound12UntrackedAckResetChangedBoxFreshEditBlocked() {
        // Untracked ack ("abc" landed, content unknown to the sender) +
        // resetBaseline with a changed box declares baseline == acked == "x"
        // and disarms resync.
        val reset = KeyboardSender()
        reset.onReconnect("", sessionGeneration = 1)
        val resetEpoch = reset.currentEpoch()
        val resetFirst = reset.onLiveTextChanged("abc")
        reset.onAck(2, "abc", sessionGeneration = 1)
        assertTrue(reset.awaitingResync)
        reset.resetBaseline("x")
        assertTrue(reset.awaitingResync)
        assertEquals("x", reset.baseline)
        assertEquals("x", reset.ackedBaseline)
        // Fresh edits while blocked generate no diff and do not move the
        // baseline away from the declared box.
        assertTrue(reset.onLiveTextChanged("xy").isEmpty())
        assertTrue(reset.onLiveTextChanged("xyz").isEmpty())
        assertEquals("x", reset.baseline)
        assertTrue(reset.awaitingResync)
        // Reveal: landed text is "abc", box is "xyz".
        reset.trackSent(
            2, resetFirst[0], sessionGeneration = 1,
            epoch = resetEpoch, currentText = "xyz"
        )
        assertEquals("abc", reset.ackedBaseline)
        assertTrue(reset.awaitingResync)
        val cumulative = reset.resyncMessages("xyz")
        assertEquals(
            EditPayload(3, "xyz"),
            (cumulative[0] as KeyboardMessage.Edit).payload
        )
        reset.trackSent(
            3, cumulative[0], sessionGeneration = 1,
            epoch = reset.currentEpoch()
        )
        reset.onAck(3, "xyz", sessionGeneration = 1)
        assertEquals("xyz", reset.ackedBaseline)
        assertFalse(reset.awaitingResync)

        // Same divergence when the untracked ack arrives only after the reset
        // declared the changed box: the fresh edit is still blocked, and a
        // fresh Live edit after the reveal sends the cumulative diff.
        val ackAfterReset = KeyboardSender()
        ackAfterReset.onReconnect("", sessionGeneration = 1)
        val ackAfterEpoch = ackAfterReset.currentEpoch()
        val ackAfterFirst = ackAfterReset.onLiveTextChanged("abc")
        ackAfterReset.resetBaseline("x")
        ackAfterReset.onAck(2, "abc", sessionGeneration = 1)
        assertTrue(ackAfterReset.awaitingResync)
        assertTrue(ackAfterReset.onLiveTextChanged("xy").isEmpty())
        assertEquals("x", ackAfterReset.baseline)
        ackAfterReset.trackSent(
            2, ackAfterFirst[0], sessionGeneration = 1,
            epoch = ackAfterEpoch, currentText = "xy"
        )
        assertEquals("abc", ackAfterReset.ackedBaseline)
        assertTrue(ackAfterReset.awaitingResync)
        val liveCumulative = ackAfterReset.onLiveTextChanged("xy")
        assertEquals(
            EditPayload(3, "xy"),
            (liveCumulative[0] as KeyboardMessage.Edit).payload
        )
        ackAfterReset.trackSent(
            3, liveCumulative[0], sessionGeneration = 1,
            epoch = ackAfterReset.currentEpoch()
        )
        ackAfterReset.onAck(3, "xy", sessionGeneration = 1)
        assertEquals("xy", ackAfterReset.ackedBaseline)
        assertFalse(ackAfterReset.awaitingResync)

        // The safe fresh-diff path is untouched: with no reset, the baseline
        // still ends the chain the untracked ack landed in, so the fresh edit
        // diffs from it exactly.
        val safe = KeyboardSender()
        safe.onReconnect("", sessionGeneration = 1)
        val safeEpoch = safe.currentEpoch()
        val safeFirst = safe.onLiveTextChanged("abc")
        safe.onAck(2, "abc", sessionGeneration = 1)
        assertTrue(safe.awaitingResync)
        val safeNext = safe.onLiveTextChanged("abcd")
        assertEquals(
            EditPayload(0, "d"),
            (safeNext[0] as KeyboardMessage.Edit).payload
        )
        safe.trackSent(
            3, safeNext[0], sessionGeneration = 1,
            epoch = safe.currentEpoch()
        )
        safe.onAck(3, "abcd", sessionGeneration = 1)
        assertTrue(safe.awaitingResync)
        safe.trackSent(
            2, safeFirst[0], sessionGeneration = 1,
            epoch = safeEpoch, currentText = "abcd"
        )
        assertEquals("abcd", safe.ackedBaseline)
        assertFalse(safe.awaitingResync)
    }

    @Test
    fun probeRound13InFlightResetChangedBoxLiveAndResyncBlocked() {
        // The round 12 guard only looked at hasUntrackedAck, so a changed-box
        // reset before the outcome was known still let a fresh Live edit /
        // Resync send a fragment from the declared box whenever there was no
        // untracked.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            return sender
        }

        // Generated-untracked, Live first: no ack has arrived at the reset,
        // so there is no untracked ack to guard on.
        val generatedLive = ackedAbcSender()
        val generatedEpoch = generatedLive.currentEpoch()
        val generatedNext = generatedLive.onLiveTextChanged("abcd")
        generatedLive.resetBaseline("x")
        assertTrue(generatedLive.awaitingResync)
        assertEquals("x", generatedLive.baseline)
        assertTrue(generatedLive.onLiveTextChanged("xy").isEmpty())
        assertTrue(generatedLive.resyncMessages("xy").isEmpty())
        assertEquals("x", generatedLive.baseline)
        assertTrue(generatedLive.awaitingResync)
        generatedLive.onAck(3, "xy", sessionGeneration = 1)
        assertTrue(generatedLive.onLiveTextChanged("xyz").isEmpty())
        assertTrue(generatedLive.resyncMessages("xyz").isEmpty())
        generatedLive.trackSent(
            3, generatedNext[0], sessionGeneration = 1,
            epoch = generatedEpoch, currentText = "xyz"
        )
        assertEquals("abcd", generatedLive.ackedBaseline)
        assertTrue(generatedLive.awaitingResync)
        val generatedCumulative =
            generatedLive.onLiveTextChanged("xyz")
        assertEquals(
            EditPayload(4, "xyz"),
            (generatedCumulative[0] as KeyboardMessage.Edit).payload
        )
        generatedLive.trackSent(
            4, generatedCumulative[0], sessionGeneration = 1,
            epoch = generatedLive.currentEpoch()
        )
        generatedLive.onAck(4, "xyz", sessionGeneration = 1)
        assertEquals("xyz", generatedLive.ackedBaseline)
        assertFalse(generatedLive.awaitingResync)

        // Generated-untracked, Resync first, then an early partial rejection
        // before the late track: the fold is chain base "abc" + applied "d",
        // never declared box "x" + "d".
        val generatedResync = ackedAbcSender()
        val resyncEpoch = generatedResync.currentEpoch()
        val resyncNext = generatedResync.onLiveTextChanged("abcd")
        generatedResync.resetBaseline("x")
        assertTrue(generatedResync.resyncMessages("xy").isEmpty())
        assertTrue(generatedResync.onLiveTextChanged("xy").isEmpty())
        assertTrue(generatedResync.awaitingResync)
        generatedResync.onRejected(
            3, appliedText = "d", sessionGeneration = 1
        )
        assertEquals("abcd", generatedResync.ackedBaseline)
        assertEquals("abcd", generatedResync.baseline)
        assertTrue(generatedResync.awaitingResync)
        val resyncCumulative = generatedResync.resyncMessages("xy")
        assertEquals(
            EditPayload(4, "xy"),
            (resyncCumulative[0] as KeyboardMessage.Edit).payload
        )
        generatedResync.trackSent(
            4, resyncCumulative[0], sessionGeneration = 1,
            epoch = generatedResync.currentEpoch()
        )
        generatedResync.onAck(4, "xy", sessionGeneration = 1)
        assertFalse(generatedResync.awaitingResync)
        generatedResync.trackSent(
            3, resyncNext[0], sessionGeneration = 1,
            epoch = resyncEpoch, currentText = "xy"
        )
        assertEquals("xy", generatedResync.ackedBaseline)
        assertFalse(generatedResync.awaitingResync)

        // Pre-reset orphan (tracked pending at the reset): Live and Resync
        // block until the orphan ack-confirm reveals the chain text, then
        // Resync is cumulative.
        val orphan = ackedAbcSender()
        val orphanNext = orphan.onLiveTextChanged("abcd")
        orphan.trackSent(
            3, orphanNext[0], sessionGeneration = 1,
            epoch = orphan.currentEpoch()
        )
        orphan.resetBaseline("x")
        assertTrue(orphan.awaitingResync)
        assertTrue(orphan.onLiveTextChanged("xy").isEmpty())
        assertTrue(orphan.resyncMessages("xy").isEmpty())
        assertEquals("x", orphan.baseline)
        orphan.onAck(3, "xy", sessionGeneration = 1)
        assertEquals("abcd", orphan.ackedBaseline)
        assertEquals("abcd", orphan.baseline)
        assertTrue(orphan.awaitingResync)
        val orphanCumulative = orphan.resyncMessages("xy")
        assertEquals(
            EditPayload(4, "xy"),
            (orphanCumulative[0] as KeyboardMessage.Edit).payload
        )
        orphan.trackSent(
            4, orphanCumulative[0], sessionGeneration = 1,
            epoch = orphan.currentEpoch()
        )
        orphan.onAck(4, "xy", sessionGeneration = 1)
        assertFalse(orphan.awaitingResync)

        // Pre-reset orphan partial rejection folds from the chain base; a
        // full rejection reverts the acked baseline from the declared box to
        // the chain base.
        val orphanPartial = ackedAbcSender()
        val partialNext = orphanPartial.onLiveTextChanged("abcd")
        orphanPartial.trackSent(
            3, partialNext[0], sessionGeneration = 1,
            epoch = orphanPartial.currentEpoch()
        )
        orphanPartial.resetBaseline("x")
        assertTrue(orphanPartial.resyncMessages("xy").isEmpty())
        orphanPartial.onRejected(
            3, appliedText = "d", sessionGeneration = 1
        )
        assertEquals("abcd", orphanPartial.ackedBaseline)
        assertEquals("abcd", orphanPartial.baseline)
        val partialCumulative = orphanPartial.resyncMessages("xy")
        assertEquals(
            EditPayload(4, "xy"),
            (partialCumulative[0] as KeyboardMessage.Edit).payload
        )

        val orphanFull = ackedAbcSender()
        val fullNext = orphanFull.onLiveTextChanged("abcd")
        orphanFull.trackSent(
            3, fullNext[0], sessionGeneration = 1,
            epoch = orphanFull.currentEpoch()
        )
        orphanFull.resetBaseline("x")
        assertTrue(orphanFull.onLiveTextChanged("xy").isEmpty())
        orphanFull.onRejected(3, sessionGeneration = 1)
        assertEquals("abc", orphanFull.ackedBaseline)
        assertEquals("abc", orphanFull.baseline)
        assertTrue(orphanFull.awaitingResync)
        val fullCumulative = orphanFull.resyncMessages("xy")
        assertEquals(
            EditPayload(3, "xy"),
            (fullCumulative[0] as KeyboardMessage.Edit).payload
        )

        // Send failure after an untracked ack: unregistering the failed
        // message erases the untracked-ack record, which used to lift the
        // guard and fragment from the declared box.
        val sendFailed = ackedAbcSender()
        val failedNext = sendFailed.onLiveTextChanged("abcd")
        sendFailed.resetBaseline("x")
        sendFailed.onAck(3, "xy", sessionGeneration = 1)
        assertTrue(sendFailed.onLiveTextChanged("xy").isEmpty())
        sendFailed.onSendFailed(
            sessionGeneration = 1, failedMessages = failedNext
        )
        assertEquals("abc", sendFailed.ackedBaseline)
        assertEquals("abc", sendFailed.baseline)
        assertTrue(sendFailed.awaitingResync)
        val failedCumulative = sendFailed.onLiveTextChanged("xy")
        assertEquals(
            EditPayload(3, "xy"),
            (failedCumulative[0] as KeyboardMessage.Edit).payload
        )
        sendFailed.trackSent(
            4, failedCumulative[0], sessionGeneration = 1,
            epoch = sendFailed.currentEpoch()
        )
        sendFailed.onAck(4, "xy", sessionGeneration = 1)
        assertFalse(sendFailed.awaitingResync)

        // Same erasure via the no-message-list send failure (whole generation
        // assumed failed): Resync is cumulative from the chain base, never a
        // fragment.
        val sendFailedAll = ackedAbcSender()
        sendFailedAll.onLiveTextChanged("abcd")
        sendFailedAll.resetBaseline("x")
        sendFailedAll.onAck(3, "xy", sessionGeneration = 1)
        assertTrue(sendFailedAll.resyncMessages("xy").isEmpty())
        sendFailedAll.onSendFailed(sessionGeneration = 1)
        assertEquals("abc", sendFailedAll.ackedBaseline)
        val failedAllCumulative = sendFailedAll.resyncMessages("xy")
        assertEquals(
            EditPayload(3, "xy"),
            (failedAllCumulative[0] as KeyboardMessage.Edit).payload
        )

        // Early key-only partial rejection after the reset folds no text, so
        // the guard stays armed until the late track surfaces the owed
        // remainder and reverts the declared box to the chain base.
        val keyPartial = ackedAbcSender()
        val keyEpoch = keyPartial.currentEpoch()
        val keyMessage =
            keyPartial.keyMessage("backspace", 5, currentText = "abc")
        keyPartial.resetBaseline("x")
        assertTrue(keyPartial.onLiveTextChanged("xy").isEmpty())
        keyPartial.onRejected(
            3, appliedKeys = 2, sessionGeneration = 1
        )
        assertTrue(keyPartial.onLiveTextChanged("xy").isEmpty())
        assertTrue(keyPartial.resyncMessages("xy").isEmpty())
        val owed = keyPartial.trackSent(
            3, keyMessage, sessionGeneration = 1,
            epoch = keyEpoch, currentText = "xy"
        )
        assertEquals(
            KeyPayload("backspace", 3),
            (owed[0] as KeyboardMessage.Key).payload
        )
        assertEquals("abc", keyPartial.ackedBaseline)
        assertEquals("abc", keyPartial.baseline)
        assertTrue(keyPartial.awaitingResync)
        val keyCumulative = keyPartial.onLiveTextChanged("xy")
        assertEquals(
            EditPayload(3, "xy"),
            (keyCumulative[0] as KeyboardMessage.Edit).payload
        )
        assertTrue(keyPartial.claimOwedForSend(owed[0]))
        keyPartial.trackSent(
            4, owed[0], sessionGeneration = 1,
            epoch = keyPartial.currentEpoch()
        )
        keyPartial.onAck(4, "xy", sessionGeneration = 1)
        keyPartial.trackSent(
            5, keyCumulative[0], sessionGeneration = 1,
            epoch = keyPartial.currentEpoch()
        )
        keyPartial.onAck(5, "xy", sessionGeneration = 1)
        assertEquals("xy", keyPartial.ackedBaseline)
        assertFalse(keyPartial.awaitingResync)

        // Safe reset (box unchanged from the baseline, fresh diff path open)
        // still declares the acked baseline ahead of the chain base while the
        // outcome is unknown: an early partial rejection folds from the chain
        // base.
        val safeFold = ackedAbcSender()
        val safeEpoch = safeFold.currentEpoch()
        val safeNext = safeFold.onLiveTextChanged("abcd")
        safeFold.resetBaseline("abcd")
        assertFalse(safeFold.awaitingResync)
        safeFold.onRejected(
            3, appliedText = "d", sessionGeneration = 1
        )
        assertEquals("abcd", safeFold.ackedBaseline)
        assertEquals("abcd", safeFold.baseline)
        val safeCumulative = safeFold.onLiveTextChanged("abcde")
        assertEquals(
            EditPayload(0, "e"),
            (safeCumulative[0] as KeyboardMessage.Edit).payload
        )
        safeFold.trackSent(
            3, safeNext[0], sessionGeneration = 1,
            epoch = safeEpoch, currentText = "abcde"
        )
        assertEquals("abcd", safeFold.ackedBaseline)
        safeFold.trackSent(
            4, safeCumulative[0], sessionGeneration = 1,
            epoch = safeFold.currentEpoch()
        )
        safeFold.onAck(4, "abcde", sessionGeneration = 1)
        assertEquals("abcde", safeFold.ackedBaseline)
        assertFalse(safeFold.awaitingResync)
    }

    @Test
    fun probeRound14SafeCaptureRevertChainBaseAndIdentityLeaks() {
        // Four blockers around the safe-reset capture (box at the chain end,
        // acked baseline declared ahead of the chain base, diverged flag NOT
        // armed): 1.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            return sender
        }

        // 1a. Safe reset, tracked orphan, full rejection: acked reverts to
        // the chain base, Resync sends the remainder instead of a false-clean
        // noop.
        val trackedFull = ackedAbcSender()
        val trackedNext = trackedFull.onLiveTextChanged("abcd")
        trackedFull.trackSent(
            3, trackedNext[0], sessionGeneration = 1,
            epoch = trackedFull.currentEpoch()
        )
        trackedFull.resetBaseline("abcd")
        assertFalse(trackedFull.awaitingResync)
        assertEquals("abcd", trackedFull.ackedBaseline)
        trackedFull.onRejected(3, sessionGeneration = 1)
        assertEquals("abc", trackedFull.ackedBaseline)
        assertEquals("abc", trackedFull.baseline)
        assertTrue(trackedFull.awaitingResync)
        val trackedResync = trackedFull.resyncMessages("abcd")
        assertEquals(
            EditPayload(0, "d"),
            (trackedResync[0] as KeyboardMessage.Edit).payload
        )
        trackedFull.trackSent(
            4, trackedResync[0], sessionGeneration = 1,
            epoch = trackedFull.currentEpoch()
        )
        trackedFull.onAck(4, "abcd", sessionGeneration = 1)
        assertFalse(trackedFull.awaitingResync)

        // 1b. Safe reset, early full rejection (before the late track): same
        // revert, Resync is not a noop, and the late track afterwards neither
        // duplicates nor re-arms.
        val earlyFull = ackedAbcSender()
        val earlyEpoch = earlyFull.currentEpoch()
        val earlyNext = earlyFull.onLiveTextChanged("abcd")
        earlyFull.resetBaseline("abcd")
        earlyFull.onRejected(3, sessionGeneration = 1)
        assertEquals("abc", earlyFull.ackedBaseline)
        assertEquals("abc", earlyFull.baseline)
        assertTrue(earlyFull.awaitingResync)
        val earlyResync = earlyFull.resyncMessages("abcd")
        assertEquals(
            EditPayload(0, "d"),
            (earlyResync[0] as KeyboardMessage.Edit).payload
        )
        earlyFull.trackSent(
            4, earlyResync[0], sessionGeneration = 1,
            epoch = earlyFull.currentEpoch()
        )
        earlyFull.onAck(4, "abcd", sessionGeneration = 1)
        assertFalse(earlyFull.awaitingResync)
        earlyFull.trackSent(
            3, earlyNext[0], sessionGeneration = 1,
            epoch = earlyEpoch, currentText = "abcd"
        )
        assertEquals("abcd", earlyFull.ackedBaseline)
        assertFalse(earlyFull.awaitingResync)

        // 1c. Safe reset, early full rejection, fresh Live edit instead of
        // Resync: one cumulative diff from the chain base, never the fragment
        // "e" onto "abc".
        val earlyFresh = ackedAbcSender()
        val freshEpoch = earlyFresh.currentEpoch()
        val freshNext = earlyFresh.onLiveTextChanged("abcd")
        earlyFresh.resetBaseline("abcd")
        earlyFresh.onRejected(3, sessionGeneration = 1)
        val freshCumulative = earlyFresh.onLiveTextChanged("abcde")
        assertEquals(
            EditPayload(0, "de"),
            (freshCumulative[0] as KeyboardMessage.Edit).payload
        )
        earlyFresh.trackSent(
            4, freshCumulative[0], sessionGeneration = 1,
            epoch = earlyFresh.currentEpoch()
        )
        earlyFresh.onAck(4, "abcde", sessionGeneration = 1)
        earlyFresh.trackSent(
            3, freshNext[0], sessionGeneration = 1,
            epoch = freshEpoch, currentText = "abcde"
        )
        assertEquals("abcde", earlyFresh.ackedBaseline)
        assertFalse(earlyFresh.awaitingResync)

        // 1d. Safe reset, send failure (message list and whole-generation
        // forms): revert from the capture, Resync / fresh edit cumulative.
        val sendFailed = ackedAbcSender()
        val failedNext = sendFailed.onLiveTextChanged("abcd")
        sendFailed.resetBaseline("abcd")
        sendFailed.onSendFailed(
            sessionGeneration = 1, failedMessages = failedNext
        )
        assertEquals("abc", sendFailed.ackedBaseline)
        assertEquals("abc", sendFailed.baseline)
        assertTrue(sendFailed.awaitingResync)
        val failedResync = sendFailed.resyncMessages("abcd")
        assertEquals(
            EditPayload(0, "d"),
            (failedResync[0] as KeyboardMessage.Edit).payload
        )

        val sendFailedAll = ackedAbcSender()
        sendFailedAll.onLiveTextChanged("abcd")
        sendFailedAll.resetBaseline("abcd")
        sendFailedAll.onSendFailed(sessionGeneration = 1)
        assertEquals("abc", sendFailedAll.ackedBaseline)
        val failedFresh = sendFailedAll.onLiveTextChanged("abcde")
        assertEquals(
            EditPayload(0, "de"),
            (failedFresh[0] as KeyboardMessage.Edit).payload
        )

        // 1e. Disconnect variant, tracked orphan: safe reset, disconnect +
        // reconnect declare the box clean, then the old generation's full
        // rejection still reverts to the chain base and Resync sends the
        // remainder.
        val droppedTracked = ackedAbcSender()
        val droppedNext = droppedTracked.onLiveTextChanged("abcd")
        droppedTracked.trackSent(
            3, droppedNext[0], sessionGeneration = 1,
            epoch = droppedTracked.currentEpoch()
        )
        droppedTracked.resetBaseline("abcd")
        droppedTracked.onDisconnect("abcd", sessionGeneration = 2)
        droppedTracked.onReconnect("abcd", sessionGeneration = 3)
        droppedTracked.onRejected(3, sessionGeneration = 1)
        assertEquals("abc", droppedTracked.ackedBaseline)
        assertTrue(droppedTracked.awaitingResync)
        val droppedResync = droppedTracked.resyncMessages("abcd")
        assertEquals(
            EditPayload(0, "d"),
            (droppedResync[0] as KeyboardMessage.Edit).payload
        )
        droppedTracked.trackSent(
            2, droppedResync[0], sessionGeneration = 3,
            epoch = droppedTracked.currentEpoch()
        )
        droppedTracked.onAck(2, "abcd", sessionGeneration = 3)
        assertFalse(droppedTracked.awaitingResync)

        // 1f. Disconnect variant, generated-untracked: the stale generation's
        // send failure after reconnect still reverts from the safe capture.
        val droppedGenerated = ackedAbcSender()
        val droppedGenNext =
            droppedGenerated.onLiveTextChanged("abcd")
        droppedGenerated.resetBaseline("abcd")
        droppedGenerated.onDisconnect("abcd", sessionGeneration = 2)
        droppedGenerated.onReconnect("abcd", sessionGeneration = 3)
        droppedGenerated.onSendFailed(
            sessionGeneration = 1, failedMessages = droppedGenNext
        )
        assertEquals("abc", droppedGenerated.ackedBaseline)
        assertTrue(droppedGenerated.awaitingResync)
        val droppedGenResync =
            droppedGenerated.resyncMessages("abcd")
        assertEquals(
            EditPayload(0, "d"),
            (droppedGenResync[0] as KeyboardMessage.Edit).payload
        )

        // 1g. Divergent reset, box back at the chain end, fresh edit: diffs
        // stay blocked while the outcome is unknown, the early full rejection
        // reverts to the chain base, and the fresh edit is cumulative.
        val chainEnd = ackedAbcSender()
        val chainEndNext = chainEnd.onLiveTextChanged("abcd")
        chainEnd.resetBaseline("x")
        assertTrue(chainEnd.onLiveTextChanged("xy").isEmpty())
        chainEnd.resetBaseline("abcd")
        assertTrue(chainEnd.awaitingResync)
        assertTrue(chainEnd.onLiveTextChanged("abcde").isEmpty())
        assertTrue(chainEnd.resyncMessages("abcde").isEmpty())
        chainEnd.onRejected(3, sessionGeneration = 1)
        assertEquals("abc", chainEnd.ackedBaseline)
        assertEquals("abc", chainEnd.baseline)
        val chainEndFresh = chainEnd.onLiveTextChanged("abcde")
        assertEquals(
            EditPayload(0, "de"),
            (chainEndFresh[0] as KeyboardMessage.Edit).payload
        )
        assertTrue(chainEndNext.isNotEmpty())

        // 2a. Safe reset then divergent reset: the partial fold keeps the
        // original chain base "abc" + "d", never the declared box "abcd" +
        // "d".
        val safeDivergent = ackedAbcSender()
        safeDivergent.onLiveTextChanged("abcd")
        safeDivergent.resetBaseline("abcd")
        safeDivergent.resetBaseline("x")
        safeDivergent.onRejected(
            3, appliedText = "d", sessionGeneration = 1
        )
        assertEquals("abcd", safeDivergent.ackedBaseline)
        val safeDivergentResync =
            safeDivergent.resyncMessages("xy")
        assertEquals(
            EditPayload(4, "xy"),
            (safeDivergentResync[0] as KeyboardMessage.Edit).payload
        )

        // 2b. Safe reset then clear reset (box emptied): same original chain
        // base for the partial fold.
        val safeClear = ackedAbcSender()
        safeClear.onLiveTextChanged("abcd")
        safeClear.resetBaseline("abcd")
        safeClear.resetBaseline("")
        safeClear.onRejected(
            3, appliedText = "d", sessionGeneration = 1
        )
        assertEquals("abcd", safeClear.ackedBaseline)
        val safeClearResync = safeClear.resyncMessages("")
        assertEquals(
            EditPayload(4, ""),
            (safeClearResync[0] as KeyboardMessage.Edit).payload
        )

        // 2c. Safe reset then divergent reset, tracked full rejection: the
        // revert lands on the original chain base "abc", not the overwritten
        // declared "abcd".
        val safeDivergentFull = ackedAbcSender()
        val sdfNext = safeDivergentFull.onLiveTextChanged("abcd")
        safeDivergentFull.trackSent(
            3, sdfNext[0], sessionGeneration = 1,
            epoch = safeDivergentFull.currentEpoch()
        )
        safeDivergentFull.resetBaseline("abcd")
        safeDivergentFull.resetBaseline("x")
        safeDivergentFull.onRejected(3, sessionGeneration = 1)
        assertEquals("abc", safeDivergentFull.ackedBaseline)
        val sdfResync = safeDivergentFull.resyncMessages("xy")
        assertEquals(
            EditPayload(3, "xy"),
            (sdfResync[0] as KeyboardMessage.Edit).payload
        )

        // 3a.
        val secondEdit = ackedAbcSender()
        val secondEpoch = secondEdit.currentEpoch()
        val secondFirst = secondEdit.onLiveTextChanged("abcd")
        val secondNext = secondEdit.onLiveTextChanged("abcde")
        secondEdit.resetBaseline("x")
        secondEdit.onRejected(
            3, appliedText = "d", sessionGeneration = 1
        )
        assertEquals("abcd", secondEdit.ackedBaseline)
        assertTrue(secondEdit.awaitingResync)
        assertTrue(secondEdit.onLiveTextChanged("xy").isEmpty())
        assertTrue(secondEdit.resyncMessages("xy").isEmpty())
        secondEdit.onSendFailed(
            sessionGeneration = 1, failedMessages = secondNext
        )
        assertTrue(secondEdit.onLiveTextChanged("xy").isEmpty())
        secondEdit.trackSent(
            3, secondFirst[0], sessionGeneration = 1,
            epoch = secondEpoch, currentText = "xy"
        )
        assertEquals("abcd", secondEdit.ackedBaseline)
        assertTrue(secondEdit.awaitingResync)
        val secondResync = secondEdit.resyncMessages("xy")
        assertEquals(
            EditPayload(4, "xy"),
            (secondResync[0] as KeyboardMessage.Edit).payload
        )
        secondEdit.trackSent(
            5, secondResync[0], sessionGeneration = 1,
            epoch = secondEdit.currentEpoch()
        )
        secondEdit.onAck(5, "xy", sessionGeneration = 1)
        assertFalse(secondEdit.awaitingResync)

        // 3a2.
        val secondAck = ackedAbcSender()
        val secondAckEpoch = secondAck.currentEpoch()
        val secondAckFirst = secondAck.onLiveTextChanged("abcd")
        val secondAckNext = secondAck.onLiveTextChanged("abcde")
        secondAck.resetBaseline("x")
        secondAck.onRejected(
            3, appliedText = "d", sessionGeneration = 1
        )
        assertTrue(secondAck.onLiveTextChanged("xy").isEmpty())
        assertTrue(secondAck.resyncMessages("xy").isEmpty())
        secondAck.onAck(4, "xy", sessionGeneration = 1)
        assertTrue(secondAck.onLiveTextChanged("xy").isEmpty())
        secondAck.trackSent(
            4, secondAckNext[0], sessionGeneration = 1,
            epoch = secondAckEpoch, currentText = "xy"
        )
        assertEquals("abcde", secondAck.ackedBaseline)
        assertTrue(secondAck.awaitingResync)
        secondAck.trackSent(
            3, secondAckFirst[0], sessionGeneration = 1,
            epoch = secondAckEpoch, currentText = "xy"
        )
        assertEquals("abcde", secondAck.ackedBaseline)
        val secondAckResync = secondAck.resyncMessages("xy")
        assertEquals(
            EditPayload(5, "xy"),
            (secondAckResync[0] as KeyboardMessage.Edit).payload
        )
        secondAck.trackSent(
            5, secondAckResync[0], sessionGeneration = 1,
            epoch = secondAck.currentEpoch()
        )
        secondAck.onAck(5, "xy", sessionGeneration = 1)
        assertFalse(secondAck.awaitingResync)

        // 3b. Early partial text with an early partial key also outstanding:
        // the clear must see that unknown outcome too, and stay blocked until
        // both late tracks surface/settle.
        val secondKey = ackedAbcSender()
        val secondKeyEpoch = secondKey.currentEpoch()
        val secondKeyFirst = secondKey.onLiveTextChanged("abcd")
        val secondKeyMessage =
            secondKey.keyMessage("backspace", 5, currentText = "abcd")
        secondKey.resetBaseline("x")
        secondKey.onRejected(
            4, appliedKeys = 2, sessionGeneration = 1
        )
        secondKey.onRejected(
            3, appliedText = "d", sessionGeneration = 1
        )
        assertEquals("abcd", secondKey.ackedBaseline)
        assertTrue(secondKey.onLiveTextChanged("xy").isEmpty())
        assertTrue(secondKey.resyncMessages("xy").isEmpty())
        val secondOwed = secondKey.trackSent(
            4, secondKeyMessage, sessionGeneration = 1,
            epoch = secondKeyEpoch, currentText = "xy"
        )
        assertEquals(
            KeyPayload("backspace", 3),
            (secondOwed[0] as KeyboardMessage.Key).payload
        )
        assertTrue(secondKey.onLiveTextChanged("xy").isEmpty())
        secondKey.trackSent(
            3, secondKeyFirst[0], sessionGeneration = 1,
            epoch = secondKeyEpoch, currentText = "xy"
        )
        assertEquals("abcd", secondKey.ackedBaseline)
        assertTrue(secondKey.awaitingResync)
        val secondKeyFresh = secondKey.onLiveTextChanged("xy")
        assertEquals(
            EditPayload(4, "xy"),
            (secondKeyFresh[0] as KeyboardMessage.Edit).payload
        )
        assertTrue(secondKey.claimOwedForSend(secondOwed[0]))
        secondKey.trackSent(
            5, secondOwed[0], sessionGeneration = 1,
            epoch = secondKey.currentEpoch()
        )
        secondKey.onAck(5, "xy", sessionGeneration = 1)
        secondKey.trackSent(
            6, secondKeyFresh[0], sessionGeneration = 1,
            epoch = secondKey.currentEpoch()
        )
        secondKey.onAck(6, "xy", sessionGeneration = 1)
        assertEquals("xy", secondKey.ackedBaseline)
        assertFalse(secondKey.awaitingResync)

        // 4a.
        val settled = ackedAbcSender()
        val settledEpoch = settled.currentEpoch()
        val settledNext = settled.onLiveTextChanged("abcd")
        settled.onRejected(
            3, appliedText = "d", sessionGeneration = 1
        )
        assertEquals("abcd", settled.ackedBaseline)
        assertTrue(settled.awaitingResync)
        assertTrue(settled.resyncMessages("abcd").isEmpty())
        assertFalse(settled.awaitingResync)
        settled.resetBaseline("x")
        assertFalse(settled.awaitingResync)
        assertEquals("x", settled.ackedBaseline)
        val settledFresh = settled.onLiveTextChanged("xy")
        assertEquals(
            EditPayload(0, "y"),
            (settledFresh[0] as KeyboardMessage.Edit).payload
        )
        settled.trackSent(
            3, settledNext[0], sessionGeneration = 1,
            epoch = settledEpoch, currentText = "xy"
        )
        settled.onAck(4, "xy", sessionGeneration = 1)
        assertTrue(settled.awaitingResync)
        settled.trackSent(
            4, settledFresh[0], sessionGeneration = 1,
            epoch = settled.currentEpoch(), currentText = "xy"
        )
        assertEquals("xy", settled.ackedBaseline)
        assertFalse(settled.awaitingResync)

        // 4b. Settled by a later ack confirming the box, then a divergent
        // reset: same no-deadlock fresh edit.
        val settledByAck = ackedAbcSender()
        settledByAck.onLiveTextChanged("abcd")
        settledByAck.onRejected(
            3, appliedText = "d", sessionGeneration = 1
        )
        val settledSecond = settledByAck.onLiveTextChanged("abcde")
        settledByAck.trackSent(
            4, settledSecond[0], sessionGeneration = 1,
            epoch = settledByAck.currentEpoch()
        )
        settledByAck.onAck(4, "abcde", sessionGeneration = 1)
        assertFalse(settledByAck.awaitingResync)
        settledByAck.resetBaseline("x")
        assertFalse(settledByAck.awaitingResync)
        val settledByAckFresh = settledByAck.onLiveTextChanged("xy")
        assertEquals(
            EditPayload(0, "y"),
            (settledByAckFresh[0] as KeyboardMessage.Edit).payload
        )
    }

    @Test
    fun probeRound15SettleIdentityStaleCaptureReconnectGuard() {
        // Three blockers: 1.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            return sender
        }

        // 1a.
        val wrong = ackedAbcSender()
        wrong.onLiveTextChanged("abcde")
        wrong.onRejected(
            3, appliedText = "d", sessionGeneration = 1
        )
        assertEquals("abcd", wrong.ackedBaseline)
        val wrongComposeEpoch = wrong.currentEpoch()
        val wrongCompose = wrong.composeMessages("abcd")
        assertTrue(wrong.resyncMessages("abcd").isEmpty())
        wrong.resetBaseline("x")
        assertTrue(wrong.awaitingResync)
        assertTrue(wrong.onLiveTextChanged("xy").isEmpty())
        assertTrue(wrong.resyncMessages("xy").isEmpty())
        wrong.onAck(4, "x", sessionGeneration = 1)
        assertTrue(wrong.awaitingResync)
        wrong.trackSent(
            4, wrongCompose[0], sessionGeneration = 1,
            epoch = wrongComposeEpoch, currentText = "x"
        )
        // Round 22: the compose ack under the reset capture lands
        // cumulatively (base "abcd" + resulting "abcd"), never the resulting
        // fragment alone, so Resync deletes the whole cumulative landing.
        assertEquals("abcdabcd", wrong.ackedBaseline)
        val wrongResync = wrong.resyncMessages("xy")
        assertEquals(
            EditPayload(8, "xy"),
            (wrongResync[0] as KeyboardMessage.Edit).payload
        )
        wrong.trackSent(
            5, wrongResync[0], sessionGeneration = 1,
            epoch = wrong.currentEpoch()
        )
        wrong.onAck(5, "xy", sessionGeneration = 1)
        assertFalse(wrong.awaitingResync)

        // 1b.
        val before = ackedAbcSender()
        before.onLiveTextChanged("abcde")
        val beforeCompose = before.composeMessages("abcd")
        before.onRejected(
            3, appliedText = "d", sessionGeneration = 1
        )
        assertTrue(before.resyncMessages("abcd").isEmpty())
        before.resetBaseline("x")
        assertTrue(before.onLiveTextChanged("xy").isEmpty())
        assertTrue(before.resyncMessages("xy").isEmpty())
        before.onSendFailed(
            sessionGeneration = 1,
            failedMessages = beforeCompose
        )
        assertEquals("abcd", before.ackedBaseline)
        val beforeResync = before.resyncMessages("xy")
        assertEquals(
            EditPayload(4, "xy"),
            (beforeResync[0] as KeyboardMessage.Edit).payload
        )

        // 2. Settled safe capture: compose full rejection, partial rejection
        // and send failure all keep/fold from the confirmed acked text, never
        // the stale chain base "abc".
        fun settledSafeCaptureSender(): KeyboardSender {
            val sender = ackedAbcSender()
            sender.onLiveTextChanged("abcd")
            sender.resetBaseline("abcd")
            assertFalse(sender.awaitingResync)
            sender.onRejected(
                3, appliedText = "d", sessionGeneration = 1
            )
            assertEquals("abcd", sender.ackedBaseline)
            assertTrue(sender.resyncMessages("abcd").isEmpty())
            assertFalse(sender.awaitingResync)
            return sender
        }
        val composeFull = settledSafeCaptureSender()
        val composeFullMessages =
            composeFull.composeMessages("abcd")
        composeFull.trackSent(
            4, composeFullMessages[0], sessionGeneration = 1,
            epoch = composeFull.currentEpoch()
        )
        composeFull.onRejected(4, sessionGeneration = 1)
        assertEquals("abcd", composeFull.ackedBaseline)
        assertEquals("abcd", composeFull.baseline)
        assertTrue(composeFull.awaitingResync)

        val composePartial = settledSafeCaptureSender()
        val composePartialMessages =
            composePartial.composeMessages("abcd")
        composePartial.trackSent(
            4, composePartialMessages[0],
            sessionGeneration = 1,
            epoch = composePartial.currentEpoch()
        )
        composePartial.onRejected(
            4, appliedText = "ab", sessionGeneration = 1
        )
        assertEquals("abcdab", composePartial.ackedBaseline)

        val composeFailed = settledSafeCaptureSender()
        val composeFailedMessages =
            composeFailed.composeMessages("abcd")
        composeFailed.onSendFailed(
            sessionGeneration = 1,
            failedMessages = composeFailedMessages
        )
        assertEquals("abcd", composeFailed.ackedBaseline)
        assertTrue(composeFailed.awaitingResync)

        // 2b. Arm after settle recaptures the current acked text as the chain
        // base: the next edit's full rejection reverts to "abcd", not the
        // stale "abc".
        val recapture = settledSafeCaptureSender()
        recapture.onLiveTextChanged("abcde")
        recapture.resetBaseline("x")
        assertTrue(recapture.onLiveTextChanged("xy").isEmpty())
        recapture.onRejected(4, sessionGeneration = 1)
        assertEquals("abcd", recapture.ackedBaseline)
        val recaptureResync = recapture.resyncMessages("xy")
        assertEquals(
            EditPayload(4, "xy"),
            (recaptureResync[0] as KeyboardMessage.Edit).payload
        )

        // 3a.
        val safeDrop = ackedAbcSender()
        safeDrop.onLiveTextChanged("abcd")
        safeDrop.resetBaseline("abcd")
        safeDrop.onDisconnect("xy", sessionGeneration = 2)
        safeDrop.onReconnect("xy", sessionGeneration = 3)
        assertTrue(safeDrop.awaitingResync)
        assertTrue(safeDrop.resyncMessages("xy").isEmpty())
        assertTrue(safeDrop.onLiveTextChanged("xy").isEmpty())
        safeDrop.onRejected(3, sessionGeneration = 1)
        assertEquals("abc", safeDrop.ackedBaseline)
        val safeDropResync = safeDrop.resyncMessages("xy")
        assertEquals(
            EditPayload(3, "xy"),
            (safeDropResync[0] as KeyboardMessage.Edit).payload
        )
        safeDrop.trackSent(
            2, safeDropResync[0], sessionGeneration = 3,
            epoch = safeDrop.currentEpoch()
        )
        safeDrop.onAck(2, "xy", sessionGeneration = 3)
        assertFalse(safeDrop.awaitingResync)

        // 3b. Generated-untracked without a capture, changed box: same block;
        // the ack reveal moves the acked baseline to the landed text and
        // Resync diffs exactly from it.
        val generatedDrop = ackedAbcSender()
        val generatedEpoch = generatedDrop.currentEpoch()
        val generatedNext =
            generatedDrop.onLiveTextChanged("abcd")
        generatedDrop.onDisconnect("xy", sessionGeneration = 2)
        generatedDrop.onReconnect("xy", sessionGeneration = 3)
        assertTrue(generatedDrop.awaitingResync)
        assertTrue(generatedDrop.resyncMessages("xy").isEmpty())
        assertTrue(
            generatedDrop.onLiveTextChanged("xy").isEmpty()
        )
        generatedDrop.onAck(3, "xy", sessionGeneration = 1)
        assertTrue(generatedDrop.awaitingResync)
        generatedDrop.trackSent(
            3, generatedNext[0], sessionGeneration = 1,
            epoch = generatedEpoch, currentText = "xy"
        )
        assertEquals("abcd", generatedDrop.ackedBaseline)
        val generatedResync =
            generatedDrop.resyncMessages("xy")
        assertEquals(
            EditPayload(4, "xy"),
            (generatedResync[0] as KeyboardMessage.Edit).payload
        )

        // 3c. Safe capture, changed box, partial rejection: the applied part
        // folds from the chain base and Resync diffs from the real applied
        // text.
        val partialDrop = ackedAbcSender()
        partialDrop.onLiveTextChanged("abcd")
        partialDrop.resetBaseline("abcd")
        partialDrop.onDisconnect("xy", sessionGeneration = 2)
        partialDrop.onReconnect("xy", sessionGeneration = 3)
        assertTrue(partialDrop.resyncMessages("xy").isEmpty())
        partialDrop.onRejected(
            3, appliedText = "d", sessionGeneration = 1
        )
        assertEquals("abcd", partialDrop.ackedBaseline)
        val partialResync = partialDrop.resyncMessages("xy")
        assertEquals(
            EditPayload(4, "xy"),
            (partialResync[0] as KeyboardMessage.Edit).payload
        )

        // 3d. Safe capture over a tracked orphan, changed box: the orphan
        // chain arms the guard too, and its full rejection reverts to the
        // chain base.
        val orphanDrop = ackedAbcSender()
        val orphanNext = orphanDrop.onLiveTextChanged("abcd")
        orphanDrop.trackSent(
            3, orphanNext[0], sessionGeneration = 1,
            epoch = orphanDrop.currentEpoch()
        )
        orphanDrop.resetBaseline("abcd")
        orphanDrop.onDisconnect("xy", sessionGeneration = 2)
        orphanDrop.onReconnect("xy", sessionGeneration = 3)
        assertTrue(orphanDrop.awaitingResync)
        assertTrue(orphanDrop.resyncMessages("xy").isEmpty())
        orphanDrop.onRejected(3, sessionGeneration = 1)
        assertEquals("abc", orphanDrop.ackedBaseline)
        val orphanResync = orphanDrop.resyncMessages("xy")
        assertEquals(
            EditPayload(3, "xy"),
            (orphanResync[0] as KeyboardMessage.Edit).payload
        )

        // 3e. Box still at the chain end after reconnect: no arm, Resync
        // sends the user-confirmed remainder from the real acked chain base
        // as before.
        val chainEndDrop = ackedAbcSender()
        chainEndDrop.onLiveTextChanged("abcd")
        chainEndDrop.onDisconnect("abcd", sessionGeneration = 2)
        chainEndDrop.onReconnect("abcd", sessionGeneration = 3)
        val chainEndResync =
            chainEndDrop.resyncMessages("abcd")
        assertEquals(
            EditPayload(0, "d"),
            (chainEndResync[0] as KeyboardMessage.Edit).payload
        )

        // 3f. Early full rejection before the boundary is a known outcome
        // (nothing landed, acked text real): reconnect with a changed box
        // does not arm, and Resync diffs exactly from the chain base.
        val knownDrop = ackedAbcSender()
        knownDrop.onLiveTextChanged("abcd")
        knownDrop.onRejected(3, sessionGeneration = 1)
        knownDrop.onDisconnect("xy", sessionGeneration = 2)
        knownDrop.onReconnect("xy", sessionGeneration = 3)
        val knownResync = knownDrop.resyncMessages("xy")
        assertEquals(
            EditPayload(3, "xy"),
            (knownResync[0] as KeyboardMessage.Edit).payload
        )
    }

    @Test
    fun probeRound16KeyComposeReconnectGuardSettleEpoch() {
        // Three blockers: 1. Reconnect with a changed box did not arm the
        // guard for an unknown direct key / early partial key without a safe
        // capture, so Resync diffed a fragment over the key's unknown effect.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            return sender
        }

        // 1a. Generated-untracked direct key, no safe capture, changed box:
        // Resync/Live block until the full rejection and late track surface
        // the owed keys and they ack; only then Resync diffs.
        val generatedKey = ackedAbcSender()
        val generatedKeyEpoch = generatedKey.currentEpoch()
        val generatedKeyMessage =
            generatedKey.keyMessage("backspace", 2, currentText = "abc")
        generatedKey.onDisconnect("xy", sessionGeneration = 2)
        generatedKey.onReconnect("xy", sessionGeneration = 3)
        assertTrue(generatedKey.awaitingResync)
        assertTrue(generatedKey.resyncMessages("xy").isEmpty())
        assertTrue(generatedKey.onLiveTextChanged("xy").isEmpty())
        generatedKey.onRejected(3, sessionGeneration = 1)
        assertTrue(generatedKey.resyncMessages("xy").isEmpty())
        val generatedOwed = generatedKey.trackSent(
            3, generatedKeyMessage, sessionGeneration = 1,
            epoch = generatedKeyEpoch, currentText = "xy"
        )
        assertEquals(
            KeyPayload("backspace", 2),
            (generatedOwed[0] as KeyboardMessage.Key).payload
        )
        assertTrue(generatedKey.claimOwedForSend(generatedOwed[0]))
        generatedKey.trackSent(
            2, generatedOwed[0], sessionGeneration = 3,
            epoch = generatedKey.currentEpoch()
        )
        generatedKey.onAck(2, "xy", sessionGeneration = 3)
        val generatedKeyResync = generatedKey.resyncMessages("xy")
        assertEquals(
            EditPayload(3, "xy"),
            (generatedKeyResync[0] as KeyboardMessage.Edit).payload
        )
        generatedKey.trackSent(
            3, generatedKeyResync[0], sessionGeneration = 3,
            epoch = generatedKey.currentEpoch()
        )
        generatedKey.onAck(3, "xy", sessionGeneration = 3)
        assertFalse(generatedKey.awaitingResync)

        // 1b. Tracked orphan direct key, no safe capture, changed box: same
        // block; its partial rejection re-owes the remainder and Resync waits
        // for it.
        val orphanKey = ackedAbcSender()
        val orphanKeyMessage =
            orphanKey.keyMessage("backspace", 3, currentText = "abc")
        orphanKey.trackSent(
            3, orphanKeyMessage, sessionGeneration = 1,
            epoch = orphanKey.currentEpoch()
        )
        orphanKey.onDisconnect("xy", sessionGeneration = 2)
        orphanKey.onReconnect("xy", sessionGeneration = 3)
        assertTrue(orphanKey.awaitingResync)
        assertTrue(orphanKey.resyncMessages("xy").isEmpty())
        assertTrue(orphanKey.onLiveTextChanged("xy").isEmpty())
        val orphanOwed = orphanKey.onRejected(
            3, appliedKeys = 1, sessionGeneration = 1
        )
        assertEquals(
            KeyPayload("backspace", 2),
            (orphanOwed[0] as KeyboardMessage.Key).payload
        )
        assertTrue(orphanKey.claimOwedForSend(orphanOwed[0]))
        orphanKey.trackSent(
            2, orphanOwed[0], sessionGeneration = 3,
            epoch = orphanKey.currentEpoch()
        )
        orphanKey.onAck(2, "xy", sessionGeneration = 3)
        val orphanKeyResync = orphanKey.resyncMessages("xy")
        assertEquals(
            EditPayload(3, "xy"),
            (orphanKeyResync[0] as KeyboardMessage.Edit).payload
        )

        // 1c. Early partial key, no safe capture, changed box: same block
        // until the late track surfaces the owed remainder and it acks.
        val earlyKey = ackedAbcSender()
        val earlyKeyEpoch = earlyKey.currentEpoch()
        val earlyKeyMessage =
            earlyKey.keyMessage("backspace", 5, currentText = "abc")
        earlyKey.onRejected(
            3, appliedKeys = 2, sessionGeneration = 1
        )
        earlyKey.onDisconnect("xy", sessionGeneration = 2)
        earlyKey.onReconnect("xy", sessionGeneration = 3)
        assertTrue(earlyKey.awaitingResync)
        assertTrue(earlyKey.resyncMessages("xy").isEmpty())
        assertTrue(earlyKey.onLiveTextChanged("xy").isEmpty())
        val earlyOwed = earlyKey.trackSent(
            3, earlyKeyMessage, sessionGeneration = 1,
            epoch = earlyKeyEpoch, currentText = "xy"
        )
        assertEquals(
            KeyPayload("backspace", 3),
            (earlyOwed[0] as KeyboardMessage.Key).payload
        )
        assertTrue(earlyKey.claimOwedForSend(earlyOwed[0]))
        earlyKey.trackSent(
            2, earlyOwed[0], sessionGeneration = 3,
            epoch = earlyKey.currentEpoch()
        )
        earlyKey.onAck(2, "xy", sessionGeneration = 3)
        val earlyKeyResync = earlyKey.resyncMessages("xy")
        assertEquals(
            EditPayload(3, "xy"),
            (earlyKeyResync[0] as KeyboardMessage.Edit).payload
        )

        // 2a. Generated compose insert, box == compose text: the chain end is
        // "abc" + "xy", not "xy", so the guard arms and Resync blocks until
        // the send failure resolves the outcome.
        val composeFailed = ackedAbcSender()
        val composeFailedMessages = composeFailed.composeMessages("xy")
        composeFailed.onDisconnect("xy", sessionGeneration = 2)
        composeFailed.onReconnect("xy", sessionGeneration = 3)
        assertTrue(composeFailed.awaitingResync)
        assertTrue(composeFailed.resyncMessages("xy").isEmpty())
        assertTrue(composeFailed.onLiveTextChanged("xy").isEmpty())
        composeFailed.onSendFailed(
            sessionGeneration = 1,
            failedMessages = composeFailedMessages
        )
        assertEquals("abc", composeFailed.ackedBaseline)
        val composeFailedResync = composeFailed.resyncMessages("xy")
        assertEquals(
            EditPayload(3, "xy"),
            (composeFailedResync[0] as KeyboardMessage.Edit).payload
        )

        // 2b. Generated compose insert, ack races the late track: blocked
        // until the reveal.
        val composeAcked = ackedAbcSender()
        val composeAckedEpoch = composeAcked.currentEpoch()
        val composeAckedMessages = composeAcked.composeMessages("xy")
        composeAcked.onDisconnect("xy", sessionGeneration = 2)
        composeAcked.onReconnect("xy", sessionGeneration = 3)
        assertTrue(composeAcked.resyncMessages("xy").isEmpty())
        composeAcked.onAck(3, "xy", sessionGeneration = 1)
        assertTrue(composeAcked.resyncMessages("xy").isEmpty())
        composeAcked.trackSent(
            3, composeAckedMessages[0], sessionGeneration = 1,
            epoch = composeAckedEpoch, currentText = "xy"
        )
        assertEquals("abcxy", composeAcked.ackedBaseline)
        assertTrue(composeAcked.awaitingResync)
        val composeAckedResync =
            composeAcked.resyncMessages("xy")
        assertEquals(
            EditPayload(5, "xy"),
            (composeAckedResync[0] as KeyboardMessage.Edit).payload
        )
        composeAcked.trackSent(
            2, composeAckedResync[0], sessionGeneration = 3,
            epoch = composeAcked.currentEpoch()
        )
        composeAcked.onAck(2, "xy", sessionGeneration = 3)
        assertFalse(composeAcked.awaitingResync)

        // 2c. Generated compose insert, partial rejection: the applied part
        // folds from the base PC text and Resync diffs from the real applied
        // state.
        val composePartial = ackedAbcSender()
        val composePartialEpoch = composePartial.currentEpoch()
        val composePartialMessages =
            composePartial.composeMessages("xy")
        composePartial.onDisconnect("xy", sessionGeneration = 2)
        composePartial.onReconnect("xy", sessionGeneration = 3)
        assertTrue(composePartial.resyncMessages("xy").isEmpty())
        composePartial.onRejected(
            3, appliedText = "x", sessionGeneration = 1
        )
        assertEquals("abcx", composePartial.ackedBaseline)
        val composePartialResync =
            composePartial.resyncMessages("xy")
        assertEquals(
            EditPayload(4, "xy"),
            (composePartialResync[0] as KeyboardMessage.Edit).payload
        )
        composePartial.trackSent(
            2, composePartialResync[0], sessionGeneration = 3,
            epoch = composePartial.currentEpoch()
        )
        composePartial.onAck(2, "xy", sessionGeneration = 3)
        composePartial.trackSent(
            3, composePartialMessages[0], sessionGeneration = 1,
            epoch = composePartialEpoch, currentText = "xy"
        )
        assertEquals("xy", composePartial.ackedBaseline)
        assertFalse(composePartial.awaitingResync)

        // 2d. Tracked compose orphan, box == compose text: same arm; its full
        // rejection resolves it and Resync then diffs from the acked base.
        val composeOrphan = ackedAbcSender()
        val composeOrphanMessages =
            composeOrphan.composeMessages("xy")
        composeOrphan.trackSent(
            3, composeOrphanMessages[0], sessionGeneration = 1,
            epoch = composeOrphan.currentEpoch()
        )
        composeOrphan.onDisconnect("xy", sessionGeneration = 2)
        composeOrphan.onReconnect("xy", sessionGeneration = 3)
        assertTrue(composeOrphan.awaitingResync)
        assertTrue(composeOrphan.resyncMessages("xy").isEmpty())
        assertTrue(composeOrphan.onLiveTextChanged("xy").isEmpty())
        composeOrphan.onRejected(3, sessionGeneration = 1)
        assertEquals("abc", composeOrphan.ackedBaseline)
        val composeOrphanResync =
            composeOrphan.resyncMessages("xy")
        assertEquals(
            EditPayload(3, "xy"),
            (composeOrphanResync[0] as KeyboardMessage.Edit).payload
        )

        // 2e. Box at the true compose chain end (base + compose text): no
        // arm, Resync sends the user-confirmed remainder as at any chain end.
        val composeChainEnd = ackedAbcSender()
        composeChainEnd.composeMessages("xy")
        composeChainEnd.onDisconnect("abcxy", sessionGeneration = 2)
        composeChainEnd.onReconnect("abcxy", sessionGeneration = 3)
        val composeChainEndResync =
            composeChainEnd.resyncMessages("abcxy")
        assertEquals(
            EditPayload(0, "xy"),
            (composeChainEndResync[0] as KeyboardMessage.Edit).payload
        )

        // 3a.
        val settled = ackedAbcSender()
        val settledEpoch = settled.currentEpoch()
        val settledNext = settled.onLiveTextChanged("abcd")
        settled.resetBaseline("x")
        settled.onRejected(
            3, appliedText = "d", sessionGeneration = 1
        )
        assertEquals("abcd", settled.ackedBaseline)
        assertTrue(settled.resyncMessages("abcd").isEmpty())
        assertFalse(settled.awaitingResync)
        settled.resetBaseline("x")
        assertFalse(settled.awaitingResync)
        settled.trackSent(
            3, settledNext[0], sessionGeneration = 1,
            epoch = settledEpoch, currentText = "x"
        )
        assertEquals("x", settled.ackedBaseline)
        assertFalse(settled.awaitingResync)
        val settledFresh = settled.onLiveTextChanged("xy")
        assertEquals(
            EditPayload(0, "y"),
            (settledFresh[0] as KeyboardMessage.Edit).payload
        )
        settled.trackSent(
            4, settledFresh[0], sessionGeneration = 1,
            epoch = settled.currentEpoch()
        )
        settled.onAck(4, "xy", sessionGeneration = 1)
        assertFalse(settled.awaitingResync)

        // 3b. Settled at reconnect (box == folded acked text): same epoch-
        // mismatch late track stays resolved and the next edit is cumulative.
        val settledDrop = ackedAbcSender()
        val settledDropEpoch = settledDrop.currentEpoch()
        val settledDropNext = settledDrop.onLiveTextChanged("abcd")
        settledDrop.resetBaseline("x")
        settledDrop.onRejected(
            3, appliedText = "d", sessionGeneration = 1
        )
        assertEquals("abcd", settledDrop.ackedBaseline)
        settledDrop.onDisconnect("abcd", sessionGeneration = 2)
        settledDrop.onReconnect("abcd", sessionGeneration = 3)
        assertFalse(settledDrop.awaitingResync)
        settledDrop.trackSent(
            3, settledDropNext[0], sessionGeneration = 1,
            epoch = settledDropEpoch, currentText = "abcd"
        )
        assertEquals("abcd", settledDrop.ackedBaseline)
        assertFalse(settledDrop.awaitingResync)
        val settledDropFresh =
            settledDrop.onLiveTextChanged("abcde")
        assertEquals(
            EditPayload(0, "e"),
            (settledDropFresh[0] as KeyboardMessage.Edit).payload
        )
    }

    @Test
    fun probeRound17ComposeResetOwedOrderingGeneratedReconnect() {
        // Three blockers: 1. resetBaseline took a tracked compose orphan's
        // resulting text (the compose text alone) as the chain end.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            return sender
        }

        // 1a. Tracked compose orphan, reset box == compose text: the chain
        // end is "abc" + "xy", so the reset is divergent, diffs block, and
        // the full rejection reverts to the base for a cumulative Resync.
        val composeReset = ackedAbcSender()
        val composeResetMessages = composeReset.composeMessages("xy")
        composeReset.trackSent(
            3, composeResetMessages[0], sessionGeneration = 1,
            epoch = composeReset.currentEpoch()
        )
        composeReset.resetBaseline("xy")
        assertTrue(composeReset.awaitingResync)
        assertTrue(composeReset.resyncMessages("xy").isEmpty())
        assertTrue(composeReset.onLiveTextChanged("xy").isEmpty())
        composeReset.onRejected(3, sessionGeneration = 1)
        assertEquals("abc", composeReset.ackedBaseline)
        val composeResetResync = composeReset.resyncMessages("xy")
        assertEquals(
            EditPayload(3, "xy"),
            (composeResetResync[0] as KeyboardMessage.Edit).payload
        )
        composeReset.trackSent(
            4, composeResetResync[0], sessionGeneration = 1,
            epoch = composeReset.currentEpoch()
        )
        composeReset.onAck(4, "xy", sessionGeneration = 1)
        assertFalse(composeReset.awaitingResync)

        // 1b. Tracked compose orphan, reset box at the true chain end (base +
        // compose text): safe reset, and the full rejection still reverts to
        // the base.
        val composeChainEnd = ackedAbcSender()
        val composeChainEndMessages =
            composeChainEnd.composeMessages("xy")
        composeChainEnd.trackSent(
            3, composeChainEndMessages[0], sessionGeneration = 1,
            epoch = composeChainEnd.currentEpoch()
        )
        composeChainEnd.resetBaseline("abcxy")
        assertFalse(composeChainEnd.awaitingResync)
        assertEquals("abcxy", composeChainEnd.ackedBaseline)
        composeChainEnd.onRejected(3, sessionGeneration = 1)
        assertEquals("abc", composeChainEnd.ackedBaseline)
        assertTrue(composeChainEnd.awaitingResync)
        val composeChainEndResync =
            composeChainEnd.resyncMessages("abcxy")
        assertEquals(
            EditPayload(0, "xy"),
            (composeChainEndResync[0] as KeyboardMessage.Edit).payload
        )

        // 1c. Tracked compose orphan, reset box == baseline == compose text:
        // the baseline is not the chain end ("xy" + "xy"), so the guard arms
        // anyway and a changed-box diff waits for the outcome.
        val composeAtBaseline = ackedAbcSender()
        composeAtBaseline.resetBaseline("xy")
        val composeAtBaselineMessages =
            composeAtBaseline.composeMessages("xy")
        composeAtBaseline.trackSent(
            3, composeAtBaselineMessages[0], sessionGeneration = 1,
            epoch = composeAtBaseline.currentEpoch()
        )
        composeAtBaseline.resetBaseline("xy")
        assertTrue(composeAtBaseline.awaitingResync)
        assertTrue(composeAtBaseline.onLiveTextChanged("xyz").isEmpty())
        assertTrue(composeAtBaseline.resyncMessages("xyz").isEmpty())
        composeAtBaseline.onRejected(3, sessionGeneration = 1)
        assertEquals("xy", composeAtBaseline.ackedBaseline)
        val composeAtBaselineResync =
            composeAtBaseline.resyncMessages("xyz")
        assertEquals(
            EditPayload(0, "z"),
            (composeAtBaselineResync[0] as KeyboardMessage.Edit).payload
        )

        // 2a. Early partial key rejection: Live, Resync and Compose diffs all
        // wait until the late track surfaces the owed remainder; the diff
        // after it is in wire order behind the owed copy.
        val earlyPartial = ackedAbcSender()
        val earlyPartialEpoch = earlyPartial.currentEpoch()
        val earlyPartialKey = earlyPartial.keyMessage(
            "backspace", 5, currentText = "abc"
        )
        earlyPartial.onRejected(
            3, appliedKeys = 2, sessionGeneration = 1
        )
        assertTrue(earlyPartial.awaitingResync)
        assertTrue(earlyPartial.onLiveTextChanged("abcd").isEmpty())
        assertTrue(earlyPartial.resyncMessages("abcd").isEmpty())
        assertTrue(earlyPartial.composeMessages("xy").isEmpty())
        assertTrue(earlyPartial.awaitingResync)
        val earlyPartialOwed = earlyPartial.trackSent(
            3, earlyPartialKey, sessionGeneration = 1,
            epoch = earlyPartialEpoch, currentText = "abcd"
        )
        assertEquals(
            KeyPayload("backspace", 3),
            (earlyPartialOwed[0] as KeyboardMessage.Key).payload
        )
        val earlyPartialResync = earlyPartial.resyncMessages("abcd")
        assertEquals(
            EditPayload(0, "d"),
            (earlyPartialResync[0] as KeyboardMessage.Edit).payload
        )
        assertTrue(earlyPartial.awaitingResync)
        assertTrue(earlyPartial.claimOwedForSend(earlyPartialOwed[0]))
        earlyPartial.trackSent(
            4, earlyPartialOwed[0], sessionGeneration = 1,
            epoch = earlyPartial.currentEpoch()
        )
        earlyPartial.onAck(4, "abcd", sessionGeneration = 1)
        assertTrue(earlyPartial.awaitingResync)
        earlyPartial.trackSent(
            5, earlyPartialResync[0], sessionGeneration = 1,
            epoch = earlyPartial.currentEpoch()
        )
        earlyPartial.onAck(5, "abcd", sessionGeneration = 1)
        assertFalse(earlyPartial.awaitingResync)

        // 2b. Early full key rejection: the whole count is owed, awaiting
        // arms at receipt, diffs wait for the late track, and Compose goes
        // out only after the owed keys settle.
        val earlyFull = ackedAbcSender()
        val earlyFullEpoch = earlyFull.currentEpoch()
        val earlyFullKey = earlyFull.keyMessage(
            "backspace", 3, currentText = "abc"
        )
        earlyFull.onRejected(3, sessionGeneration = 1)
        assertTrue(earlyFull.awaitingResync)
        assertTrue(earlyFull.needsReclaim)
        assertTrue(earlyFull.onLiveTextChanged("abcd").isEmpty())
        assertTrue(earlyFull.resyncMessages("abcd").isEmpty())
        assertTrue(earlyFull.composeMessages("xy").isEmpty())
        val earlyFullOwed = earlyFull.trackSent(
            3, earlyFullKey, sessionGeneration = 1,
            epoch = earlyFullEpoch, currentText = "abc"
        )
        assertEquals(
            KeyPayload("backspace", 3),
            (earlyFullOwed[0] as KeyboardMessage.Key).payload
        )
        assertTrue(earlyFull.claimOwedForSend(earlyFullOwed[0]))
        earlyFull.trackSent(
            4, earlyFullOwed[0], sessionGeneration = 1,
            epoch = earlyFull.currentEpoch()
        )
        earlyFull.onAck(4, "abc", sessionGeneration = 1)
        assertFalse(earlyFull.awaitingResync)
        val earlyFullCompose = earlyFull.composeMessages("xy")
        assertEquals(
            TextInsertPayload("xy"),
            (earlyFullCompose[0] as KeyboardMessage.Insert).payload
        )

        // 2c/2d. An owed debt that has not surfaced for this session
        // (deferred while the screen was closed): Compose waits, Live and
        // Resync surface the owed keys ahead of their diff in the same batch.
        fun owedSender(): KeyboardSender {
            val sender = ackedAbcSender()
            val key = sender.keyMessage(
                "backspace", 5, currentText = "abc"
            )
            sender.trackSent(
                3, key, sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            val owed = sender.onRejected(
                3, appliedKeys = 2, sessionGeneration = 1
            )
            assertEquals(
                KeyPayload("backspace", 3),
                (owed[0] as KeyboardMessage.Key).payload
            )
            sender.deferOwedKeys()
            return sender
        }
        val owedCompose = owedSender()
        assertTrue(owedCompose.composeMessages("xy").isEmpty())
        assertTrue(owedCompose.awaitingResync)
        val owedLive = owedCompose.onLiveTextChanged("abcd")
        assertEquals(
            KeyPayload("backspace", 3),
            (owedLive[0] as KeyboardMessage.Key).payload
        )
        assertEquals(
            EditPayload(0, "d"),
            (owedLive[1] as KeyboardMessage.Edit).payload
        )
        assertTrue(owedCompose.claimOwedForSend(owedLive[0]))
        owedCompose.trackSent(
            4, owedLive[0], sessionGeneration = 1,
            epoch = owedCompose.currentEpoch()
        )
        owedCompose.onAck(4, "abcd", sessionGeneration = 1)
        assertTrue(owedCompose.awaitingResync)
        owedCompose.trackSent(
            5, owedLive[1], sessionGeneration = 1,
            epoch = owedCompose.currentEpoch()
        )
        owedCompose.onAck(5, "abcd", sessionGeneration = 1)
        assertFalse(owedCompose.awaitingResync)

        val owedResyncSender = owedSender()
        val owedResync = owedResyncSender.resyncMessages("abcd")
        assertEquals(
            KeyPayload("backspace", 3),
            (owedResync[0] as KeyboardMessage.Key).payload
        )
        assertEquals(
            EditPayload(0, "d"),
            (owedResync[1] as KeyboardMessage.Edit).payload
        )

        // 3a.
        val generatedText = ackedAbcSender()
        val generatedTextEpoch = generatedText.currentEpoch()
        val generatedTextNext = generatedText.onLiveTextChanged("abcd")
        generatedText.onDisconnect("abc", sessionGeneration = 2)
        assertTrue(generatedText.awaitingResync)
        generatedText.onReconnect("abc", sessionGeneration = 3)
        assertTrue(generatedText.awaitingResync)
        assertTrue(generatedText.resyncMessages("abc").isEmpty())
        assertTrue(generatedText.awaitingResync)
        assertTrue(generatedText.onLiveTextChanged("abcd").isEmpty())
        generatedText.onRejected(3, sessionGeneration = 1)
        assertTrue(generatedText.awaitingResync)
        generatedText.trackSent(
            3, generatedTextNext[0], sessionGeneration = 1,
            epoch = generatedTextEpoch, currentText = "abc"
        )
        assertEquals("abc", generatedText.ackedBaseline)
        assertTrue(generatedText.resyncMessages("abc").isEmpty())
        assertFalse(generatedText.awaitingResync)
        val generatedTextFresh = generatedText.onLiveTextChanged("abcd")
        assertEquals(
            EditPayload(0, "d"),
            (generatedTextFresh[0] as KeyboardMessage.Edit).payload
        )

        // 3b. Generated direct key unknown, box == acked: same hold on
        // Live/Resync/Compose until the full rejection and late track surface
        // the owed keys and they ack.
        val generatedKey = ackedAbcSender()
        val generatedKeyEpoch = generatedKey.currentEpoch()
        val generatedKeyMessage = generatedKey.keyMessage(
            "backspace", 2, currentText = "abc"
        )
        generatedKey.onDisconnect("abc", sessionGeneration = 2)
        generatedKey.onReconnect("abc", sessionGeneration = 3)
        assertTrue(generatedKey.awaitingResync)
        assertTrue(generatedKey.onLiveTextChanged("abcd").isEmpty())
        assertTrue(generatedKey.resyncMessages("abcd").isEmpty())
        assertTrue(generatedKey.composeMessages("xy").isEmpty())
        generatedKey.onRejected(3, sessionGeneration = 1)
        assertTrue(generatedKey.awaitingResync)
        val generatedKeyOwed = generatedKey.trackSent(
            3, generatedKeyMessage, sessionGeneration = 1,
            epoch = generatedKeyEpoch, currentText = "abc"
        )
        assertEquals(
            KeyPayload("backspace", 2),
            (generatedKeyOwed[0] as KeyboardMessage.Key).payload
        )
        assertTrue(generatedKey.claimOwedForSend(generatedKeyOwed[0]))
        generatedKey.trackSent(
            2, generatedKeyOwed[0], sessionGeneration = 3,
            epoch = generatedKey.currentEpoch()
        )
        generatedKey.onAck(2, "abc", sessionGeneration = 3)
        assertFalse(generatedKey.awaitingResync)
        val generatedKeyFresh = generatedKey.onLiveTextChanged("abcd")
        assertEquals(
            EditPayload(0, "d"),
            (generatedKeyFresh[0] as KeyboardMessage.Edit).payload
        )

        // 3c. Generated compose insert unknown, box == acked: awaiting holds
        // until the send failure resolves it, then a noop Resync clears
        // clean.
        val generatedCompose = ackedAbcSender()
        val generatedComposeMessages =
            generatedCompose.composeMessages("xy")
        generatedCompose.onDisconnect("abc", sessionGeneration = 2)
        generatedCompose.onReconnect("abc", sessionGeneration = 3)
        assertTrue(generatedCompose.awaitingResync)
        assertTrue(generatedCompose.resyncMessages("abc").isEmpty())
        assertTrue(generatedCompose.awaitingResync)
        generatedCompose.onSendFailed(
            sessionGeneration = 1,
            failedMessages = generatedComposeMessages
        )
        assertEquals("abc", generatedCompose.ackedBaseline)
        assertTrue(generatedCompose.resyncMessages("abc").isEmpty())
        assertFalse(generatedCompose.awaitingResync)
        val generatedComposeFresh =
            generatedCompose.onLiveTextChanged("abcd")
        assertEquals(
            EditPayload(0, "d"),
            (generatedComposeFresh[0] as KeyboardMessage.Edit).payload
        )

        // 3d. Generated text unknown, box == acked, ack races the late track:
        // the reveal moves the acked baseline to the landed text and Resync
        // diffs exactly back to the box.
        val generatedAcked = ackedAbcSender()
        val generatedAckedEpoch = generatedAcked.currentEpoch()
        val generatedAckedNext = generatedAcked.onLiveTextChanged("abcd")
        generatedAcked.onDisconnect("abc", sessionGeneration = 2)
        generatedAcked.onReconnect("abc", sessionGeneration = 3)
        assertTrue(generatedAcked.awaitingResync)
        generatedAcked.onAck(3, "abc", sessionGeneration = 1)
        assertTrue(generatedAcked.awaitingResync)
        assertTrue(generatedAcked.resyncMessages("abc").isEmpty())
        generatedAcked.trackSent(
            3, generatedAckedNext[0], sessionGeneration = 1,
            epoch = generatedAckedEpoch, currentText = "abc"
        )
        assertEquals("abcd", generatedAcked.ackedBaseline)
        assertTrue(generatedAcked.awaitingResync)
        val generatedAckedResync = generatedAcked.resyncMessages("abc")
        assertEquals(
            EditPayload(1, ""),
            (generatedAckedResync[0] as KeyboardMessage.Edit).payload
        )
        generatedAcked.trackSent(
            2, generatedAckedResync[0], sessionGeneration = 3,
            epoch = generatedAcked.currentEpoch()
        )
        generatedAcked.onAck(2, "abc", sessionGeneration = 3)
        assertFalse(generatedAcked.awaitingResync)
    }

    @Test
    fun probeRound18ComposeResetOwedSendMomentEarlyFullText() {
        // Three blockers: 1. A compose reset whose box equalled any one
        // (intermediate) chain end did not arm the diverged-reset guard, even
        // with another unknown outcome outstanding, and declared false-clean.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }

        // 1a. Chunked compose: first chunk tracked, second still generated-
        // untracked, reset box at the intermediate chain end (base + first
        // chunk).
        val composeChunks = ackedAbcSender()
        val chunkText = "x".repeat(2000)
        val composeChunkMessages =
            composeChunks.composeMessages(chunkText + "y")
        assertEquals(2, composeChunkMessages.size)
        composeChunks.trackSent(
            3, composeChunkMessages[0], sessionGeneration = 1,
            epoch = composeChunks.currentEpoch()
        )
        val intermediateBox = "abc" + chunkText
        composeChunks.resetBaseline(intermediateBox)
        assertTrue(composeChunks.awaitingResync)
        assertTrue(
            composeChunks.onLiveTextChanged(intermediateBox + "z")
                .isEmpty()
        )
        assertTrue(
            composeChunks.resyncMessages(intermediateBox + "z")
                .isEmpty()
        )
        assertTrue(composeChunks.composeMessages("xy").isEmpty())
        composeChunks.onSendFailed(
            sessionGeneration = 1,
            failedMessages = listOf(composeChunkMessages[1])
        )
        // One unknown outcome resolved, one remains: the guard stays.
        assertTrue(composeChunks.awaitingResync)
        assertTrue(
            composeChunks.resyncMessages(intermediateBox).isEmpty()
        )
        composeChunks.onRejected(3, sessionGeneration = 1)
        assertEquals("abc", composeChunks.ackedBaseline)
        val composeChunksResync =
            composeChunks.resyncMessages(intermediateBox)
        assertEquals(
            EditPayload(0, chunkText),
            (composeChunksResync[0] as KeyboardMessage.Edit).payload
        )
        composeChunks.trackSent(
            4, composeChunksResync[0], sessionGeneration = 1,
            epoch = composeChunks.currentEpoch()
        )
        composeChunks.onAck(4, intermediateBox, sessionGeneration = 1)
        assertFalse(composeChunks.awaitingResync)

        // 1b. Mirror: reset box at the tracked orphan chain end, but a
        // generated compose insert is still unknown with a different chain
        // end.
        val mirror = ackedAbcSender()
        val mirrorLive = mirror.onLiveTextChanged("abcd")
        mirror.trackSent(
            3, mirrorLive[0], sessionGeneration = 1,
            epoch = mirror.currentEpoch()
        )
        val mirrorCompose = mirror.composeMessages("xy")
        mirror.resetBaseline("abcd")
        assertTrue(mirror.awaitingResync)
        assertTrue(mirror.onLiveTextChanged("abcde").isEmpty())
        assertTrue(mirror.resyncMessages("abcde").isEmpty())
        mirror.onSendFailed(
            sessionGeneration = 1, failedMessages = mirrorCompose
        )
        assertTrue(mirror.awaitingResync)
        assertTrue(mirror.resyncMessages("abcd").isEmpty())
        mirror.onRejected(3, sessionGeneration = 1)
        assertEquals("abc", mirror.ackedBaseline)
        val mirrorResync = mirror.resyncMessages("abcd")
        assertEquals(
            EditPayload(0, "d"),
            (mirrorResync[0] as KeyboardMessage.Edit).payload
        )

        // 2.
        fun owedBatchSender():
            Pair<KeyboardSender, List<KeyboardMessage>> {
            val sender = ackedAbcSender()
            val key = sender.keyMessage(
                "backspace", 5, currentText = "abc"
            )
            sender.trackSent(
                3, key, sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            val owed = sender.onRejected(
                3, appliedKeys = 2, sessionGeneration = 1
            )
            assertEquals(
                KeyPayload("backspace", 3),
                (owed[0] as KeyboardMessage.Key).payload
            )
            return sender to owed
        }

        // 2a. Queued Live diff.
        val (owedLive, owedLiveBatch) = owedBatchSender()
        val queuedLiveDiff = owedLive.onLiveTextChanged("abcd")
        assertEquals(1, queuedLiveDiff.size)
        assertEquals(
            EditPayload(0, "d"),
            (queuedLiveDiff[0] as KeyboardMessage.Edit).payload
        )
        owedLive.onSendFailed(
            sessionGeneration = 1, failedMessages = owedLiveBatch
        )
        assertTrue(owedLive.needsReclaim)
        val owedBeforeLive =
            owedLive.owedCopiesBeforeSend(queuedLiveDiff[0])
        assertEquals(1, owedBeforeLive!!.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (owedBeforeLive[0] as KeyboardMessage.Key).payload
        )
        assertTrue(owedLive.claimOwedForSend(owedBeforeLive[0]))
        owedLive.trackSent(
            4, owedBeforeLive[0], sessionGeneration = 1,
            epoch = owedLive.currentEpoch()
        )
        owedLive.onAck(4, "abcd", sessionGeneration = 1)
        assertTrue(
            owedLive.owedCopiesBeforeSend(queuedLiveDiff[0])!!
                .isEmpty()
        )
        // The failed batch's stale copy can never claim now.
        assertFalse(owedLive.claimOwedForSend(owedLiveBatch[0]))
        assertTrue(owedLive.claimOwedForSend(queuedLiveDiff[0]))
        owedLive.trackSent(
            5, queuedLiveDiff[0], sessionGeneration = 1,
            epoch = owedLive.currentEpoch()
        )
        owedLive.onAck(5, "abcd", sessionGeneration = 1)
        assertFalse(owedLive.awaitingResync)

        // 2b. Queued Compose insert.
        val (owedCompose, owedComposeBatch) = owedBatchSender()
        val queuedCompose = owedCompose.composeMessages("xy")
        assertEquals(1, queuedCompose.size)
        owedCompose.onSendFailed(
            sessionGeneration = 1, failedMessages = owedComposeBatch
        )
        val owedBeforeCompose =
            owedCompose.owedCopiesBeforeSend(queuedCompose[0])
        assertEquals(
            KeyPayload("backspace", 3),
            (owedBeforeCompose!![0] as KeyboardMessage.Key).payload
        )
        assertTrue(owedCompose.claimOwedForSend(owedBeforeCompose[0]))
        owedCompose.trackSent(
            4, owedBeforeCompose[0], sessionGeneration = 1,
            epoch = owedCompose.currentEpoch()
        )
        owedCompose.onAck(4, "xy", sessionGeneration = 1)
        assertTrue(owedCompose.claimOwedForSend(queuedCompose[0]))
        owedCompose.trackSent(
            5, queuedCompose[0], sessionGeneration = 1,
            epoch = owedCompose.currentEpoch()
        )
        owedCompose.onAck(5, "xy", sessionGeneration = 1)
        assertFalse(owedCompose.awaitingResync)

        // 2c. Queued Resync diff, and a queued fresh direct key: both
        // revalidate the owed debt ahead of them.
        val (owedResync, owedResyncBatch) = owedBatchSender()
        val queuedResync = owedResync.resyncMessages("abcd")
        assertEquals(1, queuedResync.size)
        owedResync.onSendFailed(
            sessionGeneration = 1, failedMessages = owedResyncBatch
        )
        assertEquals(
            KeyPayload("backspace", 3),
            (owedResync.owedCopiesBeforeSend(queuedResync[0])!![0]
                as KeyboardMessage.Key).payload
        )
        val (owedKey, owedKeyBatch) = owedBatchSender()
        val queuedKey = owedKey.keyMessage(
            "enter", 1, currentText = "abc"
        )
        owedKey.onSendFailed(
            sessionGeneration = 1, failedMessages = owedKeyBatch
        )
        assertEquals(
            KeyPayload("backspace", 3),
            (owedKey.owedCopiesBeforeSend(queuedKey)!![0]
                as KeyboardMessage.Key).payload
        )

        // 2d. Owed copy surfaced into a batch queued behind the diff (no
        // failure): revalidation still puts a fresh owed copy ahead of the
        // diff, and the behind-batch copy then cannot claim.
        val (owedBehind, owedBehindBatch) = owedBatchSender()
        val diffAhead = owedBehind.onLiveTextChanged("abcd")
        val owedAheadOfDiff =
            owedBehind.owedCopiesBeforeSend(diffAhead[0])
        assertEquals(
            KeyPayload("backspace", 3),
            (owedAheadOfDiff!![0] as KeyboardMessage.Key).payload
        )
        assertTrue(owedBehind.claimOwedForSend(owedAheadOfDiff[0]))
        owedBehind.trackSent(
            4, owedAheadOfDiff[0], sessionGeneration = 1,
            epoch = owedBehind.currentEpoch()
        )
        owedBehind.onAck(4, "abcd", sessionGeneration = 1)
        assertFalse(owedBehind.claimOwedForSend(owedBehindBatch[0]))

        // 2e.
        val earlyOwed = ackedAbcSender()
        val earlyOwedEpoch = earlyOwed.currentEpoch()
        val queuedEarlyDiff = earlyOwed.onLiveTextChanged("abcd")
        val earlyOwedKey = earlyOwed.keyMessage(
            "backspace", 5, currentText = "abcd"
        )
        earlyOwed.onRejected(
            4, appliedKeys = 2, sessionGeneration = 1
        )
        assertNull(earlyOwed.owedCopiesBeforeSend(queuedEarlyDiff[0]))
        earlyOwed.onSendFailed(
            sessionGeneration = 1, failedMessages = queuedEarlyDiff
        )
        val earlyOwedSurfaced = earlyOwed.trackSent(
            4, earlyOwedKey, sessionGeneration = 1,
            epoch = earlyOwedEpoch, currentText = "abcd"
        )
        assertEquals(
            KeyPayload("backspace", 3),
            (earlyOwedSurfaced[0] as KeyboardMessage.Key).payload
        )
        val earlyOwedResync = earlyOwed.resyncMessages("abcd")
        assertEquals(
            EditPayload(0, "d"),
            (earlyOwedResync[0] as KeyboardMessage.Edit).payload
        )
        val owedBeforeResync =
            earlyOwed.owedCopiesBeforeSend(earlyOwedResync[0])
        assertEquals(
            KeyPayload("backspace", 3),
            (owedBeforeResync!![0] as KeyboardMessage.Key).payload
        )
        assertTrue(earlyOwed.claimOwedForSend(owedBeforeResync[0]))
        earlyOwed.trackSent(
            5, owedBeforeResync[0], sessionGeneration = 1,
            epoch = earlyOwed.currentEpoch()
        )
        earlyOwed.onAck(5, "abcd", sessionGeneration = 1)
        assertFalse(
            earlyOwed.claimOwedForSend(earlyOwedSurfaced[0])
        )
        earlyOwed.trackSent(
            6, earlyOwedResync[0], sessionGeneration = 1,
            epoch = earlyOwed.currentEpoch()
        )
        earlyOwed.onAck(6, "abcd", sessionGeneration = 1)
        assertFalse(earlyOwed.awaitingResync)

        // 3a.
        val earlyFullText = ackedAbcSender()
        val earlyFullTextEpoch = earlyFullText.currentEpoch()
        val earlyFullTextNext =
            earlyFullText.onLiveTextChanged("abcd")
        earlyFullText.onRejected(3, sessionGeneration = 1)
        assertTrue(earlyFullText.awaitingResync)
        assertTrue(earlyFullText.needsReclaim)
        assertTrue(earlyFullText.onLiveTextChanged("abcde").isEmpty())
        assertTrue(earlyFullText.resyncMessages("abcde").isEmpty())
        assertTrue(earlyFullText.composeMessages("xy").isEmpty())
        earlyFullText.trackSent(
            3, earlyFullTextNext[0], sessionGeneration = 1,
            epoch = earlyFullTextEpoch, currentText = "abcde"
        )
        assertEquals("abc", earlyFullText.ackedBaseline)
        assertTrue(earlyFullText.awaitingResync)
        val earlyFullTextResync =
            earlyFullText.resyncMessages("abcde")
        assertEquals(
            EditPayload(0, "de"),
            (earlyFullTextResync[0] as KeyboardMessage.Edit).payload
        )
        earlyFullText.trackSent(
            4, earlyFullTextResync[0], sessionGeneration = 1,
            epoch = earlyFullText.currentEpoch()
        )
        earlyFullText.onAck(4, "abcde", sessionGeneration = 1)
        assertFalse(earlyFullText.awaitingResync)

        // 3b. Early full compose rejection: same receipt state, the box text
        // is kept, and Compose goes out again only after the late track.
        val earlyFullCompose = ackedAbcSender()
        val earlyFullComposeEpoch = earlyFullCompose.currentEpoch()
        val earlyFullComposeMessages =
            earlyFullCompose.composeMessages("xy")
        earlyFullCompose.onRejected(3, sessionGeneration = 1)
        assertTrue(earlyFullCompose.awaitingResync)
        assertTrue(earlyFullCompose.needsReclaim)
        assertTrue(earlyFullCompose.composeMessages("xy").isEmpty())
        assertTrue(earlyFullCompose.resyncMessages("xy").isEmpty())
        earlyFullCompose.trackSent(
            3, earlyFullComposeMessages[0], sessionGeneration = 1,
            epoch = earlyFullComposeEpoch, currentText = "xy"
        )
        assertEquals("abc", earlyFullCompose.ackedBaseline)
        val earlyFullComposeAgain =
            earlyFullCompose.composeMessages("xy")
        assertEquals(
            TextInsertPayload("xy"),
            (earlyFullComposeAgain[0] as KeyboardMessage.Insert)
                .payload
        )

        // 3c.
        val bogus = ackedAbcSender()
        bogus.onRejected(9, sessionGeneration = 1)
        assertTrue(bogus.awaitingResync)
        assertTrue(bogus.needsReclaim)
        assertTrue(bogus.onLiveTextChanged("abcd").isEmpty())
        assertTrue(bogus.resyncMessages("abcd").isEmpty())
        assertTrue(bogus.composeMessages("xy").isEmpty())
        bogus.onSendFailed(sessionGeneration = 1)
        val bogusNext = bogus.onLiveTextChanged("abcd")
        assertEquals(
            EditPayload(0, "d"),
            (bogusNext[0] as KeyboardMessage.Edit).payload
        )
    }

    @Test
    fun probeRound19IndependentChainsOwedSendMomentEarlyFullWholeGen() {
        // Two blockers + API deadlock: 1.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }

        // 1a. Two compose batches inserting onto the same base are
        // independent chains: a reset box at the second batch's end must not
        // declare clean over the first batch's unknown outcome.
        val twoCompose = ackedAbcSender()
        val firstCompose = twoCompose.composeMessages("xy")
        val secondCompose = twoCompose.composeMessages("zz")
        twoCompose.resetBaseline("abczz")
        assertTrue(twoCompose.awaitingResync)
        assertTrue(twoCompose.onLiveTextChanged("abczzq").isEmpty())
        assertTrue(twoCompose.resyncMessages("abczzq").isEmpty())
        assertTrue(twoCompose.composeMessages("q").isEmpty())
        twoCompose.onSendFailed(
            sessionGeneration = 1, failedMessages = secondCompose
        )
        // One chain resolved, the other still unknown: the guard stays.
        assertTrue(twoCompose.awaitingResync)
        assertTrue(twoCompose.resyncMessages("abczz").isEmpty())
        twoCompose.onSendFailed(
            sessionGeneration = 1, failedMessages = firstCompose
        )
        assertEquals("abc", twoCompose.ackedBaseline)
        val twoComposeResync = twoCompose.resyncMessages("abczz")
        assertEquals(
            EditPayload(0, "zz"),
            (twoComposeResync[0] as KeyboardMessage.Edit).payload
        )
        twoCompose.trackSent(
            3, twoComposeResync[0], sessionGeneration = 1,
            epoch = twoCompose.currentEpoch()
        )
        twoCompose.onAck(3, "abczz", sessionGeneration = 1)
        assertFalse(twoCompose.awaitingResync)

        // 1b. Tracked independent chains: a Live chain and a compose chain
        // both pending at the reset.
        val trackedChains = ackedAbcSender()
        val trackedLive = trackedChains.onLiveTextChanged("abcd")
        trackedChains.trackSent(
            3, trackedLive[0], sessionGeneration = 1,
            epoch = trackedChains.currentEpoch()
        )
        val trackedCompose = trackedChains.composeMessages("xy")
        trackedChains.trackSent(
            4, trackedCompose[0], sessionGeneration = 1,
            epoch = trackedChains.currentEpoch()
        )
        trackedChains.resetBaseline("abcxy")
        assertTrue(trackedChains.awaitingResync)
        assertTrue(
            trackedChains.onLiveTextChanged("abcxyz").isEmpty()
        )
        assertTrue(trackedChains.resyncMessages("abcxyz").isEmpty())
        trackedChains.onRejected(4, sessionGeneration = 1)
        assertEquals("abc", trackedChains.ackedBaseline)
        // The Live chain is still unknown: guard stays.
        assertTrue(trackedChains.awaitingResync)
        assertTrue(trackedChains.resyncMessages("abcxy").isEmpty())
        trackedChains.onRejected(3, sessionGeneration = 1)
        assertEquals("abc", trackedChains.ackedBaseline)
        val trackedResync = trackedChains.resyncMessages("abcxy")
        assertEquals(
            EditPayload(0, "xy"),
            (trackedResync[0] as KeyboardMessage.Edit).payload
        )
        trackedChains.trackSent(
            5, trackedResync[0], sessionGeneration = 1,
            epoch = trackedChains.currentEpoch()
        )
        trackedChains.onAck(5, "abcxy", sessionGeneration = 1)
        assertFalse(trackedChains.awaitingResync)

        // 1c. A generated Live chain and a generated Resync chain beside it
        // are independent: a reset box at the Resync end must not hide the
        // Live end (newest-generated-only collapse).
        val liveResync = ackedAbcSender()
        val liveChain = liveResync.onLiveTextChanged("abcd")
        val resyncChain = liveResync.resyncMessages("abcxy")
        assertEquals(
            EditPayload(0, "xy"),
            (resyncChain[0] as KeyboardMessage.Edit).payload
        )
        liveResync.resetBaseline("abcxy")
        assertTrue(liveResync.awaitingResync)
        assertTrue(liveResync.onLiveTextChanged("abcxyz").isEmpty())
        assertTrue(liveResync.resyncMessages("abcxyz").isEmpty())
        liveResync.onSendFailed(
            sessionGeneration = 1, failedMessages = resyncChain
        )
        assertTrue(liveResync.awaitingResync)
        assertTrue(liveResync.resyncMessages("abcxy").isEmpty())
        liveResync.onSendFailed(
            sessionGeneration = 1, failedMessages = liveChain
        )
        assertEquals("abc", liveResync.ackedBaseline)
        val liveResyncAgain = liveResync.resyncMessages("abcxy")
        assertEquals(
            EditPayload(0, "xy"),
            (liveResyncAgain[0] as KeyboardMessage.Edit).payload
        )

        // 1d. Same-chain chunks still collapse: a chunked compose batch reset
        // at its final chain end is a safe reset, and the fresh Live diff
        // path stays open.
        val chunkedCompose = ackedAbcSender()
        val chunkText = "x".repeat(2000)
        val chunkedMessages =
            chunkedCompose.composeMessages(chunkText + "y")
        assertEquals(2, chunkedMessages.size)
        val chunkedBox = "abc" + chunkText + "y"
        chunkedCompose.resetBaseline(chunkedBox)
        assertFalse(chunkedCompose.awaitingResync)
        val chunkedNext =
            chunkedCompose.onLiveTextChanged(chunkedBox + "z")
        assertEquals(
            EditPayload(0, "z"),
            (chunkedNext[0] as KeyboardMessage.Edit).payload
        )

        // 2.
        fun owedSender(): KeyboardSender {
            val sender = ackedAbcSender()
            val key = sender.keyMessage(
                "backspace", 5, currentText = "abc"
            )
            sender.trackSent(
                3, key, sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            val owed = sender.onRejected(
                3, appliedKeys = 2, sessionGeneration = 1
            )
            assertEquals(
                KeyPayload("backspace", 3),
                (owed[0] as KeyboardMessage.Key).payload
            )
            return sender
        }
        val owedClaimed = owedSender()
        val queuedDiff = owedClaimed.onLiveTextChanged("abcd")
        val owedFirst = owedClaimed.owedCopiesBeforeSend(queuedDiff[0])
        assertEquals(1, owedFirst!!.size)
        assertTrue(owedClaimed.claimOwedForSend(owedFirst[0]))
        // Claimed copy's send fails; unreleased, nothing would surface ahead
        // of the diff any more.
        assertTrue(
            owedClaimed.owedCopiesBeforeSend(queuedDiff[0])!!
                .isEmpty()
        )
        owedClaimed.releaseOwedClaim(owedFirst[0])
        val owedResurfaced =
            owedClaimed.owedCopiesBeforeSend(queuedDiff[0])
        assertEquals(1, owedResurfaced!!.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (owedResurfaced[0] as KeyboardMessage.Key).payload
        )
        assertTrue(owedClaimed.claimOwedForSend(owedResurfaced[0]))
        // The failed copy can never claim the debt now.
        assertFalse(owedClaimed.claimOwedForSend(owedFirst[0]))
        owedClaimed.trackSent(
            4, owedResurfaced[0], sessionGeneration = 1,
            epoch = owedClaimed.currentEpoch()
        )
        owedClaimed.onAck(4, "abcd", sessionGeneration = 1)
        assertTrue(
            owedClaimed.owedCopiesBeforeSend(queuedDiff[0])!!
                .isEmpty()
        )
        assertTrue(owedClaimed.claimOwedForSend(queuedDiff[0]))
        owedClaimed.trackSent(
            5, queuedDiff[0], sessionGeneration = 1,
            epoch = owedClaimed.currentEpoch()
        )
        owedClaimed.onAck(5, "abcd", sessionGeneration = 1)
        assertFalse(owedClaimed.awaitingResync)

        // 2b. The claim send itself failing before the owed copy is claim-
        // checked releases the unclaimed copy the same way: the debt surfaces
        // again.
        val owedUnclaimed = owedSender()
        val queuedCompose = owedUnclaimed.composeMessages("xy")
        val owedBeforeCompose =
            owedUnclaimed.owedCopiesBeforeSend(queuedCompose[0])
        assertEquals(1, owedBeforeCompose!!.size)
        owedUnclaimed.releaseOwedClaim(owedBeforeCompose[0])
        val owedAgain =
            owedUnclaimed.owedCopiesBeforeSend(queuedCompose[0])
        assertEquals(
            KeyPayload("backspace", 3),
            (owedAgain!![0] as KeyboardMessage.Key).payload
        )
        assertTrue(owedUnclaimed.claimOwedForSend(owedAgain[0]))
        owedUnclaimed.trackSent(
            4, owedAgain[0], sessionGeneration = 1,
            epoch = owedUnclaimed.currentEpoch()
        )
        owedUnclaimed.onAck(4, "xy", sessionGeneration = 1)
        assertTrue(owedUnclaimed.claimOwedForSend(queuedCompose[0]))
        owedUnclaimed.trackSent(
            5, queuedCompose[0], sessionGeneration = 1,
            epoch = owedUnclaimed.currentEpoch()
        )
        owedUnclaimed.onAck(5, "xy", sessionGeneration = 1)
        assertFalse(owedUnclaimed.awaitingResync)

        // 3a.
        val earlyWholeGen = ackedAbcSender()
        earlyWholeGen.onLiveTextChanged("abcd")
        earlyWholeGen.onRejected(3, sessionGeneration = 1)
        assertTrue(earlyWholeGen.awaitingResync)
        assertTrue(earlyWholeGen.resyncMessages("abcde").isEmpty())
        earlyWholeGen.onSendFailed(sessionGeneration = 1)
        assertTrue(earlyWholeGen.awaitingResync)
        assertTrue(earlyWholeGen.needsReclaim)
        val earlyWholeGenResync =
            earlyWholeGen.resyncMessages("abcde")
        assertEquals(
            EditPayload(0, "de"),
            (earlyWholeGenResync[0] as KeyboardMessage.Edit).payload
        )
        earlyWholeGen.trackSent(
            4, earlyWholeGenResync[0], sessionGeneration = 1,
            epoch = earlyWholeGen.currentEpoch()
        )
        earlyWholeGen.onAck(4, "abcde", sessionGeneration = 1)
        assertFalse(earlyWholeGen.awaitingResync)

        // 3b. Early full compose rejection, whole-generation failure with no
        // generation argument: Compose goes out again instead of staying
        // blocked.
        val earlyComposeWholeGen = ackedAbcSender()
        earlyComposeWholeGen.composeMessages("xy")
        earlyComposeWholeGen.onRejected(3, sessionGeneration = 1)
        assertTrue(earlyComposeWholeGen.composeMessages("xy").isEmpty())
        earlyComposeWholeGen.onSendFailed()
        val earlyComposeAgain =
            earlyComposeWholeGen.composeMessages("xy")
        assertEquals(
            TextInsertPayload("xy"),
            (earlyComposeAgain[0] as KeyboardMessage.Insert).payload
        )
        earlyComposeWholeGen.trackSent(
            4, earlyComposeAgain[0], sessionGeneration = 1,
            epoch = earlyComposeWholeGen.currentEpoch()
        )
        earlyComposeWholeGen.onAck(4, "xy", sessionGeneration = 1)
        assertFalse(earlyComposeWholeGen.awaitingResync)
    }

    @Test
    fun probeRound20SameEndChainsEarlyKeySendFailure() {
        // Two blockers: 1.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }

        // 1a. Two compose batches inserting the same text onto the same base:
        // both chains end at the box, and the reset must still guard.
        val twoCompose = ackedAbcSender()
        val firstCompose = twoCompose.composeMessages("xy")
        val secondCompose = twoCompose.composeMessages("xy")
        twoCompose.resetBaseline("abcxy")
        assertTrue(twoCompose.awaitingResync)
        assertTrue(twoCompose.onLiveTextChanged("abcxyz").isEmpty())
        assertTrue(twoCompose.resyncMessages("abcxyz").isEmpty())
        assertTrue(twoCompose.composeMessages("q").isEmpty())
        twoCompose.onSendFailed(
            sessionGeneration = 1, failedMessages = secondCompose
        )
        // One chain resolved, the other still unknown.
        assertTrue(twoCompose.awaitingResync)
        assertTrue(twoCompose.resyncMessages("abcxy").isEmpty())
        twoCompose.onSendFailed(
            sessionGeneration = 1, failedMessages = firstCompose
        )
        assertEquals("abc", twoCompose.ackedBaseline)
        val twoComposeResync = twoCompose.resyncMessages("abcxy")
        assertEquals(
            EditPayload(0, "xy"),
            (twoComposeResync[0] as KeyboardMessage.Edit).payload
        )
        twoCompose.trackSent(
            3, twoComposeResync[0], sessionGeneration = 1,
            epoch = twoCompose.currentEpoch()
        )
        twoCompose.onAck(3, "abcxy", sessionGeneration = 1)
        assertFalse(twoCompose.awaitingResync)

        // 1b. A generated Live chain ending at the tap box: the Resync
        // declaration beside it would duplicate the fragment, so the tap
        // blocks (round 45) instead of creating a second same-end chain.
        val liveResync = ackedAbcSender()
        val liveChain = liveResync.onLiveTextChanged("abcd")
        assertTrue(liveResync.resyncMessages("abcd").isEmpty())
        assertTrue(liveResync.awaitingResync)
        assertEquals("abcd", liveResync.baseline)
        assertTrue(liveResync.resyncMessages("abcde").isEmpty())
        liveResync.onSendFailed(
            sessionGeneration = 1, failedMessages = liveChain
        )
        assertEquals("abc", liveResync.ackedBaseline)
        val liveResyncAgain = liveResync.resyncMessages("abcd")
        assertEquals(
            EditPayload(0, "d"),
            (liveResyncAgain[0] as KeyboardMessage.Edit).payload
        )
        liveResync.trackSent(
            3, liveResyncAgain[0], sessionGeneration = 1,
            epoch = liveResync.currentEpoch()
        )
        liveResync.onAck(3, "abcd", sessionGeneration = 1)
        assertFalse(liveResync.awaitingResync)

        // 1c. Same-chain Live diffs still collapse to one chain: a reset at
        // its end is safe and the fresh diff path stays open.
        val sameChain = ackedAbcSender()
        sameChain.onLiveTextChanged("abcd")
        sameChain.onLiveTextChanged("abcde")
        sameChain.resetBaseline("abcde")
        assertFalse(sameChain.awaitingResync)
        val sameChainNext = sameChain.onLiveTextChanged("abcdef")
        assertEquals(
            EditPayload(0, "f"),
            (sameChainNext[0] as KeyboardMessage.Edit).payload
        )

        // 2a.
        val earlyPartial = ackedAbcSender()
        val earlyPartialKey = earlyPartial.keyMessage(
            "backspace", 5, currentText = "abc"
        )
        earlyPartial.onRejected(
            3, appliedKeys = 2, sessionGeneration = 1
        )
        assertTrue(earlyPartial.awaitingResync)
        assertTrue(earlyPartial.resyncMessages("abcd").isEmpty())
        assertTrue(earlyPartial.composeMessages("xy").isEmpty())
        earlyPartial.onSendFailed(
            sessionGeneration = 1,
            failedMessages = listOf(earlyPartialKey)
        )
        assertTrue(earlyPartial.awaitingResync)
        assertTrue(earlyPartial.needsReclaim)
        assertTrue(
            earlyPartial.trackSent(
                3, earlyPartialKey, sessionGeneration = 1,
                epoch = earlyPartial.currentEpoch(),
                currentText = "abcd"
            ).isEmpty()
        )
        val earlyPartialResync =
            earlyPartial.resyncMessages("abcd")
        assertEquals(2, earlyPartialResync.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (earlyPartialResync[0] as KeyboardMessage.Key).payload
        )
        assertEquals(
            EditPayload(0, "d"),
            (earlyPartialResync[1] as KeyboardMessage.Edit).payload
        )
        assertTrue(
            earlyPartial.claimOwedForSend(earlyPartialResync[0])
        )
        earlyPartial.trackSent(
            4, earlyPartialResync[0], sessionGeneration = 1,
            epoch = earlyPartial.currentEpoch()
        )
        earlyPartial.onAck(4, "abcd", sessionGeneration = 1)
        assertTrue(earlyPartial.awaitingResync)
        assertTrue(
            earlyPartial.claimOwedForSend(earlyPartialResync[1])
        )
        earlyPartial.trackSent(
            5, earlyPartialResync[1], sessionGeneration = 1,
            epoch = earlyPartial.currentEpoch()
        )
        earlyPartial.onAck(5, "abcd", sessionGeneration = 1)
        assertFalse(earlyPartial.awaitingResync)

        // 2b. Early full key rejection, then the whole-generation send
        // failure: the whole count is owed ahead of the next Live diff.
        val earlyFullWholeGen = ackedAbcSender()
        earlyFullWholeGen.keyMessage(
            "backspace", 3, currentText = "abc"
        )
        earlyFullWholeGen.onRejected(3, sessionGeneration = 1)
        assertTrue(earlyFullWholeGen.awaitingResync)
        assertTrue(earlyFullWholeGen.resyncMessages("abcd").isEmpty())
        assertTrue(
            earlyFullWholeGen.onLiveTextChanged("abcd").isEmpty()
        )
        earlyFullWholeGen.onSendFailed(sessionGeneration = 1)
        assertTrue(earlyFullWholeGen.awaitingResync)
        assertTrue(earlyFullWholeGen.needsReclaim)
        val earlyFullLive =
            earlyFullWholeGen.onLiveTextChanged("abcd")
        assertEquals(2, earlyFullLive.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (earlyFullLive[0] as KeyboardMessage.Key).payload
        )
        assertEquals(
            EditPayload(0, "d"),
            (earlyFullLive[1] as KeyboardMessage.Edit).payload
        )
        assertTrue(
            earlyFullWholeGen.claimOwedForSend(earlyFullLive[0])
        )
        earlyFullWholeGen.trackSent(
            4, earlyFullLive[0], sessionGeneration = 1,
            epoch = earlyFullWholeGen.currentEpoch()
        )
        earlyFullWholeGen.onAck(4, "abcd", sessionGeneration = 1)
        assertTrue(earlyFullWholeGen.awaitingResync)
        earlyFullWholeGen.trackSent(
            5, earlyFullLive[1], sessionGeneration = 1,
            epoch = earlyFullWholeGen.currentEpoch()
        )
        earlyFullWholeGen.onAck(5, "abcd", sessionGeneration = 1)
        assertFalse(earlyFullWholeGen.awaitingResync)

        // 2c. Early full key rejection, identity-form failure: Compose waits
        // only until the owed debt surfaces, then goes out behind it.
        val earlyFullCompose = ackedAbcSender()
        val earlyFullKey = earlyFullCompose.keyMessage(
            "tab", 2, currentText = "abc"
        )
        earlyFullCompose.onRejected(3, sessionGeneration = 1)
        assertTrue(earlyFullCompose.composeMessages("xy").isEmpty())
        earlyFullCompose.onSendFailed(
            sessionGeneration = 1,
            failedMessages = listOf(earlyFullKey)
        )
        assertTrue(earlyFullCompose.composeMessages("xy").isEmpty())
        val earlyFullOwed = earlyFullCompose.drainOwedKeys()
        assertEquals(
            KeyPayload("tab", 2),
            (earlyFullOwed[0] as KeyboardMessage.Key).payload
        )
        val earlyFullInsert = earlyFullCompose.composeMessages("xy")
        assertEquals(
            TextInsertPayload("xy"),
            (earlyFullInsert[0] as KeyboardMessage.Insert).payload
        )
        assertTrue(
            earlyFullCompose.claimOwedForSend(earlyFullOwed[0])
        )
        earlyFullCompose.trackSent(
            4, earlyFullOwed[0], sessionGeneration = 1,
            epoch = earlyFullCompose.currentEpoch()
        )
        earlyFullCompose.onAck(4, "abc", sessionGeneration = 1)
        earlyFullCompose.trackSent(
            5, earlyFullInsert[0], sessionGeneration = 1,
            epoch = earlyFullCompose.currentEpoch()
        )
        earlyFullCompose.onAck(5, "xy", sessionGeneration = 1)
        assertFalse(earlyFullCompose.awaitingResync)

        // 2d. Early partial key rejection with no captured identity
        // (accumulator key, never registered): the identity-form failure of
        // that key sizes the owed remainder from it.
        val earlyUnregistered = ackedAbcSender()
        val accumulator = DirectKeyAccumulator()
        repeat(3) { accumulator.add("backspace") }
        val accumulatorMessages = accumulator.drain("abc")
        earlyUnregistered.onRejected(
            3, appliedKeys = 1, sessionGeneration = 1
        )
        assertTrue(earlyUnregistered.resyncMessages("abcd").isEmpty())
        earlyUnregistered.onSendFailed(
            sessionGeneration = 1,
            failedMessages = accumulatorMessages
        )
        val earlyUnregisteredResync =
            earlyUnregistered.resyncMessages("abcd")
        assertEquals(2, earlyUnregisteredResync.size)
        assertEquals(
            KeyPayload("backspace", 2),
            (earlyUnregisteredResync[0] as KeyboardMessage.Key)
                .payload
        )
        assertEquals(
            EditPayload(0, "d"),
            (earlyUnregisteredResync[1] as KeyboardMessage.Edit)
                .payload
        )

        // 2e. The same unregistered partial record under a whole-generation
        // failure (no generation argument): removed unsized, diffs unblock,
        // and no owed debt is invented.
        val earlyUnregisteredWholeGen = ackedAbcSender()
        earlyUnregisteredWholeGen.onRejected(
            3, appliedKeys = 1, sessionGeneration = 1
        )
        assertTrue(
            earlyUnregisteredWholeGen.resyncMessages("abcd")
                .isEmpty()
        )
        earlyUnregisteredWholeGen.onSendFailed()
        val earlyUnregisteredWholeGenResync =
            earlyUnregisteredWholeGen.resyncMessages("abcd")
        assertEquals(1, earlyUnregisteredWholeGenResync.size)
        assertEquals(
            EditPayload(0, "d"),
            (earlyUnregisteredWholeGenResync[0]
                as KeyboardMessage.Edit).payload
        )
    }
    @Test
    fun probeRound21PruneSameEndAckEarlyFullKey() {
        // Three blockers: 1. pruneComposeIdentities built equality sets, so
        // identical compose inserts deduped to one arbitrary representative
        // and prune could drop the live identity's base/chain while its
        // resolved twin.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }

        // 1.
        repeat(40) {
            val prune = ackedAbcSender()
            val firstInsert = prune.composeMessages("xy")
            val live = prune.onLiveTextChanged("xyz")
            prune.trackSent(
                3, live[0], sessionGeneration = 1,
                epoch = prune.currentEpoch()
            )
            prune.onAck(3, "xyz", sessionGeneration = 1)
            val secondInsert = prune.composeMessages("xy")
            prune.trackSent(
                4, firstInsert[0], sessionGeneration = 1,
                epoch = prune.currentEpoch()
            )
            prune.trackSent(
                5, secondInsert[0], sessionGeneration = 1,
                epoch = prune.currentEpoch()
            )
            val trigger = prune.composeMessages("q")
            prune.onSendFailed(
                sessionGeneration = 1, failedMessages = trigger
            )
            prune.onRejected(4, sessionGeneration = 1)
            prune.resetBaseline("xyzxy")
            assertFalse(prune.awaitingResync)
            val pruneNext = prune.onLiveTextChanged("xyzxyz")
            assertEquals(
                EditPayload(0, "z"),
                (pruneNext[0] as KeyboardMessage.Edit).payload
            )
        }

        // 2a.
        val composeAckFail = ackedAbcSender()
        val composeAckFailEpoch = composeAckFail.currentEpoch()
        val composeFirst = composeAckFail.composeMessages("xy")
        val composeSecond = composeAckFail.composeMessages("xy")
        composeAckFail.resetBaseline("abcxy")
        assertTrue(composeAckFail.awaitingResync)
        composeAckFail.trackSent(
            3, composeFirst[0], sessionGeneration = 1,
            epoch = composeAckFailEpoch
        )
        composeAckFail.onAck(3, "abcxy", sessionGeneration = 1)
        assertEquals("abcxy", composeAckFail.ackedBaseline)
        assertTrue(composeAckFail.awaitingResync)
        assertTrue(
            composeAckFail.onLiveTextChanged("abcxyz").isEmpty()
        )
        assertTrue(
            composeAckFail.resyncMessages("abcxyz").isEmpty()
        )
        composeAckFail.onSendFailed(
            sessionGeneration = 1, failedMessages = composeSecond
        )
        assertEquals("abcxy", composeAckFail.ackedBaseline)
        assertTrue(
            composeAckFail.resyncMessages("abcxy").isEmpty()
        )
        assertFalse(composeAckFail.awaitingResync)

        // 2b. Both compose batches ack: the landing is cumulative, and Resync
        // deletes the extra copy.
        val composeBothAck = ackedAbcSender()
        val composeBothEpoch = composeBothAck.currentEpoch()
        val composeBothFirst = composeBothAck.composeMessages("xy")
        val composeBothSecond = composeBothAck.composeMessages("xy")
        composeBothAck.resetBaseline("abcxy")
        composeBothAck.trackSent(
            3, composeBothFirst[0], sessionGeneration = 1,
            epoch = composeBothEpoch
        )
        composeBothAck.onAck(3, "abcxy", sessionGeneration = 1)
        assertTrue(composeBothAck.awaitingResync)
        composeBothAck.trackSent(
            4, composeBothSecond[0], sessionGeneration = 1,
            epoch = composeBothEpoch
        )
        composeBothAck.onAck(4, "abcxy", sessionGeneration = 1)
        assertEquals("abcxyxy", composeBothAck.ackedBaseline)
        assertTrue(composeBothAck.awaitingResync)
        val composeBothResync =
            composeBothAck.resyncMessages("abcxy")
        assertEquals(
            EditPayload(2, ""),
            (composeBothResync[0] as KeyboardMessage.Edit).payload
        )
        composeBothAck.trackSent(
            5, composeBothResync[0], sessionGeneration = 1,
            epoch = composeBothAck.currentEpoch()
        )
        composeBothAck.onAck(5, "abcxy", sessionGeneration = 1)
        assertFalse(composeBothAck.awaitingResync)

        // 2c. Tracked orphan siblings, one ack covering both seqs: both
        // landings count, not only the last entry's resulting text.
        val orphanBoth = ackedAbcSender()
        val orphanFirst = orphanBoth.composeMessages("xy")
        val orphanSecond = orphanBoth.composeMessages("xy")
        orphanBoth.trackSent(
            3, orphanFirst[0], sessionGeneration = 1,
            epoch = orphanBoth.currentEpoch()
        )
        orphanBoth.trackSent(
            4, orphanSecond[0], sessionGeneration = 1,
            epoch = orphanBoth.currentEpoch()
        )
        orphanBoth.resetBaseline("abcxy")
        assertTrue(orphanBoth.awaitingResync)
        orphanBoth.onAck(3, "abcxy", sessionGeneration = 1)
        assertEquals("abcxy", orphanBoth.ackedBaseline)
        assertTrue(orphanBoth.awaitingResync)
        orphanBoth.onRejected(4, sessionGeneration = 1)
        assertEquals("abcxy", orphanBoth.ackedBaseline)
        assertTrue(orphanBoth.resyncMessages("abcxy").isEmpty())
        assertFalse(orphanBoth.awaitingResync)

        val orphanCovered = ackedAbcSender()
        val coveredFirst = orphanCovered.composeMessages("xy")
        val coveredSecond = orphanCovered.composeMessages("xy")
        orphanCovered.trackSent(
            3, coveredFirst[0], sessionGeneration = 1,
            epoch = orphanCovered.currentEpoch()
        )
        orphanCovered.trackSent(
            4, coveredSecond[0], sessionGeneration = 1,
            epoch = orphanCovered.currentEpoch()
        )
        orphanCovered.resetBaseline("abcxy")
        orphanCovered.onAck(4, "abcxy", sessionGeneration = 1)
        assertEquals("abcxyxy", orphanCovered.ackedBaseline)
        assertTrue(orphanCovered.awaitingResync)

        // 2d. Live chain ending at the tap box: the Resync tap beside the
        // generated fragment blocks instead of creating a duplicate same-end
        // chain (round 45); the Live ack settles exact and no second copy
        // lands.
        val liveResyncAck = ackedAbcSender()
        val liveResyncEpoch = liveResyncAck.currentEpoch()
        val liveChain = liveResyncAck.onLiveTextChanged("abcd")
        assertTrue(
            liveResyncAck.resyncMessages("abcd").isEmpty()
        )
        assertTrue(liveResyncAck.awaitingResync)
        liveResyncAck.trackSent(
            3, liveChain[0], sessionGeneration = 1,
            epoch = liveResyncEpoch
        )
        liveResyncAck.onAck(3, "abcd", sessionGeneration = 1)
        assertEquals("abcd", liveResyncAck.ackedBaseline)
        assertFalse(liveResyncAck.awaitingResync)
        assertTrue(
            liveResyncAck.resyncMessages("abcd").isEmpty()
        )
        assertFalse(liveResyncAck.awaitingResync)

        // 2e. The ack races the late track of one sibling: the reveal lands
        // base + resulting and the guard keeps awaiting over the other
        // sibling.
        val racedAck = ackedAbcSender()
        val racedEpoch = racedAck.currentEpoch()
        val racedFirst = racedAck.composeMessages("xy")
        val racedSecond = racedAck.composeMessages("xy")
        racedAck.resetBaseline("abcxy")
        racedAck.onAck(3, "abcxy", sessionGeneration = 1)
        assertTrue(racedAck.awaitingResync)
        racedAck.trackSent(
            3, racedFirst[0], sessionGeneration = 1,
            epoch = racedEpoch, currentText = "abcxy"
        )
        assertEquals("abcxy", racedAck.ackedBaseline)
        assertTrue(racedAck.awaitingResync)
        assertTrue(racedAck.resyncMessages("abcxy").isEmpty())
        racedAck.onSendFailed(
            sessionGeneration = 1, failedMessages = racedSecond
        )
        assertEquals("abcxy", racedAck.ackedBaseline)
        assertTrue(racedAck.resyncMessages("abcxy").isEmpty())
        assertFalse(racedAck.awaitingResync)

        // 2f. A sibling partly applying after the first ack folds onto the
        // confirmed landing, not its recorded pre-ack base.
        val partialSibling = ackedAbcSender()
        val partialFirst = partialSibling.composeMessages("xy")
        val partialSecond = partialSibling.composeMessages("xy")
        partialSibling.trackSent(
            3, partialFirst[0], sessionGeneration = 1,
            epoch = partialSibling.currentEpoch()
        )
        partialSibling.trackSent(
            4, partialSecond[0], sessionGeneration = 1,
            epoch = partialSibling.currentEpoch()
        )
        partialSibling.resetBaseline("abcxy")
        partialSibling.onAck(3, "abcxy", sessionGeneration = 1)
        assertTrue(partialSibling.awaitingResync)
        partialSibling.onRejected(
            4, appliedText = "x", sessionGeneration = 1
        )
        assertEquals("abcxyx", partialSibling.ackedBaseline)
        assertTrue(partialSibling.awaitingResync)
        val partialSiblingResync =
            partialSibling.resyncMessages("abcxy")
        assertEquals(
            EditPayload(1, ""),
            (partialSiblingResync[0]
                as KeyboardMessage.Edit).payload
        )

        // 3a. Early full key rejection, key never registered: the identity-
        // form send failure owes the exact count ahead of the Resync diff.
        val earlyFull = ackedAbcSender()
        val accumulator = DirectKeyAccumulator()
        repeat(3) { accumulator.add("backspace") }
        val accumulatorMessages = accumulator.drain("abc")
        earlyFull.onRejected(3, sessionGeneration = 1)
        earlyFull.onSendFailed(
            sessionGeneration = 1,
            failedMessages = accumulatorMessages
        )
        assertTrue(earlyFull.awaitingResync)
        assertTrue(earlyFull.needsReclaim)
        val earlyFullResync = earlyFull.resyncMessages("abcd")
        assertEquals(2, earlyFullResync.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (earlyFullResync[0] as KeyboardMessage.Key).payload
        )
        assertEquals(
            EditPayload(0, "d"),
            (earlyFullResync[1] as KeyboardMessage.Edit).payload
        )
        assertTrue(earlyFull.claimOwedForSend(earlyFullResync[0]))
        earlyFull.trackSent(
            4, earlyFullResync[0], sessionGeneration = 1,
            epoch = earlyFull.currentEpoch()
        )
        earlyFull.onAck(4, "abcd", sessionGeneration = 1)
        assertTrue(earlyFull.awaitingResync)
        earlyFull.trackSent(
            5, earlyFullResync[1], sessionGeneration = 1,
            epoch = earlyFull.currentEpoch()
        )
        earlyFull.onAck(5, "abcd", sessionGeneration = 1)
        assertFalse(earlyFull.awaitingResync)

        // 3b. The same full record under a whole-generation failure resolves
        // unsized: no debt is invented and diffs unblock.
        val earlyFullWholeGen = ackedAbcSender()
        earlyFullWholeGen.onRejected(3, sessionGeneration = 1)
        earlyFullWholeGen.onSendFailed(sessionGeneration = 1)
        val earlyFullWholeGenResync =
            earlyFullWholeGen.resyncMessages("abcd")
        assertEquals(1, earlyFullWholeGenResync.size)
        assertEquals(
            EditPayload(0, "d"),
            (earlyFullWholeGenResync[0]
                as KeyboardMessage.Edit).payload
        )

        // 3c. Partial matching checks the key name: a captured backspace
        // remainder is not settled by a same-count tab in the failed list,
        // and the reconstructed backspace copy owes the exact remainder.
        val earlyPartialNamed = ackedAbcSender()
        earlyPartialNamed.keyMessage(
            "backspace", 5, currentText = "abc"
        )
        earlyPartialNamed.onRejected(
            3, appliedKeys = 2, sessionGeneration = 1
        )
        assertTrue(
            earlyPartialNamed.resyncMessages("abcd").isEmpty()
        )
        earlyPartialNamed.onSendFailed(
            sessionGeneration = 1,
            failedMessages = listOf(
                KeyboardMessage.Key(
                    KeyPayload("tab", 5), "abc"
                ),
                KeyboardMessage.Key(
                    KeyPayload("backspace", 5), "abc"
                )
            )
        )
        val earlyPartialNamedResync =
            earlyPartialNamed.resyncMessages("abcd")
        assertEquals(2, earlyPartialNamedResync.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (earlyPartialNamedResync[0]
                as KeyboardMessage.Key).payload
        )
        assertEquals(
            EditPayload(0, "d"),
            (earlyPartialNamedResync[1]
                as KeyboardMessage.Edit).payload
        )
    }
    @Test
    fun probeRound22ComposeAckFragmentEarlyFullKeyExactCount() {
        // Two blockers + one small bug: 1.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }

        // 1a. Two same-end composes, reset box away from the chain end,
        // tracked after the reset, acked one by one: each landing is
        // cumulative.
        val divergedBox = ackedAbcSender()
        val divergedEpoch = divergedBox.currentEpoch()
        val divergedFirst = divergedBox.composeMessages("xy")
        val divergedSecond = divergedBox.composeMessages("xy")
        divergedBox.resetBaseline("zz")
        assertTrue(divergedBox.awaitingResync)
        divergedBox.trackSent(
            3, divergedFirst[0], sessionGeneration = 1,
            epoch = divergedEpoch
        )
        divergedBox.onAck(3, "zz", sessionGeneration = 1)
        assertEquals("abcxy", divergedBox.ackedBaseline)
        assertTrue(divergedBox.awaitingResync)
        divergedBox.trackSent(
            4, divergedSecond[0], sessionGeneration = 1,
            epoch = divergedEpoch
        )
        divergedBox.onAck(4, "zz", sessionGeneration = 1)
        assertEquals("abcxyxy", divergedBox.ackedBaseline)
        assertTrue(divergedBox.awaitingResync)
        val divergedResync = divergedBox.resyncMessages("zz")
        assertEquals(
            EditPayload(7, "zz"),
            (divergedResync[0] as KeyboardMessage.Edit).payload
        )
        divergedBox.trackSent(
            5, divergedResync[0], sessionGeneration = 1,
            epoch = divergedBox.currentEpoch()
        )
        divergedBox.onAck(5, "zz", sessionGeneration = 1)
        assertFalse(divergedBox.awaitingResync)

        // 1b. Reset box holding only the compose text, tracked orphans, one
        // ack covering both seqs.
        val composeTextBox = ackedAbcSender()
        val composeTextFirst = composeTextBox.composeMessages("xy")
        val composeTextSecond = composeTextBox.composeMessages("xy")
        composeTextBox.trackSent(
            3, composeTextFirst[0], sessionGeneration = 1,
            epoch = composeTextBox.currentEpoch()
        )
        composeTextBox.trackSent(
            4, composeTextSecond[0], sessionGeneration = 1,
            epoch = composeTextBox.currentEpoch()
        )
        composeTextBox.resetBaseline("xy")
        composeTextBox.onAck(4, "xy", sessionGeneration = 1)
        assertEquals("abcxyxy", composeTextBox.ackedBaseline)
        assertTrue(composeTextBox.awaitingResync)
        val composeTextResync = composeTextBox.resyncMessages("xy")
        assertEquals(
            EditPayload(7, "xy"),
            (composeTextResync[0] as KeyboardMessage.Edit).payload
        )

        // 1c. The ack races both tracks and the late tracks land in reverse
        // order: each reveal applies its own insert once, cumulatively.
        val racedBox = ackedAbcSender()
        val racedEpoch = racedBox.currentEpoch()
        val racedFirst = racedBox.composeMessages("xy")
        val racedSecond = racedBox.composeMessages("xy")
        racedBox.resetBaseline("zz")
        racedBox.onAck(4, "zz", sessionGeneration = 1)
        assertTrue(racedBox.awaitingResync)
        racedBox.trackSent(
            4, racedSecond[0], sessionGeneration = 1,
            epoch = racedEpoch, currentText = "zz"
        )
        assertEquals("abcxy", racedBox.ackedBaseline)
        assertTrue(racedBox.awaitingResync)
        racedBox.trackSent(
            3, racedFirst[0], sessionGeneration = 1,
            epoch = racedEpoch, currentText = "zz"
        )
        assertEquals("abcxyxy", racedBox.ackedBaseline)
        assertTrue(racedBox.awaitingResync)
        val racedResync = racedBox.resyncMessages("zz")
        assertEquals(
            EditPayload(7, "zz"),
            (racedResync[0] as KeyboardMessage.Edit).payload
        )

        // 1d. A single compose insert, diverged reset box: the ack is base +
        // resulting, never the fragment.
        val singleDiverged = ackedAbcSender()
        val singleDivergedEpoch = singleDiverged.currentEpoch()
        val singleDivergedMessages =
            singleDiverged.composeMessages("xy")
        singleDiverged.resetBaseline("zz")
        singleDiverged.trackSent(
            3, singleDivergedMessages[0], sessionGeneration = 1,
            epoch = singleDivergedEpoch
        )
        singleDiverged.onAck(3, "zz", sessionGeneration = 1)
        assertEquals("abcxy", singleDiverged.ackedBaseline)
        assertTrue(singleDiverged.awaitingResync)
        val singleDivergedResync =
            singleDiverged.resyncMessages("zz")
        assertEquals(
            EditPayload(5, "zz"),
            (singleDivergedResync[0]
                as KeyboardMessage.Edit).payload
        )

        // 1e. A single compose insert, reset box back at the chain base: same
        // cumulative ack, Resync deletes exactly the insert.
        val singleBase = ackedAbcSender()
        val singleBaseEpoch = singleBase.currentEpoch()
        val singleBaseMessages = singleBase.composeMessages("xy")
        singleBase.resetBaseline("abc")
        assertTrue(singleBase.awaitingResync)
        singleBase.trackSent(
            3, singleBaseMessages[0], sessionGeneration = 1,
            epoch = singleBaseEpoch
        )
        singleBase.onAck(3, "abc", sessionGeneration = 1)
        assertEquals("abcxy", singleBase.ackedBaseline)
        assertTrue(singleBase.awaitingResync)
        val singleBaseResync = singleBase.resyncMessages("abc")
        assertEquals(
            EditPayload(2, ""),
            (singleBaseResync[0] as KeyboardMessage.Edit).payload
        )

        // 1f. A single compose insert, reset box holding the compose text,
        // ack racing the late track.
        val singleComposeBox = ackedAbcSender()
        val singleComposeEpoch = singleComposeBox.currentEpoch()
        val singleComposeMessages =
            singleComposeBox.composeMessages("xy")
        singleComposeBox.resetBaseline("xy")
        singleComposeBox.onAck(3, "xy", sessionGeneration = 1)
        singleComposeBox.trackSent(
            3, singleComposeMessages[0], sessionGeneration = 1,
            epoch = singleComposeEpoch, currentText = "xy"
        )
        assertEquals("abcxy", singleComposeBox.ackedBaseline)
        assertTrue(singleComposeBox.awaitingResync)
        val singleComposeResync =
            singleComposeBox.resyncMessages("xy")
        assertEquals(
            EditPayload(5, "xy"),
            (singleComposeResync[0]
                as KeyboardMessage.Edit).payload
        )

        // 2a. Early full key rejection, key never registered: awaiting arms
        // at receipt and every diff path blocks, through a reset and a
        // disconnect/reconnect, until the late track surfaces the owed keys.
        val earlyFullKey = ackedAbcSender()
        val earlyFullEpoch = earlyFullKey.currentEpoch()
        val accumulator = DirectKeyAccumulator()
        repeat(3) { accumulator.add("backspace") }
        val accumulatorMessages = accumulator.drain("abc")
        earlyFullKey.onRejected(3, sessionGeneration = 1)
        assertTrue(earlyFullKey.awaitingResync)
        assertTrue(earlyFullKey.needsReclaim)
        assertTrue(earlyFullKey.onLiveTextChanged("abcd").isEmpty())
        assertTrue(earlyFullKey.resyncMessages("abcd").isEmpty())
        assertTrue(earlyFullKey.composeMessages("xy").isEmpty())
        assertNull(
            earlyFullKey.owedCopiesBeforeSend(
                KeyboardMessage.Edit(EditPayload(0, "d"), "abcd")
            )
        )
        earlyFullKey.resetBaseline("abcd")
        assertTrue(earlyFullKey.awaitingResync)
        assertTrue(earlyFullKey.onLiveTextChanged("abcd").isEmpty())
        assertTrue(earlyFullKey.resyncMessages("abcd").isEmpty())
        assertTrue(earlyFullKey.composeMessages("xy").isEmpty())
        earlyFullKey.onDisconnect("abcd", sessionGeneration = 2)
        assertTrue(earlyFullKey.awaitingResync)
        earlyFullKey.onReconnect("abcd", sessionGeneration = 3)
        assertTrue(earlyFullKey.awaitingResync)
        assertTrue(earlyFullKey.onLiveTextChanged("abcd").isEmpty())
        assertTrue(earlyFullKey.resyncMessages("abcd").isEmpty())
        assertTrue(earlyFullKey.composeMessages("xy").isEmpty())
        val earlyFullOwed = earlyFullKey.trackSent(
            3, accumulatorMessages[0], sessionGeneration = 1,
            epoch = earlyFullEpoch, currentText = "abcd"
        )
        assertEquals(
            KeyPayload("backspace", 3),
            (earlyFullOwed[0] as KeyboardMessage.Key).payload
        )
        // The owed copy already surfaced in the track return above, so Resync
        // carries only the diff queued behind it.
        val earlyFullResync = earlyFullKey.resyncMessages("abcd")
        assertEquals(1, earlyFullResync.size)
        assertEquals(
            EditPayload(0, "d"),
            (earlyFullResync[0] as KeyboardMessage.Edit).payload
        )
        assertTrue(earlyFullKey.claimOwedForSend(earlyFullOwed[0]))
        earlyFullKey.trackSent(
            2, earlyFullOwed[0], sessionGeneration = 3,
            epoch = earlyFullKey.currentEpoch()
        )
        earlyFullKey.onAck(2, "abcd", sessionGeneration = 3)
        assertTrue(earlyFullKey.awaitingResync)
        earlyFullKey.trackSent(
            3, earlyFullResync[0], sessionGeneration = 3,
            epoch = earlyFullKey.currentEpoch()
        )
        earlyFullKey.onAck(3, "abcd", sessionGeneration = 3)
        assertFalse(earlyFullKey.awaitingResync)

        // 2b. The same record across a disconnect with the box at the acked
        // text is not declared clean, and the identity-form send failure
        // after the boundary owes the exact count ahead of the Resync diff.
        val earlyFullBoundary = ackedAbcSender()
        val boundaryAccumulator = DirectKeyAccumulator()
        repeat(3) { boundaryAccumulator.add("backspace") }
        val boundaryMessages = boundaryAccumulator.drain("abc")
        earlyFullBoundary.onRejected(3, sessionGeneration = 1)
        earlyFullBoundary.onDisconnect("abc", sessionGeneration = 2)
        assertTrue(earlyFullBoundary.awaitingResync)
        earlyFullBoundary.onReconnect("abc", sessionGeneration = 3)
        assertTrue(earlyFullBoundary.awaitingResync)
        assertTrue(
            earlyFullBoundary.onLiveTextChanged("abcd").isEmpty()
        )
        assertTrue(earlyFullBoundary.resyncMessages("abcd").isEmpty())
        assertTrue(earlyFullBoundary.composeMessages("xy").isEmpty())
        earlyFullBoundary.onSendFailed(
            sessionGeneration = 1,
            failedMessages = boundaryMessages
        )
        val boundaryResync = earlyFullBoundary.resyncMessages("abcd")
        assertEquals(2, boundaryResync.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (boundaryResync[0] as KeyboardMessage.Key).payload
        )
        assertEquals(
            EditPayload(0, "d"),
            (boundaryResync[1] as KeyboardMessage.Edit).payload
        )

        // 3a. Captured partial key: a smaller same-name key in the failed
        // list does not settle the remainder; the exact count does, whatever
        // box text the reconstructed copy carries.
        val capturedPartial = ackedAbcSender()
        capturedPartial.keyMessage(
            "backspace", 5, currentText = "abc"
        )
        capturedPartial.onRejected(
            3, appliedKeys = 2, sessionGeneration = 1
        )
        assertTrue(capturedPartial.resyncMessages("abcd").isEmpty())
        capturedPartial.onSendFailed(
            sessionGeneration = 1,
            failedMessages = listOf(
                KeyboardMessage.Key(
                    KeyPayload("backspace", 3), "abc"
                )
            )
        )
        assertTrue(capturedPartial.awaitingResync)
        assertTrue(capturedPartial.resyncMessages("abcd").isEmpty())
        assertTrue(
            capturedPartial.onLiveTextChanged("abcd").isEmpty()
        )
        capturedPartial.onSendFailed(
            sessionGeneration = 1,
            failedMessages = listOf(
                KeyboardMessage.Key(
                    KeyPayload("backspace", 5), "xyz"
                )
            )
        )
        val capturedPartialResync =
            capturedPartial.resyncMessages("abcd")
        assertEquals(2, capturedPartialResync.size)
        assertEquals(
            KeyPayload("backspace", 3),
            (capturedPartialResync[0]
                as KeyboardMessage.Key).payload
        )
        assertEquals(
            EditPayload(0, "d"),
            (capturedPartialResync[1]
                as KeyboardMessage.Edit).payload
        )

        // 3b. Captured full key: the same exact-count rule.
        val capturedFull = ackedAbcSender()
        capturedFull.keyMessage("backspace", 5, currentText = "abc")
        capturedFull.onRejected(3, sessionGeneration = 1)
        capturedFull.onSendFailed(
            sessionGeneration = 1,
            failedMessages = listOf(
                KeyboardMessage.Key(
                    KeyPayload("backspace", 2), "abc"
                )
            )
        )
        assertTrue(capturedFull.awaitingResync)
        assertTrue(capturedFull.resyncMessages("abcd").isEmpty())
        capturedFull.onSendFailed(
            sessionGeneration = 1,
            failedMessages = listOf(
                KeyboardMessage.Key(
                    KeyPayload("backspace", 5), "abc"
                )
            )
        )
        val capturedFullResync = capturedFull.resyncMessages("abcd")
        assertEquals(2, capturedFullResync.size)
        assertEquals(
            KeyPayload("backspace", 5),
            (capturedFullResync[0] as KeyboardMessage.Key).payload
        )
    }

    @Test
    fun probeRound23PermutedLateTrackRevealDuplicateTrack() {
        // 1. Reverse / permuted late-track reveals under a reset capture
        // landed cumulatively in reveal order, not wire order.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }

        // 1a. Two different-text composes, ack races both tracks, late tracks
        // in reverse order: the final landing is wire order "xy" then "pq",
        // never "pq" then "xy".
        val reversed = ackedAbcSender()
        val reversedEpoch = reversed.currentEpoch()
        val reversedFirst = reversed.composeMessages("xy")
        val reversedSecond = reversed.composeMessages("pq")
        reversed.resetBaseline("zz")
        reversed.onAck(4, "zz", sessionGeneration = 1)
        assertTrue(reversed.awaitingResync)
        reversed.trackSent(
            4, reversedSecond[0], sessionGeneration = 1,
            epoch = reversedEpoch, currentText = "zz"
        )
        assertTrue(reversed.awaitingResync)
        assertTrue(reversed.resyncMessages("zz").isEmpty())
        reversed.trackSent(
            3, reversedFirst[0], sessionGeneration = 1,
            epoch = reversedEpoch, currentText = "zz"
        )
        assertEquals("abcxypq", reversed.ackedBaseline)
        assertTrue(reversed.awaitingResync)
        // Duplicate late tracks of either reveal change nothing.
        reversed.trackSent(
            3, reversedFirst[0], sessionGeneration = 1,
            epoch = reversedEpoch, currentText = "zz"
        )
        reversed.trackSent(
            4, reversedSecond[0], sessionGeneration = 1,
            epoch = reversedEpoch, currentText = "zz"
        )
        assertEquals("abcxypq", reversed.ackedBaseline)
        assertTrue(reversed.awaitingResync)
        val reversedResync = reversed.resyncMessages("zz")
        assertEquals(
            EditPayload(7, "zz"),
            (reversedResync[0] as KeyboardMessage.Edit).payload
        )

        // 1b. Three different-text composes, tracks in the permutation 5, 3,
        // 4: every intermediate landing is the wire-order rebuild of the
        // effects known so far, and the final landing is wire order.
        val permuted = ackedAbcSender()
        val permutedEpoch = permuted.currentEpoch()
        val permutedFirst = permuted.composeMessages("xy")
        val permutedSecond = permuted.composeMessages("pq")
        val permutedThird = permuted.composeMessages("mn")
        permuted.resetBaseline("zz")
        permuted.onAck(5, "zz", sessionGeneration = 1)
        permuted.trackSent(
            5, permutedThird[0], sessionGeneration = 1,
            epoch = permutedEpoch, currentText = "zz"
        )
        assertEquals("abcmn", permuted.ackedBaseline)
        assertTrue(permuted.awaitingResync)
        permuted.trackSent(
            3, permutedFirst[0], sessionGeneration = 1,
            epoch = permutedEpoch, currentText = "zz"
        )
        assertEquals("abcxymn", permuted.ackedBaseline)
        assertTrue(permuted.awaitingResync)
        assertTrue(permuted.resyncMessages("zz").isEmpty())
        permuted.trackSent(
            4, permutedSecond[0], sessionGeneration = 1,
            epoch = permutedEpoch, currentText = "zz"
        )
        assertEquals("abcxypqmn", permuted.ackedBaseline)
        assertTrue(permuted.awaitingResync)
        val permutedResync = permuted.resyncMessages("zz")
        assertEquals(
            EditPayload(9, "zz"),
            (permutedResync[0] as KeyboardMessage.Edit).payload
        )

        // 1c. A compose insert and a Live edit sibling, edit revealed first:
        // the rebuild applies the insert before the edit, as on the wire.
        val mixed = ackedAbcSender()
        val mixedEpoch = mixed.currentEpoch()
        val mixedCompose = mixed.composeMessages("xy")
        val mixedEdit = mixed.onLiveTextChanged("abx")
        mixed.resetBaseline("zz")
        mixed.onAck(4, "zz", sessionGeneration = 1)
        mixed.trackSent(
            4, mixedEdit[0], sessionGeneration = 1,
            epoch = mixedEpoch, currentText = "zz"
        )
        assertTrue(mixed.awaitingResync)
        mixed.trackSent(
            3, mixedCompose[0], sessionGeneration = 1,
            epoch = mixedEpoch, currentText = "zz"
        )
        // Wire order: "abc" + "xy", then the edit deletes one grapheme and
        // inserts "x": "abcxx".
        assertEquals("abcxx", mixed.ackedBaseline)
        assertTrue(mixed.awaitingResync)
        val mixedResync = mixed.resyncMessages("zz")
        assertEquals(
            EditPayload(5, "zz"),
            (mixedResync[0] as KeyboardMessage.Edit).payload
        )

        // 1d.
        val boundary = ackedAbcSender()
        val boundaryEpoch = boundary.currentEpoch()
        val boundaryFirst = boundary.composeMessages("xy")
        val boundarySecond = boundary.composeMessages("pq")
        boundary.resetBaseline("zz")
        boundary.onAck(4, "zz", sessionGeneration = 1)
        boundary.onDisconnect("zz", sessionGeneration = 2)
        boundary.onReconnect("zz", sessionGeneration = 3)
        assertTrue(boundary.awaitingResync)
        boundary.trackSent(
            4, boundarySecond[0], sessionGeneration = 1,
            epoch = boundaryEpoch, currentText = "zz"
        )
        assertEquals("abcpq", boundary.ackedBaseline)
        assertTrue(boundary.awaitingResync)
        boundary.resetBaseline("ww")
        assertTrue(boundary.awaitingResync)
        boundary.trackSent(
            3, boundaryFirst[0], sessionGeneration = 1,
            epoch = boundaryEpoch, currentText = "ww"
        )
        assertEquals("abcxypq", boundary.ackedBaseline)
        assertTrue(boundary.awaitingResync)
        val boundaryResync = boundary.resyncMessages("ww")
        assertEquals(
            EditPayload(7, "ww"),
            (boundaryResync[0] as KeyboardMessage.Edit).payload
        )

        // 2a. Duplicate track after a cumulative ack with the capture still
        // standing over a sibling: the insert is not applied a second time.
        val duplicateStanding = ackedAbcSender()
        val duplicateStandingEpoch =
            duplicateStanding.currentEpoch()
        val duplicateFirst =
            duplicateStanding.composeMessages("xy")
        val duplicateSecond =
            duplicateStanding.composeMessages("pq")
        duplicateStanding.trackSent(
            3, duplicateFirst[0], sessionGeneration = 1,
            epoch = duplicateStandingEpoch
        )
        duplicateStanding.trackSent(
            4, duplicateSecond[0], sessionGeneration = 1,
            epoch = duplicateStandingEpoch
        )
        duplicateStanding.resetBaseline("zz")
        duplicateStanding.onAck(4, "zz", sessionGeneration = 1)
        assertEquals("abcxypq", duplicateStanding.ackedBaseline)
        duplicateStanding.trackSent(
            4, duplicateSecond[0], sessionGeneration = 1,
            epoch = duplicateStandingEpoch, currentText = "zz"
        )
        duplicateStanding.trackSent(
            3, duplicateFirst[0], sessionGeneration = 1,
            epoch = duplicateStandingEpoch, currentText = "zz"
        )
        assertEquals("abcxypq", duplicateStanding.ackedBaseline)
        assertTrue(duplicateStanding.awaitingResync)

        // 2b. Duplicate track after the cumulative ack settled clean and the
        // capture cleared: the acked baseline must not regress to the compose
        // fragment "xy".
        val duplicateClean = ackedAbcSender()
        val duplicateCleanEpoch = duplicateClean.currentEpoch()
        val duplicateCleanMessages =
            duplicateClean.composeMessages("xy")
        duplicateClean.resetBaseline("abcxy")
        duplicateClean.trackSent(
            3, duplicateCleanMessages[0], sessionGeneration = 1,
            epoch = duplicateCleanEpoch
        )
        duplicateClean.onAck(3, "abcxy", sessionGeneration = 1)
        assertEquals("abcxy", duplicateClean.ackedBaseline)
        assertFalse(duplicateClean.awaitingResync)
        duplicateClean.trackSent(
            3, duplicateCleanMessages[0], sessionGeneration = 1,
            epoch = duplicateCleanEpoch, currentText = "abcxy"
        )
        assertEquals("abcxy", duplicateClean.ackedBaseline)
        assertFalse(duplicateClean.awaitingResync)
    }

    @Test
    fun probeRound24PartialSiblingAckedSiblingRevealOrder() {
        // A partly-applied sibling and an acked sibling revealed in the
        // opposite order landed in reveal order, not wire order.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }

        // 1a. Early partial insert revealed before the acked sibling: "p" of
        // "pq" (seq 4) folds first, then the late track reveals "xy" (seq 3).
        val earlyInsert = ackedAbcSender()
        val earlyInsertEpoch = earlyInsert.currentEpoch()
        val earlyInsertFirst = earlyInsert.composeMessages("xy")
        val earlyInsertSecond = earlyInsert.composeMessages("pq")
        earlyInsert.resetBaseline("zz")
        earlyInsert.onRejected(
            4, appliedText = "p", sessionGeneration = 1
        )
        assertEquals("abcp", earlyInsert.ackedBaseline)
        assertTrue(earlyInsert.awaitingResync)
        assertTrue(earlyInsert.resyncMessages("zz").isEmpty())
        earlyInsert.onAck(3, "zz", sessionGeneration = 1)
        earlyInsert.trackSent(
            3, earlyInsertFirst[0], sessionGeneration = 1,
            epoch = earlyInsertEpoch, currentText = "zz"
        )
        assertEquals("abcxyp", earlyInsert.ackedBaseline)
        assertTrue(earlyInsert.awaitingResync)
        // The partial message's own late track changes nothing: its applied
        // part is already recorded.
        earlyInsert.trackSent(
            4, earlyInsertSecond[0], sessionGeneration = 1,
            epoch = earlyInsertEpoch, currentText = "zz"
        )
        assertEquals("abcxyp", earlyInsert.ackedBaseline)
        assertTrue(earlyInsert.awaitingResync)
        val earlyInsertResync = earlyInsert.resyncMessages("zz")
        assertEquals(
            EditPayload(6, "zz"),
            (earlyInsertResync[0] as KeyboardMessage.Edit).payload
        )
        earlyInsert.trackSent(
            5, earlyInsertResync[0], sessionGeneration = 1,
            epoch = earlyInsert.currentEpoch()
        )
        earlyInsert.onAck(5, "zz", sessionGeneration = 1)
        assertFalse(earlyInsert.awaitingResync)

        // 1b. The same partial insert on the tracked path: both siblings
        // tracked orphans, the partial rejection lands before the sibling
        // ack.
        val trackedInsert = ackedAbcSender()
        val trackedInsertFirst = trackedInsert.composeMessages("xy")
        val trackedInsertSecond = trackedInsert.composeMessages("pq")
        trackedInsert.trackSent(
            3, trackedInsertFirst[0], sessionGeneration = 1,
            epoch = trackedInsert.currentEpoch()
        )
        trackedInsert.trackSent(
            4, trackedInsertSecond[0], sessionGeneration = 1,
            epoch = trackedInsert.currentEpoch()
        )
        trackedInsert.resetBaseline("zz")
        trackedInsert.onRejected(
            4, appliedText = "p", sessionGeneration = 1
        )
        assertEquals("abcp", trackedInsert.ackedBaseline)
        assertTrue(trackedInsert.awaitingResync)
        assertTrue(trackedInsert.resyncMessages("zz").isEmpty())
        trackedInsert.onAck(3, "zz", sessionGeneration = 1)
        assertEquals("abcxyp", trackedInsert.ackedBaseline)
        assertTrue(trackedInsert.awaitingResync)
        val trackedInsertResync = trackedInsert.resyncMessages("zz")
        assertEquals(
            EditPayload(6, "zz"),
            (trackedInsertResync[0] as KeyboardMessage.Edit).payload
        )

        // 1c. Early partial edit beside an acked insert: the edit (seq 4)
        // deletes one grapheme and inserts "pq"; only the backspace and "p"
        // applied.
        val earlyEdit = ackedAbcSender()
        val earlyEditEpoch = earlyEdit.currentEpoch()
        val earlyEditCompose = earlyEdit.composeMessages("xy")
        val earlyEditMessages = earlyEdit.onLiveTextChanged("abpq")
        earlyEdit.resetBaseline("zz")
        earlyEdit.onRejected(
            4, appliedBackspaces = 1, appliedText = "p",
            sessionGeneration = 1
        )
        assertEquals("abp", earlyEdit.ackedBaseline)
        assertTrue(earlyEdit.awaitingResync)
        assertTrue(earlyEdit.resyncMessages("zz").isEmpty())
        earlyEdit.onAck(3, "zz", sessionGeneration = 1)
        earlyEdit.trackSent(
            3, earlyEditCompose[0], sessionGeneration = 1,
            epoch = earlyEditEpoch, currentText = "zz"
        )
        assertEquals("abcxp", earlyEdit.ackedBaseline)
        assertTrue(earlyEdit.awaitingResync)
        earlyEdit.trackSent(
            4, earlyEditMessages[0], sessionGeneration = 1,
            epoch = earlyEditEpoch, currentText = "zz"
        )
        assertEquals("abcxp", earlyEdit.ackedBaseline)
        val earlyEditResync = earlyEdit.resyncMessages("zz")
        assertEquals(
            EditPayload(5, "zz"),
            (earlyEditResync[0] as KeyboardMessage.Edit).payload
        )

        // 1d. The same partial edit on the tracked path.
        val trackedEdit = ackedAbcSender()
        val trackedEditCompose = trackedEdit.composeMessages("xy")
        val trackedEditMessages = trackedEdit.onLiveTextChanged("abpq")
        trackedEdit.trackSent(
            3, trackedEditCompose[0], sessionGeneration = 1,
            epoch = trackedEdit.currentEpoch()
        )
        trackedEdit.trackSent(
            4, trackedEditMessages[0], sessionGeneration = 1,
            epoch = trackedEdit.currentEpoch()
        )
        trackedEdit.resetBaseline("zz")
        trackedEdit.onRejected(
            4, appliedBackspaces = 1, appliedText = "p",
            sessionGeneration = 1
        )
        assertEquals("abp", trackedEdit.ackedBaseline)
        assertTrue(trackedEdit.awaitingResync)
        assertTrue(trackedEdit.resyncMessages("zz").isEmpty())
        trackedEdit.onAck(3, "zz", sessionGeneration = 1)
        assertEquals("abcxp", trackedEdit.ackedBaseline)
        assertTrue(trackedEdit.awaitingResync)
        val trackedEditResync = trackedEdit.resyncMessages("zz")
        assertEquals(
            EditPayload(5, "zz"),
            (trackedEditResync[0] as KeyboardMessage.Edit).payload
        )

        // 2. Three siblings: "xy" (3) and "pq" (4) acked, "mn" (5) partly
        // applied ("m").
        val three = ackedAbcSender()
        val threeEpoch = three.currentEpoch()
        val threeFirst = three.composeMessages("xy")
        val threeSecond = three.composeMessages("pq")
        val threeThird = three.composeMessages("mn")
        three.resetBaseline("zz")
        three.onRejected(
            5, appliedText = "m", sessionGeneration = 1
        )
        assertEquals("abcm", three.ackedBaseline)
        assertTrue(three.awaitingResync)
        three.onAck(4, "zz", sessionGeneration = 1)
        three.trackSent(
            4, threeSecond[0], sessionGeneration = 1,
            epoch = threeEpoch, currentText = "zz"
        )
        assertEquals("abcpqm", three.ackedBaseline)
        assertTrue(three.awaitingResync)
        assertTrue(three.resyncMessages("zz").isEmpty())
        three.trackSent(
            3, threeFirst[0], sessionGeneration = 1,
            epoch = threeEpoch, currentText = "zz"
        )
        assertEquals("abcxypqm", three.ackedBaseline)
        assertTrue(three.awaitingResync)
        three.trackSent(
            5, threeThird[0], sessionGeneration = 1,
            epoch = threeEpoch, currentText = "zz"
        )
        assertEquals("abcxypqm", three.ackedBaseline)
        val threeResync = three.resyncMessages("zz")
        assertEquals(
            EditPayload(8, "zz"),
            (threeResync[0] as KeyboardMessage.Edit).payload
        )

        // 3a. Boundary: the early partial folds, then a disconnect /
        // reconnect falls before the acked sibling reveals.
        val boundary = ackedAbcSender()
        val boundaryEpoch = boundary.currentEpoch()
        val boundaryFirst = boundary.composeMessages("xy")
        val boundarySecond = boundary.composeMessages("pq")
        boundary.resetBaseline("zz")
        boundary.onRejected(
            4, appliedText = "p", sessionGeneration = 1
        )
        assertEquals("abcp", boundary.ackedBaseline)
        boundary.onDisconnect("zz", sessionGeneration = 2)
        boundary.onReconnect("zz", sessionGeneration = 3)
        assertTrue(boundary.awaitingResync)
        assertTrue(boundary.resyncMessages("zz").isEmpty())
        boundary.onAck(3, "zz", sessionGeneration = 1)
        boundary.trackSent(
            3, boundaryFirst[0], sessionGeneration = 1,
            epoch = boundaryEpoch, currentText = "zz"
        )
        assertEquals("abcxyp", boundary.ackedBaseline)
        assertTrue(boundary.awaitingResync)
        boundary.trackSent(
            4, boundarySecond[0], sessionGeneration = 1,
            epoch = boundaryEpoch, currentText = "zz"
        )
        assertEquals("abcxyp", boundary.ackedBaseline)
        val boundaryResync = boundary.resyncMessages("zz")
        assertEquals(
            EditPayload(6, "zz"),
            (boundaryResync[0] as KeyboardMessage.Edit).payload
        )

        // 3b. A second changed-box reset between the partial fold and the
        // acked reveal: same landing.
        val secondReset = ackedAbcSender()
        val secondResetEpoch = secondReset.currentEpoch()
        val secondResetFirst = secondReset.composeMessages("xy")
        val secondResetSecond = secondReset.composeMessages("pq")
        secondReset.resetBaseline("zz")
        secondReset.onRejected(
            4, appliedText = "p", sessionGeneration = 1
        )
        assertEquals("abcp", secondReset.ackedBaseline)
        secondReset.resetBaseline("ww")
        assertTrue(secondReset.awaitingResync)
        secondReset.onAck(3, "ww", sessionGeneration = 1)
        secondReset.trackSent(
            3, secondResetFirst[0], sessionGeneration = 1,
            epoch = secondResetEpoch, currentText = "ww"
        )
        assertEquals("abcxyp", secondReset.ackedBaseline)
        assertTrue(secondReset.awaitingResync)
        secondReset.trackSent(
            4, secondResetSecond[0], sessionGeneration = 1,
            epoch = secondResetEpoch, currentText = "ww"
        )
        assertEquals("abcxyp", secondReset.ackedBaseline)
        val secondResetResync = secondReset.resyncMessages("ww")
        assertEquals(
            EditPayload(6, "ww"),
            (secondResetResync[0] as KeyboardMessage.Edit).payload
        )

        // 4a.
        val beforeReset = ackedAbcSender()
        val beforeResetEpoch = beforeReset.currentEpoch()
        val beforeResetFirst = beforeReset.composeMessages("xy")
        beforeReset.composeMessages("pq")
        beforeReset.onRejected(
            4, appliedText = "p", sessionGeneration = 1
        )
        assertEquals("abcp", beforeReset.ackedBaseline)
        assertTrue(beforeReset.awaitingResync)
        beforeReset.resetBaseline("zz")
        assertTrue(beforeReset.awaitingResync)
        assertTrue(beforeReset.resyncMessages("zz").isEmpty())
        beforeReset.onAck(3, "zz", sessionGeneration = 1)
        beforeReset.trackSent(
            3, beforeResetFirst[0], sessionGeneration = 1,
            epoch = beforeResetEpoch, currentText = "zz"
        )
        assertEquals("abcxyp", beforeReset.ackedBaseline)
        assertTrue(beforeReset.awaitingResync)

        // 4b. The same before-reset partial on the tracked path.
        val trackedBeforeReset = ackedAbcSender()
        val trackedBeforeFirst =
            trackedBeforeReset.composeMessages("xy")
        val trackedBeforeSecond =
            trackedBeforeReset.composeMessages("pq")
        trackedBeforeReset.trackSent(
            3, trackedBeforeFirst[0], sessionGeneration = 1,
            epoch = trackedBeforeReset.currentEpoch()
        )
        trackedBeforeReset.trackSent(
            4, trackedBeforeSecond[0], sessionGeneration = 1,
            epoch = trackedBeforeReset.currentEpoch()
        )
        trackedBeforeReset.onRejected(
            4, appliedText = "p", sessionGeneration = 1
        )
        assertEquals("abcp", trackedBeforeReset.ackedBaseline)
        assertTrue(trackedBeforeReset.awaitingResync)
        trackedBeforeReset.resetBaseline("zz")
        assertTrue(trackedBeforeReset.awaitingResync)
        assertTrue(trackedBeforeReset.resyncMessages("zz").isEmpty())
        trackedBeforeReset.onAck(3, "zz", sessionGeneration = 1)
        assertEquals("abcxyp", trackedBeforeReset.ackedBaseline)
        assertTrue(trackedBeforeReset.awaitingResync)
        val trackedBeforeResync =
            trackedBeforeReset.resyncMessages("zz")
        assertEquals(
            EditPayload(6, "zz"),
            (trackedBeforeResync[0] as KeyboardMessage.Edit).payload
        )

        // 5a. Acked sibling reveals first, early partial second: the partial
        // records beside the acked effect and rebuilds after it in wire
        // order.
        val ackFirstEarly = ackedAbcSender()
        val ackFirstEarlyEpoch = ackFirstEarly.currentEpoch()
        val ackFirstEarlyFirst = ackFirstEarly.composeMessages("xy")
        val ackFirstEarlySecond = ackFirstEarly.composeMessages("pq")
        ackFirstEarly.resetBaseline("zz")
        ackFirstEarly.onAck(3, "zz", sessionGeneration = 1)
        ackFirstEarly.trackSent(
            3, ackFirstEarlyFirst[0], sessionGeneration = 1,
            epoch = ackFirstEarlyEpoch, currentText = "zz"
        )
        assertEquals("abcxy", ackFirstEarly.ackedBaseline)
        ackFirstEarly.onRejected(
            4, appliedText = "p", sessionGeneration = 1
        )
        assertEquals("abcxyp", ackFirstEarly.ackedBaseline)
        assertTrue(ackFirstEarly.awaitingResync)
        ackFirstEarly.trackSent(
            4, ackFirstEarlySecond[0], sessionGeneration = 1,
            epoch = ackFirstEarlyEpoch, currentText = "zz"
        )
        assertEquals("abcxyp", ackFirstEarly.ackedBaseline)
        val ackFirstEarlyResync = ackFirstEarly.resyncMessages("zz")
        assertEquals(
            EditPayload(6, "zz"),
            (ackFirstEarlyResync[0] as KeyboardMessage.Edit).payload
        )

        // 5b. Acked sibling first, tracked partial second, different texts
        // (round 22's 2f used identical inserts, where the order was
        // invisible).
        val ackFirstTracked = ackedAbcSender()
        val ackFirstTrackedFirst =
            ackFirstTracked.composeMessages("xy")
        val ackFirstTrackedSecond =
            ackFirstTracked.composeMessages("pq")
        ackFirstTracked.trackSent(
            3, ackFirstTrackedFirst[0], sessionGeneration = 1,
            epoch = ackFirstTracked.currentEpoch()
        )
        ackFirstTracked.trackSent(
            4, ackFirstTrackedSecond[0], sessionGeneration = 1,
            epoch = ackFirstTracked.currentEpoch()
        )
        ackFirstTracked.resetBaseline("zz")
        ackFirstTracked.onAck(3, "zz", sessionGeneration = 1)
        assertEquals("abcxy", ackFirstTracked.ackedBaseline)
        ackFirstTracked.onRejected(
            4, appliedText = "p", sessionGeneration = 1
        )
        assertEquals("abcxyp", ackFirstTracked.ackedBaseline)
        assertTrue(ackFirstTracked.awaitingResync)
        val ackFirstTrackedResync =
            ackFirstTracked.resyncMessages("zz")
        assertEquals(
            EditPayload(6, "zz"),
            (ackFirstTrackedResync[0] as KeyboardMessage.Edit).payload
        )

        // 6a. The partial sibling is the earlier seq: "x" of "xy" (3) folds
        // first, then "pq" (4) acks.
        val partialEarlierEarly = ackedAbcSender()
        val partialEarlierEpoch = partialEarlierEarly.currentEpoch()
        val partialEarlierFirst =
            partialEarlierEarly.composeMessages("xy")
        val partialEarlierSecond =
            partialEarlierEarly.composeMessages("pq")
        partialEarlierEarly.resetBaseline("zz")
        partialEarlierEarly.onRejected(
            3, appliedText = "x", sessionGeneration = 1
        )
        assertEquals("abcx", partialEarlierEarly.ackedBaseline)
        assertTrue(partialEarlierEarly.awaitingResync)
        partialEarlierEarly.onAck(4, "zz", sessionGeneration = 1)
        partialEarlierEarly.trackSent(
            4, partialEarlierSecond[0], sessionGeneration = 1,
            epoch = partialEarlierEpoch, currentText = "zz"
        )
        assertEquals("abcxpq", partialEarlierEarly.ackedBaseline)
        partialEarlierEarly.trackSent(
            3, partialEarlierFirst[0], sessionGeneration = 1,
            epoch = partialEarlierEpoch, currentText = "zz"
        )
        assertEquals("abcxpq", partialEarlierEarly.ackedBaseline)
        val partialEarlierResync =
            partialEarlierEarly.resyncMessages("zz")
        assertEquals(
            EditPayload(6, "zz"),
            (partialEarlierResync[0] as KeyboardMessage.Edit).payload
        )

        val partialEarlierTracked = ackedAbcSender()
        val partialEarlierTrackedFirst =
            partialEarlierTracked.composeMessages("xy")
        val partialEarlierTrackedSecond =
            partialEarlierTracked.composeMessages("pq")
        partialEarlierTracked.trackSent(
            3, partialEarlierTrackedFirst[0],
            sessionGeneration = 1,
            epoch = partialEarlierTracked.currentEpoch()
        )
        partialEarlierTracked.trackSent(
            4, partialEarlierTrackedSecond[0],
            sessionGeneration = 1,
            epoch = partialEarlierTracked.currentEpoch()
        )
        partialEarlierTracked.resetBaseline("zz")
        partialEarlierTracked.onRejected(
            3, appliedText = "x", sessionGeneration = 1
        )
        assertEquals("abcx", partialEarlierTracked.ackedBaseline)
        assertTrue(partialEarlierTracked.awaitingResync)
        partialEarlierTracked.onAck(4, "zz", sessionGeneration = 1)
        assertEquals("abcxpq", partialEarlierTracked.ackedBaseline)
        assertTrue(partialEarlierTracked.awaitingResync)

        // 6b. The acked later sibling reveals first and the earlier partial
        // folds after it: the recorded partial effect still rebuilds before
        // "pq".
        val ackBeforePartial = ackedAbcSender()
        val ackBeforePartialEpoch = ackBeforePartial.currentEpoch()
        val ackBeforePartialFirst =
            ackBeforePartial.composeMessages("xy")
        val ackBeforePartialSecond =
            ackBeforePartial.composeMessages("pq")
        ackBeforePartial.resetBaseline("zz")
        ackBeforePartial.onAck(4, "zz", sessionGeneration = 1)
        ackBeforePartial.trackSent(
            4, ackBeforePartialSecond[0], sessionGeneration = 1,
            epoch = ackBeforePartialEpoch, currentText = "zz"
        )
        assertEquals("abcpq", ackBeforePartial.ackedBaseline)
        ackBeforePartial.onRejected(
            3, appliedText = "x", sessionGeneration = 1
        )
        assertEquals("abcxpq", ackBeforePartial.ackedBaseline)
        assertTrue(ackBeforePartial.awaitingResync)
        ackBeforePartial.trackSent(
            3, ackBeforePartialFirst[0], sessionGeneration = 1,
            epoch = ackBeforePartialEpoch, currentText = "zz"
        )
        assertEquals("abcxpq", ackBeforePartial.ackedBaseline)
        val ackBeforePartialResync =
            ackBeforePartial.resyncMessages("zz")
        assertEquals(
            EditPayload(6, "zz"),
            (ackBeforePartialResync[0] as KeyboardMessage.Edit).payload
        )

        // 7. A same-seq ack supersedes the recorded partial applied part: the
        // message landed after all, so its full effect replaces the partial
        // one instead of appending to it.
        val supersededPartial = ackedAbcSender()
        val supersededEpoch = supersededPartial.currentEpoch()
        val supersededFirst = supersededPartial.composeMessages("xy")
        val supersededSecond = supersededPartial.composeMessages("pq")
        supersededPartial.resetBaseline("zz")
        supersededPartial.onRejected(
            4, appliedText = "p", sessionGeneration = 1
        )
        assertEquals("abcp", supersededPartial.ackedBaseline)
        supersededPartial.onAck(4, "zz", sessionGeneration = 1)
        supersededPartial.trackSent(
            4, supersededSecond[0], sessionGeneration = 1,
            epoch = supersededEpoch, currentText = "zz"
        )
        assertEquals("abcpq", supersededPartial.ackedBaseline)
        supersededPartial.trackSent(
            3, supersededFirst[0], sessionGeneration = 1,
            epoch = supersededEpoch, currentText = "zz"
        )
        assertEquals("abcxypq", supersededPartial.ackedBaseline)
        assertTrue(supersededPartial.awaitingResync)

        // 8. The acked sibling instead fully rejects after the partial fold:
        // the revert lands on the partial landing, never past the applied
        // part.
        val siblingFull = ackedAbcSender()
        val siblingFullFirst = siblingFull.composeMessages("xy")
        val siblingFullSecond = siblingFull.composeMessages("pq")
        siblingFull.trackSent(
            3, siblingFullFirst[0], sessionGeneration = 1,
            epoch = siblingFull.currentEpoch()
        )
        siblingFull.trackSent(
            4, siblingFullSecond[0], sessionGeneration = 1,
            epoch = siblingFull.currentEpoch()
        )
        siblingFull.resetBaseline("zz")
        siblingFull.onRejected(
            4, appliedText = "p", sessionGeneration = 1
        )
        assertEquals("abcp", siblingFull.ackedBaseline)
        siblingFull.onRejected(3, sessionGeneration = 1)
        assertEquals("abcp", siblingFull.ackedBaseline)
        assertTrue(siblingFull.awaitingResync)
        val siblingFullResync = siblingFull.resyncMessages("zz")
        assertEquals(
            EditPayload(4, "zz"),
            (siblingFullResync[0] as KeyboardMessage.Edit).payload
        )
    }

    @Test
    fun probeRound25PartialPartialReverseFold() {
        // Two partly-applied siblings folded in reverse wire order lost the
        // earlier partial's applied part.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }

        // Two compose siblings "xy" (seq 3) and "pq" (seq 4), each partly
        // applied ("x" / "p"): the wire landing is "abcxp" however the
        // outcomes arrive, tracked or early, reset or not.
        fun partialPartial(
            trackedFirst: Boolean,
            trackedSecond: Boolean,
            reset: Boolean,
            reverse: Boolean
        ) {
            val label = "tracked=$trackedFirst/$trackedSecond " +
                "reset=$reset reverse=$reverse"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val first = sender.composeMessages("xy")
            val second = sender.composeMessages("pq")
            if (trackedFirst) {
                sender.trackSent(
                    3, first[0], sessionGeneration = 1,
                    epoch = epoch
                )
            }
            if (trackedSecond) {
                sender.trackSent(
                    4, second[0], sessionGeneration = 1,
                    epoch = epoch
                )
            }
            if (reset) sender.resetBaseline("zz")
            val partials = listOf(3 to "x", 4 to "p")
            for ((seq, applied) in
                if (reverse) partials.reversed() else partials) {
                sender.onRejected(
                    seq.toLong(), appliedText = applied,
                    sessionGeneration = 1
                )
            }
            assertEquals(label, "abcxp", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            // Late tracks of the early partials change nothing: both applied
            // parts are recorded.
            if (!trackedFirst) {
                sender.trackSent(
                    3, first[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "zz"
                )
            }
            if (!trackedSecond) {
                sender.trackSent(
                    4, second[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "zz"
                )
            }
            assertEquals(label, "abcxp", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            val resync = sender.resyncMessages("zz")
            assertEquals(
                label, EditPayload(5, "zz"),
                (resync[0] as KeyboardMessage.Edit).payload
            )
            sender.trackSent(
                5, resync[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(5, "zz", sessionGeneration = 1)
            assertEquals(label, "zz", sender.ackedBaseline)
            assertFalse(label, sender.awaitingResync)
        }
        for (trackedFirst in listOf(true, false)) {
            for (trackedSecond in listOf(true, false)) {
                for (reset in listOf(true, false)) {
                    for (reverse in listOf(true, false)) {
                        partialPartial(
                            trackedFirst, trackedSecond,
                            reset, reverse
                        )
                    }
                }
            }
        }

        // Three partial siblings "xy"/"pq"/"mn" applied "x"/"p"/"m", outcomes
        // in reverse wire order, mixed tracked/early, no reset: "abcxpm".
        val three = ackedAbcSender()
        val threeEpoch = three.currentEpoch()
        val threeFirst = three.composeMessages("xy")
        val threeSecond = three.composeMessages("pq")
        val threeThird = three.composeMessages("mn")
        three.trackSent(
            4, threeSecond[0], sessionGeneration = 1,
            epoch = threeEpoch
        )
        three.onRejected(5, appliedText = "m", sessionGeneration = 1)
        three.onRejected(4, appliedText = "p", sessionGeneration = 1)
        three.onRejected(3, appliedText = "x", sessionGeneration = 1)
        assertEquals("abcxpm", three.ackedBaseline)
        assertTrue(three.awaitingResync)
        three.trackSent(
            3, threeFirst[0], sessionGeneration = 1,
            epoch = threeEpoch, currentText = "zz"
        )
        three.trackSent(
            5, threeThird[0], sessionGeneration = 1,
            epoch = threeEpoch, currentText = "zz"
        )
        assertEquals("abcxpm", three.ackedBaseline)
        val threeResync = three.resyncMessages("zz")
        assertEquals(
            EditPayload(6, "zz"),
            (threeResync[0] as KeyboardMessage.Edit).payload
        )

        // A partial edit beside a partial insert, reverse fold: "xy" (3)
        // applied "x", then the edit (4) deletes one grapheme and inserts
        // "pq", applied backspace + "p".
        for (reset in listOf(true, false)) {
            for (tracked in listOf(true, false)) {
                val label = "edit reset=$reset tracked=$tracked"
                val sender = ackedAbcSender()
                val epoch = sender.currentEpoch()
                val compose = sender.composeMessages("xy")
                val edit = sender.onLiveTextChanged("abpq")
                if (tracked) {
                    sender.trackSent(
                        3, compose[0], sessionGeneration = 1,
                        epoch = epoch
                    )
                    sender.trackSent(
                        4, edit[0], sessionGeneration = 1,
                        epoch = epoch
                    )
                }
                if (reset) sender.resetBaseline("zz")
                sender.onRejected(
                    4, appliedBackspaces = 1, appliedText = "p",
                    sessionGeneration = 1
                )
                sender.onRejected(
                    3, appliedText = "x", sessionGeneration = 1
                )
                assertEquals(label, "abcp", sender.ackedBaseline)
                assertTrue(label, sender.awaitingResync)
                if (!tracked) {
                    sender.trackSent(
                        3, compose[0], sessionGeneration = 1,
                        epoch = epoch, currentText = "zz"
                    )
                    sender.trackSent(
                        4, edit[0], sessionGeneration = 1,
                        epoch = epoch, currentText = "zz"
                    )
                    assertEquals(
                        label, "abcp", sender.ackedBaseline
                    )
                }
                val resync = sender.resyncMessages("zz")
                assertEquals(
                    label, EditPayload(4, "zz"),
                    (resync[0] as KeyboardMessage.Edit).payload
                )
            }
        }

        // No reset, partial sibling beside an acked sibling: the ack reveal
        // (early or tracked) must not fragment the acked baseline to the
        // compose text alone or drop the partial applied part, in either
        // arrival order.
        fun partialAckedNoReset(
            partialFirst: Boolean,
            earlyAck: Boolean,
            trackedPartial: Boolean
        ) {
            val label = "partialFirst=$partialFirst " +
                "earlyAck=$earlyAck trackedPartial=$trackedPartial"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val first = sender.composeMessages("xy")
            val second = sender.composeMessages("pq")
            if (trackedPartial) {
                sender.trackSent(
                    4, second[0], sessionGeneration = 1,
                    epoch = epoch
                )
            }
            if (!earlyAck) {
                sender.trackSent(
                    3, first[0], sessionGeneration = 1,
                    epoch = epoch
                )
            }
            fun partial() = sender.onRejected(
                4, appliedText = "p", sessionGeneration = 1
            )
            fun ack() {
                sender.onAck(3, "zz", sessionGeneration = 1)
                if (earlyAck) {
                    sender.trackSent(
                        3, first[0], sessionGeneration = 1,
                        epoch = epoch, currentText = "zz"
                    )
                }
            }
            if (partialFirst) {
                partial(); ack()
            } else {
                ack(); partial()
            }
            assertEquals(label, "abcxyp", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            if (!trackedPartial) {
                sender.trackSent(
                    4, second[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "zz"
                )
                assertEquals(
                    label, "abcxyp", sender.ackedBaseline
                )
            }
            val resync = sender.resyncMessages("zz")
            assertEquals(
                label, EditPayload(6, "zz"),
                (resync[0] as KeyboardMessage.Edit).payload
            )
        }
        for (partialFirst in listOf(true, false)) {
            for (earlyAck in listOf(true, false)) {
                for (trackedPartial in listOf(true, false)) {
                    partialAckedNoReset(
                        partialFirst, earlyAck, trackedPartial
                    )
                }
            }
        }

        // The partial sibling is the earlier seq and the later sibling acks
        // first, no reset: the partial still rebuilds before the acked
        // effect.
        val ackBeforePartial = ackedAbcSender()
        val ackBeforeEpoch = ackBeforePartial.currentEpoch()
        val ackBeforeFirst = ackBeforePartial.composeMessages("xy")
        val ackBeforeSecond = ackBeforePartial.composeMessages("pq")
        ackBeforePartial.onAck(4, "zz", sessionGeneration = 1)
        ackBeforePartial.trackSent(
            4, ackBeforeSecond[0], sessionGeneration = 1,
            epoch = ackBeforeEpoch, currentText = "zz"
        )
        assertEquals("abcpq", ackBeforePartial.ackedBaseline)
        ackBeforePartial.onRejected(
            3, appliedText = "x", sessionGeneration = 1
        )
        assertEquals("abcxpq", ackBeforePartial.ackedBaseline)
        assertTrue(ackBeforePartial.awaitingResync)
        ackBeforePartial.trackSent(
            3, ackBeforeFirst[0], sessionGeneration = 1,
            epoch = ackBeforeEpoch, currentText = "zz"
        )
        assertEquals("abcxpq", ackBeforePartial.ackedBaseline)
        val ackBeforeResync = ackBeforePartial.resyncMessages("zz")
        assertEquals(
            EditPayload(6, "zz"),
            (ackBeforeResync[0] as KeyboardMessage.Edit).payload
        )

        // A later same-seq ack supersedes the recorded partial: "pq" landed
        // after all, so its full effect replaces "p" instead of appending to
        // it, no reset needed for the replacement to hold.
        val superseded = ackedAbcSender()
        val supersededEpoch = superseded.currentEpoch()
        val supersededFirst = superseded.composeMessages("xy")
        val supersededSecond = superseded.composeMessages("pq")
        superseded.onRejected(
            4, appliedText = "p", sessionGeneration = 1
        )
        assertEquals("abcp", superseded.ackedBaseline)
        superseded.onAck(4, "zz", sessionGeneration = 1)
        superseded.trackSent(
            4, supersededSecond[0], sessionGeneration = 1,
            epoch = supersededEpoch, currentText = "zz"
        )
        assertEquals("abcpq", superseded.ackedBaseline)
        superseded.onAck(3, "zz", sessionGeneration = 1)
        superseded.trackSent(
            3, supersededFirst[0], sessionGeneration = 1,
            epoch = supersededEpoch, currentText = "zz"
        )
        assertEquals("abcxypq", superseded.ackedBaseline)
        assertTrue(superseded.awaitingResync)

        // A boundary or a second changed-box reset between the two partial
        // folds changes nothing: the recorded effect and origin survive both.
        val boundary = ackedAbcSender()
        val boundaryEpoch = boundary.currentEpoch()
        val boundaryFirst = boundary.composeMessages("xy")
        val boundarySecond = boundary.composeMessages("pq")
        boundary.onRejected(4, appliedText = "p", sessionGeneration = 1)
        assertEquals("abcp", boundary.ackedBaseline)
        boundary.onDisconnect("zz", sessionGeneration = 2)
        boundary.onReconnect("zz", sessionGeneration = 3)
        boundary.onRejected(3, appliedText = "x", sessionGeneration = 1)
        assertEquals("abcxp", boundary.ackedBaseline)
        assertTrue(boundary.awaitingResync)
        boundary.trackSent(
            3, boundaryFirst[0], sessionGeneration = 1,
            epoch = boundaryEpoch, currentText = "zz"
        )
        boundary.trackSent(
            4, boundarySecond[0], sessionGeneration = 1,
            epoch = boundaryEpoch, currentText = "zz"
        )
        assertEquals("abcxp", boundary.ackedBaseline)
        val boundaryResync = boundary.resyncMessages("zz")
        assertEquals(
            EditPayload(5, "zz"),
            (boundaryResync[0] as KeyboardMessage.Edit).payload
        )

        val secondReset = ackedAbcSender()
        val secondResetEpoch = secondReset.currentEpoch()
        val secondResetFirst = secondReset.composeMessages("xy")
        val secondResetSecond = secondReset.composeMessages("pq")
        secondReset.resetBaseline("zz")
        secondReset.onRejected(
            4, appliedText = "p", sessionGeneration = 1
        )
        assertEquals("abcp", secondReset.ackedBaseline)
        secondReset.resetBaseline("ww")
        secondReset.onRejected(
            3, appliedText = "x", sessionGeneration = 1
        )
        assertEquals("abcxp", secondReset.ackedBaseline)
        assertTrue(secondReset.awaitingResync)
        secondReset.trackSent(
            3, secondResetFirst[0], sessionGeneration = 1,
            epoch = secondResetEpoch, currentText = "ww"
        )
        secondReset.trackSent(
            4, secondResetSecond[0], sessionGeneration = 1,
            epoch = secondResetEpoch, currentText = "ww"
        )
        assertEquals("abcxp", secondReset.ackedBaseline)
        val secondResetResync = secondReset.resyncMessages("ww")
        assertEquals(
            EditPayload(5, "ww"),
            (secondResetResync[0] as KeyboardMessage.Edit).payload
        )

        // Both partials folded, then a same-seq ack for one of them: its full
        // effect replaces the partial applied part beside the other partial.
        val bothThenAck = ackedAbcSender()
        val bothThenAckEpoch = bothThenAck.currentEpoch()
        val bothThenAckFirst = bothThenAck.composeMessages("xy")
        val bothThenAckSecond = bothThenAck.composeMessages("pq")
        bothThenAck.onRejected(
            4, appliedText = "p", sessionGeneration = 1
        )
        bothThenAck.onRejected(
            3, appliedText = "x", sessionGeneration = 1
        )
        assertEquals("abcxp", bothThenAck.ackedBaseline)
        bothThenAck.onAck(4, "zz", sessionGeneration = 1)
        bothThenAck.trackSent(
            4, bothThenAckSecond[0], sessionGeneration = 1,
            epoch = bothThenAckEpoch, currentText = "zz"
        )
        assertEquals("abcxpq", bothThenAck.ackedBaseline)
        bothThenAck.trackSent(
            3, bothThenAckFirst[0], sessionGeneration = 1,
            epoch = bothThenAckEpoch, currentText = "zz"
        )
        assertEquals("abcxpq", bothThenAck.ackedBaseline)
        assertTrue(bothThenAck.awaitingResync)

        // An acked edit beside a partial insert, both orders, no reset: the
        // edit effect rebuilds in wire order beside the applied part instead
        // of its resulting text superseding it.
        val editAckAfterPartial = ackedAbcSender()
        val editAckEpoch = editAckAfterPartial.currentEpoch()
        val editAckCompose = editAckAfterPartial.composeMessages("xy")
        val editAckEdit = editAckAfterPartial.onLiveTextChanged("abpq")
        editAckAfterPartial.onRejected(
            3, appliedText = "x", sessionGeneration = 1
        )
        assertEquals("abcx", editAckAfterPartial.ackedBaseline)
        editAckAfterPartial.onAck(4, "zz", sessionGeneration = 1)
        editAckAfterPartial.trackSent(
            4, editAckEdit[0], sessionGeneration = 1,
            epoch = editAckEpoch, currentText = "zz"
        )
        assertEquals("abcpq", editAckAfterPartial.ackedBaseline)
        editAckAfterPartial.trackSent(
            3, editAckCompose[0], sessionGeneration = 1,
            epoch = editAckEpoch, currentText = "zz"
        )
        assertEquals("abcpq", editAckAfterPartial.ackedBaseline)

        val editAckBeforePartial = ackedAbcSender()
        val editAckBeforeEpoch = editAckBeforePartial.currentEpoch()
        val editAckBeforeCompose =
            editAckBeforePartial.composeMessages("xy")
        val editAckBeforeEdit =
            editAckBeforePartial.onLiveTextChanged("abpq")
        editAckBeforePartial.onAck(4, "zz", sessionGeneration = 1)
        editAckBeforePartial.trackSent(
            4, editAckBeforeEdit[0], sessionGeneration = 1,
            epoch = editAckBeforeEpoch, currentText = "zz"
        )
        assertEquals("abpq", editAckBeforePartial.ackedBaseline)
        editAckBeforePartial.onRejected(
            3, appliedText = "x", sessionGeneration = 1
        )
        assertEquals("abcpq", editAckBeforePartial.ackedBaseline)
        editAckBeforePartial.trackSent(
            3, editAckBeforeCompose[0], sessionGeneration = 1,
            epoch = editAckBeforeEpoch, currentText = "zz"
        )
        assertEquals("abcpq", editAckBeforePartial.ackedBaseline)

        // Same-chain partial edits in reverse fold order: "abcd" (3) applied
        // "d", "abcde" (4) applied "e"; both applied parts rebuild in wire
        // order.
        for (tracked in listOf(true, false)) {
            val label = "same-chain tracked=$tracked"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val firstEdit = sender.onLiveTextChanged("abcd")
            val secondEdit = sender.onLiveTextChanged("abcde")
            if (tracked) {
                sender.trackSent(
                    3, firstEdit[0], sessionGeneration = 1,
                    epoch = epoch
                )
                sender.trackSent(
                    4, secondEdit[0], sessionGeneration = 1,
                    epoch = epoch
                )
            }
            sender.onRejected(
                4, appliedText = "e", sessionGeneration = 1
            )
            sender.onRejected(
                3, appliedText = "d", sessionGeneration = 1
            )
            assertEquals(label, "abcde", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            if (!tracked) {
                sender.trackSent(
                    3, firstEdit[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "zz"
                )
                sender.trackSent(
                    4, secondEdit[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "zz"
                )
                assertEquals(label, "abcde", sender.ackedBaseline)
            }
        }

        // A contradictory partial rejection for a message already acked is
        // ignored: it neither folds its applied part over the confirmed text
        // nor re-arms resync, tracked or early-ack revealed.
        val contradictory = ackedAbcSender()
        val contradictoryMessages =
            contradictory.onLiveTextChanged("abcd")
        contradictory.trackSent(
            3, contradictoryMessages[0], sessionGeneration = 1,
            epoch = contradictory.currentEpoch()
        )
        contradictory.onAck(3, "abcd", sessionGeneration = 1)
        assertEquals("abcd", contradictory.ackedBaseline)
        assertFalse(contradictory.awaitingResync)
        contradictory.onRejected(
            3, appliedText = "d", sessionGeneration = 1
        )
        assertEquals("abcd", contradictory.ackedBaseline)
        assertFalse(contradictory.awaitingResync)

        val contradictoryEarly = ackedAbcSender()
        val contradictoryEarlyEpoch =
            contradictoryEarly.currentEpoch()
        val contradictoryEarlyMessages =
            contradictoryEarly.onLiveTextChanged("abcd")
        contradictoryEarly.onAck(3, "abcd", sessionGeneration = 1)
        contradictoryEarly.trackSent(
            3, contradictoryEarlyMessages[0],
            sessionGeneration = 1, epoch = contradictoryEarlyEpoch,
            currentText = "abcd"
        )
        assertEquals("abcd", contradictoryEarly.ackedBaseline)
        contradictoryEarly.onRejected(
            3, appliedText = "d", sessionGeneration = 1
        )
        assertEquals("abcd", contradictoryEarly.ackedBaseline)
    }

    @Test
    fun probeRound26ExactBoxSettleSiblingAck() {
        // An exact-box reset / disconnect / reconnect in the middle settled
        // the early partial and cleared the capture, erasing the recorded
        // cumulative effect while the sibling outcome was still unknown.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }

        // Compose siblings "xy" (seq 3) and "pq" (seq 4); "pq" partly applied
        // ("p", acked "abcp", recorded as a cumulative effect beside the
        // unknown "xy").
        fun exactBox(kind: String, siblingTracked: Boolean) {
            val label = "kind=$kind tracked=$siblingTracked"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val first = sender.composeMessages("xy")
            val second = sender.composeMessages("pq")
            if (siblingTracked) {
                sender.trackSent(
                    3, first[0], sessionGeneration = 1,
                    epoch = epoch
                )
            }
            sender.onRejected(
                4, appliedText = "p", sessionGeneration = 1
            )
            assertEquals(label, "abcp", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            var resyncGeneration = 1L
            var resyncSeq = 5L
            when (kind) {
                "reset" -> sender.resetBaseline("abcp")
                "disconnect" -> {
                    sender.onDisconnect(
                        "abcp", sessionGeneration = 2
                    )
                    assertTrue(label, sender.awaitingResync)
                    sender.onReconnect(
                        "abcp", sessionGeneration = 3
                    )
                    resyncGeneration = 3
                    resyncSeq = 2
                }
                else -> {
                    sender.onDisconnect(
                        "zz", sessionGeneration = 2
                    )
                    sender.onReconnect(
                        "abcp", sessionGeneration = 3
                    )
                    resyncGeneration = 3
                    resyncSeq = 2
                }
            }
            assertEquals(label, "abcp", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            sender.onAck(3, "zz", sessionGeneration = 1)
            if (!siblingTracked) {
                sender.trackSent(
                    3, first[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "zz"
                )
            }
            assertEquals(label, "abcxyp", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            // The settled partial's late track changes nothing: its applied
            // part is already recorded.
            sender.trackSent(
                4, second[0], sessionGeneration = 1,
                epoch = epoch, currentText = "zz"
            )
            assertEquals(label, "abcxyp", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            val resync = sender.resyncMessages("zz")
            assertEquals(
                label, EditPayload(6, "zz"),
                (resync[0] as KeyboardMessage.Edit).payload
            )
            sender.trackSent(
                resyncSeq, resync[0],
                sessionGeneration = resyncGeneration,
                epoch = sender.currentEpoch()
            )
            sender.onAck(
                resyncSeq, "zz",
                sessionGeneration = resyncGeneration
            )
            assertEquals(label, "zz", sender.ackedBaseline)
            assertFalse(label, sender.awaitingResync)
        }
        for (kind in listOf("reset", "disconnect", "reconnect")) {
            for (siblingTracked in listOf(true, false)) {
                exactBox(kind, siblingTracked)
            }
        }

        // False-clean form: the tracked sibling ack arrives with the box
        // holding the compose text alone.
        val falseClean = ackedAbcSender()
        val falseCleanEpoch = falseClean.currentEpoch()
        val falseCleanFirst = falseClean.composeMessages("xy")
        val falseCleanSecond = falseClean.composeMessages("pq")
        falseClean.trackSent(
            3, falseCleanFirst[0], sessionGeneration = 1,
            epoch = falseCleanEpoch
        )
        falseClean.onRejected(
            4, appliedText = "p", sessionGeneration = 1
        )
        falseClean.resetBaseline("abcp")
        falseClean.onAck(3, "xy", sessionGeneration = 1)
        assertEquals("abcxyp", falseClean.ackedBaseline)
        assertTrue(falseClean.awaitingResync)
        falseClean.trackSent(
            4, falseCleanSecond[0], sessionGeneration = 1,
            epoch = falseCleanEpoch, currentText = "xy"
        )
        assertEquals("abcxyp", falseClean.ackedBaseline)
        assertTrue(falseClean.awaitingResync)

        // The sibling is partly applied after the exact reset instead of
        // acking: both applied parts rebuild in wire order, "abcxp", never
        // "abcpx".
        val partialSibling = ackedAbcSender()
        val partialEpoch = partialSibling.currentEpoch()
        val partialFirst = partialSibling.composeMessages("xy")
        val partialSecond = partialSibling.composeMessages("pq")
        partialSibling.onRejected(
            4, appliedText = "p", sessionGeneration = 1
        )
        partialSibling.resetBaseline("abcp")
        partialSibling.onRejected(
            3, appliedText = "x", sessionGeneration = 1
        )
        assertEquals("abcxp", partialSibling.ackedBaseline)
        assertTrue(partialSibling.awaitingResync)
        partialSibling.trackSent(
            3, partialFirst[0], sessionGeneration = 1,
            epoch = partialEpoch, currentText = "zz"
        )
        partialSibling.trackSent(
            4, partialSecond[0], sessionGeneration = 1,
            epoch = partialEpoch, currentText = "zz"
        )
        assertEquals("abcxp", partialSibling.ackedBaseline)
        val partialResync = partialSibling.resyncMessages("zz")
        assertEquals(
            EditPayload(5, "zz"),
            (partialResync[0] as KeyboardMessage.Edit).payload
        )

        // Sibling generated after the partial folded (no cumulative effect
        // recorded yet), exact reset, then its ack: the capture the reset
        // armed is the sibling's base and must survive the settle.
        val afterPartial = ackedAbcSender()
        val afterEpoch = afterPartial.currentEpoch()
        val afterFirst = afterPartial.composeMessages("pq")
        afterPartial.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        assertEquals("abcp", afterPartial.ackedBaseline)
        val afterSecond = afterPartial.composeMessages("xy")
        afterPartial.resetBaseline("abcp")
        assertTrue(afterPartial.awaitingResync)
        afterPartial.onAck(4, "zz", sessionGeneration = 1)
        afterPartial.trackSent(
            4, afterSecond[0], sessionGeneration = 1,
            epoch = afterEpoch, currentText = "zz"
        )
        assertEquals("abcpxy", afterPartial.ackedBaseline)
        assertTrue(afterPartial.awaitingResync)
        afterPartial.trackSent(
            3, afterFirst[0], sessionGeneration = 1,
            epoch = afterEpoch, currentText = "zz"
        )
        assertEquals("abcpxy", afterPartial.ackedBaseline)
        val afterResync = afterPartial.resyncMessages("zz")
        assertEquals(
            EditPayload(6, "zz"),
            (afterResync[0] as KeyboardMessage.Edit).payload
        )

        // Sibling full rejection / send failure after the exact reset:
        // nothing of it landed, the partial applied part stands, and Resync
        // diffs from it.
        val rejectedSibling = ackedAbcSender()
        val rejectedEpoch = rejectedSibling.currentEpoch()
        val rejectedFirst = rejectedSibling.composeMessages("xy")
        val rejectedSecond = rejectedSibling.composeMessages("pq")
        rejectedSibling.trackSent(
            3, rejectedFirst[0], sessionGeneration = 1,
            epoch = rejectedEpoch
        )
        rejectedSibling.onRejected(
            4, appliedText = "p", sessionGeneration = 1
        )
        rejectedSibling.resetBaseline("abcp")
        rejectedSibling.onRejected(3, sessionGeneration = 1)
        assertEquals("abcp", rejectedSibling.ackedBaseline)
        assertTrue(rejectedSibling.awaitingResync)
        rejectedSibling.trackSent(
            4, rejectedSecond[0], sessionGeneration = 1,
            epoch = rejectedEpoch, currentText = "zz"
        )
        val rejectedResync = rejectedSibling.resyncMessages("zz")
        assertEquals(
            EditPayload(4, "zz"),
            (rejectedResync[0] as KeyboardMessage.Edit).payload
        )

        val failedSibling = ackedAbcSender()
        val failedEpoch = failedSibling.currentEpoch()
        val failedFirst = failedSibling.composeMessages("xy")
        val failedSecond = failedSibling.composeMessages("pq")
        failedSibling.onRejected(
            4, appliedText = "p", sessionGeneration = 1
        )
        failedSibling.resetBaseline("abcp")
        failedSibling.onSendFailed(
            sessionGeneration = 1, failedMessages = failedFirst
        )
        assertEquals("abcp", failedSibling.ackedBaseline)
        assertTrue(failedSibling.awaitingResync)
        failedSibling.trackSent(
            4, failedSecond[0], sessionGeneration = 1,
            epoch = failedEpoch, currentText = "zz"
        )
        val failedResync = failedSibling.resyncMessages("zz")
        assertEquals(
            EditPayload(4, "zz"),
            (failedResync[0] as KeyboardMessage.Edit).payload
        )
    }

    @Test
    fun probeRound27ConsistentSiblingSettleSettledPartialAck() {
        // Bug 1: the early partial's applied part ("p") is consistent with
        // both the sibling compose "px" (seq 3) and the rejected compose "pq"
        // (seq 4), so capture took the oldest consistent identity, the
        // sibling.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }

        // Sibling ack before the partial's late track.
        val ackFirst = ackedAbcSender()
        val ackFirstEpoch = ackFirst.currentEpoch()
        val ackFirstSibling = ackFirst.composeMessages("px")
        val ackFirstPartial = ackFirst.composeMessages("pq")
        ackFirst.onRejected(
            4, appliedText = "p", sessionGeneration = 1
        )
        assertEquals("abcp", ackFirst.ackedBaseline)
        ackFirst.resetBaseline("abcp")
        assertTrue(ackFirst.awaitingResync)
        ackFirst.onAck(3, "abcp", sessionGeneration = 1)
        assertEquals("abcp", ackFirst.ackedBaseline)
        assertTrue(ackFirst.awaitingResync)
        ackFirst.trackSent(
            4, ackFirstPartial[0], sessionGeneration = 1,
            epoch = ackFirstEpoch, currentText = "abcp"
        )
        assertEquals("abcp", ackFirst.ackedBaseline)
        assertTrue(ackFirst.awaitingResync)
        ackFirst.trackSent(
            3, ackFirstSibling[0], sessionGeneration = 1,
            epoch = ackFirstEpoch, currentText = "abcp"
        )
        assertEquals("abcpxp", ackFirst.ackedBaseline)
        assertTrue(ackFirst.awaitingResync)
        val ackFirstResync = ackFirst.resyncMessages("zz")
        assertEquals(
            EditPayload(6, "zz"),
            (ackFirstResync[0] as KeyboardMessage.Edit).payload
        )

        // Sibling ack after the partial's late track, and an exact-box reset
        // in between must not declare clean over the still-unknown sibling.
        val ackLast = ackedAbcSender()
        val ackLastEpoch = ackLast.currentEpoch()
        val ackLastSibling = ackLast.composeMessages("px")
        val ackLastPartial = ackLast.composeMessages("pq")
        ackLast.onRejected(
            4, appliedText = "p", sessionGeneration = 1
        )
        ackLast.resetBaseline("abcp")
        ackLast.trackSent(
            4, ackLastPartial[0], sessionGeneration = 1,
            epoch = ackLastEpoch, currentText = "abcp"
        )
        ackLast.resetBaseline("abcp")
        assertEquals("abcp", ackLast.ackedBaseline)
        assertTrue(ackLast.awaitingResync)
        ackLast.onAck(3, "abcp", sessionGeneration = 1)
        assertEquals("abcp", ackLast.ackedBaseline)
        assertTrue(ackLast.awaitingResync)
        ackLast.trackSent(
            3, ackLastSibling[0], sessionGeneration = 1,
            epoch = ackLastEpoch, currentText = "abcp"
        )
        assertEquals("abcpxp", ackLast.ackedBaseline)
        assertTrue(ackLast.awaitingResync)

        // Bug 2: a same-seq ack after the partial settled (tombstone
        // standing) proves the full message landed after all.
        val settledAck = ackedAbcSender()
        val settledEpoch = settledAck.currentEpoch()
        val settledSibling = settledAck.composeMessages("xy")
        val settledPartial = settledAck.composeMessages("pq")
        settledAck.onRejected(
            4, appliedText = "p", sessionGeneration = 1
        )
        assertEquals("abcp", settledAck.ackedBaseline)
        settledAck.resetBaseline("abcp")
        settledAck.onAck(4, "abcp", sessionGeneration = 1)
        assertEquals("abcp", settledAck.ackedBaseline)
        assertTrue(settledAck.awaitingResync)
        settledAck.trackSent(
            4, settledPartial[0], sessionGeneration = 1,
            epoch = settledEpoch, currentText = "abcp"
        )
        assertEquals("abcpq", settledAck.ackedBaseline)
        assertTrue(settledAck.awaitingResync)
        settledAck.onAck(3, "abcp", sessionGeneration = 1)
        settledAck.trackSent(
            3, settledSibling[0], sessionGeneration = 1,
            epoch = settledEpoch, currentText = "abcp"
        )
        assertEquals("abcxypq", settledAck.ackedBaseline)
        assertTrue(settledAck.awaitingResync)
        val settledResync = settledAck.resyncMessages("zz")
        assertEquals(
            EditPayload(7, "zz"),
            (settledResync[0] as KeyboardMessage.Edit).payload
        )
        settledAck.trackSent(
            5, settledResync[0], sessionGeneration = 1,
            epoch = settledAck.currentEpoch()
        )
        settledAck.onAck(5, "zz", sessionGeneration = 1)
        assertEquals("zz", settledAck.ackedBaseline)
        assertFalse(settledAck.awaitingResync)

        // No sibling: ack after settle, reveal at track.
        val lone = ackedAbcSender()
        val loneEpoch = lone.currentEpoch()
        val lonePartial = lone.composeMessages("pq")
        lone.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        assertEquals("abcp", lone.ackedBaseline)
        lone.resetBaseline("abcp")
        lone.onAck(3, "abcp", sessionGeneration = 1)
        assertEquals("abcp", lone.ackedBaseline)
        assertTrue(lone.awaitingResync)
        lone.trackSent(
            3, lonePartial[0], sessionGeneration = 1,
            epoch = loneEpoch, currentText = "abcp"
        )
        assertEquals("abcpq", lone.ackedBaseline)
        assertTrue(lone.awaitingResync)
        val loneResync = lone.resyncMessages("zz")
        assertEquals(
            EditPayload(5, "zz"),
            (loneResync[0] as KeyboardMessage.Edit).payload
        )

        // Ack after the settled partial's late track: the tracked identity is
        // exact, so the full effect replaces the partial at the ack itself.
        val ackAfterTrack = ackedAbcSender()
        val ackAfterEpoch = ackAfterTrack.currentEpoch()
        val ackAfterPartial = ackAfterTrack.composeMessages("pq")
        ackAfterTrack.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        ackAfterTrack.resetBaseline("abcp")
        ackAfterTrack.trackSent(
            3, ackAfterPartial[0], sessionGeneration = 1,
            epoch = ackAfterEpoch, currentText = "abcp"
        )
        assertEquals("abcp", ackAfterTrack.ackedBaseline)
        ackAfterTrack.onAck(3, "abcp", sessionGeneration = 1)
        assertEquals("abcpq", ackAfterTrack.ackedBaseline)
        assertTrue(ackAfterTrack.awaitingResync)

        // Ambiguous capture, ack after the partial track, sibling still
        // unknown: the full "pq" replaces the partial beside the sibling,
        // whose ack then lands in wire order ahead of it.
        val ambiguousAck = ackedAbcSender()
        val ambiguousEpoch = ambiguousAck.currentEpoch()
        val ambiguousSibling = ambiguousAck.composeMessages("px")
        val ambiguousPartial = ambiguousAck.composeMessages("pq")
        ambiguousAck.onRejected(
            4, appliedText = "p", sessionGeneration = 1
        )
        ambiguousAck.resetBaseline("abcp")
        ambiguousAck.trackSent(
            4, ambiguousPartial[0], sessionGeneration = 1,
            epoch = ambiguousEpoch, currentText = "abcp"
        )
        ambiguousAck.onAck(4, "abcp", sessionGeneration = 1)
        assertEquals("abcpq", ambiguousAck.ackedBaseline)
        assertTrue(ambiguousAck.awaitingResync)
        ambiguousAck.onAck(3, "abcp", sessionGeneration = 1)
        ambiguousAck.trackSent(
            3, ambiguousSibling[0], sessionGeneration = 1,
            epoch = ambiguousEpoch, currentText = "abcp"
        )
        assertEquals("abcpxpq", ambiguousAck.ackedBaseline)
        assertTrue(ambiguousAck.awaitingResync)

        // Sibling resolved before the settled partial's ack: the replacement
        // still rebuilds beside the sibling landing, not over it.
        val siblingFirst = ackedAbcSender()
        val siblingFirstEpoch = siblingFirst.currentEpoch()
        val siblingFirstSibling =
            siblingFirst.composeMessages("xy")
        val siblingFirstPartial =
            siblingFirst.composeMessages("pq")
        siblingFirst.onRejected(
            4, appliedText = "p", sessionGeneration = 1
        )
        siblingFirst.resetBaseline("abcp")
        siblingFirst.onAck(3, "abcp", sessionGeneration = 1)
        siblingFirst.trackSent(
            3, siblingFirstSibling[0], sessionGeneration = 1,
            epoch = siblingFirstEpoch, currentText = "abcp"
        )
        assertEquals("abcxyp", siblingFirst.ackedBaseline)
        siblingFirst.trackSent(
            4, siblingFirstPartial[0], sessionGeneration = 1,
            epoch = siblingFirstEpoch, currentText = "abcp"
        )
        siblingFirst.onAck(4, "abcp", sessionGeneration = 1)
        assertEquals("abcxypq", siblingFirst.ackedBaseline)
        assertTrue(siblingFirst.awaitingResync)

        // Boundary settle, ambiguous capture: disconnect / reconnect at the
        // exact box settles the partial without eating the sibling identity.
        val boundary = ackedAbcSender()
        val boundaryEpoch = boundary.currentEpoch()
        val boundarySibling = boundary.composeMessages("px")
        val boundaryPartial = boundary.composeMessages("pq")
        boundary.onRejected(
            4, appliedText = "p", sessionGeneration = 1
        )
        boundary.onDisconnect("abcp", sessionGeneration = 2)
        boundary.onReconnect("abcp", sessionGeneration = 3)
        assertEquals("abcp", boundary.ackedBaseline)
        assertTrue(boundary.awaitingResync)
        boundary.onAck(3, "abcp", sessionGeneration = 1)
        assertTrue(boundary.awaitingResync)
        boundary.trackSent(
            4, boundaryPartial[0], sessionGeneration = 1,
            epoch = boundaryEpoch, currentText = "abcp"
        )
        assertTrue(boundary.awaitingResync)
        boundary.trackSent(
            3, boundarySibling[0], sessionGeneration = 1,
            epoch = boundaryEpoch, currentText = "abcp"
        )
        assertEquals("abcpxp", boundary.ackedBaseline)
        assertTrue(boundary.awaitingResync)

        // Ambiguous capture on a blocking full rejection: settle at the exact
        // box eats neither identity, the sibling ack reveals, the rejected
        // message's track unregisters only itself.
        val fullAmbiguous = ackedAbcSender()
        val fullEpoch = fullAmbiguous.currentEpoch()
        val fullSibling = fullAmbiguous.composeMessages("px")
        val fullRejected = fullAmbiguous.composeMessages("pq")
        fullAmbiguous.onRejected(4, sessionGeneration = 1)
        fullAmbiguous.resetBaseline("abc")
        fullAmbiguous.onAck(3, "abc", sessionGeneration = 1)
        assertTrue(fullAmbiguous.awaitingResync)
        fullAmbiguous.trackSent(
            4, fullRejected[0], sessionGeneration = 1,
            epoch = fullEpoch, currentText = "abc"
        )
        assertTrue(fullAmbiguous.awaitingResync)
        fullAmbiguous.trackSent(
            3, fullSibling[0], sessionGeneration = 1,
            epoch = fullEpoch, currentText = "abc"
        )
        assertEquals("abcpx", fullAmbiguous.ackedBaseline)
        assertTrue(fullAmbiguous.awaitingResync)

        // Boundary settle, settled partial ack from the old generation after
        // reconnect: retained, reveal at the late track replaces the partial
        // effect.
        val boundaryAck = ackedAbcSender()
        val boundaryAckEpoch = boundaryAck.currentEpoch()
        val boundaryAckPartial = boundaryAck.composeMessages("pq")
        boundaryAck.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        boundaryAck.onDisconnect("abcp", sessionGeneration = 2)
        boundaryAck.onReconnect("abcp", sessionGeneration = 3)
        // Settled at the exact box: clean until the same-seq ack re-arms it
        // below.
        assertFalse(boundaryAck.awaitingResync)
        boundaryAck.onAck(3, "abcp", sessionGeneration = 1)
        assertEquals("abcp", boundaryAck.ackedBaseline)
        assertTrue(boundaryAck.awaitingResync)
        boundaryAck.trackSent(
            3, boundaryAckPartial[0], sessionGeneration = 1,
            epoch = boundaryAckEpoch, currentText = "abcp"
        )
        assertEquals("abcpq", boundaryAck.ackedBaseline)
        assertTrue(boundaryAck.awaitingResync)

        // A later sibling ack (higher seq) first, then the settled partial's
        // ack, track before and after the ack: not stale, full effect
        // replaces the partial beside the sibling landing.
        fun laterSiblingAck(trackFirst: Boolean) {
            val label = "trackFirst=$trackFirst"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val partial = sender.composeMessages("pq")
            sender.onRejected(
                3, appliedText = "p", sessionGeneration = 1
            )
            val sibling = sender.composeMessages("xy")
            sender.resetBaseline("abcp")
            sender.onAck(4, "abcp", sessionGeneration = 1)
            sender.trackSent(
                4, sibling[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcp"
            )
            assertEquals(label, "abcpxy", sender.ackedBaseline)
            if (trackFirst) {
                sender.trackSent(
                    3, partial[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "abcp"
                )
            }
            sender.onAck(3, "abcp", sessionGeneration = 1)
            assertTrue(label, sender.awaitingResync)
            if (!trackFirst) {
                assertEquals(label, "abcpxy", sender.ackedBaseline)
                sender.trackSent(
                    3, partial[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "abcp"
                )
            }
            assertEquals(label, "abcpqxy", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
        }
        laterSiblingAck(trackFirst = true)
        laterSiblingAck(trackFirst = false)

        // Backspaces in the applied part: the full edit replaces the partial
        // edit from the fold origin.
        val backspacePartial = ackedAbcSender()
        val backspaceEpoch = backspacePartial.currentEpoch()
        val backspaceEdit = backspacePartial.onLiveTextChanged("xy")
        backspacePartial.onRejected(
            3, appliedBackspaces = 2, appliedText = "x",
            sessionGeneration = 1
        )
        assertEquals("ax", backspacePartial.ackedBaseline)
        backspacePartial.resetBaseline("ax")
        backspacePartial.onAck(3, "ax", sessionGeneration = 1)
        assertTrue(backspacePartial.awaitingResync)
        backspacePartial.trackSent(
            3, backspaceEdit[0], sessionGeneration = 1,
            epoch = backspaceEpoch, currentText = "ax"
        )
        assertEquals("xy", backspacePartial.ackedBaseline)
        assertTrue(backspacePartial.awaitingResync)

        // The remainder already landed via a later diff and that ack settled
        // the partial: a same-seq ack after it proves the full message landed
        // before that diff too.
        val remainderLanded = ackedAbcSender()
        val remainderEpoch = remainderLanded.currentEpoch()
        val remainderPartial = remainderLanded.composeMessages("pq")
        remainderLanded.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        val remainder = remainderLanded.onLiveTextChanged("abcpq")
        remainderLanded.trackSent(
            4, remainder[0], sessionGeneration = 1,
            epoch = remainderEpoch
        )
        remainderLanded.onAck(4, "abcpq", sessionGeneration = 1)
        assertEquals("abcpq", remainderLanded.ackedBaseline)
        assertFalse(remainderLanded.awaitingResync)
        remainderLanded.trackSent(
            3, remainderPartial[0], sessionGeneration = 1,
            epoch = remainderEpoch, currentText = "abcpq"
        )
        remainderLanded.onAck(3, "abcpq", sessionGeneration = 1)
        assertEquals("abcpqq", remainderLanded.ackedBaseline)
        assertTrue(remainderLanded.awaitingResync)

        // Confirmed past the partial landing by a Resync ack: the settled
        // partial's same-seq ack is stale there and must not regress the
        // confirmed text.
        val superseded = ackedAbcSender()
        val supersededEpoch = superseded.currentEpoch()
        val supersededPartial = superseded.composeMessages("pq")
        superseded.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        superseded.resetBaseline("abcp")
        val supersededResync = superseded.resyncMessages("zz")
        superseded.trackSent(
            4, supersededResync[0], sessionGeneration = 1,
            epoch = superseded.currentEpoch()
        )
        superseded.onAck(4, "zz", sessionGeneration = 1)
        assertEquals("zz", superseded.ackedBaseline)
        assertFalse(superseded.awaitingResync)
        superseded.trackSent(
            3, supersededPartial[0], sessionGeneration = 1,
            epoch = supersededEpoch, currentText = "zz"
        )
        superseded.onAck(3, "zz", sessionGeneration = 1)
        assertEquals("zz", superseded.ackedBaseline)
        assertFalse(superseded.awaitingResync)
    }

    @Test
    fun probeRound28FullSettleAndLaterLandingSettledAck() {
        // Bug 1: a full rejection (nothing applied) that settles at the exact
        // box was not retained, so its same-seq ack after the settle
        // tombstone was dropped as a resolved duplicate and the full message
        // was lost.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }

        // Lone full rejection, ack before and after track.
        for (trackFirst in listOf(false, true)) {
            val label = "lone full trackFirst=$trackFirst"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val rejected = sender.composeMessages("pq")
            sender.onRejected(3, sessionGeneration = 1)
            sender.resetBaseline("abc")
            assertEquals(label, "abc", sender.ackedBaseline)
            assertFalse(label, sender.awaitingResync)
            if (trackFirst) {
                sender.trackSent(
                    3, rejected[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "abc"
                )
            }
            sender.onAck(3, "abc", sessionGeneration = 1)
            assertTrue(label, sender.awaitingResync)
            if (!trackFirst) {
                assertEquals(label, "abc", sender.ackedBaseline)
                sender.trackSent(
                    3, rejected[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "abc"
                )
            }
            assertEquals(label, "abcpq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            val resync = sender.resyncMessages("zz")
            assertEquals(
                label, EditPayload(5, "zz"),
                (resync[0] as KeyboardMessage.Edit).payload
            )
        }

        // Full rejection beside a sibling: the sibling confirms or partly
        // folds after the settle, then the settled message's ack lands in
        // wire order.
        for (siblingPartial in listOf(false, true)) {
            val label = "full siblingPartial=$siblingPartial"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val sibling = sender.composeMessages("xy")
            val rejected = sender.composeMessages("pq")
            sender.onRejected(4, sessionGeneration = 1)
            sender.resetBaseline("abc")
            assertTrue(label, sender.awaitingResync)
            if (siblingPartial) {
                sender.onRejected(
                    3, appliedText = "x", sessionGeneration = 1
                )
                assertEquals(label, "abcx", sender.ackedBaseline)
            } else {
                sender.onAck(3, "abc", sessionGeneration = 1)
                sender.trackSent(
                    3, sibling[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "abc"
                )
                assertEquals(label, "abcxy", sender.ackedBaseline)
            }
            sender.trackSent(
                4, rejected[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abc"
            )
            sender.onAck(4, "abc", sessionGeneration = 1)
            assertEquals(
                label,
                if (siblingPartial) "abcxpq" else "abcxypq",
                sender.ackedBaseline
            )
            assertTrue(label, sender.awaitingResync)
        }

        // Later sibling (higher seq) confirms / folds after a full settle:
        // wire order is "pq" before it.
        for (siblingPartial in listOf(false, true)) {
            val label = "full later siblingPartial=$siblingPartial"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val rejected = sender.composeMessages("pq")
            val sibling = sender.composeMessages("xy")
            sender.onRejected(3, sessionGeneration = 1)
            sender.resetBaseline("abc")
            if (siblingPartial) {
                sender.onRejected(
                    4, appliedText = "x", sessionGeneration = 1
                )
                assertEquals(label, "abcx", sender.ackedBaseline)
            } else {
                sender.onAck(4, "abc", sessionGeneration = 1)
                sender.trackSent(
                    4, sibling[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "abc"
                )
                assertEquals(label, "abcxy", sender.ackedBaseline)
            }
            sender.onAck(3, "abc", sessionGeneration = 1)
            sender.trackSent(
                3, rejected[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abc"
            )
            assertEquals(
                label,
                if (siblingPartial) "abcpqx" else "abcpqxy",
                sender.ackedBaseline
            )
            assertTrue(label, sender.awaitingResync)
        }

        // Partial settle, then a fresh Live append confirms or partly folds:
        // the later landing is in the snapshot, so the settled ack keeps "q"
        // ahead of it.
        for (laterPartial in listOf(false, true)) {
            val label = "partial live laterPartial=$laterPartial"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val partial = sender.composeMessages("pq")
            sender.onRejected(
                3, appliedText = "p", sessionGeneration = 1
            )
            sender.resetBaseline("abcp")
            val later = sender.onLiveTextChanged("abcpxy")
            sender.trackSent(
                4, later[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            if (laterPartial) {
                sender.onRejected(
                    4, appliedText = "x", sessionGeneration = 1
                )
                assertEquals(label, "abcpx", sender.ackedBaseline)
            } else {
                sender.onAck(4, "abcpxy", sessionGeneration = 1)
                assertEquals(label, "abcpxy", sender.ackedBaseline)
            }
            sender.trackSent(
                3, partial[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpxy"
            )
            sender.onAck(3, "abcpxy", sessionGeneration = 1)
            assertEquals(
                label,
                if (laterPartial) "abcpqx" else "abcpqxy",
                sender.ackedBaseline
            )
            assertTrue(label, sender.awaitingResync)
        }

        // Partial settle, then a fresh compose confirms: its landing is
        // cumulative beside the partial, and the settled ack still replaces
        // "p" with "pq".
        val composeLater = ackedAbcSender()
        val composeEpoch = composeLater.currentEpoch()
        val composePartial = composeLater.composeMessages("pq")
        composeLater.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        composeLater.resetBaseline("abcp")
        val composeSibling = composeLater.composeMessages("xy")
        composeLater.trackSent(
            4, composeSibling[0], sessionGeneration = 1,
            epoch = composeLater.currentEpoch()
        )
        composeLater.onAck(4, "abcp", sessionGeneration = 1)
        assertEquals("abcpxy", composeLater.ackedBaseline)
        composeLater.onAck(3, "abcp", sessionGeneration = 1)
        composeLater.trackSent(
            3, composePartial[0], sessionGeneration = 1,
            epoch = composeEpoch, currentText = "abcp"
        )
        assertEquals("abcpqxy", composeLater.ackedBaseline)
        assertTrue(composeLater.awaitingResync)

        // Declaration standing over a still-unknown sibling: the sibling
        // confirms / folds after the settle and the settled ack applies in
        // wire order beside it, for a partial and for a full rejection alike.
        for (full in listOf(false, true)) {
            for (siblingPartial in listOf(false, true)) {
                val label = "declared full=$full " +
                    "siblingPartial=$siblingPartial"
                val sender = ackedAbcSender()
                val epoch = sender.currentEpoch()
                val sibling = sender.composeMessages("xy")
                val settled = sender.composeMessages("pq")
                if (full) {
                    sender.onRejected(4, sessionGeneration = 1)
                    sender.resetBaseline("abc")
                } else {
                    sender.onRejected(
                        4, appliedText = "p",
                        sessionGeneration = 1
                    )
                    sender.resetBaseline("abcp")
                }
                sender.resetBaseline("zz")
                assertEquals(label, "zz", sender.ackedBaseline)
                assertTrue(label, sender.awaitingResync)
                if (siblingPartial) {
                    sender.onRejected(
                        3, appliedText = "x",
                        sessionGeneration = 1
                    )
                } else {
                    sender.onAck(3, "zz", sessionGeneration = 1)
                    sender.trackSent(
                        3, sibling[0], sessionGeneration = 1,
                        epoch = epoch, currentText = "zz"
                    )
                }
                assertEquals(
                    label,
                    when {
                        full && siblingPartial -> "abcx"
                        full -> "abcxy"
                        siblingPartial -> "abcxp"
                        else -> "abcxyp"
                    },
                    sender.ackedBaseline
                )
                sender.trackSent(
                    4, settled[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "zz"
                )
                sender.onAck(4, "zz", sessionGeneration = 1)
                assertEquals(
                    label,
                    if (siblingPartial) "abcxpq" else "abcxypq",
                    sender.ackedBaseline
                )
                assertTrue(label, sender.awaitingResync)
            }
        }

        // Tracked sibling outcomes after the settle, and the settled ack
        // arriving before the later landing with its track after it: same
        // wire-order landing.
        for (siblingPartial in listOf(false, true)) {
            val label = "tracked siblingPartial=$siblingPartial"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val sibling = sender.composeMessages("xy")
            val settled = sender.composeMessages("pq")
            sender.trackSent(
                3, sibling[0], sessionGeneration = 1,
                epoch = epoch
            )
            sender.onRejected(
                4, appliedText = "p", sessionGeneration = 1
            )
            sender.resetBaseline("abcp")
            if (siblingPartial) {
                sender.onRejected(
                    3, appliedText = "x", sessionGeneration = 1
                )
                assertEquals(label, "abcxp", sender.ackedBaseline)
            } else {
                sender.onAck(3, "abcp", sessionGeneration = 1)
                assertEquals(label, "abcxyp", sender.ackedBaseline)
            }
            sender.onAck(4, "abcp", sessionGeneration = 1)
            sender.trackSent(
                4, settled[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcp"
            )
            assertEquals(
                label,
                if (siblingPartial) "abcxpq" else "abcxypq",
                sender.ackedBaseline
            )
            assertTrue(label, sender.awaitingResync)
        }

        val ackBeforeLater = ackedAbcSender()
        val ackBeforeEpoch = ackBeforeLater.currentEpoch()
        val ackBeforePartial = ackBeforeLater.composeMessages("pq")
        ackBeforeLater.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        ackBeforeLater.resetBaseline("abcp")
        ackBeforeLater.onAck(3, "abcp", sessionGeneration = 1)
        assertTrue(ackBeforeLater.awaitingResync)
        val ackBeforeLive =
            ackBeforeLater.onLiveTextChanged("abcpxy")
        ackBeforeLater.trackSent(
            4, ackBeforeLive[0], sessionGeneration = 1,
            epoch = ackBeforeLater.currentEpoch()
        )
        ackBeforeLater.onAck(4, "abcpxy", sessionGeneration = 1)
        assertEquals("abcpxy", ackBeforeLater.ackedBaseline)
        ackBeforeLater.trackSent(
            3, ackBeforePartial[0], sessionGeneration = 1,
            epoch = ackBeforeEpoch, currentText = "abcpxy"
        )
        assertEquals("abcpqxy", ackBeforeLater.ackedBaseline)
        assertTrue(ackBeforeLater.awaitingResync)

        // Boundary settle (full and partial), sibling ack from the old
        // generation after reconnect, then the settled ack: cumulative in
        // wire order.
        for (full in listOf(false, true)) {
            val label = "boundary full=$full"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val sibling = sender.composeMessages("xy")
            val settled = sender.composeMessages("pq")
            if (full) {
                sender.onRejected(4, sessionGeneration = 1)
            } else {
                sender.onRejected(
                    4, appliedText = "p", sessionGeneration = 1
                )
            }
            val exactBox = if (full) "abc" else "abcp"
            sender.onDisconnect(exactBox, sessionGeneration = 2)
            sender.onReconnect(exactBox, sessionGeneration = 3)
            assertEquals(label, exactBox, sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            sender.onAck(3, exactBox, sessionGeneration = 1)
            sender.trackSent(
                3, sibling[0], sessionGeneration = 1,
                epoch = epoch, currentText = exactBox
            )
            assertEquals(
                label,
                if (full) "abcxy" else "abcxyp",
                sender.ackedBaseline
            )
            sender.onAck(4, exactBox, sessionGeneration = 1)
            sender.trackSent(
                4, settled[0], sessionGeneration = 1,
                epoch = epoch, currentText = exactBox
            )
            assertEquals(label, "abcxypq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
        }

        // Ambiguous capture on a full rejection: settle eats neither
        // identity, the sibling ack reveals beside the empty applied effect,
        // and the settled ack then lands its full effect after it.
        val ambiguousFull = ackedAbcSender()
        val ambiguousEpoch = ambiguousFull.currentEpoch()
        val ambiguousSibling = ambiguousFull.composeMessages("px")
        val ambiguousRejected = ambiguousFull.composeMessages("pq")
        ambiguousFull.onRejected(4, sessionGeneration = 1)
        ambiguousFull.resetBaseline("abc")
        ambiguousFull.onAck(3, "abc", sessionGeneration = 1)
        ambiguousFull.trackSent(
            3, ambiguousSibling[0], sessionGeneration = 1,
            epoch = ambiguousEpoch, currentText = "abc"
        )
        assertEquals("abcpx", ambiguousFull.ackedBaseline)
        ambiguousFull.onAck(4, "abc", sessionGeneration = 1)
        ambiguousFull.trackSent(
            4, ambiguousRejected[0], sessionGeneration = 1,
            epoch = ambiguousEpoch, currentText = "abc"
        )
        assertEquals("abcpxpq", ambiguousFull.ackedBaseline)
        assertTrue(ambiguousFull.awaitingResync)

        // Full rejection of an edit with backspaces: the settled ack reveals
        // the whole edit from the snapshot origin, not its resulting fragment
        // alone beside a later append.
        val editFull = ackedAbcSender()
        val editEpoch = editFull.currentEpoch()
        val editRejected = editFull.onLiveTextChanged("xy")
        editFull.onRejected(3, sessionGeneration = 1)
        editFull.resetBaseline("abc")
        val editLater = editFull.onLiveTextChanged("abcxy")
        editFull.trackSent(
            4, editLater[0], sessionGeneration = 1,
            epoch = editFull.currentEpoch()
        )
        editFull.onAck(4, "abcxy", sessionGeneration = 1)
        assertEquals("abcxy", editFull.ackedBaseline)
        editFull.onAck(3, "abcxy", sessionGeneration = 1)
        editFull.trackSent(
            3, editRejected[0], sessionGeneration = 1,
            epoch = editEpoch, currentText = "abcxy"
        )
        // Wire order: delete "abc" insert "xy", then the later append "xy"
        // lands on it.
        assertEquals("xyxy", editFull.ackedBaseline)
        assertTrue(editFull.awaitingResync)

        // Two settled records (partial "xy", full "pq") beside one later
        // landing: both snapshots seed, and both settled acks land in wire
        // order.
        val twoSettled = ackedAbcSender()
        val twoEpoch = twoSettled.currentEpoch()
        val twoPartial = twoSettled.composeMessages("xy")
        val twoFull = twoSettled.composeMessages("pq")
        twoSettled.onRejected(
            3, appliedText = "x", sessionGeneration = 1
        )
        twoSettled.onRejected(4, sessionGeneration = 1)
        twoSettled.resetBaseline("abcx")
        val twoLater = twoSettled.onLiveTextChanged("abcxmn")
        twoSettled.trackSent(
            5, twoLater[0], sessionGeneration = 1,
            epoch = twoSettled.currentEpoch()
        )
        twoSettled.onAck(5, "abcxmn", sessionGeneration = 1)
        assertEquals("abcxmn", twoSettled.ackedBaseline)
        twoSettled.onAck(4, "abcxmn", sessionGeneration = 1)
        twoSettled.trackSent(
            4, twoFull[0], sessionGeneration = 1,
            epoch = twoEpoch, currentText = "abcxmn"
        )
        assertEquals("abcxpqmn", twoSettled.ackedBaseline)
        twoSettled.onAck(3, "abcxmn", sessionGeneration = 1)
        twoSettled.trackSent(
            3, twoPartial[0], sessionGeneration = 1,
            epoch = twoEpoch, currentText = "abcxmn"
        )
        assertEquals("abcxypqmn", twoSettled.ackedBaseline)
        assertTrue(twoSettled.awaitingResync)

        // A Resync partial fold never completes the declaration: the settled
        // ack after it reveals exactly beside the fold.
        val resyncPartial = ackedAbcSender()
        val resyncPartialEpoch = resyncPartial.currentEpoch()
        val resyncPartialSettled =
            resyncPartial.composeMessages("pq")
        resyncPartial.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        resyncPartial.resetBaseline("abcp")
        val resyncPartialDiff = resyncPartial.resyncMessages("zz")
        resyncPartial.trackSent(
            4, resyncPartialDiff[0], sessionGeneration = 1,
            epoch = resyncPartial.currentEpoch()
        )
        resyncPartial.onRejected(
            4, appliedBackspaces = 2, appliedText = "z",
            sessionGeneration = 1
        )
        assertEquals("abz", resyncPartial.ackedBaseline)
        resyncPartial.trackSent(
            3, resyncPartialSettled[0], sessionGeneration = 1,
            epoch = resyncPartialEpoch, currentText = "zz"
        )
        resyncPartial.onAck(3, "zz", sessionGeneration = 1)
        // PC "abcpq" less the 2 applied deletions, plus "z".
        assertEquals("abcz", resyncPartial.ackedBaseline)
        assertTrue(resyncPartial.awaitingResync)
        val resyncPartialFix = resyncPartial.resyncMessages("zz")
        resyncPartial.trackSent(
            5, resyncPartialFix[0], sessionGeneration = 1,
            epoch = resyncPartial.currentEpoch()
        )
        resyncPartial.onAck(5, "zz", sessionGeneration = 1)
        assertEquals("zz", resyncPartial.ackedBaseline)
        assertFalse(resyncPartial.awaitingResync)

        // Resync declaration design intact, full form: a Resync ack
        // confirming past the settled landing supersedes the settled ack,
        // which stays stale.
        val resyncFull = ackedAbcSender()
        val resyncEpoch = resyncFull.currentEpoch()
        val resyncRejected = resyncFull.composeMessages("pq")
        resyncFull.onRejected(3, sessionGeneration = 1)
        resyncFull.resetBaseline("abc")
        val resync = resyncFull.resyncMessages("zz")
        resyncFull.trackSent(
            4, resync[0], sessionGeneration = 1,
            epoch = resyncFull.currentEpoch()
        )
        resyncFull.onAck(4, "zz", sessionGeneration = 1)
        assertEquals("zz", resyncFull.ackedBaseline)
        assertFalse(resyncFull.awaitingResync)
        resyncFull.trackSent(
            3, resyncRejected[0], sessionGeneration = 1,
            epoch = resyncEpoch, currentText = "zz"
        )
        resyncFull.onAck(3, "zz", sessionGeneration = 1)
        assertEquals("zz", resyncFull.ackedBaseline)
        assertFalse(resyncFull.awaitingResync)
    }

    @Test
    fun probeRound29LoneFullBoundarySettleAndKeyEarlyAck() {
        // Blocker: a lone full rejection settling at a session boundary was
        // never retained.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }

        // Lone full rejection, boundary settle, ack/track in every position
        // around the reconnect.
        for (variant in 0..4) {
            val label = "lone full boundary variant=$variant"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val rejected = sender.composeMessages("pq")
            sender.onRejected(3, sessionGeneration = 1)
            sender.onDisconnect("abc", sessionGeneration = 2)
            when (variant) {
                0 -> {
                    sender.onReconnect("abc", sessionGeneration = 3)
                    sender.onAck(3, "abc", sessionGeneration = 1)
                    assertTrue(label, sender.awaitingResync)
                    sender.trackSent(
                        3, rejected[0], sessionGeneration = 1,
                        epoch = epoch, currentText = "abc"
                    )
                }
                1 -> {
                    sender.onReconnect("abc", sessionGeneration = 3)
                    sender.trackSent(
                        3, rejected[0], sessionGeneration = 1,
                        epoch = epoch, currentText = "abc"
                    )
                    sender.onAck(3, "abc", sessionGeneration = 1)
                }
                2 -> {
                    sender.onAck(3, "abc", sessionGeneration = 1)
                    sender.onReconnect("abc", sessionGeneration = 3)
                    sender.trackSent(
                        3, rejected[0], sessionGeneration = 1,
                        epoch = epoch, currentText = "abc"
                    )
                }
                3 -> {
                    sender.trackSent(
                        3, rejected[0], sessionGeneration = 1,
                        epoch = epoch, currentText = "abc"
                    )
                    sender.onReconnect("abc", sessionGeneration = 3)
                    sender.onAck(3, "abc", sessionGeneration = 1)
                }
                else -> {
                    sender.onAck(3, "abc", sessionGeneration = 1)
                    sender.trackSent(
                        3, rejected[0], sessionGeneration = 1,
                        epoch = epoch, currentText = "abc"
                    )
                    sender.onReconnect("abc", sessionGeneration = 3)
                }
            }
            assertEquals(label, "abcpq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
        }

        // Settle only at the reconnect (disconnect box diverged), and a full
        // rejection arriving after the boundary settling at the next one.
        for (trackFirst in listOf(false, true)) {
            val label = "reconnect settle trackFirst=$trackFirst"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val rejected = sender.composeMessages("pq")
            sender.onRejected(3, sessionGeneration = 1)
            sender.onDisconnect("zz", sessionGeneration = 2)
            sender.onReconnect("abc", sessionGeneration = 3)
            assertFalse(label, sender.awaitingResync)
            if (trackFirst) {
                sender.trackSent(
                    3, rejected[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "abc"
                )
            }
            sender.onAck(3, "abc", sessionGeneration = 1)
            if (!trackFirst) {
                sender.trackSent(
                    3, rejected[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "abc"
                )
            }
            assertEquals(label, "abcpq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)

            val lateLabel = "late rejection trackFirst=$trackFirst"
            val late = ackedAbcSender()
            val lateEpoch = late.currentEpoch()
            val lateRejected = late.composeMessages("pq")
            late.onDisconnect("abc", sessionGeneration = 2)
            late.onReconnect("abc", sessionGeneration = 3)
            late.onRejected(3, sessionGeneration = 1)
            late.onDisconnect("abc", sessionGeneration = 4)
            late.onReconnect("abc", sessionGeneration = 5)
            assertFalse(lateLabel, late.awaitingResync)
            if (trackFirst) {
                late.trackSent(
                    3, lateRejected[0], sessionGeneration = 1,
                    epoch = lateEpoch, currentText = "abc"
                )
            }
            late.onAck(3, "abc", sessionGeneration = 1)
            if (!trackFirst) {
                late.trackSent(
                    3, lateRejected[0], sessionGeneration = 1,
                    epoch = lateEpoch, currentText = "abc"
                )
            }
            assertEquals(lateLabel, "abcpq", late.ackedBaseline)
            assertTrue(lateLabel, late.awaitingResync)
        }

        // Later landing after the boundary settle (fresh Live / Compose, ack
        // or partial fold, settled ack/track either order.
        for (kind in listOf(
            "liveAck", "livePartial",
            "composeAck", "composePartial"
        )) {
            for (trackFirst in listOf(false, true)) {
                val label = "later $kind trackFirst=$trackFirst"
                val sender = ackedAbcSender()
                val epoch = sender.currentEpoch()
                val rejected = sender.composeMessages("pq")
                sender.onRejected(3, sessionGeneration = 1)
                sender.onDisconnect("abc", sessionGeneration = 2)
                sender.onReconnect("abc", sessionGeneration = 3)
                val later = if (kind.startsWith("live")) {
                    sender.onLiveTextChanged("abcxy")
                } else {
                    sender.composeMessages("xy")
                }
                sender.trackSent(
                    2, later[0], sessionGeneration = 3,
                    epoch = sender.currentEpoch()
                )
                if (kind.endsWith("Partial")) {
                    sender.onRejected(
                        2, appliedText = "x",
                        sessionGeneration = 3
                    )
                    assertEquals(label, "abcx", sender.ackedBaseline)
                } else {
                    sender.onAck(
                        2,
                        if (kind.startsWith("live")) {
                            "abcxy"
                        } else {
                            "abc"
                        },
                        sessionGeneration = 3
                    )
                    assertEquals(
                        label, "abcxy", sender.ackedBaseline
                    )
                }
                if (trackFirst) {
                    sender.trackSent(
                        3, rejected[0], sessionGeneration = 1,
                        epoch = epoch, currentText = "abcxy"
                    )
                }
                sender.onAck(3, "abcxy", sessionGeneration = 1)
                if (!trackFirst) {
                    sender.trackSent(
                        3, rejected[0], sessionGeneration = 1,
                        epoch = epoch, currentText = "abcxy"
                    )
                }
                assertEquals(
                    label,
                    if (kind.endsWith("Partial")) {
                        "abcpqx"
                    } else {
                        "abcpqxy"
                    },
                    sender.ackedBaseline
                )
                assertTrue(label, sender.awaitingResync)
            }
        }

        // Settled ack retained before the later landing, track after it; and
        // a boundary after the later landing before the settled ack.
        val ackBeforeLater = ackedAbcSender()
        val ackBeforeEpoch = ackBeforeLater.currentEpoch()
        val ackBeforeRejected = ackBeforeLater.composeMessages("pq")
        ackBeforeLater.onRejected(3, sessionGeneration = 1)
        ackBeforeLater.onDisconnect("abc", sessionGeneration = 2)
        ackBeforeLater.onReconnect("abc", sessionGeneration = 3)
        ackBeforeLater.onAck(3, "abc", sessionGeneration = 1)
        assertTrue(ackBeforeLater.awaitingResync)
        val ackBeforeLive = ackBeforeLater.onLiveTextChanged("abcxy")
        ackBeforeLater.trackSent(
            2, ackBeforeLive[0], sessionGeneration = 3,
            epoch = ackBeforeLater.currentEpoch()
        )
        ackBeforeLater.onAck(2, "abcxy", sessionGeneration = 3)
        ackBeforeLater.trackSent(
            3, ackBeforeRejected[0], sessionGeneration = 1,
            epoch = ackBeforeEpoch, currentText = "abcxy"
        )
        assertEquals("abcpqxy", ackBeforeLater.ackedBaseline)
        assertTrue(ackBeforeLater.awaitingResync)

        for (trackFirst in listOf(false, true)) {
            val label = "boundary after landing tf=$trackFirst"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val rejected = sender.composeMessages("pq")
            sender.onRejected(3, sessionGeneration = 1)
            sender.onDisconnect("abc", sessionGeneration = 2)
            sender.onReconnect("abc", sessionGeneration = 3)
            val later = sender.onLiveTextChanged("abcxy")
            sender.trackSent(
                2, later[0], sessionGeneration = 3,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abcxy", sessionGeneration = 3)
            sender.onDisconnect("abcxy", sessionGeneration = 4)
            sender.onReconnect("abcxy", sessionGeneration = 5)
            if (trackFirst) {
                sender.trackSent(
                    3, rejected[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "abcxy"
                )
            }
            sender.onAck(3, "abcxy", sessionGeneration = 1)
            if (!trackFirst) {
                sender.trackSent(
                    3, rejected[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "abcxy"
                )
            }
            assertEquals(label, "abcpqxy", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
        }

        // Full edit with backspaces, boundary settle, later append landing
        // first: wire order deletes "abc", inserts "xy", then the append
        // lands on it.
        val editFull = ackedAbcSender()
        val editEpoch = editFull.currentEpoch()
        val editRejected = editFull.onLiveTextChanged("xy")
        editFull.onRejected(3, sessionGeneration = 1)
        editFull.onDisconnect("abc", sessionGeneration = 2)
        editFull.onReconnect("abc", sessionGeneration = 3)
        val editLater = editFull.onLiveTextChanged("abcxy")
        editFull.trackSent(
            2, editLater[0], sessionGeneration = 3,
            epoch = editFull.currentEpoch()
        )
        editFull.onAck(2, "abcxy", sessionGeneration = 3)
        editFull.onAck(3, "abcxy", sessionGeneration = 1)
        editFull.trackSent(
            3, editRejected[0], sessionGeneration = 1,
            epoch = editEpoch, currentText = "abcxy"
        )
        assertEquals("xyxy", editFull.ackedBaseline)
        assertTrue(editFull.awaitingResync)

        // Ambiguous capture at the boundary: settle eats neither identity,
        // the sibling reveals beside the empty applied effect, the settled
        // ack lands after.
        val ambiguous = ackedAbcSender()
        val ambiguousEpoch = ambiguous.currentEpoch()
        val ambiguousSibling = ambiguous.composeMessages("px")
        val ambiguousRejected = ambiguous.composeMessages("pq")
        ambiguous.onRejected(4, sessionGeneration = 1)
        ambiguous.onDisconnect("abc", sessionGeneration = 2)
        ambiguous.onReconnect("abc", sessionGeneration = 3)
        ambiguous.onAck(3, "abc", sessionGeneration = 1)
        ambiguous.trackSent(
            3, ambiguousSibling[0], sessionGeneration = 1,
            epoch = ambiguousEpoch, currentText = "abc"
        )
        assertEquals("abcpx", ambiguous.ackedBaseline)
        ambiguous.onAck(4, "abc", sessionGeneration = 1)
        ambiguous.trackSent(
            4, ambiguousRejected[0], sessionGeneration = 1,
            epoch = ambiguousEpoch, currentText = "abc"
        )
        assertEquals("abcpxpq", ambiguous.ackedBaseline)
        assertTrue(ambiguous.awaitingResync)

        // Resync declaration design intact: a Resync ack confirming past the
        // boundary-settled landing supersedes it, and the settled ack stays
        // stale.
        val resync = ackedAbcSender()
        val resyncEpoch = resync.currentEpoch()
        val resyncRejected = resync.composeMessages("pq")
        resync.onRejected(3, sessionGeneration = 1)
        resync.onDisconnect("abc", sessionGeneration = 2)
        resync.onReconnect("abc", sessionGeneration = 3)
        val resyncDiff = resync.resyncMessages("zz")
        resync.trackSent(
            2, resyncDiff[0], sessionGeneration = 3,
            epoch = resync.currentEpoch()
        )
        resync.onAck(2, "zz", sessionGeneration = 3)
        assertEquals("zz", resync.ackedBaseline)
        assertFalse(resync.awaitingResync)
        resync.trackSent(
            3, resyncRejected[0], sessionGeneration = 1,
            epoch = resyncEpoch, currentText = "zz"
        )
        resync.onAck(3, "zz", sessionGeneration = 1)
        assertEquals("zz", resync.ackedBaseline)
        assertFalse(resync.awaitingResync)

        // Minor: awaiting window, direct-key early ack.
        val keyEarly = ackedAbcSender()
        val keyEpoch = keyEarly.currentEpoch()
        val keyPartial = keyEarly.composeMessages("pq")
        keyEarly.trackSent(
            3, keyPartial[0], sessionGeneration = 1,
            epoch = keyEpoch
        )
        keyEarly.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        assertEquals("abcp", keyEarly.ackedBaseline)
        assertTrue(keyEarly.awaitingResync)
        val accumulator = DirectKeyAccumulator()
        accumulator.add("enter")
        val accumulatorKey = accumulator.drain("abcp")
        keyEarly.onAck(4, "abcp", sessionGeneration = 1)
        assertTrue(keyEarly.awaitingResync)
        keyEarly.trackSent(
            4, accumulatorKey[0], sessionGeneration = 1,
            epoch = keyEpoch, currentText = "abcp"
        )
        assertFalse(keyEarly.awaitingResync)

        // Awaiting for a box ahead of the acked text: a tracked direct key's
        // ack reporting no box, and an orphan key's ack likewise, confirm no
        // text and keep awaiting armed.
        val keyNoBox = ackedAbcSender()
        keyNoBox.onDisconnect("abcZZ", sessionGeneration = 2)
        keyNoBox.onReconnect("abcZZ", sessionGeneration = 3)
        assertTrue(keyNoBox.awaitingResync)
        val noBoxKey = keyNoBox.keyMessage("enter", 1, "abcZZ")
        keyNoBox.trackSent(
            2, noBoxKey, sessionGeneration = 3,
            epoch = keyNoBox.currentEpoch()
        )
        keyNoBox.onAck(2, null, sessionGeneration = 3)
        assertTrue(keyNoBox.awaitingResync)

        val orphanKey = ackedAbcSender()
        val orphanEpoch = orphanKey.currentEpoch()
        val orphanKeyMessage = orphanKey.keyMessage("enter", 1, "abc")
        orphanKey.trackSent(
            3, orphanKeyMessage, sessionGeneration = 1,
            epoch = orphanEpoch
        )
        orphanKey.onDisconnect("abcZZ", sessionGeneration = 2)
        orphanKey.onReconnect("abcZZ", sessionGeneration = 3)
        assertTrue(orphanKey.awaitingResync)
        orphanKey.onAck(3, null, sessionGeneration = 1)
        assertTrue(orphanKey.awaitingResync)
    }

    @Test
    fun probeRound30MultipleFullBoundarySettle() {
        // Blocker: several full rejections settling together at a session
        // boundary each kept a separate fallback snapshot (origin + its own
        // empty applied effect).
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }

        // Two full rejections, boundary settle, reveals in both orders,
        // ack/track in both orders.
        for (reverse in listOf(false, true)) {
            for (trackFirst in listOf(false, true)) {
                val label = "two full reverse=$reverse " +
                    "trackFirst=$trackFirst"
                val sender = ackedAbcSender()
                val epoch = sender.currentEpoch()
                val first = sender.composeMessages("pq")
                val second = sender.composeMessages("xy")
                sender.onRejected(3, sessionGeneration = 1)
                sender.onRejected(4, sessionGeneration = 1)
                sender.onDisconnect("abc", sessionGeneration = 2)
                sender.onReconnect("abc", sessionGeneration = 3)
                assertEquals(label, "abc", sender.ackedBaseline)
                val reveals = listOf(
                    3L to first[0], 4L to second[0]
                ).let { if (reverse) it.reversed() else it }
                for ((seq, message) in reveals) {
                    if (trackFirst) {
                        sender.trackSent(
                            seq, message, sessionGeneration = 1,
                            epoch = epoch, currentText = "abc"
                        )
                    }
                    sender.onAck(seq, "abc", sessionGeneration = 1)
                    if (!trackFirst) {
                        sender.trackSent(
                            seq, message, sessionGeneration = 1,
                            epoch = epoch, currentText = "abc"
                        )
                    }
                }
                assertEquals(label, "abcpqxy", sender.ackedBaseline)
                assertTrue(label, sender.awaitingResync)
            }
        }

        // Both acks retained before either track, tracks in reverse wire
        // order: still one cumulative landing.
        val acksFirst = ackedAbcSender()
        val acksEpoch = acksFirst.currentEpoch()
        val acksFirstMsg = acksFirst.composeMessages("pq")
        val acksSecondMsg = acksFirst.composeMessages("xy")
        acksFirst.onRejected(3, sessionGeneration = 1)
        acksFirst.onRejected(4, sessionGeneration = 1)
        acksFirst.onDisconnect("abc", sessionGeneration = 2)
        acksFirst.onReconnect("abc", sessionGeneration = 3)
        acksFirst.onAck(4, "abc", sessionGeneration = 1)
        acksFirst.onAck(3, "abc", sessionGeneration = 1)
        acksFirst.trackSent(
            4, acksSecondMsg[0], sessionGeneration = 1,
            epoch = acksEpoch, currentText = "abc"
        )
        acksFirst.trackSent(
            3, acksFirstMsg[0], sessionGeneration = 1,
            epoch = acksEpoch, currentText = "abc"
        )
        assertEquals("abcpqxy", acksFirst.ackedBaseline)
        assertTrue(acksFirst.awaitingResync)

        // Three full rejections settling together, revealed in reverse wire
        // order: none is lost.
        val three = ackedAbcSender()
        val threeEpoch = three.currentEpoch()
        val threeMsgs = listOf("pq", "xy", "mn").map {
            three.composeMessages(it)[0]
        }
        for (seq in 3L..5L) {
            three.onRejected(seq, sessionGeneration = 1)
        }
        three.onDisconnect("abc", sessionGeneration = 2)
        three.onReconnect("abc", sessionGeneration = 3)
        for (index in threeMsgs.indices.reversed()) {
            val seq = 3L + index
            three.onAck(seq, "abc", sessionGeneration = 1)
            three.trackSent(
                seq, threeMsgs[index], sessionGeneration = 1,
                epoch = threeEpoch, currentText = "abc"
            )
        }
        assertEquals("abcpqxymn", three.ackedBaseline)
        assertTrue(three.awaitingResync)

        // Chunked compose: every chunk full-rejected, boundary settle, chunks
        // revealed in reverse order rebuild in wire order.
        val chunked = ackedAbcSender()
        val chunkedEpoch = chunked.currentEpoch()
        val chunkText = "p".repeat(2000) +
            "q".repeat(2000) + "r".repeat(10)
        val chunks = chunked.composeMessages(chunkText)
        assertEquals(3, chunks.size)
        for (seq in 3L..5L) {
            chunked.onRejected(seq, sessionGeneration = 1)
        }
        chunked.onDisconnect("abc", sessionGeneration = 2)
        chunked.onReconnect("abc", sessionGeneration = 3)
        for (index in chunks.indices.reversed()) {
            val seq = 3L + index
            chunked.trackSent(
                seq, chunks[index], sessionGeneration = 1,
                epoch = chunkedEpoch, currentText = "abc"
            )
            chunked.onAck(seq, "abc", sessionGeneration = 1)
        }
        assertEquals("abc" + chunkText, chunked.ackedBaseline)
        assertTrue(chunked.awaitingResync)

        // A later landing beside two boundary-settled full rejections: both
        // settled acks still apply, in wire order ahead of the later landing.
        val later = ackedAbcSender()
        val laterEpoch = later.currentEpoch()
        val laterFirst = later.composeMessages("pq")
        val laterSecond = later.composeMessages("xy")
        val laterSibling = later.composeMessages("mn")
        later.onRejected(3, sessionGeneration = 1)
        later.onRejected(4, sessionGeneration = 1)
        later.onDisconnect("abc", sessionGeneration = 2)
        later.onReconnect("abc", sessionGeneration = 3)
        // The still-unknown sibling from the old generation lands beside both
        // settled records.
        later.onAck(5, "abc", sessionGeneration = 1)
        later.trackSent(
            5, laterSibling[0], sessionGeneration = 1,
            epoch = laterEpoch, currentText = "abc"
        )
        assertEquals("abcmn", later.ackedBaseline)
        later.onAck(4, "abcmn", sessionGeneration = 1)
        later.trackSent(
            4, laterSecond[0], sessionGeneration = 1,
            epoch = laterEpoch, currentText = "abcmn"
        )
        later.onAck(3, "abcmn", sessionGeneration = 1)
        later.trackSent(
            3, laterFirst[0], sessionGeneration = 1,
            epoch = laterEpoch, currentText = "abcmn"
        )
        assertEquals("abcpqxymn", later.ackedBaseline)
        assertTrue(later.awaitingResync)

        // Ambiguous captures, both full-rejected: settle eats neither
        // identity wrongly and both reveals land, whichever rejection arrived
        // first.
        for (reverseReject in listOf(false, true)) {
            val label = "ambiguous two full " +
                "reverseReject=$reverseReject"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val first = sender.composeMessages("px")
            val second = sender.composeMessages("pq")
            val rejectSeqs = if (reverseReject) {
                listOf(4L, 3L)
            } else {
                listOf(3L, 4L)
            }
            for (seq in rejectSeqs) {
                sender.onRejected(seq, sessionGeneration = 1)
            }
            sender.onDisconnect("abc", sessionGeneration = 2)
            sender.onReconnect("abc", sessionGeneration = 3)
            sender.onAck(3, "abc", sessionGeneration = 1)
            sender.trackSent(
                3, first[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abc"
            )
            sender.onAck(4, "abc", sessionGeneration = 1)
            sender.trackSent(
                4, second[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abc"
            )
            assertEquals(label, "abcpxpq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
        }

        // The same pair settling at a reset instead of a boundary, and a
        // partial beside two full rejections at a boundary: one shared
        // context, reveals in reverse wire order lose nothing.
        val resetPair = ackedAbcSender()
        val resetEpoch = resetPair.currentEpoch()
        val resetFirst = resetPair.composeMessages("pq")
        val resetSecond = resetPair.composeMessages("xy")
        resetPair.onRejected(3, sessionGeneration = 1)
        resetPair.onRejected(4, sessionGeneration = 1)
        resetPair.resetBaseline("abc")
        resetPair.onAck(4, "abc", sessionGeneration = 1)
        resetPair.trackSent(
            4, resetSecond[0], sessionGeneration = 1,
            epoch = resetEpoch, currentText = "abc"
        )
        resetPair.onAck(3, "abc", sessionGeneration = 1)
        resetPair.trackSent(
            3, resetFirst[0], sessionGeneration = 1,
            epoch = resetEpoch, currentText = "abc"
        )
        assertEquals("abcpqxy", resetPair.ackedBaseline)
        assertTrue(resetPair.awaitingResync)

        val mixed = ackedAbcSender()
        val mixedEpoch = mixed.currentEpoch()
        val mixedMsgs = listOf("xy", "pq", "mn").map {
            mixed.composeMessages(it)[0]
        }
        mixed.onRejected(
            3, appliedText = "x", sessionGeneration = 1
        )
        mixed.onRejected(4, sessionGeneration = 1)
        mixed.onRejected(5, sessionGeneration = 1)
        mixed.onDisconnect("abcx", sessionGeneration = 2)
        mixed.onReconnect("abcx", sessionGeneration = 3)
        for (index in mixedMsgs.indices.reversed()) {
            val seq = 3L + index
            mixed.onAck(seq, "abcx", sessionGeneration = 1)
            mixed.trackSent(
                seq, mixedMsgs[index], sessionGeneration = 1,
                epoch = mixedEpoch, currentText = "abcx"
            )
        }
        assertEquals("abcxypqmn", mixed.ackedBaseline)
        assertTrue(mixed.awaitingResync)

        // Resync declaration design intact with two settled records: a Resync
        // ack confirming past their landing supersedes both, and neither
        // settled ack resurrects beside it.
        val resync = ackedAbcSender()
        val resyncEpoch = resync.currentEpoch()
        val resyncFirst = resync.composeMessages("pq")
        val resyncSecond = resync.composeMessages("xy")
        resync.onRejected(3, sessionGeneration = 1)
        resync.onRejected(4, sessionGeneration = 1)
        resync.onDisconnect("abc", sessionGeneration = 2)
        resync.onReconnect("abc", sessionGeneration = 3)
        resync.trackSent(
            3, resyncFirst[0], sessionGeneration = 1,
            epoch = resyncEpoch, currentText = "abc"
        )
        resync.trackSent(
            4, resyncSecond[0], sessionGeneration = 1,
            epoch = resyncEpoch, currentText = "abc"
        )
        val resyncDiff = resync.resyncMessages("zz")
        assertEquals(1, resyncDiff.size)
        resync.trackSent(
            2, resyncDiff[0], sessionGeneration = 3,
            epoch = resync.currentEpoch()
        )
        resync.onAck(2, "zz", sessionGeneration = 3)
        assertEquals("zz", resync.ackedBaseline)
        assertFalse(resync.awaitingResync)
        resync.onAck(3, "zz", sessionGeneration = 1)
        resync.onAck(4, "zz", sessionGeneration = 1)
        assertEquals("zz", resync.ackedBaseline)
        assertFalse(resync.awaitingResync)
    }

    @Test
    fun probeRound31ResyncDeclarationUnsettledAndResetSettled() {
        // Blocker 1: a text-only early partial rejection still untracked, box
        // retained at the full text.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }

        // Blocker 1, same-seq ack / late track in both orders after the
        // Resync declaration acked.
        for (trackFirst in listOf(false, true)) {
            val label = "resync declaration " +
                "trackFirst=$trackFirst"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val rejected = sender.composeMessages("pq")
            sender.onRejected(
                3, appliedText = "p", sessionGeneration = 1
            )
            assertEquals(label, "abcp", sender.ackedBaseline)
            val diff = sender.resyncMessages("abcpq")
            assertEquals(
                label, EditPayload(0, "q"),
                (diff[0] as KeyboardMessage.Edit).payload
            )
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(4, "abcpq", sessionGeneration = 1)
            assertEquals(label, "abcpq", sender.ackedBaseline)
            assertFalse(label, sender.awaitingResync)
            if (trackFirst) {
                sender.trackSent(
                    3, rejected[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "abcpq"
                )
            }
            sender.onAck(3, "abcpq", sessionGeneration = 1)
            if (!trackFirst) {
                sender.trackSent(
                    3, rejected[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "abcpq"
                )
            }
            assertEquals(label, "abcpq", sender.ackedBaseline)
            assertFalse(label, sender.awaitingResync)
        }

        // Blocker 1 across a boundary: the early partial folds at the
        // disconnect, Resync sends the remainder in the new session, and the
        // same-seq ack after it stays stale.
        val boundary = ackedAbcSender()
        val boundaryEpoch = boundary.currentEpoch()
        val boundaryMsg = boundary.composeMessages("pq")
        boundary.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        boundary.onDisconnect("abcpq", sessionGeneration = 2)
        boundary.onReconnect("abcpq", sessionGeneration = 3)
        val boundaryDiff = boundary.resyncMessages("abcpq")
        assertEquals(
            EditPayload(0, "q"),
            (boundaryDiff[0] as KeyboardMessage.Edit).payload
        )
        boundary.trackSent(
            2, boundaryDiff[0], sessionGeneration = 3,
            epoch = boundary.currentEpoch()
        )
        boundary.onAck(2, "abcpq", sessionGeneration = 3)
        assertEquals("abcpq", boundary.ackedBaseline)
        assertFalse(boundary.awaitingResync)
        boundary.onAck(3, "abcpq", sessionGeneration = 1)
        boundary.trackSent(
            3, boundaryMsg[0], sessionGeneration = 1,
            epoch = boundaryEpoch, currentText = "abcpq"
        )
        assertEquals("abcpq", boundary.ackedBaseline)
        assertFalse(boundary.awaitingResync)

        // A Resync diff rejected in full confirms no declaration: the
        // unsettled record stands, the next Resync sends the remainder again,
        // and only that landing supersedes it.
        val rejectedDiff = ackedAbcSender()
        val rejectedEpoch = rejectedDiff.currentEpoch()
        val rejectedMsg = rejectedDiff.composeMessages("pq")
        rejectedDiff.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        val firstDiff = rejectedDiff.resyncMessages("abcpq")
        rejectedDiff.trackSent(
            4, firstDiff[0], sessionGeneration = 1,
            epoch = rejectedDiff.currentEpoch()
        )
        rejectedDiff.onRejected(4, sessionGeneration = 1)
        assertEquals("abcp", rejectedDiff.ackedBaseline)
        assertTrue(rejectedDiff.awaitingResync)
        val secondDiff = rejectedDiff.resyncMessages("abcpq")
        assertEquals(
            EditPayload(0, "q"),
            (secondDiff[0] as KeyboardMessage.Edit).payload
        )
        rejectedDiff.trackSent(
            5, secondDiff[0], sessionGeneration = 1,
            epoch = rejectedDiff.currentEpoch()
        )
        rejectedDiff.onAck(5, "abcpq", sessionGeneration = 1)
        rejectedDiff.onAck(3, "abcpq", sessionGeneration = 1)
        rejectedDiff.trackSent(
            3, rejectedMsg[0], sessionGeneration = 1,
            epoch = rejectedEpoch, currentText = "abcpq"
        )
        assertEquals("abcpq", rejectedDiff.ackedBaseline)
        assertFalse(rejectedDiff.awaitingResync)

        // A Resync partial fold never completes the declaration: it
        // supersedes nothing, and the same-seq ack after the fold reveals the
        // full message exactly beside the folded part (PC "abcpqq").
        val fold = ackedAbcSender()
        val foldEpoch = fold.currentEpoch()
        val foldMsg = fold.composeMessages("pq")
        fold.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        val foldDiff = fold.resyncMessages("abcpqr")
        assertEquals(
            EditPayload(0, "qr"),
            (foldDiff[0] as KeyboardMessage.Edit).payload
        )
        fold.trackSent(
            4, foldDiff[0], sessionGeneration = 1,
            epoch = fold.currentEpoch()
        )
        fold.onRejected(
            4, appliedText = "q", sessionGeneration = 1
        )
        assertEquals("abcpq", fold.ackedBaseline)
        assertTrue(fold.awaitingResync)
        fold.onAck(3, "abcpqr", sessionGeneration = 1)
        fold.trackSent(
            3, foldMsg[0], sessionGeneration = 1,
            epoch = foldEpoch, currentText = "abcpqr"
        )
        assertEquals("abcpqq", fold.ackedBaseline)
        assertTrue(fold.awaitingResync)
        val foldFix = fold.resyncMessages("abcpqr")
        assertEquals(
            EditPayload(1, "r"),
            (foldFix[0] as KeyboardMessage.Edit).payload
        )
        fold.trackSent(
            5, foldFix[0], sessionGeneration = 1,
            epoch = fold.currentEpoch()
        )
        fold.onAck(5, "abcpqr", sessionGeneration = 1)
        assertEquals("abcpqr", fold.ackedBaseline)
        assertFalse(fold.awaitingResync)

        // A noop Resync sends no declaration: the record settles and retains,
        // and its same-seq ack still reveals over the applied landing
        // exactly.
        val noop = ackedAbcSender()
        val noopEpoch = noop.currentEpoch()
        val noopMsg = noop.composeMessages("pq")
        noop.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        assertTrue(noop.resyncMessages("abcp").isEmpty())
        assertFalse(noop.awaitingResync)
        noop.onAck(3, "abcp", sessionGeneration = 1)
        noop.trackSent(
            3, noopMsg[0], sessionGeneration = 1,
            epoch = noopEpoch, currentText = "abcp"
        )
        assertEquals("abcpq", noop.ackedBaseline)
        assertTrue(noop.awaitingResync)

        // Blocker 2: three settled full rejections, all but the last reveal,
        // then a reset.
        fun allButLastRevealed():
            Pair<KeyboardSender, Pair<Long, KeyboardMessage>> {
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val messages = listOf("pq", "xy", "mn").map {
                sender.composeMessages(it)[0]
            }
            for (seq in 3L..5L) {
                sender.onRejected(seq, sessionGeneration = 1)
            }
            sender.onDisconnect("abc", sessionGeneration = 2)
            sender.onReconnect("abc", sessionGeneration = 3)
            for (index in 0..1) {
                sender.onAck(
                    3L + index, "abc", sessionGeneration = 1
                )
                sender.trackSent(
                    3L + index, messages[index],
                    sessionGeneration = 1, epoch = epoch,
                    currentText = "abc"
                )
            }
            assertEquals("abcpqxy", sender.ackedBaseline)
            assertTrue(sender.awaitingResync)
            return sender to (epoch to messages[2])
        }
        for (box in listOf("abcpqxy", "zz", "abc")) {
            val label = "reset settled box=$box"
            val (sender, last) = allButLastRevealed()
            val (epoch, lastMessage) = last
            sender.resetBaseline(box)
            assertEquals(label, box, sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            assertTrue(
                label,
                sender.onLiveTextChanged(box + "q").isEmpty()
            )
            sender.onAck(5, box, sessionGeneration = 1)
            sender.trackSent(
                5, lastMessage, sessionGeneration = 1,
                epoch = epoch, currentText = box
            )
            assertEquals(
                label, "abcpqxymn", sender.ackedBaseline
            )
            assertTrue(label, sender.awaitingResync)
            assertTrue(
                label,
                sender.resyncMessages("abcpqxymn").isEmpty()
            )
            assertFalse(label, sender.awaitingResync)
        }

        // The last settled message tracking first does not resolve the guard:
        // only its ack reveals.
        val trackFirst = allButLastRevealed()
        val trackSender = trackFirst.first
        val (trackEpoch, trackMessage) = trackFirst.second
        trackSender.resetBaseline("zz")
        trackSender.trackSent(
            5, trackMessage, sessionGeneration = 1,
            epoch = trackEpoch, currentText = "zz"
        )
        assertTrue(trackSender.awaitingResync)
        assertTrue(trackSender.onLiveTextChanged("zzq").isEmpty())
        trackSender.onAck(5, "zz", sessionGeneration = 1)
        assertEquals("abcpqxymn", trackSender.ackedBaseline)
        assertTrue(trackSender.awaitingResync)

        // Resync escape: the settled ack never comes, so the user's Resync
        // declaration supersedes the last record and diffs from the capture
        // base (the snapshot landing), not the declared box.
        val escape = allButLastRevealed()
        val escapeSender = escape.first
        val (escapeEpoch, escapeMessage) = escape.second
        escapeSender.resetBaseline("zz")
        assertTrue(escapeSender.onLiveTextChanged("zzq").isEmpty())
        val escapeDiff = escapeSender.resyncMessages("zz")
        assertEquals(
            EditPayload(7, "zz"),
            (escapeDiff[0] as KeyboardMessage.Edit).payload
        )
        escapeSender.trackSent(
            2, escapeDiff[0], sessionGeneration = 3,
            epoch = escapeSender.currentEpoch()
        )
        escapeSender.onAck(2, "zz", sessionGeneration = 3)
        assertEquals("zz", escapeSender.ackedBaseline)
        assertFalse(escapeSender.awaitingResync)
        escapeSender.onAck(5, "zz", sessionGeneration = 1)
        escapeSender.trackSent(
            5, escapeMessage, sessionGeneration = 1,
            epoch = escapeEpoch, currentText = "zz"
        )
        assertEquals("zz", escapeSender.ackedBaseline)
        assertFalse(escapeSender.awaitingResync)
    }
    @Test
    fun probeRound32MarkedAckBeforeDeclarationAndEscapeRetain() {
        // Blocker 1: a same-seq ack for an unsettled / settled record marked
        // by a queued or in-flight Resync declaration, arriving before the
        // declaration completed.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }

        // Every ack/track permutation of the marked message and the
        // declaration, declaration sent anyway: exact both effects and
        // awaiting when the marked ack arrives before the declaration
        // completes.
        fun permutations(
            items: List<String>
        ): List<List<String>> =
            if (items.size <= 1) {
                listOf(items)
            } else {
                items.flatMap { head ->
                    permutations(items - head).map {
                        listOf(head) + it
                    }
                }
            }
        for (order in permutations(
            listOf("ackP", "trackP", "trackR", "ackR")
        )) {
            val label = "perm $order"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val rejected = sender.composeMessages("pq")
            sender.onRejected(
                3, appliedText = "p", sessionGeneration = 1
            )
            assertEquals(label, "abcp", sender.ackedBaseline)
            val diff = sender.resyncMessages("abcpq")
            assertEquals(
                label, EditPayload(0, "q"),
                (diff[0] as KeyboardMessage.Edit).payload
            )
            for (event in order) {
                when (event) {
                    "ackP" -> sender.onAck(
                        3, "abcpq", sessionGeneration = 1
                    )
                    "trackP" -> sender.trackSent(
                        3, rejected[0], sessionGeneration = 1,
                        epoch = epoch, currentText = "abcpq"
                    )
                    "trackR" -> sender.trackSent(
                        4, diff[0], sessionGeneration = 1,
                        epoch = sender.currentEpoch(),
                        currentText = "abcpq"
                    )
                    "ackR" -> sender.onAck(
                        4, "abcpq", sessionGeneration = 1
                    )
                }
            }
            val ackBeforeComplete = order.indexOf("ackP") <
                maxOf(
                    order.indexOf("trackR"),
                    order.indexOf("ackR")
                )
            if (ackBeforeComplete) {
                assertEquals(
                    label, "abcpqq", sender.ackedBaseline
                )
                assertTrue(label, sender.awaitingResync)
                val fix = sender.resyncMessages("abcpq")
                assertEquals(
                    label, EditPayload(1, ""),
                    (fix[0] as KeyboardMessage.Edit).payload
                )
                sender.trackSent(
                    5, fix[0], sessionGeneration = 1,
                    epoch = sender.currentEpoch()
                )
                sender.onAck(5, "abcpq", sessionGeneration = 1)
                assertEquals(
                    label, "abcpq", sender.ackedBaseline
                )
                assertFalse(label, sender.awaitingResync)
            } else {
                assertEquals(
                    label, "abcpq", sender.ackedBaseline
                )
                assertFalse(label, sender.awaitingResync)
            }
            // A later duplicate ack is stale either way.
            sender.onAck(3, "abcpq", sessionGeneration = 1)
            assertEquals(label, "abcpq", sender.ackedBaseline)
            assertFalse(label, sender.awaitingResync)
        }

        // Queued declaration: the marked ack cancels it at the send moment
        // (null), the consumer fails the batch, the reveal stands exact, and
        // a second Resync is a clean noop.
        for (trackFirst in listOf(false, true)) {
            val label = "queued cancel trackFirst=$trackFirst"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val rejected = sender.composeMessages("pq")
            sender.onRejected(
                3, appliedText = "p", sessionGeneration = 1
            )
            val diff = sender.resyncMessages("abcpq")
            if (trackFirst) {
                sender.trackSent(
                    3, rejected[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "abcpq"
                )
            }
            sender.onAck(3, "abcpq", sessionGeneration = 1)
            if (!trackFirst) {
                sender.trackSent(
                    3, rejected[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "abcpq"
                )
            }
            assertEquals(label, "abcpq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            assertNull(
                label, sender.owedCopiesBeforeSend(diff[0])
            )
            sender.onSendFailed(
                sessionGeneration = 1, failedMessages = diff
            )
            assertEquals(label, "abcpq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            assertTrue(
                label, sender.resyncMessages("abcpq").isEmpty()
            )
            assertFalse(label, sender.awaitingResync)
            sender.onAck(3, "abcpq", sessionGeneration = 1)
            assertFalse(label, sender.awaitingResync)
        }
        val ackOnly = ackedAbcSender()
        val ackOnlyEpoch = ackOnly.currentEpoch()
        val ackOnlyMsg = ackOnly.composeMessages("pq")
        ackOnly.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        val ackOnlyDiff = ackOnly.resyncMessages("abcpq")
        ackOnly.onAck(3, "abcpq", sessionGeneration = 1)
        assertNull(ackOnly.owedCopiesBeforeSend(ackOnlyDiff[0]))
        ackOnly.onSendFailed(
            sessionGeneration = 1, failedMessages = ackOnlyDiff
        )
        ackOnly.trackSent(
            3, ackOnlyMsg[0], sessionGeneration = 1,
            epoch = ackOnlyEpoch, currentText = "abcpq"
        )
        assertEquals("abcpq", ackOnly.ackedBaseline)
        assertTrue(ackOnly.resyncMessages("abcpq").isEmpty())
        assertFalse(ackOnly.awaitingResync)

        // Full unsettled record across a boundary, and settled partial / full
        // records: the marked ack cancels the queued declaration, and a
        // declaration already sent lands exactly.
        for (trackFirst in listOf(false, true)) {
            val label = "full unsettled trackFirst=$trackFirst"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val rejected = sender.composeMessages("pq")
            sender.onRejected(3, sessionGeneration = 1)
            sender.onDisconnect("abcpq", sessionGeneration = 2)
            sender.onReconnect("abcpq", sessionGeneration = 3)
            val diff = sender.resyncMessages("abcpq")
            assertEquals(
                label, EditPayload(0, "pq"),
                (diff[0] as KeyboardMessage.Edit).payload
            )
            if (trackFirst) {
                sender.trackSent(
                    3, rejected[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "abcpq"
                )
            }
            sender.onAck(3, "abcpq", sessionGeneration = 1)
            if (!trackFirst) {
                sender.trackSent(
                    3, rejected[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "abcpq"
                )
            }
            assertEquals(label, "abcpq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            assertNull(
                label, sender.owedCopiesBeforeSend(diff[0])
            )
            sender.onSendFailed(
                sessionGeneration = 3, failedMessages = diff
            )
            assertTrue(
                label, sender.resyncMessages("abcpq").isEmpty()
            )
            assertFalse(label, sender.awaitingResync)
        }
        val fullSent = ackedAbcSender()
        val fullSentEpoch = fullSent.currentEpoch()
        val fullSentMsg = fullSent.composeMessages("pq")
        fullSent.onRejected(3, sessionGeneration = 1)
        fullSent.onDisconnect("abcpq", sessionGeneration = 2)
        fullSent.onReconnect("abcpq", sessionGeneration = 3)
        val fullSentDiff = fullSent.resyncMessages("abcpq")
        fullSent.trackSent(
            2, fullSentDiff[0], sessionGeneration = 3,
            epoch = fullSent.currentEpoch()
        )
        fullSent.onAck(3, "abcpq", sessionGeneration = 1)
        fullSent.trackSent(
            3, fullSentMsg[0], sessionGeneration = 1,
            epoch = fullSentEpoch, currentText = "abcpq"
        )
        fullSent.onAck(2, "abcpq", sessionGeneration = 3)
        assertEquals("abcpqpq", fullSent.ackedBaseline)
        assertTrue(fullSent.awaitingResync)
        val fullFix = fullSent.resyncMessages("abcpq")
        assertEquals(
            EditPayload(2, ""),
            (fullFix[0] as KeyboardMessage.Edit).payload
        )
        fullSent.trackSent(
            3, fullFix[0], sessionGeneration = 3,
            epoch = fullSent.currentEpoch()
        )
        fullSent.onAck(3, "abcpq", sessionGeneration = 3)
        assertFalse(fullSent.awaitingResync)

        // Settled partial, then a declaration over it.
        val settled = ackedAbcSender()
        val settledEpoch = settled.currentEpoch()
        val settledMsg = settled.composeMessages("pq")
        settled.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        assertTrue(settled.resyncMessages("abcp").isEmpty())
        assertFalse(settled.awaitingResync)
        val settledDiff = settled.resyncMessages("abcpq")
        settled.onAck(3, "abcpq", sessionGeneration = 1)
        settled.trackSent(
            3, settledMsg[0], sessionGeneration = 1,
            epoch = settledEpoch, currentText = "abcpq"
        )
        assertEquals("abcpq", settled.ackedBaseline)
        assertTrue(settled.awaitingResync)
        assertNull(settled.owedCopiesBeforeSend(settledDiff[0]))
        settled.onSendFailed(
            sessionGeneration = 1, failedMessages = settledDiff
        )
        assertTrue(settled.resyncMessages("abcpq").isEmpty())
        assertFalse(settled.awaitingResync)

        // Tracked partial rejection, then a declaration.
        val tracked = ackedAbcSender()
        val trackedMsg = tracked.composeMessages("pq")
        tracked.trackSent(
            3, trackedMsg[0], sessionGeneration = 1,
            epoch = tracked.currentEpoch()
        )
        tracked.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        assertEquals("abcp", tracked.ackedBaseline)
        val trackedDiff = tracked.resyncMessages("abcpq")
        tracked.onAck(3, "abcpq", sessionGeneration = 1)
        assertEquals("abcpq", tracked.ackedBaseline)
        assertTrue(tracked.awaitingResync)
        assertNull(tracked.owedCopiesBeforeSend(trackedDiff[0]))
        tracked.onSendFailed(
            sessionGeneration = 1, failedMessages = trackedDiff
        )
        assertTrue(tracked.resyncMessages("abcpq").isEmpty())
        assertFalse(tracked.awaitingResync)

        // Declaration partial fold after the marked ack: both effects exact,
        // awaiting, second Resync fixes the box.
        val fold = ackedAbcSender()
        val foldEpoch = fold.currentEpoch()
        val foldMsg = fold.composeMessages("pq")
        fold.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        val foldDiff = fold.resyncMessages("abcpqr")
        fold.trackSent(
            4, foldDiff[0], sessionGeneration = 1,
            epoch = fold.currentEpoch()
        )
        fold.onAck(3, "abcpqr", sessionGeneration = 1)
        fold.trackSent(
            3, foldMsg[0], sessionGeneration = 1,
            epoch = foldEpoch, currentText = "abcpqr"
        )
        fold.onRejected(
            4, appliedText = "q", sessionGeneration = 1
        )
        assertEquals("abcpqq", fold.ackedBaseline)
        assertTrue(fold.awaitingResync)
        val foldFix = fold.resyncMessages("abcpqr")
        fold.trackSent(
            5, foldFix[0], sessionGeneration = 1,
            epoch = fold.currentEpoch()
        )
        fold.onAck(5, "abcpqr", sessionGeneration = 1)
        assertEquals("abcpqr", fold.ackedBaseline)
        assertFalse(fold.awaitingResync)

        // Chunked declaration, marked ack between chunks: the remaining chunk
        // cancels at the send moment and the acked baseline is the exact PC
        // prefix.
        val chunked = ackedAbcSender()
        val chunkedEpoch = chunked.currentEpoch()
        val chunkedMsg = chunked.composeMessages("pq")
        chunked.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        val chunkedBox = "abcp" + "q".repeat(2500)
        val chunkedDiff = chunked.resyncMessages(chunkedBox)
        assertEquals(2, chunkedDiff.size)
        chunked.trackSent(
            4, chunkedDiff[0], sessionGeneration = 1,
            epoch = chunked.currentEpoch()
        )
        chunked.onAck(4, chunkedBox, sessionGeneration = 1)
        chunked.onAck(3, chunkedBox, sessionGeneration = 1)
        chunked.trackSent(
            3, chunkedMsg[0], sessionGeneration = 1,
            epoch = chunkedEpoch, currentText = chunkedBox
        )
        assertEquals(
            "abcpq" + "q".repeat(2000), chunked.ackedBaseline
        )
        assertTrue(chunked.awaitingResync)
        assertNull(chunked.owedCopiesBeforeSend(chunkedDiff[1]))
        chunked.onSendFailed(
            sessionGeneration = 1, failedMessages = chunkedDiff
        )
        val chunkedFix = chunked.resyncMessages(chunkedBox)
        assertEquals(
            EditPayload(0, "q".repeat(499)),
            (chunkedFix[0] as KeyboardMessage.Edit).payload
        )
        chunked.trackSent(
            6, chunkedFix[0], sessionGeneration = 1,
            epoch = chunked.currentEpoch()
        )
        chunked.onAck(6, chunkedBox, sessionGeneration = 1)
        assertEquals(chunkedBox, chunked.ackedBaseline)
        assertFalse(chunked.awaitingResync)

        // Blocker 2 setup: all but the last settled sibling revealed, then a
        // reset over the last.
        fun allButLastRevealed():
            Triple<KeyboardSender, Long, KeyboardMessage> {
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val messages = listOf("pq", "xy", "mn").map {
                sender.composeMessages(it)[0]
            }
            for (seq in 3L..5L) {
                sender.onRejected(seq, sessionGeneration = 1)
            }
            sender.onDisconnect("abc", sessionGeneration = 2)
            sender.onReconnect("abc", sessionGeneration = 3)
            for (index in 0..1) {
                sender.onAck(
                    3L + index, "abc", sessionGeneration = 1
                )
                sender.trackSent(
                    3L + index, messages[index],
                    sessionGeneration = 1, epoch = epoch,
                    currentText = "abc"
                )
            }
            assertEquals("abcpqxy", sender.ackedBaseline)
            assertTrue(sender.awaitingResync)
            return Triple(sender, epoch, messages[2])
        }

        // Noop escape retains the settled record: its ack reveals exactly and
        // a second Resync fixes.
        val noop = allButLastRevealed()
        noop.first.resetBaseline("abcpqxy")
        assertTrue(noop.first.resyncMessages("abcpqxy").isEmpty())
        assertFalse(noop.first.awaitingResync)
        noop.first.onAck(5, "abcpqxy", sessionGeneration = 1)
        noop.first.trackSent(
            5, noop.third, sessionGeneration = 1,
            epoch = noop.second, currentText = "abcpqxy"
        )
        assertEquals("abcpqxymn", noop.first.ackedBaseline)
        assertTrue(noop.first.awaitingResync)
        val noopFix = noop.first.resyncMessages("abcpqxy")
        assertEquals(
            EditPayload(2, ""),
            (noopFix[0] as KeyboardMessage.Edit).payload
        )
        noop.first.trackSent(
            2, noopFix[0], sessionGeneration = 3,
            epoch = noop.first.currentEpoch()
        )
        noop.first.onAck(2, "abcpqxy", sessionGeneration = 3)
        assertFalse(noop.first.awaitingResync)
        noop.first.onAck(5, "abcpqxy", sessionGeneration = 1)
        assertFalse(noop.first.awaitingResync)

        // Escape diff queued: the marked ack cancels it at the send moment;
        // the second Resync diffs from the revealed PC text exactly.
        val queued = allButLastRevealed()
        queued.first.resetBaseline("zz")
        val queuedDiff = queued.first.resyncMessages("zz")
        assertEquals(
            EditPayload(7, "zz"),
            (queuedDiff[0] as KeyboardMessage.Edit).payload
        )
        queued.first.onAck(5, "zz", sessionGeneration = 1)
        queued.first.trackSent(
            5, queued.third, sessionGeneration = 1,
            epoch = queued.second, currentText = "zz"
        )
        assertEquals("abcpqxymn", queued.first.ackedBaseline)
        assertTrue(queued.first.awaitingResync)
        assertNull(queued.first.owedCopiesBeforeSend(queuedDiff[0]))
        queued.first.onSendFailed(
            sessionGeneration = 3, failedMessages = queuedDiff
        )
        val queuedFix = queued.first.resyncMessages("zz")
        assertEquals(
            EditPayload(9, "zz"),
            (queuedFix[0] as KeyboardMessage.Edit).payload
        )
        queued.first.trackSent(
            3, queuedFix[0], sessionGeneration = 3,
            epoch = queued.first.currentEpoch()
        )
        queued.first.onAck(3, "zz", sessionGeneration = 3)
        assertEquals("zz", queued.first.ackedBaseline)
        assertFalse(queued.first.awaitingResync)

        // Escape diff already sent: both effects exact.
        val sent = allButLastRevealed()
        sent.first.resetBaseline("zz")
        val sentDiff = sent.first.resyncMessages("zz")
        sent.first.trackSent(
            2, sentDiff[0], sessionGeneration = 3,
            epoch = sent.first.currentEpoch()
        )
        sent.first.onAck(5, "zz", sessionGeneration = 1)
        sent.first.trackSent(
            5, sent.third, sessionGeneration = 1,
            epoch = sent.second, currentText = "zz"
        )
        sent.first.onAck(2, "zz", sessionGeneration = 3)
        assertEquals("abzz", sent.first.ackedBaseline)
        assertTrue(sent.first.awaitingResync)
        val sentFix = sent.first.resyncMessages("zz")
        assertEquals(
            EditPayload(4, "zz"),
            (sentFix[0] as KeyboardMessage.Edit).payload
        )
        sent.first.trackSent(
            3, sentFix[0], sessionGeneration = 3,
            epoch = sent.first.currentEpoch()
        )
        sent.first.onAck(3, "zz", sessionGeneration = 3)
        assertFalse(sent.first.awaitingResync)
        sent.first.onAck(5, "zz", sessionGeneration = 1)
        assertFalse(sent.first.awaitingResync)

        // Escape rejected in full / failed to send: the settled record stays
        // ordinary, its ack reveals, and the fix diff is exact.
        for (failSend in listOf(false, true)) {
            val label = "escape failSend=$failSend"
            val escape = allButLastRevealed()
            escape.first.resetBaseline("zz")
            val escapeDiff = escape.first.resyncMessages("zz")
            if (failSend) {
                escape.first.onSendFailed(
                    sessionGeneration = 3,
                    failedMessages = escapeDiff
                )
            } else {
                escape.first.trackSent(
                    2, escapeDiff[0], sessionGeneration = 3,
                    epoch = escape.first.currentEpoch()
                )
                escape.first.onRejected(2, sessionGeneration = 3)
            }
            assertEquals(
                label, "abcpqxy", escape.first.ackedBaseline
            )
            assertTrue(label, escape.first.awaitingResync)
            escape.first.onAck(5, "zz", sessionGeneration = 1)
            escape.first.trackSent(
                5, escape.third, sessionGeneration = 1,
                epoch = escape.second, currentText = "zz"
            )
            assertEquals(
                label, "abcpqxymn", escape.first.ackedBaseline
            )
            assertTrue(label, escape.first.awaitingResync)
            val escapeFix = escape.first.resyncMessages("zz")
            assertEquals(
                label, EditPayload(9, "zz"),
                (escapeFix[0] as KeyboardMessage.Edit).payload
            )
            escape.first.trackSent(
                3, escapeFix[0], sessionGeneration = 3,
                epoch = escape.first.currentEpoch()
            )
            escape.first.onAck(3, "zz", sessionGeneration = 3)
            assertEquals(label, "zz", escape.first.ackedBaseline)
            assertFalse(label, escape.first.awaitingResync)
        }

        // Escape partial fold after the marked ack.
        val escapeFold = allButLastRevealed()
        escapeFold.first.resetBaseline("zz")
        val escapeFoldDiff = escapeFold.first.resyncMessages("zz")
        escapeFold.first.trackSent(
            2, escapeFoldDiff[0], sessionGeneration = 3,
            epoch = escapeFold.first.currentEpoch()
        )
        escapeFold.first.onAck(5, "zz", sessionGeneration = 1)
        escapeFold.first.trackSent(
            5, escapeFold.third, sessionGeneration = 1,
            epoch = escapeFold.second, currentText = "zz"
        )
        escapeFold.first.onRejected(
            2, appliedBackspaces = 7, appliedText = "z",
            sessionGeneration = 3
        )
        assertEquals("abz", escapeFold.first.ackedBaseline)
        assertTrue(escapeFold.first.awaitingResync)
        val escapeFoldFix = escapeFold.first.resyncMessages("zz")
        escapeFold.first.trackSent(
            3, escapeFoldFix[0], sessionGeneration = 3,
            epoch = escapeFold.first.currentEpoch()
        )
        escapeFold.first.onAck(3, "zz", sessionGeneration = 3)
        assertEquals("zz", escapeFold.first.ackedBaseline)
        assertFalse(escapeFold.first.awaitingResync)

        // Chunked escape, marked ack between chunks: the remaining chunk
        // cancels and the acked baseline is the exact PC prefix; a second
        // Resync fixes.
        val chunkEscape = allButLastRevealed()
        val chunkBox = "z".repeat(2500)
        chunkEscape.first.resetBaseline(chunkBox)
        val chunkDiff = chunkEscape.first.resyncMessages(chunkBox)
        assertEquals(2, chunkDiff.size)
        chunkEscape.first.trackSent(
            2, chunkDiff[0], sessionGeneration = 3,
            epoch = chunkEscape.first.currentEpoch()
        )
        chunkEscape.first.onAck(2, chunkBox, sessionGeneration = 3)
        chunkEscape.first.onAck(5, chunkBox, sessionGeneration = 1)
        chunkEscape.first.trackSent(
            5, chunkEscape.third, sessionGeneration = 1,
            epoch = chunkEscape.second, currentText = chunkBox
        )
        assertEquals(
            "ab" + "z".repeat(2000),
            chunkEscape.first.ackedBaseline
        )
        assertTrue(chunkEscape.first.awaitingResync)
        assertNull(
            chunkEscape.first.owedCopiesBeforeSend(chunkDiff[1])
        )
        chunkEscape.first.onSendFailed(
            sessionGeneration = 3, failedMessages = chunkDiff
        )
        val chunkFix = chunkEscape.first.resyncMessages(chunkBox)
        var chunkSeq = 4L
        for (message in chunkFix) {
            chunkEscape.first.trackSent(
                chunkSeq, message, sessionGeneration = 3,
                epoch = chunkEscape.first.currentEpoch()
            )
            chunkEscape.first.onAck(
                chunkSeq, chunkBox, sessionGeneration = 3
            )
            chunkSeq++
        }
        assertEquals(chunkBox, chunkEscape.first.ackedBaseline)
        assertFalse(chunkEscape.first.awaitingResync)
        chunkEscape.first.onAck(5, chunkBox, sessionGeneration = 1)
        assertFalse(chunkEscape.first.awaitingResync)

        // Chunked escape with the remaining chunk already sent: both effects
        // exact and awaiting.
        val chunkSent = allButLastRevealed()
        chunkSent.first.resetBaseline(chunkBox)
        val chunkSentDiff = chunkSent.first.resyncMessages(chunkBox)
        chunkSent.first.trackSent(
            2, chunkSentDiff[0], sessionGeneration = 3,
            epoch = chunkSent.first.currentEpoch()
        )
        chunkSent.first.onAck(2, chunkBox, sessionGeneration = 3)
        chunkSent.first.trackSent(
            3, chunkSentDiff[1], sessionGeneration = 3,
            epoch = chunkSent.first.currentEpoch()
        )
        chunkSent.first.onAck(5, chunkBox, sessionGeneration = 1)
        chunkSent.first.trackSent(
            5, chunkSent.third, sessionGeneration = 1,
            epoch = chunkSent.second, currentText = chunkBox
        )
        chunkSent.first.onAck(3, chunkBox, sessionGeneration = 3)
        assertEquals(
            "ab" + chunkBox, chunkSent.first.ackedBaseline
        )
        assertTrue(chunkSent.first.awaitingResync)
        val chunkSentFix = chunkSent.first.resyncMessages(chunkBox)
        var chunkSentSeq = 4L
        for (message in chunkSentFix) {
            chunkSent.first.trackSent(
                chunkSentSeq, message, sessionGeneration = 3,
                epoch = chunkSent.first.currentEpoch()
            )
            chunkSent.first.onAck(
                chunkSentSeq, chunkBox, sessionGeneration = 3
            )
            chunkSentSeq++
        }
        assertFalse(chunkSent.first.awaitingResync)
    }

    @Test
    fun probeRound33DeclarationPartialFoldRetainsMarkedAck() {
        // A Resync declaration that partly folded was treated as fully landed
        // (fullyLandedWith's second clause repeated the first), so the fold
        // superseded the marked record and made its same-seq ack stale.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }
        fun secondResync(
            sender: KeyboardSender,
            box: String,
            firstSeq: Long,
            generation: Long = 1,
            label: String = ""
        ) {
            var seq = firstSeq
            for (message in sender.resyncMessages(box)) {
                sender.trackSent(
                    seq, message, sessionGeneration = generation,
                    epoch = sender.currentEpoch(),
                    currentText = box
                )
                sender.onAck(seq, box, sessionGeneration = generation)
                seq++
            }
            assertEquals(label, box, sender.ackedBaseline)
            assertFalse(label, sender.awaitingResync)
        }
        fun permutations(
            items: List<String>
        ): List<List<String>> =
            if (items.size <= 1) {
                listOf(items)
            } else {
                items.flatMap { head ->
                    permutations(items - head).map {
                        listOf(head) + it
                    }
                }
            }

        // Early partial, every ack/track/fold permutation of the marked
        // message and the declaration sent anyway: ackP before, between, and
        // after the fold all reveal exactly beside it.
        for (order in permutations(
            listOf("ackP", "trackP", "trackR", "foldR")
        )) {
            val label = "early perm $order"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val rejected = sender.composeMessages("pq")
            sender.onRejected(
                3, appliedText = "p", sessionGeneration = 1
            )
            val diff = sender.resyncMessages("abcpqr")
            assertEquals(
                label, EditPayload(0, "qr"),
                (diff[0] as KeyboardMessage.Edit).payload
            )
            for (event in order) {
                when (event) {
                    "ackP" -> sender.onAck(
                        3, "abcpqr", sessionGeneration = 1
                    )
                    "trackP" -> sender.trackSent(
                        3, rejected[0], sessionGeneration = 1,
                        epoch = epoch, currentText = "abcpqr"
                    )
                    "trackR" -> sender.trackSent(
                        4, diff[0], sessionGeneration = 1,
                        epoch = sender.currentEpoch(),
                        currentText = "abcpqr"
                    )
                    "foldR" -> sender.onRejected(
                        4, appliedText = "q",
                        sessionGeneration = 1
                    )
                }
            }
            assertEquals(label, "abcpqq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            secondResync(sender, "abcpqr", 5, label = label)
            sender.onAck(3, "abcpqr", sessionGeneration = 1)
            assertEquals(label, "abcpqr", sender.ackedBaseline)
            assertFalse(label, sender.awaitingResync)
        }

        // Settled partial and tracked partial / full, ackP after the fold
        // (trackP in both orders where it is still outstanding).
        for (variant in listOf(
            "settled", "trackedPartial", "trackedFull",
            "earlyFull"
        )) {
            for (trackFirst in listOf(false, true)) {
                val label = "$variant trackFirst=$trackFirst"
                val sender = ackedAbcSender()
                val epoch = sender.currentEpoch()
                val rejected = sender.composeMessages("pq")
                when (variant) {
                    "settled" -> {
                        sender.onRejected(
                            3, appliedText = "p",
                            sessionGeneration = 1
                        )
                        assertTrue(
                            label,
                            sender.resyncMessages("abcp").isEmpty()
                        )
                        assertFalse(label, sender.awaitingResync)
                    }
                    "trackedPartial" -> {
                        sender.trackSent(
                            3, rejected[0],
                            sessionGeneration = 1,
                            epoch = epoch
                        )
                        sender.onRejected(
                            3, appliedText = "p",
                            sessionGeneration = 1
                        )
                    }
                    "trackedFull" -> {
                        sender.trackSent(
                            3, rejected[0],
                            sessionGeneration = 1,
                            epoch = epoch
                        )
                        sender.onRejected(
                            3, sessionGeneration = 1
                        )
                    }
                    else -> {
                        sender.onRejected(
                            3, sessionGeneration = 1
                        )
                        sender.onDisconnect(
                            "abcpqr", sessionGeneration = 2
                        )
                        sender.onReconnect(
                            "abcpqr", sessionGeneration = 3
                        )
                    }
                }
                val generation =
                    if (variant == "earlyFull") 3L else 1L
                val diffSeq =
                    if (variant == "earlyFull") 2L else 4L
                val diff = sender.resyncMessages("abcpqr")
                assertEquals(label, 1, diff.size)
                sender.trackSent(
                    diffSeq, diff[0],
                    sessionGeneration = generation,
                    epoch = sender.currentEpoch(),
                    currentText = "abcpqr"
                )
                // Fold everything but the last grapheme of the declaration.
                val payload =
                    (diff[0] as KeyboardMessage.Edit).payload
                sender.onRejected(
                    diffSeq,
                    appliedText = payload.text.dropLast(1),
                    sessionGeneration = generation
                )
                val outstandingTrack = variant == "settled" ||
                    variant == "earlyFull"
                if (trackFirst && outstandingTrack) {
                    sender.trackSent(
                        3, rejected[0], sessionGeneration = 1,
                        epoch = epoch, currentText = "abcpqr"
                    )
                }
                sender.onAck(3, "abcpqr", sessionGeneration = 1)
                if (!trackFirst && outstandingTrack) {
                    sender.trackSent(
                        3, rejected[0], sessionGeneration = 1,
                        epoch = epoch, currentText = "abcpqr"
                    )
                }
                // PC: marked "pq" in full beside the fold.
                val expected = if (
                    variant == "trackedFull" ||
                    variant == "earlyFull"
                ) {
                    "abcpqpq"
                } else {
                    "abcpqq"
                }
                assertEquals(label, expected, sender.ackedBaseline)
                assertTrue(label, sender.awaitingResync)
                secondResync(
                    sender, "abcpqr", diffSeq + 1,
                    generation = generation, label = label
                )
                sender.onAck(3, "abcpqr", sessionGeneration = 1)
                assertFalse(label, sender.awaitingResync)
            }
        }

        // Backspace declaration partly folded, ackP after: declaration
        // deletes 3, only 2 applied.
        for (trackFirst in listOf(false, true)) {
            val label = "backspace trackFirst=$trackFirst"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val rejected = sender.composeMessages("pq")
            sender.onRejected(
                3, appliedText = "p", sessionGeneration = 1
            )
            val diff = sender.resyncMessages("a")
            assertEquals(
                label, EditPayload(3, ""),
                (diff[0] as KeyboardMessage.Edit).payload
            )
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = "a"
            )
            sender.onRejected(
                4, appliedBackspaces = 2, sessionGeneration = 1
            )
            assertEquals(label, "ab", sender.ackedBaseline)
            if (trackFirst) {
                sender.trackSent(
                    3, rejected[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "a"
                )
            }
            sender.onAck(3, "a", sessionGeneration = 1)
            if (!trackFirst) {
                sender.trackSent(
                    3, rejected[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "a"
                )
            }
            // PC "abcpq" less the 2 applied deletions.
            assertEquals(label, "abc", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            secondResync(sender, "a", 5, label = label)
        }

        // Reset-escape declaration partly folded, ackP after (and every event
        // permutation): escape deletes 7 and inserts "zz", only delete-7 +
        // "z" applied, over the settled full "mn".
        fun allButLastRevealed():
            Triple<KeyboardSender, Long, KeyboardMessage> {
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val messages = listOf("pq", "xy", "mn").map {
                sender.composeMessages(it)[0]
            }
            for (seq in 3L..5L) {
                sender.onRejected(seq, sessionGeneration = 1)
            }
            sender.onDisconnect("abc", sessionGeneration = 2)
            sender.onReconnect("abc", sessionGeneration = 3)
            for (index in 0..1) {
                sender.onAck(
                    3L + index, "abc", sessionGeneration = 1
                )
                sender.trackSent(
                    3L + index, messages[index],
                    sessionGeneration = 1, epoch = epoch,
                    currentText = "abc"
                )
            }
            assertEquals("abcpqxy", sender.ackedBaseline)
            assertTrue(sender.awaitingResync)
            return Triple(sender, epoch, messages[2])
        }
        for (order in permutations(
            listOf("ackP", "trackP", "trackE", "foldE")
        )) {
            val label = "escape perm $order"
            val (sender, epoch, last) = allButLastRevealed()
            sender.resetBaseline("zz")
            val diff = sender.resyncMessages("zz")
            assertEquals(
                label, EditPayload(7, "zz"),
                (diff[0] as KeyboardMessage.Edit).payload
            )
            for (event in order) {
                when (event) {
                    "ackP" -> sender.onAck(
                        5, "zz", sessionGeneration = 1
                    )
                    "trackP" -> sender.trackSent(
                        5, last, sessionGeneration = 1,
                        epoch = epoch, currentText = "zz"
                    )
                    "trackE" -> sender.trackSent(
                        2, diff[0], sessionGeneration = 3,
                        epoch = sender.currentEpoch(),
                        currentText = "zz"
                    )
                    "foldE" -> sender.onRejected(
                        2, appliedBackspaces = 7,
                        appliedText = "z", sessionGeneration = 3
                    )
                }
            }
            // PC "abcpqxymn" less 7, plus the folded "z".
            assertEquals(label, "abz", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            secondResync(
                sender, "zz", 3, generation = 3, label = label
            )
            sender.onAck(5, "zz", sessionGeneration = 1)
            assertEquals(label, "zz", sender.ackedBaseline)
            assertFalse(label, sender.awaitingResync)
        }

        // Chunked declaration: chunk outcomes permuted, ackP before / between
        // / after the chunks.
        val chunkBox = "abcp" + "q".repeat(2500)
        // (part1 applied q count or -1 ack / -2 fail, part2 applied q count
        // or -1 ack / -2 fail)
        val chunkOutcomes = listOf(
            1000 to -1, -1 to 250, 1000 to 250,
            1000 to -2, -2 to 250, 0 to -1
        )
        for ((applied1, applied2) in chunkOutcomes) {
            for (ackPosition in listOf(
                "before", "middle", "after"
            )) {
                for (chunkOrder in listOf(
                    listOf(0, 1), listOf(1, 0)
                )) {
                    val label = "chunked $applied1/$applied2 " +
                        "ackP=$ackPosition order=$chunkOrder"
                    val sender = ackedAbcSender()
                    val epoch = sender.currentEpoch()
                    val rejected = sender.composeMessages("pq")
                    sender.onRejected(
                        3, appliedText = "p",
                        sessionGeneration = 1
                    )
                    val diff = sender.resyncMessages(chunkBox)
                    assertEquals(label, 2, diff.size)
                    // Both chunks already sent.
                    diff.forEachIndexed { index, message ->
                        sender.trackSent(
                            4L + index, message,
                            sessionGeneration = 1,
                            epoch = sender.currentEpoch(),
                            currentText = chunkBox
                        )
                    }
                    fun chunkOutcome(index: Int) {
                        val applied =
                            if (index == 0) applied1 else applied2
                        when {
                            applied == -1 -> sender.onAck(
                                4L + index, chunkBox,
                                sessionGeneration = 1
                            )
                            applied == -2 -> sender.onRejected(
                                4L + index,
                                sessionGeneration = 1
                            )
                            else -> sender.onRejected(
                                4L + index,
                                appliedText = "q".repeat(applied),
                                sessionGeneration = 1
                            )
                        }
                    }
                    fun ackMarked() {
                        sender.onAck(
                            3, chunkBox, sessionGeneration = 1
                        )
                        sender.trackSent(
                            3, rejected[0],
                            sessionGeneration = 1,
                            epoch = epoch,
                            currentText = chunkBox
                        )
                    }
                    if (ackPosition == "before") ackMarked()
                    chunkOutcome(chunkOrder[0])
                    if (ackPosition == "middle") ackMarked()
                    chunkOutcome(chunkOrder[1])
                    if (ackPosition == "after") ackMarked()
                    // A part-2 ack arriving first covers part 1 too (acks
                    // cover every seq up to theirs), so part 1 landed in
                    // full whatever its later duplicate outcome says.
                    val effective1 = if (
                        chunkOrder[0] == 1 && applied2 == -1
                    ) {
                        -1
                    } else {
                        applied1
                    }
                    val appliedTotal =
                        (if (effective1 > 0) {
                            effective1
                        } else if (effective1 == -1) {
                            2000
                        } else {
                            0
                        }) + (if (applied2 > 0) {
                            applied2
                        } else if (applied2 == -1) {
                            500
                        } else {
                            0
                        })
                    // Marked "pq" in full (+1 q over the folded "p") beside
                    // the applied chunks, unless every chunk acked in full
                    // before ackP (a part-2 ack first covers part 1): then
                    // the declaration completed and ackP is stale.
                    val completedBeforeAck =
                        effective1 == -1 && applied2 == -1 &&
                            ackPosition != "before"
                    if (completedBeforeAck) {
                        assertEquals(
                            label, chunkBox,
                            sender.ackedBaseline
                        )
                        assertFalse(label, sender.awaitingResync)
                    } else {
                        assertEquals(
                            label,
                            "abcp" +
                                "q".repeat(appliedTotal + 1),
                            sender.ackedBaseline
                        )
                        assertTrue(label, sender.awaitingResync)
                    }
                    secondResync(
                        sender, chunkBox, 6, label = label
                    )
                    sender.onAck(
                        3, chunkBox, sessionGeneration = 1
                    )
                    assertFalse(label, sender.awaitingResync)
                }
            }
        }

        // Chunked declaration with the remaining chunk still queued when ackP
        // lands between a fold and that chunk: it cancels at the send moment.
        val queued = ackedAbcSender()
        val queuedEpoch = queued.currentEpoch()
        val queuedMsg = queued.composeMessages("pq")
        queued.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        val queuedDiff = queued.resyncMessages(chunkBox)
        queued.trackSent(
            4, queuedDiff[0], sessionGeneration = 1,
            epoch = queued.currentEpoch(),
            currentText = chunkBox
        )
        queued.onRejected(
            4, appliedText = "q".repeat(1000),
            sessionGeneration = 1
        )
        queued.onAck(3, chunkBox, sessionGeneration = 1)
        queued.trackSent(
            3, queuedMsg[0], sessionGeneration = 1,
            epoch = queuedEpoch, currentText = chunkBox
        )
        assertEquals(
            "abcp" + "q".repeat(1001), queued.ackedBaseline
        )
        assertTrue(queued.awaitingResync)
        assertNull(queued.owedCopiesBeforeSend(queuedDiff[1]))
        queued.onSendFailed(
            sessionGeneration = 1, failedMessages = queuedDiff
        )
        secondResync(queued, chunkBox, 6, label = "queued")


        // A second declaration that also folds retains the marked ack the
        // same way.
        val twice = ackedAbcSender()
        val twiceEpoch = twice.currentEpoch()
        val twiceMsg = twice.composeMessages("pq")
        twice.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        val twiceDiff = twice.resyncMessages("abcpqrs")
        twice.trackSent(
            4, twiceDiff[0], sessionGeneration = 1,
            epoch = twice.currentEpoch(),
            currentText = "abcpqrs"
        )
        twice.onRejected(
            4, appliedText = "q", sessionGeneration = 1
        )
        assertEquals("abcpq", twice.ackedBaseline)
        val twiceSecond = twice.resyncMessages("abcpqrs")
        assertEquals(
            EditPayload(0, "rs"),
            (twiceSecond[0] as KeyboardMessage.Edit).payload
        )
        twice.trackSent(
            5, twiceSecond[0], sessionGeneration = 1,
            epoch = twice.currentEpoch(),
            currentText = "abcpqrs"
        )
        twice.onRejected(
            5, appliedText = "r", sessionGeneration = 1
        )
        assertEquals("abcpqr", twice.ackedBaseline)
        twice.onAck(3, "abcpqrs", sessionGeneration = 1)
        twice.trackSent(
            3, twiceMsg[0], sessionGeneration = 1,
            epoch = twiceEpoch, currentText = "abcpqrs"
        )
        assertEquals("abcpqqr", twice.ackedBaseline)
        assertTrue(twice.awaitingResync)
        secondResync(twice, "abcpqrs", 6, label = "twice")

        // Chunked escape partly folded, ackP between and after the chunks,
        // chunk outcomes permuted.
        val escapeBox = "z".repeat(2500)
        for (ackPosition in listOf("before", "middle", "after")) {
            for (chunkOrder in listOf(
                listOf(0, 1), listOf(1, 0)
            )) {
                val label = "chunked escape ackP=$ackPosition " +
                    "order=$chunkOrder"
                val (sender, epoch, last) = allButLastRevealed()
                sender.resetBaseline(escapeBox)
                val diff = sender.resyncMessages(escapeBox)
                assertEquals(label, 2, diff.size)
                diff.forEachIndexed { index, message ->
                    sender.trackSent(
                        2L + index, message,
                        sessionGeneration = 3,
                        epoch = sender.currentEpoch(),
                        currentText = escapeBox
                    )
                }
                fun chunkOutcome(index: Int) {
                    if (index == 0) {
                        sender.onRejected(
                            2, appliedBackspaces = 7,
                            appliedText = "z".repeat(1000),
                            sessionGeneration = 3
                        )
                    } else {
                        sender.onAck(
                            3, escapeBox, sessionGeneration = 3
                        )
                    }
                }
                fun ackMarked() {
                    sender.onAck(
                        5, escapeBox, sessionGeneration = 1
                    )
                    sender.trackSent(
                        5, last, sessionGeneration = 1,
                        epoch = epoch, currentText = escapeBox
                    )
                }
                if (ackPosition == "before") ackMarked()
                chunkOutcome(chunkOrder[0])
                if (ackPosition == "middle") ackMarked()
                chunkOutcome(chunkOrder[1])
                if (ackPosition == "after") ackMarked()
                // PC "abcpqxymn" less 7, plus 1000 + 500 z. A part-2 ack
                // first covers part 1 in full instead: 2000 + 500 z, and
                // ackP after that completion is stale.
                if (chunkOrder[0] == 1 &&
                    ackPosition != "before"
                ) {
                    assertEquals(
                        label, escapeBox, sender.ackedBaseline
                    )
                    assertFalse(label, sender.awaitingResync)
                } else if (chunkOrder[0] == 1) {
                    assertEquals(
                        label, "ab" + escapeBox,
                        sender.ackedBaseline
                    )
                    assertTrue(label, sender.awaitingResync)
                    secondResync(
                        sender, escapeBox, 4,
                        generation = 3, label = label
                    )
                } else {
                    assertEquals(
                        label, "ab" + "z".repeat(1500),
                        sender.ackedBaseline
                    )
                    assertTrue(label, sender.awaitingResync)
                    secondResync(
                        sender, escapeBox, 4,
                        generation = 3, label = label
                    )
                }
            }
        }

        // Chunked backspace declaration partly folded, ackP after both
        // chunks.
        val deletion = KeyboardSender()
        deletion.onReconnect("", sessionGeneration = 1)
        val deletionFirst =
            deletion.onLiveTextChanged("x".repeat(2500))
        deletionFirst.forEachIndexed { index, message ->
            deletion.trackSent(
                2L + index, message, sessionGeneration = 1,
                epoch = deletion.currentEpoch()
            )
            deletion.onAck(
                2L + index, "x".repeat(2500),
                sessionGeneration = 1
            )
        }
        deletion.clearReclaim()
        val deletionEpoch = deletion.currentEpoch()
        val deletionMsg = deletion.composeMessages("pq")
        deletion.onRejected(
            4, appliedText = "p", sessionGeneration = 1
        )
        val deletionDiff = deletion.resyncMessages("a")
        assertEquals(2, deletionDiff.size)
        deletionDiff.forEachIndexed { index, message ->
            deletion.trackSent(
                5L + index, message, sessionGeneration = 1,
                epoch = deletion.currentEpoch(),
                currentText = "a"
            )
        }
        deletion.onRejected(
            5, appliedBackspaces = 1000,
            sessionGeneration = 1
        )
        deletion.onAck(6, "a", sessionGeneration = 1)
        deletion.onAck(4, "a", sessionGeneration = 1)
        deletion.trackSent(
            4, deletionMsg[0], sessionGeneration = 1,
            epoch = deletionEpoch, currentText = "a"
        )
        // PC x2500 + "pq", less the 1000 applied deletions and part 2's 501,
        // plus "a".
        assertEquals(
            "x".repeat(1001) + "a", deletion.ackedBaseline
        )
        assertTrue(deletion.awaitingResync)
        secondResync(deletion, "a", 7, label = "deletion")

        // Duplicate full ack for a folded declaration chunk, then ackP: both
        // full effects exact.
        val duplicate = ackedAbcSender()
        val duplicateEpoch = duplicate.currentEpoch()
        val duplicateMsg = duplicate.composeMessages("pq")
        duplicate.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        val duplicateDiff = duplicate.resyncMessages("abcpqr")
        duplicate.trackSent(
            4, duplicateDiff[0], sessionGeneration = 1,
            epoch = duplicate.currentEpoch(),
            currentText = "abcpqr"
        )
        duplicate.onRejected(
            4, appliedText = "q", sessionGeneration = 1
        )
        duplicate.onAck(4, "abcpqr", sessionGeneration = 1)
        duplicate.onAck(3, "abcpqr", sessionGeneration = 1)
        duplicate.trackSent(
            3, duplicateMsg[0], sessionGeneration = 1,
            epoch = duplicateEpoch, currentText = "abcpqr"
        )
        assertEquals("abcpqqr", duplicate.ackedBaseline)
        assertTrue(duplicate.awaitingResync)
        secondResync(
            duplicate, "abcpqr", 5, label = "duplicate"
        )

        // Design intact: a declaration whose every chunk acked in full still
        // supersedes, single and chunked, and the marked ack after it is
        // stale.
        val full = ackedAbcSender()
        val fullEpoch = full.currentEpoch()
        val fullMsg = full.composeMessages("pq")
        full.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        val fullDiff = full.resyncMessages("abcpqr")
        full.trackSent(
            4, fullDiff[0], sessionGeneration = 1,
            epoch = full.currentEpoch(), currentText = "abcpqr"
        )
        full.onAck(4, "abcpqr", sessionGeneration = 1)
        assertEquals("abcpqr", full.ackedBaseline)
        assertFalse(full.awaitingResync)
        full.onAck(3, "abcpqr", sessionGeneration = 1)
        full.trackSent(
            3, fullMsg[0], sessionGeneration = 1,
            epoch = fullEpoch, currentText = "abcpqr"
        )
        assertEquals("abcpqr", full.ackedBaseline)
        assertFalse(full.awaitingResync)

        val fullChunked = ackedAbcSender()
        val fullChunkedEpoch = fullChunked.currentEpoch()
        val fullChunkedMsg = fullChunked.composeMessages("pq")
        fullChunked.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        val fullChunkedDiff = fullChunked.resyncMessages(chunkBox)
        fullChunkedDiff.forEachIndexed { index, message ->
            fullChunked.trackSent(
                4L + index, message, sessionGeneration = 1,
                epoch = fullChunked.currentEpoch(),
                currentText = chunkBox
            )
            fullChunked.onAck(
                4L + index, chunkBox, sessionGeneration = 1
            )
        }
        assertEquals(chunkBox, fullChunked.ackedBaseline)
        assertFalse(fullChunked.awaitingResync)
        fullChunked.onAck(3, chunkBox, sessionGeneration = 1)
        fullChunked.trackSent(
            3, fullChunkedMsg[0], sessionGeneration = 1,
            epoch = fullChunkedEpoch, currentText = chunkBox
        )
        assertEquals(chunkBox, fullChunked.ackedBaseline)
        assertFalse(fullChunked.awaitingResync)
    }

    @Test
    fun probeRound34DeclarationFullRejectExactLanding() {
        // "abc" acked, "pq" partly applied "p" (baseline "abcp"), box
        // "abcpq", Resync declaration "+q" tracked, then the marked "pq" ack
        // reveals the PC already holds "abcpq" exactly.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }

        // Single, tracked partial and early partial (marked ack before /
        // after its late track), and the declaration's own rejection racing
        // ahead of its track.
        for (variant in listOf(
            "tracked", "earlyAckFirst", "earlyTrackFirst",
            "earlyDeclarationReject"
        )) {
            val label = "single $variant"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val marked = sender.composeMessages("pq")
            if (variant == "tracked" ||
                variant == "earlyDeclarationReject"
            ) {
                sender.trackSent(
                    3, marked[0], sessionGeneration = 1,
                    epoch = epoch
                )
            }
            sender.onRejected(
                3, appliedText = "p", sessionGeneration = 1
            )
            assertEquals(label, "abcp", sender.ackedBaseline)
            val diff = sender.resyncMessages("abcpq")
            assertEquals(
                label, EditPayload(0, "q"),
                (diff[0] as KeyboardMessage.Edit).payload
            )
            if (variant != "earlyDeclarationReject") {
                sender.trackSent(
                    4, diff[0], sessionGeneration = 1,
                    epoch = sender.currentEpoch(),
                    currentText = "abcpq"
                )
            }
            fun ackMarked() {
                sender.onAck(
                    3, "abcpq", sessionGeneration = 1
                )
                if (variant.startsWith("early") &&
                    variant != "earlyDeclarationReject"
                ) {
                    sender.trackSent(
                        3, marked[0], sessionGeneration = 1,
                        epoch = epoch, currentText = "abcpq"
                    )
                }
            }
            if (variant == "earlyTrackFirst") {
                sender.trackSent(
                    3, marked[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "abcpq"
                )
            }
            ackMarked()
            assertEquals(label, "abcpq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            sender.onRejected(4, sessionGeneration = 1)
            if (variant == "earlyDeclarationReject") {
                // Outcome known, late track still owed: awaiting stands until
                // it reconciles.
                assertEquals(
                    label, "abcpq", sender.ackedBaseline
                )
                assertTrue(label, sender.awaitingResync)
                sender.trackSent(
                    4, diff[0], sessionGeneration = 1,
                    epoch = sender.currentEpoch(),
                    currentText = "abcpq"
                )
            }
            assertEquals(label, "abcpq", sender.ackedBaseline)
            assertFalse(label, sender.awaitingResync)
            assertTrue(
                label,
                sender.resyncMessages("abcpq").isEmpty()
            )
            assertFalse(label, sender.awaitingResync)
        }

        // Settled partial: the fold settles at box "abcp" first, the box then
        // grows to "abcpq" and the declaration over the settled record
        // rejects in full after the marked reveal.
        val settled = ackedAbcSender()
        val settledEpoch = settled.currentEpoch()
        val settledMsg = settled.composeMessages("pq")
        settled.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        assertTrue(settled.resyncMessages("abcp").isEmpty())
        assertFalse(settled.awaitingResync)
        val settledDiff = settled.resyncMessages("abcpq")
        settled.trackSent(
            4, settledDiff[0], sessionGeneration = 1,
            epoch = settled.currentEpoch(),
            currentText = "abcpq"
        )
        settled.onAck(3, "abcpq", sessionGeneration = 1)
        settled.trackSent(
            3, settledMsg[0], sessionGeneration = 1,
            epoch = settledEpoch, currentText = "abcpq"
        )
        assertEquals("abcpq", settled.ackedBaseline)
        assertTrue(settled.awaitingResync)
        settled.onRejected(4, sessionGeneration = 1)
        assertEquals("abcpq", settled.ackedBaseline)
        assertFalse(settled.awaitingResync)
        assertTrue(settled.resyncMessages("abcpq").isEmpty())

        // Second declaration: the first "+qq" folds "q", the second "+q"
        // rejects in full after the marked ack reveals the exact box.
        val second = ackedAbcSender()
        val secondEpoch = second.currentEpoch()
        val secondMsg = second.composeMessages("pq")
        second.trackSent(
            3, secondMsg[0], sessionGeneration = 1,
            epoch = secondEpoch
        )
        second.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        val secondFirst = second.resyncMessages("abcpqq")
        second.trackSent(
            4, secondFirst[0], sessionGeneration = 1,
            epoch = second.currentEpoch(),
            currentText = "abcpqq"
        )
        second.onRejected(
            4, appliedText = "q", sessionGeneration = 1
        )
        assertEquals("abcpq", second.ackedBaseline)
        val secondDiff = second.resyncMessages("abcpqq")
        assertEquals(
            EditPayload(0, "q"),
            (secondDiff[0] as KeyboardMessage.Edit).payload
        )
        second.trackSent(
            5, secondDiff[0], sessionGeneration = 1,
            epoch = second.currentEpoch(),
            currentText = "abcpqq"
        )
        second.onAck(3, "abcpqq", sessionGeneration = 1)
        assertEquals("abcpqq", second.ackedBaseline)
        assertTrue(second.awaitingResync)
        second.onRejected(5, sessionGeneration = 1)
        assertEquals("abcpqq", second.ackedBaseline)
        assertFalse(second.awaitingResync)
        assertTrue(second.resyncMessages("abcpqq").isEmpty())

        // Chunked declaration, both chunk-rejection orders: rejecting the
        // last chunk first used to revert to the first chunk's resulting
        // text, then rejecting the first chunk reverted again to the folded
        // baseline.
        for (order in listOf(listOf(0, 1), listOf(1, 0))) {
            val label = "chunked order=$order"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val markedText = "p" + "q".repeat(2500)
            val marked = sender.composeMessages(markedText)
            sender.onRejected(
                3, appliedText = "p", sessionGeneration = 1
            )
            val box = "abc" + markedText
            val diff = sender.resyncMessages(box)
            assertEquals(label, 2, diff.size)
            diff.forEachIndexed { index, message ->
                sender.trackSent(
                    10L + index, message,
                    sessionGeneration = 1,
                    epoch = sender.currentEpoch(),
                    currentText = box
                )
            }
            sender.onAck(3, box, sessionGeneration = 1)
            sender.trackSent(
                3, marked[0], sessionGeneration = 1,
                epoch = epoch, currentText = box
            )
            sender.onAck(4, box, sessionGeneration = 1)
            sender.trackSent(
                4, marked[1], sessionGeneration = 1,
                epoch = epoch, currentText = box
            )
            assertEquals(label, box, sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            for (index in order) {
                sender.onRejected(
                    10L + index, sessionGeneration = 1
                )
                assertEquals(
                    label, box, sender.ackedBaseline
                )
            }
            assertFalse(label, sender.awaitingResync)
            assertTrue(
                label, sender.resyncMessages(box).isEmpty()
            )
        }

        // Box outside the exact landing: box "abcpqr", declaration "+qr"
        // rejects in full after the marked reveal "abcpq"; only "r" is
        // resent.
        val outside = ackedAbcSender()
        val outsideEpoch = outside.currentEpoch()
        val outsideMsg = outside.composeMessages("pq")
        outside.trackSent(
            3, outsideMsg[0], sessionGeneration = 1,
            epoch = outsideEpoch
        )
        outside.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        val outsideDiff = outside.resyncMessages("abcpqr")
        outside.trackSent(
            4, outsideDiff[0], sessionGeneration = 1,
            epoch = outside.currentEpoch(),
            currentText = "abcpqr"
        )
        outside.onAck(3, "abcpqr", sessionGeneration = 1)
        assertEquals("abcpq", outside.ackedBaseline)
        outside.onRejected(4, sessionGeneration = 1)
        assertEquals("abcpq", outside.ackedBaseline)
        assertTrue(outside.awaitingResync)
        val outsideResync = outside.resyncMessages("abcpqr")
        assertEquals(
            EditPayload(0, "r"),
            (outsideResync[0] as KeyboardMessage.Edit).payload
        )
        outside.trackSent(
            5, outsideResync[0], sessionGeneration = 1,
            epoch = outside.currentEpoch(),
            currentText = "abcpqr"
        )
        outside.onAck(5, "abcpqr", sessionGeneration = 1)
        assertEquals("abcpqr", outside.ackedBaseline)
        assertFalse(outside.awaitingResync)

        // Send-fail control: the queued declaration cancels at the send
        // moment after the marked exact landing; baseline stands, awaiting
        // stands until the clean noop Resync (round 32 behaviour, unchanged).
        val sendFail = ackedAbcSender()
        val sendFailEpoch = sendFail.currentEpoch()
        val sendFailMsg = sendFail.composeMessages("pq")
        sendFail.trackSent(
            3, sendFailMsg[0], sessionGeneration = 1,
            epoch = sendFailEpoch
        )
        sendFail.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        val sendFailDiff = sendFail.resyncMessages("abcpq")
        sendFail.onAck(3, "abcpq", sessionGeneration = 1)
        assertEquals("abcpq", sendFail.ackedBaseline)
        assertTrue(sendFail.awaitingResync)
        sendFail.onSendFailed(
            sessionGeneration = 1,
            failedMessages = sendFailDiff
        )
        assertEquals("abcpq", sendFail.ackedBaseline)
        assertTrue(sendFail.awaitingResync)
        assertTrue(sendFail.resyncMessages("abcpq").isEmpty())
        assertFalse(sendFail.awaitingResync)

        // Unconfirmed controls: with no marked ack, a full rejection and a
        // send failure both keep the folded baseline and resend the
        // remainder.
        for (variant in listOf("reject", "sendFail")) {
            val label = "unconfirmed $variant"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val marked = sender.composeMessages("pq")
            sender.trackSent(
                3, marked[0], sessionGeneration = 1,
                epoch = epoch
            )
            sender.onRejected(
                3, appliedText = "p", sessionGeneration = 1
            )
            val diff = sender.resyncMessages("abcpq")
            if (variant == "reject") {
                sender.trackSent(
                    4, diff[0], sessionGeneration = 1,
                    epoch = sender.currentEpoch(),
                    currentText = "abcpq"
                )
                sender.onRejected(4, sessionGeneration = 1)
            } else {
                sender.onSendFailed(
                    sessionGeneration = 1,
                    failedMessages = diff
                )
            }
            assertEquals(label, "abcp", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            val resync = sender.resyncMessages("abcpq")
            assertEquals(
                label, EditPayload(0, "q"),
                (resync[0] as KeyboardMessage.Edit).payload
            )
        }

        // Secondary: exact fold "+qq" folding "q" beside the marked ack,
        // before and after the fold, tracked and early partial alike.
        for (early in listOf(false, true)) {
            for (ackFirst in listOf(true, false)) {
                val label = "fold early=$early " +
                    "ackFirst=$ackFirst"
                val sender = ackedAbcSender()
                val epoch = sender.currentEpoch()
                val marked = sender.composeMessages("pq")
                if (!early) {
                    sender.trackSent(
                        3, marked[0], sessionGeneration = 1,
                        epoch = epoch
                    )
                }
                sender.onRejected(
                    3, appliedText = "p",
                    sessionGeneration = 1
                )
                val diff = sender.resyncMessages("abcpqq")
                sender.trackSent(
                    4, diff[0], sessionGeneration = 1,
                    epoch = sender.currentEpoch(),
                    currentText = "abcpqq"
                )
                fun ackMarked() {
                    sender.onAck(
                        3, "abcpqq", sessionGeneration = 1
                    )
                    if (early) {
                        sender.trackSent(
                            3, marked[0],
                            sessionGeneration = 1,
                            epoch = epoch,
                            currentText = "abcpqq"
                        )
                    }
                }
                if (ackFirst) ackMarked()
                sender.onRejected(
                    4, appliedText = "q",
                    sessionGeneration = 1
                )
                if (!ackFirst) ackMarked()
                assertEquals(
                    label, "abcpqq", sender.ackedBaseline
                )
                assertFalse(label, sender.awaitingResync)
                assertTrue(
                    label,
                    sender.resyncMessages("abcpqq").isEmpty()
                )
            }
        }

        // Chunked exact fold as the last event: ackP before, between, and
        // after the chunks.
        val foldBox = "abcp" + "q".repeat(2501)
        for (ackPosition in listOf(
            "before", "middle", "after"
        )) {
            val label = "chunked fold ackP=$ackPosition"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val marked = sender.composeMessages("pq")
            sender.trackSent(
                3, marked[0], sessionGeneration = 1,
                epoch = epoch
            )
            sender.onRejected(
                3, appliedText = "p", sessionGeneration = 1
            )
            val diff = sender.resyncMessages(foldBox)
            assertEquals(label, 2, diff.size)
            diff.forEachIndexed { index, message ->
                sender.trackSent(
                    4L + index, message,
                    sessionGeneration = 1,
                    epoch = sender.currentEpoch(),
                    currentText = foldBox
                )
            }
            fun ackMarked() {
                sender.onAck(
                    3, foldBox, sessionGeneration = 1
                )
            }
            if (ackPosition == "before") ackMarked()
            sender.onRejected(
                4, appliedText = "q".repeat(1999),
                sessionGeneration = 1
            )
            if (ackPosition == "middle") ackMarked()
            sender.onRejected(
                5, appliedText = "q".repeat(501),
                sessionGeneration = 1
            )
            if (ackPosition == "after") ackMarked()
            assertEquals(label, foldBox, sender.ackedBaseline)
            assertFalse(label, sender.awaitingResync)
            assertTrue(
                label,
                sender.resyncMessages(foldBox).isEmpty()
            )
        }
    }

    @Test
    fun probeRound35EarlyFullRejectedDeclarationLateTrack() {
        // The Resync declaration "+q" (box "abcpq" over the folded "abcp")
        // rejects in full BEFORE its trackSent, then the marked "pq" ack
        // reveals the PC already holds "abcpq" exactly.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }
        fun assertClean(
            sender: KeyboardSender, box: String, label: String
        ) {
            assertEquals(label, box, sender.ackedBaseline)
            assertEquals(label, box, sender.baseline)
            assertFalse(label, sender.awaitingResync)
            assertTrue(
                label, sender.resyncMessages(box).isEmpty()
            )
            assertFalse(label, sender.awaitingResync)
        }

        // Single declaration, every marked-record form: tracked partial,
        // early partial (marked ack before / after its own late track), and a
        // settled partial.
        for (variant in listOf(
            "tracked", "earlyAckFirst", "earlyTrackFirst",
            "settled"
        )) {
            val label = "single $variant"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val marked = sender.composeMessages("pq")
            if (variant == "tracked") {
                sender.trackSent(
                    3, marked[0], sessionGeneration = 1,
                    epoch = epoch
                )
            }
            sender.onRejected(
                3, appliedText = "p", sessionGeneration = 1
            )
            assertEquals(label, "abcp", sender.ackedBaseline)
            if (variant == "settled") {
                assertTrue(
                    label,
                    sender.resyncMessages("abcp").isEmpty()
                )
                assertFalse(label, sender.awaitingResync)
            }
            val diff = sender.resyncMessages("abcpq")
            assertEquals(
                label, EditPayload(0, "q"),
                (diff[0] as KeyboardMessage.Edit).payload
            )
            // Full rejection races ahead of the track, twice: the duplicate
            // record stands.
            sender.onRejected(4, sessionGeneration = 1)
            sender.onRejected(4, sessionGeneration = 1)
            assertEquals(label, "abcp", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            if (variant == "earlyTrackFirst") {
                sender.trackSent(
                    3, marked[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "abcpq"
                )
            }
            sender.onAck(3, "abcpq", sessionGeneration = 1)
            // Duplicate marked ack before the tracks reveals nothing twice.
            sender.onAck(3, "abcpq", sessionGeneration = 1)
            if (variant == "earlyAckFirst" ||
                variant == "settled"
            ) {
                sender.trackSent(
                    3, marked[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "abcpq"
                )
            }
            assertEquals(label, "abcpq", sender.ackedBaseline)
            // Duplicate declaration rejection after the marked ack changes
            // nothing either.
            sender.onRejected(4, sessionGeneration = 1)
            assertEquals(label, "abcpq", sender.ackedBaseline)
            // Outcome known, declaration track still owed: awaiting stands,
            // and a noop Resync before that track must not declare clean.
            assertTrue(label, sender.awaitingResync)
            assertTrue(
                label,
                sender.resyncMessages("abcpq").isEmpty()
            )
            assertTrue(label, sender.awaitingResync)
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = "abcpq"
            )
            assertClean(sender, "abcpq", label)
            // Duplicates of every outcome and of the late track itself stay
            // clean and exact.
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = "abcpq"
            )
            sender.onRejected(4, sessionGeneration = 1)
            sender.onAck(3, "abcpq", sessionGeneration = 1)
            assertClean(sender, "abcpq", "$label duplicate")
        }

        // Fold triggers between the early full rejection and the late track:
        // a disconnect / reconnect boundary folds the full record
        // (folded=true) before the marked ack, after the marked ack.
        for (trigger in listOf(
            "boundaryBeforeAck", "boundaryAfterAck",
            "resetAfterAck"
        )) {
            val label = "fold $trigger"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val marked = sender.composeMessages("pq")
            sender.trackSent(
                3, marked[0], sessionGeneration = 1,
                epoch = epoch
            )
            sender.onRejected(
                3, appliedText = "p", sessionGeneration = 1
            )
            val diff = sender.resyncMessages("abcpq")
            sender.onRejected(4, sessionGeneration = 1)
            if (trigger == "boundaryBeforeAck") {
                sender.onDisconnect(
                    "abcpq", sessionGeneration = 2
                )
                sender.onReconnect(
                    "abcpq", sessionGeneration = 3
                )
                assertTrue(label, sender.awaitingResync)
            }
            sender.onAck(3, "abcpq", sessionGeneration = 1)
            assertEquals(label, "abcpq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            when (trigger) {
                "boundaryAfterAck" -> {
                    sender.onDisconnect(
                        "abcpq", sessionGeneration = 2
                    )
                    sender.onReconnect(
                        "abcpq", sessionGeneration = 3
                    )
                }
                "resetAfterAck" ->
                    sender.resetBaseline("abcpq")
            }
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpq"
            )
            assertClean(sender, "abcpq", label)
            sender.onDisconnect(
                "abcpq", sessionGeneration = 4
            )
            sender.onReconnect(
                "abcpq", sessionGeneration = 5
            )
            assertClean(sender, "abcpq", "$label reconnect")
        }

        // Live ack after the marked reveal but before the declaration late
        // track, and a Live ack after the clean landing: neither re-arms, and
        // the late track over the moved box does not resurrect the
        // declaration.
        for (liveFirst in listOf(true, false)) {
            val label = "live liveFirst=$liveFirst"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val marked = sender.composeMessages("pq")
            sender.trackSent(
                3, marked[0], sessionGeneration = 1,
                epoch = epoch
            )
            sender.onRejected(
                3, appliedText = "p", sessionGeneration = 1
            )
            val diff = sender.resyncMessages("abcpq")
            sender.onRejected(4, sessionGeneration = 1)
            sender.onAck(3, "abcpq", sessionGeneration = 1)
            fun liveAck() {
                val live = sender.onLiveTextChanged("abcpqx")
                assertEquals(label, 1, live.size)
                sender.trackSent(
                    5, live[0], sessionGeneration = 1,
                    epoch = sender.currentEpoch(),
                    currentText = "abcpqx"
                )
                sender.onAck(
                    5, "abcpqx", sessionGeneration = 1
                )
            }
            if (liveFirst) liveAck()
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch,
                currentText = if (liveFirst) {
                    "abcpqx"
                } else {
                    "abcpq"
                }
            )
            if (!liveFirst) {
                assertClean(sender, "abcpq", label)
                liveAck()
            }
            assertClean(sender, "abcpqx", label)
        }

        // Controls that must NOT clear: no marked ack (the remainder is
        // resent exactly), a box past the marked landing (only the extra
        // letter is resent).
        val noMarked = ackedAbcSender()
        val noMarkedEpoch = noMarked.currentEpoch()
        val noMarkedMsg = noMarked.composeMessages("pq")
        noMarked.trackSent(
            3, noMarkedMsg[0], sessionGeneration = 1,
            epoch = noMarkedEpoch
        )
        noMarked.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        val noMarkedDiff = noMarked.resyncMessages("abcpq")
        noMarked.onRejected(4, sessionGeneration = 1)
        noMarked.trackSent(
            4, noMarkedDiff[0], sessionGeneration = 1,
            epoch = noMarked.currentEpoch(),
            currentText = "abcpq"
        )
        assertEquals("abcp", noMarked.ackedBaseline)
        assertTrue(noMarked.awaitingResync)
        val noMarkedResync = noMarked.resyncMessages("abcpq")
        assertEquals(
            EditPayload(0, "q"),
            (noMarkedResync[0] as KeyboardMessage.Edit).payload
        )
        noMarked.trackSent(
            5, noMarkedResync[0], sessionGeneration = 1,
            epoch = noMarked.currentEpoch(),
            currentText = "abcpq"
        )
        noMarked.onAck(5, "abcpq", sessionGeneration = 1)
        assertClean(noMarked, "abcpq", "no marked ack")

        val outside = ackedAbcSender()
        val outsideEpoch = outside.currentEpoch()
        val outsideMsg = outside.composeMessages("pq")
        outside.trackSent(
            3, outsideMsg[0], sessionGeneration = 1,
            epoch = outsideEpoch
        )
        outside.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        val outsideDiff = outside.resyncMessages("abcpqr")
        outside.onRejected(4, sessionGeneration = 1)
        outside.onAck(3, "abcpqr", sessionGeneration = 1)
        outside.trackSent(
            4, outsideDiff[0], sessionGeneration = 1,
            epoch = outside.currentEpoch(),
            currentText = "abcpqr"
        )
        assertEquals("abcpq", outside.ackedBaseline)
        assertTrue(outside.awaitingResync)
        val outsideResync = outside.resyncMessages("abcpqr")
        assertEquals(
            EditPayload(0, "r"),
            (outsideResync[0] as KeyboardMessage.Edit).payload
        )
        outside.trackSent(
            5, outsideResync[0], sessionGeneration = 1,
            epoch = outside.currentEpoch(),
            currentText = "abcpqr"
        )
        outside.onAck(5, "abcpqr", sessionGeneration = 1)
        assertClean(outside, "abcpqr", "box outside")

        for (ackOrder in listOf(
            "declarationAckFirst", "markedAckFirst"
        )) {
            val label = "declaration ack $ackOrder"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val marked = sender.composeMessages("pq")
            sender.trackSent(
                3, marked[0], sessionGeneration = 1,
                epoch = epoch
            )
            sender.onRejected(
                3, appliedText = "p", sessionGeneration = 1
            )
            val diff = sender.resyncMessages("abcpq")
            sender.onRejected(4, sessionGeneration = 1)
            if (ackOrder == "markedAckFirst") {
                sender.onAck(
                    3, "abcpq", sessionGeneration = 1
                )
            }
            sender.onAck(4, "abcpq", sessionGeneration = 1)
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = "abcpq"
            )
            if (ackOrder == "declarationAckFirst") {
                // The declaration landed after all and completed over the
                // marked record: the box is exact and clean, and a marked ack
                // after that completion is the stale superseded outcome.
                assertClean(sender, "abcpq", label)
                sender.onAck(
                    3, "abcpq", sessionGeneration = 1
                )
                assertClean(sender, "abcpq", label)
                continue
            }
            // Marked ack first, declaration ack beside it: both landed, PC
            // holds "abcpqq" over the "abcpq" box, awaiting, one backspace
            // owed.
            assertEquals(label, "abcpqq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            val fix = sender.resyncMessages("abcpq")
            assertEquals(
                label, EditPayload(1, ""),
                (fix[0] as KeyboardMessage.Edit).payload
            )
            sender.trackSent(
                5, fix[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = "abcpq"
            )
            sender.onAck(5, "abcpq", sessionGeneration = 1)
            assertClean(sender, "abcpq", label)
            // Duplicates of the already-counted marked and declaration acks
            // reveal nothing twice.
            sender.onAck(3, "abcpq", sessionGeneration = 1)
            sender.onAck(4, "abcpq", sessionGeneration = 1)
            sender.onRejected(4, sessionGeneration = 1)
            assertClean(sender, "abcpq", "$label duplicate")
        }

        // Fold control: the declaration partly folds instead of rejecting in
        // full, early (before its track) and tracked, marked ack before and
        // after the fold.
        for (early in listOf(true, false)) {
            for (ackFirst in listOf(true, false)) {
                val label = "fold control early=$early " +
                    "ackFirst=$ackFirst"
                val sender = ackedAbcSender()
                val epoch = sender.currentEpoch()
                val marked = sender.composeMessages("pq")
                sender.trackSent(
                    3, marked[0], sessionGeneration = 1,
                    epoch = epoch
                )
                sender.onRejected(
                    3, appliedText = "p",
                    sessionGeneration = 1
                )
                val diff = sender.resyncMessages("abcpqq")
                if (!early) {
                    sender.trackSent(
                        4, diff[0], sessionGeneration = 1,
                        epoch = sender.currentEpoch(),
                        currentText = "abcpqq"
                    )
                }
                if (ackFirst) {
                    sender.onAck(
                        3, "abcpqq", sessionGeneration = 1
                    )
                }
                sender.onRejected(
                    4, appliedText = "q",
                    sessionGeneration = 1
                )
                if (early) {
                    sender.trackSent(
                        4, diff[0], sessionGeneration = 1,
                        epoch = sender.currentEpoch(),
                        currentText = "abcpqq"
                    )
                }
                if (!ackFirst) {
                    sender.onAck(
                        3, "abcpqq", sessionGeneration = 1
                    )
                }
                assertClean(sender, "abcpqq", label)
            }
        }

        // Chunked declaration, BOTH chunks rejecting in full before their
        // tracks and before the marked acks; rejection order and late-track
        // order permuted.
        for (rejectOrder in listOf(listOf(0, 1), listOf(1, 0))) {
            for (trackOrder in listOf(
                listOf(0, 1), listOf(1, 0)
            )) {
                val label = "chunked both reject=" +
                    "$rejectOrder track=$trackOrder"
                val sender = ackedAbcSender()
                val epoch = sender.currentEpoch()
                val markedText = "p" + "q".repeat(2500)
                val marked = sender.composeMessages(markedText)
                assertEquals(label, 2, marked.size)
                sender.onRejected(
                    3, appliedText = "p",
                    sessionGeneration = 1
                )
                val box = "abc" + markedText
                val diff = sender.resyncMessages(box)
                assertEquals(label, 2, diff.size)
                for (index in rejectOrder) {
                    sender.onRejected(
                        10L + index, sessionGeneration = 1
                    )
                }
                sender.onAck(3, box, sessionGeneration = 1)
                sender.trackSent(
                    3, marked[0], sessionGeneration = 1,
                    epoch = epoch, currentText = box
                )
                sender.onAck(4, box, sessionGeneration = 1)
                sender.trackSent(
                    4, marked[1], sessionGeneration = 1,
                    epoch = epoch, currentText = box
                )
                assertEquals(label, box, sender.ackedBaseline)
                assertTrue(label, sender.awaitingResync)
                sender.trackSent(
                    10L + trackOrder[0], diff[trackOrder[0]],
                    sessionGeneration = 1,
                    epoch = sender.currentEpoch(),
                    currentText = box
                )
                assertTrue(label, sender.awaitingResync)
                sender.trackSent(
                    10L + trackOrder[1], diff[trackOrder[1]],
                    sessionGeneration = 1,
                    epoch = sender.currentEpoch(),
                    currentText = box
                )
                assertClean(sender, box, label)
            }
        }

        // Mixed chunks: one chunk early full-rejected with its late track
        // last, the other chunk landing by ack, folding partly (early and
        // tracked), rejecting in full tracked, failing to send.
        val mixedBox = "abcp" + "q".repeat(2001)
        for (other in listOf(
            "ackExact", "ackShort", "foldTracked",
            "foldEarly", "rejectTracked", "sendFail",
            "sendFailWholeGen", "pendingThenAck"
        )) {
            val label = "mixed $other"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val marked = sender.composeMessages("pq")
            sender.trackSent(
                3, marked[0], sessionGeneration = 1,
                epoch = epoch
            )
            sender.onRejected(
                3, appliedText = "p", sessionGeneration = 1
            )
            val diff = sender.resyncMessages(mixedBox)
            assertEquals(label, 2, diff.size)
            // (the single q) always rejects in full before its track; part 1
            // varies. ackShort swaps the roles: part 1 rejects early and
            // part 2 acks, landing short.
            val earlyIndex = if (other == "ackShort") 0 else 1
            sender.onRejected(
                10L + earlyIndex, sessionGeneration = 1
            )
            when (other) {
                "ackExact", "pendingThenAck" ->
                    sender.trackSent(
                        10, diff[0], sessionGeneration = 1,
                        epoch = sender.currentEpoch(),
                        currentText = mixedBox
                    )
                "ackShort" -> {
                    sender.trackSent(
                        11, diff[1], sessionGeneration = 1,
                        epoch = sender.currentEpoch(),
                        currentText = mixedBox
                    )
                    sender.onAck(
                        11, mixedBox, sessionGeneration = 1
                    )
                }
                "foldTracked", "rejectTracked" -> {
                    sender.trackSent(
                        10, diff[0], sessionGeneration = 1,
                        epoch = sender.currentEpoch(),
                        currentText = mixedBox
                    )
                    if (other == "foldTracked") {
                        sender.onRejected(
                            10,
                            appliedText = "q".repeat(2000),
                            sessionGeneration = 1
                        )
                    } else {
                        sender.onRejected(
                            10, sessionGeneration = 1
                        )
                    }
                }
                "foldEarly" -> sender.onRejected(
                    10, appliedText = "q".repeat(2000),
                    sessionGeneration = 1
                )
                "sendFail" -> sender.onSendFailed(
                    sessionGeneration = 1,
                    failedMessages = listOf(diff[0])
                )
                "sendFailWholeGen" -> sender.onSendFailed(
                    sessionGeneration = 1
                )
            }
            if (other == "ackExact") {
                sender.onAck(
                    10, mixedBox, sessionGeneration = 1
                )
            }
            sender.onAck(3, mixedBox, sessionGeneration = 1)
            if (other == "foldEarly") {
                sender.trackSent(
                    10, diff[0], sessionGeneration = 1,
                    epoch = sender.currentEpoch(),
                    currentText = mixedBox
                )
            }
            sender.trackSent(
                10L + earlyIndex, diff[earlyIndex],
                sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = mixedBox
            )
            when (other) {
                // Landed / folded q*2000 beside the marked +q: exact box,
                // clean.
                "ackExact", "foldTracked", "foldEarly" ->
                    assertClean(sender, mixedBox, label)
                // Still pending: never clean at the late track; its ack lands
                // exact.
                "pendingThenAck" -> {
                    assertTrue(
                        label, sender.awaitingResync
                    )
                    sender.onAck(
                        10, mixedBox, sessionGeneration = 1
                    )
                    assertClean(sender, mixedBox, label)
                }
                // Short landings: awaiting, and the resync sends exactly the
                // missing q's (marked +q and, for ackShort, part 2 already
                // on the PC, never resent).
                else -> {
                    val landed = if (other == "ackShort") {
                        "abcpqq"
                    } else {
                        "abcpq"
                    }
                    assertEquals(
                        label, landed, sender.ackedBaseline
                    )
                    assertTrue(label, sender.awaitingResync)
                    val resync =
                        sender.resyncMessages(mixedBox)
                    assertEquals(label, 1, resync.size)
                    assertEquals(
                        label,
                        EditPayload(
                            0,
                            "q".repeat(
                                mixedBox.length - landed.length
                            )
                        ),
                        (resync[0] as KeyboardMessage.Edit)
                            .payload
                    )
                    sender.trackSent(
                        20, resync[0], sessionGeneration = 1,
                        epoch = sender.currentEpoch(),
                        currentText = mixedBox
                    )
                    sender.onAck(
                        20, mixedBox, sessionGeneration = 1
                    )
                    assertClean(sender, mixedBox, label)
                }
            }
        }

        // Mixed early fold, reverse late-track order, marked ack with and
        // without the box: part 2 rejects in full first (capturing part 1's
        // identity ambiguously).
        for (ackBox in listOf(true, false)) {
            val label = "mixed foldEarly reverse " +
                "ackBox=$ackBox"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val marked = sender.composeMessages("pq")
            sender.trackSent(
                3, marked[0], sessionGeneration = 1,
                epoch = epoch
            )
            sender.onRejected(
                3, appliedText = "p", sessionGeneration = 1
            )
            val diff = sender.resyncMessages(mixedBox)
            assertEquals(label, 2, diff.size)
            sender.onRejected(11, sessionGeneration = 1)
            sender.onRejected(
                10, appliedText = "q".repeat(2000),
                sessionGeneration = 1
            )
            sender.onAck(
                3,
                if (ackBox) mixedBox else null,
                sessionGeneration = 1
            )
            assertEquals(
                label, mixedBox, sender.ackedBaseline
            )
            assertTrue(label, sender.awaitingResync)
            sender.trackSent(
                11, diff[1], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = mixedBox
            )
            assertTrue(label, sender.awaitingResync)
            sender.trackSent(
                10, diff[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = mixedBox
            )
            assertClean(sender, mixedBox, label)
        }

        // Pending marked reveal: both declaration chunks resolve at their
        // late tracks while the marked ack's full effect still waits for its
        // own track.
        val pendingReveal = ackedAbcSender()
        val pendingEpoch = pendingReveal.currentEpoch()
        val pendingMarked = pendingReveal.composeMessages("pq")
        pendingReveal.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        val pendingDiff = pendingReveal.resyncMessages(mixedBox)
        pendingReveal.onRejected(11, sessionGeneration = 1)
        pendingReveal.onRejected(
            10, appliedText = "q".repeat(2000),
            sessionGeneration = 1
        )
        pendingReveal.onAck(
            3, mixedBox, sessionGeneration = 1
        )
        pendingReveal.trackSent(
            11, pendingDiff[1], sessionGeneration = 1,
            epoch = pendingReveal.currentEpoch(),
            currentText = mixedBox
        )
        pendingReveal.trackSent(
            10, pendingDiff[0], sessionGeneration = 1,
            epoch = pendingReveal.currentEpoch(),
            currentText = mixedBox
        )
        assertEquals(
            "abcp" + "q".repeat(2000),
            pendingReveal.ackedBaseline
        )
        assertTrue(pendingReveal.awaitingResync)
        pendingReveal.trackSent(
            3, pendingMarked[0], sessionGeneration = 1,
            epoch = pendingEpoch, currentText = mixedBox
        )
        assertClean(
            pendingReveal, mixedBox, "pending marked reveal"
        )

        // Changed-box reset control: a reset declaring a different box over
        // the settled declaration record keeps its guard at the late track
        // (never declared clean over the real PC text).
        val changedReset = ackedAbcSender()
        val changedEpoch = changedReset.currentEpoch()
        val changedMarked = changedReset.composeMessages("pq")
        changedReset.trackSent(
            3, changedMarked[0], sessionGeneration = 1,
            epoch = changedEpoch
        )
        changedReset.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        val changedDiff = changedReset.resyncMessages("abcpq")
        changedReset.onRejected(4, sessionGeneration = 1)
        changedReset.onAck(3, "abcpq", sessionGeneration = 1)
        changedReset.resetBaseline("xy")
        changedReset.trackSent(
            4, changedDiff[0], sessionGeneration = 1,
            epoch = changedEpoch, currentText = "xy"
        )
        assertTrue(changedReset.awaitingResync)
        val changedResync = changedReset.resyncMessages("xy")
        assertEquals(
            EditPayload(5, "xy"),
            (changedResync[0] as KeyboardMessage.Edit).payload
        )
        changedReset.trackSent(
            5, changedResync[0], sessionGeneration = 1,
            epoch = changedReset.currentEpoch(),
            currentText = "xy"
        )
        changedReset.onAck(5, "xy", sessionGeneration = 1)
        assertClean(changedReset, "xy", "changed-box reset")

        // Chunked both early full-rejected across a boundary fold: disconnect
        // / reconnect folds both full records before the marked acks, and the
        // old-generation late tracks still resolve the group exact.
        val boundaryChunked = ackedAbcSender()
        val boundaryEpoch = boundaryChunked.currentEpoch()
        val boundaryMarkedText = "p" + "q".repeat(2500)
        val boundaryMarked =
            boundaryChunked.composeMessages(boundaryMarkedText)
        boundaryChunked.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        val boundaryBox = "abc" + boundaryMarkedText
        val boundaryDiff =
            boundaryChunked.resyncMessages(boundaryBox)
        assertEquals(2, boundaryDiff.size)
        boundaryChunked.onRejected(10, sessionGeneration = 1)
        boundaryChunked.onRejected(11, sessionGeneration = 1)
        boundaryChunked.onDisconnect(
            boundaryBox, sessionGeneration = 2
        )
        boundaryChunked.onReconnect(
            boundaryBox, sessionGeneration = 3
        )
        boundaryChunked.onAck(
            3, boundaryBox, sessionGeneration = 1
        )
        boundaryChunked.trackSent(
            3, boundaryMarked[0], sessionGeneration = 1,
            epoch = boundaryEpoch, currentText = boundaryBox
        )
        boundaryChunked.onAck(
            4, boundaryBox, sessionGeneration = 1
        )
        boundaryChunked.trackSent(
            4, boundaryMarked[1], sessionGeneration = 1,
            epoch = boundaryEpoch, currentText = boundaryBox
        )
        assertEquals(boundaryBox, boundaryChunked.ackedBaseline)
        assertTrue(boundaryChunked.awaitingResync)
        boundaryChunked.trackSent(
            11, boundaryDiff[1], sessionGeneration = 1,
            epoch = boundaryEpoch, currentText = boundaryBox
        )
        assertTrue(boundaryChunked.awaitingResync)
        boundaryChunked.trackSent(
            10, boundaryDiff[0], sessionGeneration = 1,
            epoch = boundaryEpoch, currentText = boundaryBox
        )
        assertClean(
            boundaryChunked, boundaryBox, "boundary chunked"
        )
    }

    @Test
    fun probeRound36SecondDeclarationSupersedeLateTrack() {
        // Declaration 1 "+q" rejects in full before its track, the marked
        // "pq" ack reveals the exact box, and a second declaration over the
        // grown box acks BEFORE declaration 1's late track.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }
        fun assertClean(
            sender: KeyboardSender, box: String, label: String
        ) {
            assertEquals(label, box, sender.ackedBaseline)
            assertEquals(label, box, sender.baseline)
            assertFalse(label, sender.awaitingResync)
            assertTrue(
                label, sender.resyncMessages(box).isEmpty()
            )
            assertFalse(label, sender.awaitingResync)
        }

        // Single declaration 1, second declaration ack first, late track
        // last; duplicates and a reconnect after the clean landing stay
        // clean.
        val sender = ackedAbcSender()
        val epoch = sender.currentEpoch()
        val marked = sender.composeMessages("pq")
        sender.trackSent(
            3, marked[0], sessionGeneration = 1, epoch = epoch
        )
        sender.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        assertEquals("abcp", sender.ackedBaseline)
        val diff1 = sender.resyncMessages("abcpq")
        assertEquals(
            EditPayload(0, "q"),
            (diff1[0] as KeyboardMessage.Edit).payload
        )
        sender.onRejected(4, sessionGeneration = 1)
        sender.onAck(3, "abcpq", sessionGeneration = 1)
        assertEquals("abcpq", sender.ackedBaseline)
        assertTrue(sender.awaitingResync)
        val diff2 = sender.resyncMessages("abcpqx")
        assertEquals(
            EditPayload(0, "x"),
            (diff2[0] as KeyboardMessage.Edit).payload
        )
        sender.trackSent(
            5, diff2[0], sessionGeneration = 1,
            epoch = sender.currentEpoch(),
            currentText = "abcpqx"
        )
        sender.onAck(5, "abcpqx", sessionGeneration = 1)
        assertEquals("abcpqx", sender.ackedBaseline)
        // Declaration 1's track is still owed: awaiting stands until it
        // reconciles.
        assertTrue(sender.awaitingResync)
        sender.trackSent(
            4, diff1[0], sessionGeneration = 1,
            epoch = epoch, currentText = "abcpqx"
        )
        assertClean(sender, "abcpqx", "second ack first")
        sender.trackSent(
            4, diff1[0], sessionGeneration = 1,
            epoch = epoch, currentText = "abcpqx"
        )
        sender.onAck(3, "abcpqx", sessionGeneration = 1)
        sender.onRejected(4, sessionGeneration = 1)
        assertClean(sender, "abcpqx", "duplicate")
        sender.onDisconnect("abcpqx", sessionGeneration = 2)
        sender.onReconnect("abcpqx", sessionGeneration = 3)
        assertClean(sender, "abcpqx", "reconnect")

        // Superseded record, box moved before the late track: the group still
        // resolves by identity, but the exact clear must not fire over the
        // moved box; Resync sends the exact acked-to-box diff and cleans.
        val moved = ackedAbcSender()
        val movedEpoch = moved.currentEpoch()
        val movedMarked = moved.composeMessages("pq")
        moved.trackSent(
            3, movedMarked[0], sessionGeneration = 1,
            epoch = movedEpoch
        )
        moved.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        val movedDiff1 = moved.resyncMessages("abcpq")
        moved.onRejected(4, sessionGeneration = 1)
        moved.onAck(3, "abcpq", sessionGeneration = 1)
        val movedDiff2 = moved.resyncMessages("abcpqx")
        moved.trackSent(
            5, movedDiff2[0], sessionGeneration = 1,
            epoch = moved.currentEpoch(),
            currentText = "abcpqx"
        )
        moved.onAck(5, "abcpqx", sessionGeneration = 1)
        moved.trackSent(
            4, movedDiff1[0], sessionGeneration = 1,
            epoch = movedEpoch, currentText = "xyz"
        )
        assertEquals("abcpqx", moved.ackedBaseline)
        assertTrue(moved.awaitingResync)
        val movedResync = moved.resyncMessages("xyz")
        assertEquals(
            EditPayload(6, "xyz"),
            (movedResync[0] as KeyboardMessage.Edit).payload
        )
        moved.trackSent(
            6, movedResync[0], sessionGeneration = 1,
            epoch = moved.currentEpoch(), currentText = "xyz"
        )
        moved.onAck(6, "xyz", sessionGeneration = 1)
        assertClean(moved, "xyz", "superseded moved box")

        // Pending duplicate control: a duplicate track of a declaration chunk
        // still pending (outcome unknown) resolves nothing; its full
        // rejection over the marked exact landing then cleans.
        val pendingDup = ackedAbcSender()
        val pendingEpoch = pendingDup.currentEpoch()
        val pendingMarked = pendingDup.composeMessages("pq")
        pendingDup.trackSent(
            3, pendingMarked[0], sessionGeneration = 1,
            epoch = pendingEpoch
        )
        pendingDup.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        val pendingDiff = pendingDup.resyncMessages("abcpq")
        pendingDup.trackSent(
            4, pendingDiff[0], sessionGeneration = 1,
            epoch = pendingDup.currentEpoch(),
            currentText = "abcpq"
        )
        pendingDup.onAck(3, "abcpq", sessionGeneration = 1)
        assertTrue(pendingDup.awaitingResync)
        pendingDup.trackSent(
            4, pendingDiff[0], sessionGeneration = 1,
            epoch = pendingDup.currentEpoch(),
            currentText = "abcpq"
        )
        assertEquals("abcpq", pendingDup.ackedBaseline)
        assertTrue(pendingDup.awaitingResync)
        pendingDup.onRejected(
            4, sessionGeneration = 1, currentText = "abcpq"
        )
        assertClean(pendingDup, "abcpq", "pending duplicate")

        // Control: late track before the second declaration (round 35 order)
        // still cleans at the track, and the second declaration then lands
        // exact over the clean session.
        val control = ackedAbcSender()
        val controlEpoch = control.currentEpoch()
        val controlMarked = control.composeMessages("pq")
        control.trackSent(
            3, controlMarked[0], sessionGeneration = 1,
            epoch = controlEpoch
        )
        control.onRejected(
            3, appliedText = "p", sessionGeneration = 1
        )
        val controlDiff1 = control.resyncMessages("abcpq")
        control.onRejected(4, sessionGeneration = 1)
        control.onAck(3, "abcpq", sessionGeneration = 1)
        control.trackSent(
            4, controlDiff1[0], sessionGeneration = 1,
            epoch = controlEpoch, currentText = "abcpq"
        )
        assertClean(control, "abcpq", "control late track")
        val controlDiff2 = control.resyncMessages("abcpqx")
        control.trackSent(
            5, controlDiff2[0], sessionGeneration = 1,
            epoch = control.currentEpoch(),
            currentText = "abcpqx"
        )
        control.onAck(5, "abcpqx", sessionGeneration = 1)
        assertClean(control, "abcpqx", "control second")

        // Chunked declaration 1: both chunks reject in full before their
        // tracks, the marked chunks reveal the exact box, the second
        // declaration acks over the grown box.
        for (trackOrder in listOf(
            listOf(0, 1), listOf(1, 0)
        )) {
            val label = "chunked track=$trackOrder"
            val chunked = ackedAbcSender()
            val chunkedEpoch = chunked.currentEpoch()
            val markedText = "p" + "q".repeat(2500)
            val chunkedMarked =
                chunked.composeMessages(markedText)
            assertEquals(label, 2, chunkedMarked.size)
            chunked.onRejected(
                3, appliedText = "p", sessionGeneration = 1
            )
            val box1 = "abc" + markedText
            val chunkedDiff1 = chunked.resyncMessages(box1)
            assertEquals(label, 2, chunkedDiff1.size)
            chunked.onRejected(10, sessionGeneration = 1)
            chunked.onRejected(11, sessionGeneration = 1)
            chunked.onAck(3, box1, sessionGeneration = 1)
            chunked.trackSent(
                3, chunkedMarked[0], sessionGeneration = 1,
                epoch = chunkedEpoch, currentText = box1
            )
            chunked.onAck(4, box1, sessionGeneration = 1)
            chunked.trackSent(
                4, chunkedMarked[1], sessionGeneration = 1,
                epoch = chunkedEpoch, currentText = box1
            )
            assertEquals(label, box1, chunked.ackedBaseline)
            assertTrue(label, chunked.awaitingResync)
            val box2 = box1 + "x"
            val chunkedDiff2 = chunked.resyncMessages(box2)
            assertEquals(
                label, EditPayload(0, "x"),
                (chunkedDiff2[0] as KeyboardMessage.Edit)
                    .payload
            )
            chunked.trackSent(
                12, chunkedDiff2[0], sessionGeneration = 1,
                epoch = chunked.currentEpoch(),
                currentText = box2
            )
            chunked.onAck(12, box2, sessionGeneration = 1)
            assertEquals(label, box2, chunked.ackedBaseline)
            assertTrue(label, chunked.awaitingResync)
            chunked.trackSent(
                10L + trackOrder[0],
                chunkedDiff1[trackOrder[0]],
                sessionGeneration = 1,
                epoch = chunkedEpoch, currentText = box2
            )
            assertTrue(label, chunked.awaitingResync)
            chunked.trackSent(
                10L + trackOrder[1],
                chunkedDiff1[trackOrder[1]],
                sessionGeneration = 1,
                epoch = chunkedEpoch, currentText = box2
            )
            assertClean(chunked, box2, label)
        }
    }

    @Test
    fun probeRound36MovedBoxLateTrackFalseClean() {
        // The declaration "+q" rejects in full before its track and the
        // marked ack reveals the exact box "abcpq", but the box then moves
        // ("abcpqx" / "abcp" / "xyz", across a reconnect or after a second
        // fold.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }
        fun assertClean(
            sender: KeyboardSender, box: String, label: String
        ) {
            assertEquals(label, box, sender.ackedBaseline)
            assertEquals(label, box, sender.baseline)
            assertFalse(label, sender.awaitingResync)
            assertTrue(
                label, sender.resyncMessages(box).isEmpty()
            )
            assertFalse(label, sender.awaitingResync)
        }
        // Exact landing awaiting its late track: returns sender, declaration
        // epoch, diff.
        fun exactAwaiting(
            declarationBox: String = "abcpq"
        ): Triple<KeyboardSender, Long, List<KeyboardMessage>> {
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val marked = sender.composeMessages("pq")
            sender.trackSent(
                3, marked[0], sessionGeneration = 1,
                epoch = epoch
            )
            sender.onRejected(
                3, appliedText = "p", sessionGeneration = 1
            )
            val diff = sender.resyncMessages(declarationBox)
            sender.onRejected(4, sessionGeneration = 1)
            sender.onAck(
                3, declarationBox, sessionGeneration = 1
            )
            assertEquals("abcpq", sender.ackedBaseline)
            assertTrue(sender.awaitingResync)
            return Triple(sender, epoch, diff)
        }
        fun resyncAndClean(
            sender: KeyboardSender,
            box: String,
            generation: Long,
            label: String
        ) {
            val acked = sender.ackedBaseline
            val resync = sender.resyncMessages(box)
            assertEquals(label, 1, resync.size)
            val expected = KeyboardDiff.diff(acked, box)
            assertEquals(
                label,
                EditPayload(expected.backspaces, expected.text),
                (resync[0] as KeyboardMessage.Edit).payload
            )
            sender.trackSent(
                20, resync[0], sessionGeneration = generation,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            sender.onAck(
                20, box, sessionGeneration = generation
            )
            assertClean(sender, box, label)
        }

        // Moved box at the late track, plain and across a disconnect /
        // reconnect.
        for (moved in listOf("abcpqx", "abcp", "xyz")) {
            for (reconnect in listOf(false, true)) {
                val label = "moved=$moved " +
                    "reconnect=$reconnect"
                val (sender, epoch, diff) = exactAwaiting()
                if (reconnect) {
                    sender.onDisconnect(
                        moved, sessionGeneration = 2
                    )
                    sender.onReconnect(
                        moved, sessionGeneration = 3
                    )
                    assertTrue(label, sender.awaitingResync)
                }
                sender.trackSent(
                    4, diff[0], sessionGeneration = 1,
                    epoch = epoch, currentText = moved
                )
                assertEquals(
                    label, "abcpq", sender.ackedBaseline
                )
                assertTrue(label, sender.awaitingResync)
                resyncAndClean(
                    sender, moved,
                    if (reconnect) 3 else 1, label
                )
            }
        }

        // Second fold after the marked reveal: declaration 1 "+qq" (box
        // "abcpqq") rejects in full early, the marked ack lands "abcpq", a
        // boundary folds the early record.
        run {
            val label = "second fold"
            val (sender, epoch, diff) =
                exactAwaiting("abcpqq")
            sender.onDisconnect(
                "abcpqq", sessionGeneration = 2
            )
            sender.onReconnect(
                "abcpqq", sessionGeneration = 3
            )
            assertTrue(label, sender.awaitingResync)
            val second = sender.resyncMessages("abcpqq")
            assertEquals(
                label, EditPayload(0, "q"),
                (second[0] as KeyboardMessage.Edit).payload
            )
            sender.trackSent(
                5, second[0], sessionGeneration = 3,
                epoch = sender.currentEpoch(),
                currentText = "abcpqq"
            )
            sender.onRejected(
                5, appliedText = "q", sessionGeneration = 3,
                currentText = "abcpqq"
            )
            assertEquals(label, "abcpqq", sender.ackedBaseline)
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            assertEquals(label, "abcpqq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqqx", 3, label)
        }

        // Send failure, early rejection, and Live send failure after the
        // marked reveal, each leaving the moved box awaiting before the late
        // track.
        for (variant in listOf(
            "sendFail", "earlyReject", "liveFail"
        )) {
            val label = "after $variant"
            val (sender, epoch, diff) = exactAwaiting()
            val live = sender.onLiveTextChanged("abcpqx")
            assertEquals(label, 1, live.size)
            when (variant) {
                "sendFail", "liveFail" ->
                    sender.onSendFailed(
                        sessionGeneration = 1,
                        failedMessages = live
                    )
                "earlyReject" -> {
                    sender.onRejected(
                        5, sessionGeneration = 1
                    )
                    sender.trackSent(
                        5, live[0], sessionGeneration = 1,
                        epoch = sender.currentEpoch(),
                        currentText = "abcpqx"
                    )
                }
            }
            assertEquals(label, "abcpq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqx"
            )
            assertEquals(label, "abcpq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqx", 1, label)
        }

        // Tracked declaration resolving exact at its own rejection, box
        // already moved: a fold "+qq" folding "q" beside the marked ack, and
        // a full rejection over the marked exact landing.
        for (variant in listOf("fold", "fullReject")) {
            for (moved in listOf<String?>(null, "moved")) {
                val label = "tracked $variant moved=$moved"
                val sender = ackedAbcSender()
                val epoch = sender.currentEpoch()
                val marked = sender.composeMessages("pq")
                sender.trackSent(
                    3, marked[0], sessionGeneration = 1,
                    epoch = epoch
                )
                sender.onRejected(
                    3, appliedText = "p",
                    sessionGeneration = 1
                )
                val box = if (variant == "fold") {
                    "abcpqq"
                } else {
                    "abcpq"
                }
                val diff = sender.resyncMessages(box)
                sender.trackSent(
                    4, diff[0], sessionGeneration = 1,
                    epoch = sender.currentEpoch(),
                    currentText = box
                )
                sender.onAck(3, box, sessionGeneration = 1)
                // Marked full effect alone lands "abcpq"; the fold beside it
                // reaches the box.
                assertEquals(
                    label, "abcpq", sender.ackedBaseline
                )
                assertTrue(label, sender.awaitingResync)
                val current = if (moved == null) {
                    box
                } else {
                    box + "x"
                }
                if (variant == "fold") {
                    sender.onRejected(
                        4, appliedText = "q",
                        sessionGeneration = 1,
                        currentText = current
                    )
                } else {
                    sender.onRejected(
                        4, sessionGeneration = 1,
                        currentText = current
                    )
                }
                assertEquals(label, box, sender.ackedBaseline)
                if (moved == null) {
                    assertClean(sender, box, label)
                } else {
                    assertTrue(label, sender.awaitingResync)
                    resyncAndClean(sender, current, 1, label)
                }
            }
        }

        // Early fold at the late track, box moved: declaration "+qq" folds
        // "q" before its track, the marked ack lands the exact group box
        // beside the fold, and the late track reports the moved box, so
        // awaiting stands.
        run {
            val label = "early fold moved"
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val marked = sender.composeMessages("pq")
            sender.trackSent(
                3, marked[0], sessionGeneration = 1,
                epoch = epoch
            )
            sender.onRejected(
                3, appliedText = "p", sessionGeneration = 1
            )
            val diff = sender.resyncMessages("abcpqq")
            sender.onRejected(
                4, appliedText = "q", sessionGeneration = 1
            )
            sender.onAck(3, "abcpqq", sessionGeneration = 1)
            assertEquals(label, "abcpqq", sender.ackedBaseline)
            // Exact fold beside the marked ack already cleans at the ack
            // (round 34); the moved box at the late track must re-arm, not
            // stay false-clean.
            assertFalse(label, sender.awaitingResync)
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            assertEquals(label, "abcpqq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqqx", 1, label)
        }

        // Control: box still exact at the late track clears, as in round 35.
        val (control, controlEpoch, controlDiff) =
            exactAwaiting()
        control.trackSent(
            4, controlDiff[0], sessionGeneration = 1,
            epoch = controlEpoch, currentText = "abcpq"
        )
        assertClean(control, "abcpq", "exact control")
    }

    @Test
    fun probeRound37PendingKeyMovedBoxFalseClean() {
        // The early fold beside the marked ack cleans exact on "abcpqq", a
        // direct key (Enter) is pending, the box moves to "abcpqqx", and only
        // then does declaration 1's late track arrive.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }
        fun assertClean(
            sender: KeyboardSender, box: String, label: String
        ) {
            assertEquals(label, box, sender.ackedBaseline)
            assertEquals(label, box, sender.baseline)
            assertFalse(label, sender.awaitingResync)
            assertTrue(
                label, sender.resyncMessages(box).isEmpty()
            )
            assertFalse(label, sender.awaitingResync)
        }
        // Early fold exact clean, declaration late track still outstanding:
        // sender, epoch, diff.
        fun exactClean():
            Triple<KeyboardSender, Long, List<KeyboardMessage>> {
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val marked = sender.composeMessages("pq")
            sender.trackSent(
                3, marked[0], sessionGeneration = 1,
                epoch = epoch
            )
            sender.onRejected(
                3, appliedText = "p", sessionGeneration = 1
            )
            val diff = sender.resyncMessages("abcpqq")
            sender.onRejected(
                4, appliedText = "q", sessionGeneration = 1
            )
            sender.onAck(3, "abcpqq", sessionGeneration = 1)
            assertEquals("abcpqq", sender.ackedBaseline)
            assertFalse(sender.awaitingResync)
            return Triple(sender, epoch, diff)
        }
        fun resyncAndClean(
            sender: KeyboardSender, box: String, label: String
        ) {
            val acked = sender.ackedBaseline
            val resync = sender.resyncMessages(box)
            assertEquals(label, 1, resync.size)
            val expected = KeyboardDiff.diff(acked, box)
            assertEquals(
                label,
                EditPayload(expected.backspaces, expected.text),
                (resync[0] as KeyboardMessage.Edit).payload
            )
            sender.trackSent(
                20, resync[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            sender.onAck(20, box, sessionGeneration = 1)
            assertClean(sender, box, label)
        }

        // Blocker: Enter pending, box moved, late track, key ack.
        for ((label, key, count, moved) in listOf(
            listOf("enter pending", "enter", "1", "abcpqqx"),
            listOf("duplicate track", "enter", "1", "abcpqqx"),
            listOf("key count xyz", "backspace", "3", "xyz")
        )) {
            val (sender, epoch, diff) = exactClean()
            val pendingKey = sender.keyMessage(
                key, count.toInt(), currentText = "abcpqq"
            )
            sender.trackSent(
                5, pendingKey, sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = moved
            )
            if (label == "duplicate track") {
                sender.trackSent(
                    4, diff[0], sessionGeneration = 1,
                    epoch = epoch, currentText = moved
                )
            }
            assertEquals(label, "abcpqq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            sender.onAck(5, moved, sessionGeneration = 1)
            assertEquals(label, "abcpqq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            if (label == "duplicate track") {
                sender.trackSent(
                    4, diff[0], sessionGeneration = 1,
                    epoch = epoch, currentText = moved
                )
                assertTrue(label, sender.awaitingResync)
            }
            resyncAndClean(sender, moved, label)
        }

        // Pending Live / Compose text not toward the moved box: its ack
        // advances the acked text short of the box and must recompute the
        // moved debt, not stay false-clean.
        for (variant in listOf("live", "compose")) {
            val label = "pending $variant ack moved"
            val (sender, epoch, diff) = exactClean()
            val pendingText = if (variant == "live") {
                sender.onLiveTextChanged("abcpqqr")
            } else {
                sender.composeMessages("r")
            }
            assertEquals(label, 1, pendingText.size)
            sender.trackSent(
                5, pendingText[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            sender.onAck(5, "abcpqqx", sessionGeneration = 1)
            assertEquals(label, "abcpqqr", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqqx", label)
        }

        // Mixed pending key + text: the text ack leaves the key pending, the
        // key ack empties pending and recomputes the debt.
        run {
            val label = "mixed key text pending"
            val (sender, epoch, diff) = exactClean()
            val pendingText = sender.composeMessages("r")
            sender.trackSent(
                5, pendingText[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            val pendingKey = sender.keyMessage(
                "enter", 1, currentText = "abcpqq"
            )
            sender.trackSent(
                6, pendingKey, sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            sender.onAck(5, "abcpqqx", sessionGeneration = 1)
            sender.onAck(6, "abcpqqx", sessionGeneration = 1)
            assertEquals(label, "abcpqqr", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqqx", label)
        }
        run {
            val label = "pending compose ack no box"
            val (sender, epoch, diff) = exactClean()
            val pendingText = sender.composeMessages("r")
            sender.trackSent(
                5, pendingText[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            sender.onAck(5, null, sessionGeneration = 1)
            assertEquals(label, "abcpqqr", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqqx", label)
        }

        // Controls: exact box with Enter pending stays clean through the late
        // track and the key ack; a pending Live diff toward the moved box
        // lands exact and stays clean.
        run {
            val label = "exact enter control"
            val (sender, epoch, diff) = exactClean()
            val pendingKey = sender.keyMessage(
                "enter", 1, currentText = "abcpqq"
            )
            sender.trackSent(
                5, pendingKey, sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqq"
            )
            sender.onAck(5, "abcpqq", sessionGeneration = 1)
            assertClean(sender, "abcpqq", label)
        }
        run {
            val label = "live toward moved control"
            val (sender, epoch, diff) = exactClean()
            val pendingText =
                sender.onLiveTextChanged("abcpqqx")
            sender.trackSent(
                5, pendingText[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            sender.onAck(5, "abcpqqx", sessionGeneration = 1)
            assertClean(sender, "abcpqqx", label)
        }
    }

    @Test
    fun probeRound38DuplicateExactErasesMovedDebt() {
        // Exact clean on "abcpqq", a Compose / Live text toward "abcpqqr"
        // pending, the declaration late track reports the box moved to
        // "abcpqqx" (moved debt owed).
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }
        fun exactClean():
            Triple<KeyboardSender, Long, List<KeyboardMessage>> {
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val marked = sender.composeMessages("pq")
            sender.trackSent(
                3, marked[0], sessionGeneration = 1,
                epoch = epoch
            )
            sender.onRejected(
                3, appliedText = "p", sessionGeneration = 1
            )
            val diff = sender.resyncMessages("abcpqq")
            sender.onRejected(
                4, appliedText = "q", sessionGeneration = 1
            )
            sender.onAck(3, "abcpqq", sessionGeneration = 1)
            assertEquals("abcpqq", sender.ackedBaseline)
            assertFalse(sender.awaitingResync)
            return Triple(sender, epoch, diff)
        }
        fun pendingText(
            sender: KeyboardSender, variant: String
        ): List<KeyboardMessage> =
            if (variant == "live") {
                sender.onLiveTextChanged("abcpqqr")
            } else {
                sender.composeMessages("r")
            }
        fun resyncAndClean(
            sender: KeyboardSender, box: String, label: String
        ) {
            val acked = sender.ackedBaseline
            val resync = sender.resyncMessages(box)
            assertEquals(label, 1, resync.size)
            val expected = KeyboardDiff.diff(acked, box)
            assertEquals(
                label,
                EditPayload(expected.backspaces, expected.text),
                (resync[0] as KeyboardMessage.Edit).payload
            )
            sender.trackSent(
                20, resync[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            sender.onAck(20, box, sessionGeneration = 1)
            assertEquals(label, box, sender.ackedBaseline)
            assertEquals(label, box, sender.baseline)
            assertFalse(label, sender.awaitingResync)
            assertTrue(
                label, sender.resyncMessages(box).isEmpty()
            )
            assertFalse(label, sender.awaitingResync)
        }
        // Exact clean, pending text toward "abcpqqr", late track moved to
        // "abcpqqx" (debt owed), duplicate track reporting [reported].
        fun debtThenDuplicate(
            variant: String, reported: String
        ): KeyboardSender {
            val (sender, epoch, diff) = exactClean()
            val pending = pendingText(sender, variant)
            assertEquals(1, pending.size)
            sender.trackSent(
                5, pending[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = reported
            )
            assertEquals("abcpqq", sender.ackedBaseline)
            return sender
        }

        // Blocker: duplicate exact, ack exact and ack null, Compose and Live.
        for (variant in listOf("compose", "live")) {
            for (ackBox in listOf<String?>("abcpqq", null)) {
                val label =
                    "duplicate exact $variant ack $ackBox"
                val sender = debtThenDuplicate(
                    variant, "abcpqq"
                )
                sender.onAck(5, ackBox, sessionGeneration = 1)
                assertEquals(label, "abcpqqr", sender.ackedBaseline)
                assertTrue(label, sender.awaitingResync)
                resyncAndClean(sender, "abcpqq", label)
            }
            // Control: duplicate exact, but the box then moves to the pending
            // resulting text and the ack reports it: clean.
            val label = "duplicate exact $variant ack resulting"
            val sender = debtThenDuplicate(variant, "abcpqq")
            sender.onAck(5, "abcpqqr", sessionGeneration = 1)
            assertEquals(label, "abcpqqr", sender.ackedBaseline)
            assertFalse(label, sender.awaitingResync)
            assertTrue(
                label,
                sender.resyncMessages("abcpqqr").isEmpty()
            )
            assertFalse(label, sender.awaitingResync)
        }

        // Mixed pending key + text: duplicate exact beside both, text ack
        // then key ack (exact and null) must still arm awaiting; the key-
        // first cumulative ack likewise.
        for (ackBox in listOf<String?>("abcpqq", null)) {
            val label = "mixed key text duplicate exact $ackBox"
            val (sender, epoch, diff) = exactClean()
            val pending = sender.composeMessages("r")
            sender.trackSent(
                5, pending[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            val pendingKey = sender.keyMessage(
                "enter", 1, currentText = "abcpqq"
            )
            sender.trackSent(
                6, pendingKey, sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqq"
            )
            sender.onAck(5, ackBox, sessionGeneration = 1)
            sender.onAck(6, ackBox, sessionGeneration = 1)
            assertEquals(label, "abcpqqr", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqq", label)
        }
        run {
            val label = "mixed key first duplicate exact"
            val (sender, epoch, diff) = exactClean()
            val pendingKey = sender.keyMessage(
                "enter", 1, currentText = "abcpqq"
            )
            sender.trackSent(
                5, pendingKey, sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            val pending = sender.composeMessages("r")
            sender.trackSent(
                6, pending[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqq"
            )
            sender.onAck(6, "abcpqq", sessionGeneration = 1)
            assertEquals(label, "abcpqqr", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqq", label)
        }

        // Minor: debt, then the box moves to the pending resulting text and a
        // duplicate reports it; a null ack (and an exact resulting ack)
        // discharges the stale debt clean, Compose, Live, and mixed key.
        for (variant in listOf("compose", "live")) {
            for (ackBox in listOf<String?>(null, "abcpqqr")) {
                val label =
                    "duplicate resulting $variant ack $ackBox"
                val sender = debtThenDuplicate(
                    variant, "abcpqqr"
                )
                sender.onAck(5, ackBox, sessionGeneration = 1)
                assertEquals(label, "abcpqqr", sender.ackedBaseline)
                assertFalse(label, sender.awaitingResync)
                assertTrue(
                    label,
                    sender.resyncMessages("abcpqqr").isEmpty()
                )
                assertFalse(label, sender.awaitingResync)
            }
        }
        run {
            val label = "mixed key text duplicate resulting null"
            val (sender, epoch, diff) = exactClean()
            val pending = sender.composeMessages("r")
            sender.trackSent(
                5, pending[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            val pendingKey = sender.keyMessage(
                "enter", 1, currentText = "abcpqq"
            )
            sender.trackSent(
                6, pendingKey, sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqr"
            )
            sender.onAck(5, null, sessionGeneration = 1)
            sender.onAck(6, null, sessionGeneration = 1)
            assertEquals(label, "abcpqqr", sender.ackedBaseline)
            assertFalse(label, sender.awaitingResync)
            assertTrue(
                label,
                sender.resyncMessages("abcpqqr").isEmpty()
            )
            assertFalse(label, sender.awaitingResync)
        }

        // Control: no pending text, only a direct key. The moved report arms
        // awaiting, the duplicate exact discharges it, and the key ack stays
        // clean.
        run {
            val label = "duplicate exact key only control"
            val (sender, epoch, diff) = exactClean()
            val pendingKey = sender.keyMessage(
                "enter", 1, currentText = "abcpqq"
            )
            sender.trackSent(
                5, pendingKey, sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            assertTrue(label, sender.awaitingResync)
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqq"
            )
            sender.onAck(5, "abcpqq", sessionGeneration = 1)
            assertEquals(label, "abcpqq", sender.ackedBaseline)
            assertFalse(label, sender.awaitingResync)
            assertTrue(
                label,
                sender.resyncMessages("abcpqq").isEmpty()
            )
            assertFalse(label, sender.awaitingResync)
        }
    }

    @Test
    fun probeRound39LiveGenerationErasesComposeDebt() {
        // Exact clean on "abcpqq", a Compose text toward "abcpqqr" pending,
        // the declaration late track reports the box moved to "abcpqqx"
        // (moved debt owed), then a Live generation erased the debt
        // unconditionally.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }
        fun exactClean():
            Triple<KeyboardSender, Long, List<KeyboardMessage>> {
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val marked = sender.composeMessages("pq")
            sender.trackSent(
                3, marked[0], sessionGeneration = 1,
                epoch = epoch
            )
            sender.onRejected(
                3, appliedText = "p", sessionGeneration = 1
            )
            val diff = sender.resyncMessages("abcpqq")
            sender.onRejected(
                4, appliedText = "q", sessionGeneration = 1
            )
            sender.onAck(3, "abcpqq", sessionGeneration = 1)
            assertEquals("abcpqq", sender.ackedBaseline)
            assertFalse(sender.awaitingResync)
            return Triple(sender, epoch, diff)
        }
        fun assertClean(
            sender: KeyboardSender, box: String, label: String
        ) {
            assertEquals(label, box, sender.ackedBaseline)
            assertEquals(label, box, sender.baseline)
            assertFalse(label, sender.awaitingResync)
            assertTrue(
                label, sender.resyncMessages(box).isEmpty()
            )
            assertFalse(label, sender.awaitingResync)
        }
        fun resyncAndClean(
            sender: KeyboardSender, box: String, label: String
        ) {
            val acked = sender.ackedBaseline
            val resync = sender.resyncMessages(box)
            assertEquals(label, 1, resync.size)
            val expected = KeyboardDiff.diff(acked, box)
            assertEquals(
                label,
                EditPayload(expected.backspaces, expected.text),
                (resync[0] as KeyboardMessage.Edit).payload
            )
            sender.trackSent(
                20, resync[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            sender.onAck(20, box, sessionGeneration = 1)
            assertClean(sender, box, label)
        }
        // Exact clean, pending Compose "r", late track moved to "abcpqqx":
        // debt owed.
        fun composeDebt(): KeyboardSender {
            val (sender, epoch, diff) = exactClean()
            val pending = sender.composeMessages("r")
            assertEquals(1, pending.size)
            sender.trackSent(
                5, pending[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            assertEquals("abcpqq", sender.ackedBaseline)
            assertFalse(sender.awaitingResync)
            return sender
        }

        // Blocker variants: Live noop / diff / toward the compose landing /
        // to the debt text / back over the compose base, acks reporting the
        // box and reporting no box.
        for ((liveText, cumulative) in listOf(
            "abcpqq" to "abcpqqr",
            "abcpqqy" to "abcpqqry",
            "abcpqqr" to "abcpqqrr",
            "abcpqqx" to "abcpqqrx",
            "abc" to "abcp"
        )) {
            for (ackBox in listOf<String?>(liveText, null)) {
                val label = "compose debt live $liveText ack $ackBox"
                val sender = composeDebt()
                val live = sender.onLiveTextChanged(liveText)
                if (live.isNotEmpty()) {
                    sender.trackSent(
                        6, live[0], sessionGeneration = 1,
                        epoch = sender.currentEpoch()
                    )
                }
                sender.onAck(5, ackBox, sessionGeneration = 1)
                if (live.isNotEmpty()) {
                    sender.onAck(6, ackBox, sessionGeneration = 1)
                }
                assertEquals(label, cumulative, sender.ackedBaseline)
                assertTrue(label, sender.awaitingResync)
                resyncAndClean(sender, liveText, label)
            }
            // Cumulative ack covering both at once.
            val label = "compose debt live $liveText cumulative ack"
            val sender = composeDebt()
            val live = sender.onLiveTextChanged(liveText)
            if (live.isNotEmpty()) {
                sender.trackSent(
                    6, live[0], sessionGeneration = 1,
                    epoch = sender.currentEpoch()
                )
                sender.onAck(6, liveText, sessionGeneration = 1)
            } else {
                sender.onAck(5, liveText, sessionGeneration = 1)
            }
            assertEquals(label, cumulative, sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, liveText, label)
        }

        // Mixed pending key + Compose, Live noop and diff: the key ack
        // empties pending (or the Live ack does) and recomputes.
        for (liveText in listOf("abcpqq", "abcpqqy")) {
            val label = "mixed key compose debt live $liveText"
            val (sender, epoch, diff) = exactClean()
            val pending = sender.composeMessages("r")
            sender.trackSent(
                5, pending[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            val pendingKey = sender.keyMessage(
                "enter", 1, currentText = "abcpqq"
            )
            sender.trackSent(
                6, pendingKey, sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            val live = sender.onLiveTextChanged(liveText)
            if (live.isNotEmpty()) {
                sender.trackSent(
                    7, live[0], sessionGeneration = 1,
                    epoch = sender.currentEpoch()
                )
            }
            sender.onAck(5, liveText, sessionGeneration = 1)
            sender.onAck(6, liveText, sessionGeneration = 1)
            if (live.isNotEmpty()) {
                sender.onAck(7, liveText, sessionGeneration = 1)
            }
            assertEquals(
                label,
                if (liveText == "abcpqq") "abcpqqr" else "abcpqqry",
                sender.ackedBaseline
            )
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, liveText, label)
        }

        // Chunked Compose pending (two chunks), Live noop: the second chunk
        // ack empties pending over the whole compose landing.
        run {
            val label = "chunked compose debt live noop"
            val (sender, epoch, diff) = exactClean()
            val pending = sender.composeMessages("r".repeat(2001))
            assertEquals(label, 2, pending.size)
            pending.forEachIndexed { index, message ->
                sender.trackSent(
                    5L + index, message,
                    sessionGeneration = 1,
                    epoch = sender.currentEpoch()
                )
            }
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            assertTrue(
                label,
                sender.onLiveTextChanged("abcpqq").isEmpty()
            )
            sender.onAck(5, "abcpqq", sessionGeneration = 1)
            sender.onAck(6, "abcpqq", sessionGeneration = 1)
            assertEquals(
                label, "abcpqq" + "r".repeat(2001),
                sender.ackedBaseline
            )
            assertTrue(label, sender.awaitingResync)
            val resync = sender.resyncMessages("abcpqq")
            assertTrue(label, resync.isNotEmpty())
            resync.forEachIndexed { index, message ->
                sender.trackSent(
                    20L + index, message,
                    sessionGeneration = 1,
                    epoch = sender.currentEpoch(),
                    currentText = "abcpqq"
                )
            }
            sender.onAck(
                20L + resync.lastIndex, "abcpqq",
                sessionGeneration = 1
            )
            assertClean(sender, "abcpqq", label)
        }

        // Second Compose generated beside the pending one, Live noop and
        // diff: the first ack empties pending while the second is still
        // generated, and its own ack must not declare clean either.
        for (liveText in listOf("abcpqq", "abcpqqy")) {
            val label = "generated second compose live $liveText"
            val sender = composeDebt()
            val second = sender.composeMessages("s")
            assertEquals(label, 1, second.size)
            val live = sender.onLiveTextChanged(liveText)
            if (live.isNotEmpty()) {
                sender.trackSent(
                    7, live[0], sessionGeneration = 1,
                    epoch = sender.currentEpoch()
                )
            }
            sender.onAck(5, liveText, sessionGeneration = 1)
            // Pending emptied beside the still generated second compose: the
            // debt recompute defers to that compose ack below instead of
            // discharging here.
            sender.trackSent(
                6, second[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(6, liveText, sessionGeneration = 1)
            if (live.isNotEmpty()) {
                sender.onAck(7, liveText, sessionGeneration = 1)
            }
            assertEquals(
                label,
                if (liveText == "abcpqq") "abcpqqrs" else "abcpqqrsy",
                sender.ackedBaseline
            )
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, liveText, label)
        }

        // Generated Compose only: no pending text stood at the moved late
        // track, so the moved box is owed as debt beside the generated chain.
        for ((liveText, cumulative) in listOf(
            "abcpqq" to "abcpqqr",
            "abcpqqy" to "abcpqqry",
            "abcpqqr" to "abcpqqrr"
        )) {
            val label = "generated compose moved live $liveText"
            val (sender, epoch, diff) = exactClean()
            val generated = sender.composeMessages("r")
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            // The moved box is owed as debt beside the generated compose
            // chain; its ack recomputes below.
            val live = sender.onLiveTextChanged(liveText)
            sender.trackSent(
                5, generated[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            if (live.isNotEmpty()) {
                sender.trackSent(
                    6, live[0], sessionGeneration = 1,
                    epoch = sender.currentEpoch()
                )
            }
            sender.onAck(5, liveText, sessionGeneration = 1)
            if (live.isNotEmpty()) {
                sender.onAck(6, liveText, sessionGeneration = 1)
            }
            assertEquals(label, cumulative, sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, liveText, label)
        }

        // Pending Live debt with a generated Compose beside it, Live noop:
        // the generated chain is independent, so the debt survives to its
        // ack.
        run {
            val label = "live debt generated compose noop"
            val (sender, epoch, diff) = exactClean()
            val pending = sender.onLiveTextChanged("abcpqqr")
            sender.trackSent(
                5, pending[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            val generated = sender.composeMessages("s")
            assertTrue(
                label,
                sender.onLiveTextChanged("abcpqqr").isEmpty()
            )
            sender.onAck(5, "abcpqqr", sessionGeneration = 1)
            sender.trackSent(
                6, generated[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(6, "abcpqqr", sessionGeneration = 1)
            assertEquals(label, "abcpqqrs", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqqr", label)
        }

        // Duplicate track reporting the pending resulting text beside a
        // generated Compose chain: the exact resulting report must not erase
        // the debt.
        run {
            val label = "duplicate resulting generated compose"
            val (sender, epoch, diff) = exactClean()
            val pending = sender.onLiveTextChanged("abcpqqr")
            sender.trackSent(
                5, pending[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            val generated = sender.composeMessages("s")
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqr"
            )
            sender.onAck(5, "abcpqqr", sessionGeneration = 1)
            sender.trackSent(
                6, generated[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(6, "abcpqqr", sessionGeneration = 1)
            assertEquals(label, "abcpqqrs", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqqr", label)
        }

        // Controls: Live-only pending debt, Live noop / diff / exact / to the
        // debt text all land exactly on the box and stay clean, box ack and
        // null ack alike.
        for (liveText in listOf(
            "abcpqqr", "abcpqqry", "abcpqq", "abcpqqx"
        )) {
            for (ackBox in listOf<String?>(liveText, null)) {
                val label = "live only debt live $liveText ack $ackBox"
                val (sender, epoch, diff) = exactClean()
                val pending = sender.onLiveTextChanged("abcpqqr")
                sender.trackSent(
                    5, pending[0], sessionGeneration = 1,
                    epoch = sender.currentEpoch()
                )
                sender.trackSent(
                    4, diff[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "abcpqqx"
                )
                val live = sender.onLiveTextChanged(liveText)
                if (live.isNotEmpty()) {
                    sender.trackSent(
                        6, live[0], sessionGeneration = 1,
                        epoch = sender.currentEpoch()
                    )
                }
                sender.onAck(5, ackBox, sessionGeneration = 1)
                if (live.isNotEmpty()) {
                    sender.onAck(6, ackBox, sessionGeneration = 1)
                }
                assertClean(sender, liveText, label)
            }
        }
    }

    @Test
    fun probeRound40NoopResyncErasesComposeDebt() {
        // Exact clean on "abcpqq", a Compose "r" generated, the declaration
        // late track reports the box moved (debt owed), a Live noop moves the
        // debt to the exact box.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }
        fun exactClean():
            Triple<KeyboardSender, Long, List<KeyboardMessage>> {
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val marked = sender.composeMessages("pq")
            sender.trackSent(
                3, marked[0], sessionGeneration = 1,
                epoch = epoch
            )
            sender.onRejected(
                3, appliedText = "p", sessionGeneration = 1
            )
            val diff = sender.resyncMessages("abcpqq")
            sender.onRejected(
                4, appliedText = "q", sessionGeneration = 1
            )
            sender.onAck(3, "abcpqq", sessionGeneration = 1)
            assertEquals("abcpqq", sender.ackedBaseline)
            assertFalse(sender.awaitingResync)
            return Triple(sender, epoch, diff)
        }
        fun assertClean(
            sender: KeyboardSender, box: String, label: String
        ) {
            assertEquals(label, box, sender.ackedBaseline)
            assertEquals(label, box, sender.baseline)
            assertFalse(label, sender.awaitingResync)
            assertTrue(
                label, sender.resyncMessages(box).isEmpty()
            )
            assertFalse(label, sender.awaitingResync)
        }
        fun resyncAndClean(
            sender: KeyboardSender, box: String, label: String,
            generation: Long = 1
        ) {
            val acked = sender.ackedBaseline
            val resync = sender.resyncMessages(box)
            assertEquals(label, 1, resync.size)
            val expected = KeyboardDiff.diff(acked, box)
            assertEquals(
                label,
                EditPayload(expected.backspaces, expected.text),
                (resync[0] as KeyboardMessage.Edit).payload
            )
            sender.trackSent(
                20, resync[0], sessionGeneration = generation,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            sender.onAck(20, box, sessionGeneration = generation)
            assertClean(sender, box, label)
        }
        // Exact clean, Compose "r" generated, late track moved to "abcpqqx":
        // debt owed.
        fun generatedComposeDebt(
            liveNoop: Boolean = true
        ): Pair<KeyboardSender, List<KeyboardMessage>> {
            val (sender, epoch, diff) = exactClean()
            val generated = sender.composeMessages("r")
            assertEquals(1, generated.size)
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            if (liveNoop) {
                assertTrue(
                    sender.onLiveTextChanged("abcpqq")
                        .isEmpty()
                )
            }
            assertEquals("abcpqq", sender.ackedBaseline)
            assertFalse(sender.awaitingResync)
            return sender to generated
        }
        fun noopResyncBlocked(
            sender: KeyboardSender, label: String
        ) {
            assertTrue(
                label, sender.resyncMessages("abcpqq").isEmpty()
            )
            assertEquals(label, "abcpqq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            // A second noop tap retains it too.
            assertTrue(
                label, sender.resyncMessages("abcpqq").isEmpty()
            )
            assertTrue(label, sender.awaitingResync)
        }

        // Blocker variants: Live noop debt exact / moved debt, compose ack
        // reporting the box and reporting no box.
        for (liveNoop in listOf(true, false)) {
            for (ackBox in listOf<String?>("abcpqq", null)) {
                val label =
                    "noop resync compose debt liveNoop=$liveNoop ack $ackBox"
                val (sender, generated) =
                    generatedComposeDebt(liveNoop)
                noopResyncBlocked(sender, label)
                sender.trackSent(
                    5, generated[0], sessionGeneration = 1,
                    epoch = sender.currentEpoch()
                )
                sender.onAck(5, ackBox, sessionGeneration = 1)
                assertEquals(label, "abcpqqr", sender.ackedBaseline)
                assertTrue(label, sender.awaitingResync)
                resyncAndClean(sender, "abcpqq", label)
            }
        }

        // Chunked Compose generated beside the debt, noop Resync: the second
        // chunk ack empties pending over the whole landing.
        run {
            val label = "chunked compose noop resync debt"
            val (sender, epoch, diff) = exactClean()
            val generated = sender.composeMessages("r".repeat(2001))
            assertEquals(label, 2, generated.size)
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            assertTrue(
                label,
                sender.onLiveTextChanged("abcpqq").isEmpty()
            )
            noopResyncBlocked(sender, label)
            generated.forEachIndexed { index, message ->
                sender.trackSent(
                    5L + index, message,
                    sessionGeneration = 1,
                    epoch = sender.currentEpoch()
                )
            }
            sender.onAck(5, "abcpqq", sessionGeneration = 1)
            sender.onAck(6, "abcpqq", sessionGeneration = 1)
            assertEquals(
                label, "abcpqq" + "r".repeat(2001),
                sender.ackedBaseline
            )
            assertTrue(label, sender.awaitingResync)
            val resync = sender.resyncMessages("abcpqq")
            assertTrue(label, resync.isNotEmpty())
            resync.forEachIndexed { index, message ->
                sender.trackSent(
                    20L + index, message,
                    sessionGeneration = 1,
                    epoch = sender.currentEpoch(),
                    currentText = "abcpqq"
                )
            }
            sender.onAck(
                20L + resync.lastIndex, "abcpqq",
                sessionGeneration = 1
            )
            assertClean(sender, "abcpqq", label)
        }

        // Second Compose generated before / after the noop Resync: the first
        // ack empties pending beside the still generated second chain, and
        // its ack must not clean either.
        for (secondBefore in listOf(true, false)) {
            val label = "second compose noop resync before=$secondBefore"
            val (sender, generated) = generatedComposeDebt()
            val second = if (secondBefore) {
                sender.composeMessages("s")
            } else {
                null
            }
            noopResyncBlocked(sender, label)
            val secondMessages = second
                ?: sender.composeMessages("s")
            assertEquals(label, 1, secondMessages.size)
            sender.trackSent(
                5, generated[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(5, "abcpqq", sessionGeneration = 1)
            sender.trackSent(
                6, secondMessages[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(6, "abcpqq", sessionGeneration = 1)
            assertEquals(label, "abcpqqrs", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqq", label)
        }

        // Mixed pending key beside the generated Compose: neither ack order
        // cleans.
        for (keyAckFirst in listOf(true, false)) {
            val label = "mixed key noop resync keyFirst=$keyAckFirst"
            val (sender, generated) = generatedComposeDebt()
            val pendingKey = sender.keyMessage(
                "enter", 1, currentText = "abcpqq"
            )
            sender.trackSent(
                6, pendingKey, sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            noopResyncBlocked(sender, label)
            sender.trackSent(
                5, generated[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            if (keyAckFirst) {
                sender.onAck(6, "abcpqq", sessionGeneration = 1)
                sender.onAck(5, "abcpqq", sessionGeneration = 1)
            } else {
                sender.onAck(5, "abcpqq", sessionGeneration = 1)
                sender.onAck(6, "abcpqq", sessionGeneration = 1)
            }
            assertEquals(label, "abcpqqr", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqq", label)
        }

        // Pending Compose control: the existing pending-text block already
        // retains it.
        run {
            val label = "pending compose noop resync debt"
            val (sender, epoch, diff) = exactClean()
            val pending = sender.composeMessages("r")
            sender.trackSent(
                5, pending[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            assertTrue(
                label,
                sender.onLiveTextChanged("abcpqq").isEmpty()
            )
            noopResyncBlocked(sender, label)
            sender.onAck(5, "abcpqq", sessionGeneration = 1)
            assertEquals(label, "abcpqqr", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqq", label)
        }

        // Orphan Compose across a reconnect: the noop Resync retains the debt
        // until the orphan's own ack reveals its landing.
        run {
            val label = "orphan compose noop resync debt"
            val (sender, epoch, diff) = exactClean()
            val pending = sender.composeMessages("r")
            sender.trackSent(
                5, pending[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            assertTrue(
                label,
                sender.onLiveTextChanged("abcpqq").isEmpty()
            )
            sender.onDisconnect("abcpqq", sessionGeneration = 1)
            sender.onReconnect("abcpqq", sessionGeneration = 2)
            sender.clearReclaim()
            noopResyncBlocked(sender, label)
            sender.onAck(5, "abcpqq", sessionGeneration = 1)
            assertEquals(label, "abcpqqr", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqq", label, generation = 2)
        }

        // Generated Compose across a reconnect: its late track and ack in the
        // old generation still reveal beside the debt.
        run {
            val label = "generated across boundary noop resync"
            val (sender, generated) = generatedComposeDebt()
            sender.onDisconnect("abcpqq", sessionGeneration = 1)
            sender.onReconnect("abcpqq", sessionGeneration = 2)
            sender.clearReclaim()
            noopResyncBlocked(sender, label)
            sender.trackSent(
                5, generated[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = "abcpqq"
            )
            sender.onAck(5, "abcpqq", sessionGeneration = 1)
            assertEquals(label, "abcpqqr", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqq", label, generation = 2)
        }

        // Compose rejected / failed to send after the noop Resync: nothing
        // landed, so the next noop Resync declares the exact box clean
        // instead of staying stuck.
        for (rejected in listOf(true, false)) {
            val label = "compose outcome noop resync rejected=$rejected"
            val (sender, generated) = generatedComposeDebt()
            noopResyncBlocked(sender, label)
            if (rejected) {
                sender.trackSent(
                    5, generated[0], sessionGeneration = 1,
                    epoch = sender.currentEpoch()
                )
                sender.onRejected(5, sessionGeneration = 1)
            } else {
                sender.onSendFailed(
                    sessionGeneration = 1,
                    failedMessages = generated
                )
            }
            assertEquals(label, "abcpqq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            assertTrue(
                label, sender.resyncMessages("abcpqq").isEmpty()
            )
            assertClean(sender, "abcpqq", label)
        }

        // Non-empty Resync control: the declaration still goes out beside the
        // generated Compose chain, and the cumulative landing stays awaiting
        // until a second Resync diffs acked -> box exactly.
        for (box in listOf("abcpqqy", "abc")) {
            val label = "non-empty resync compose debt box $box"
            val (sender, generated) = generatedComposeDebt()
            val resync = sender.resyncMessages(box)
            assertEquals(label, 1, resync.size)
            val expected = KeyboardDiff.diff("abcpqq", box)
            assertEquals(
                label,
                EditPayload(expected.backspaces, expected.text),
                (resync[0] as KeyboardMessage.Edit).payload
            )
            sender.trackSent(
                5, generated[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.trackSent(
                6, resync[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            sender.onAck(5, box, sessionGeneration = 1)
            sender.onAck(6, box, sessionGeneration = 1)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, box, label)
        }

        // No Compose chain control: a noop Resync over the exact box still
        // declares clean.
        run {
            val label = "noop resync no compose chain"
            val (sender, epoch, diff) = exactClean()
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            assertTrue(label, sender.awaitingResync)
            assertTrue(
                label,
                sender.onLiveTextChanged("abcpqq").isEmpty()
            )
            assertTrue(
                label, sender.resyncMessages("abcpqq").isEmpty()
            )
            assertClean(sender, "abcpqq", label)
        }
    }

    @Test
    fun probeRound41NonEmptyResyncComposeDebt() {
        // Exact clean on "abcpqq", a Compose "r" generated, the declaration
        // late track reports the box moved (debt owed), a Live noop moves the
        // debt to the exact box.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }
        fun exactClean():
            Triple<KeyboardSender, Long, List<KeyboardMessage>> {
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val marked = sender.composeMessages("pq")
            sender.trackSent(
                3, marked[0], sessionGeneration = 1,
                epoch = epoch
            )
            sender.onRejected(
                3, appliedText = "p", sessionGeneration = 1
            )
            val diff = sender.resyncMessages("abcpqq")
            sender.onRejected(
                4, appliedText = "q", sessionGeneration = 1
            )
            sender.onAck(3, "abcpqq", sessionGeneration = 1)
            assertEquals("abcpqq", sender.ackedBaseline)
            assertFalse(sender.awaitingResync)
            return Triple(sender, epoch, diff)
        }
        fun assertClean(
            sender: KeyboardSender, box: String, label: String
        ) {
            assertEquals(label, box, sender.ackedBaseline)
            assertEquals(label, box, sender.baseline)
            assertFalse(label, sender.awaitingResync)
            assertTrue(
                label, sender.resyncMessages(box).isEmpty()
            )
            assertFalse(label, sender.awaitingResync)
        }
        fun resyncAndClean(
            sender: KeyboardSender, box: String, label: String,
            generation: Long = 1
        ) {
            val acked = sender.ackedBaseline
            val resync = sender.resyncMessages(box)
            assertEquals(label, 1, resync.size)
            val expected = KeyboardDiff.diff(acked, box)
            assertEquals(
                label,
                EditPayload(expected.backspaces, expected.text),
                (resync[0] as KeyboardMessage.Edit).payload
            )
            sender.trackSent(
                20, resync[0], sessionGeneration = generation,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            sender.onAck(20, box, sessionGeneration = generation)
            assertClean(sender, box, label)
        }
        fun generatedComposeDebt():
            Pair<KeyboardSender, List<KeyboardMessage>> {
            val (sender, epoch, diff) = exactClean()
            val generated = sender.composeMessages("r")
            assertEquals(1, generated.size)
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            assertTrue(
                sender.onLiveTextChanged("abcpqq").isEmpty()
            )
            assertEquals("abcpqq", sender.ackedBaseline)
            assertFalse(sender.awaitingResync)
            return sender to generated
        }
        fun assertDiverged(
            sender: KeyboardSender, pc: String, box: String,
            label: String, generation: Long = 1
        ) {
            assertEquals(label, pc, sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, box, label, generation)
        }

        // Ack ordering / cumulative / null, both wire orders, append and
        // delete boxes.
        for (box in listOf("abcpqqy", "abc")) {
            val pcComposeFirst =
                if (box == "abcpqqy") "abcpqqry" else "abcp"
            val pcResyncFirst =
                if (box == "abcpqqy") "abcpqqyr" else "abcr"
            for (ackBox in listOf<String?>(box, null)) {
                for (order in listOf(
                    listOf(5L, 6L), listOf(6L, 5L), listOf(6L)
                )) {
                    val label =
                        "compose-first box $box ack $order box $ackBox"
                    val (sender, generated) =
                        generatedComposeDebt()
                    val resync = sender.resyncMessages(box)
                    assertEquals(label, 1, resync.size)
                    sender.trackSent(
                        5, generated[0], sessionGeneration = 1,
                        epoch = sender.currentEpoch()
                    )
                    sender.trackSent(
                        6, resync[0], sessionGeneration = 1,
                        epoch = sender.currentEpoch(),
                        currentText = box
                    )
                    order.forEach {
                        sender.onAck(
                            it, ackBox, sessionGeneration = 1
                        )
                    }
                    assertDiverged(
                        sender, pcComposeFirst, box, label
                    )

                    val label2 =
                        "resync-first box $box ack $order box $ackBox"
                    val (sender2, generated2) =
                        generatedComposeDebt()
                    val resync2 = sender2.resyncMessages(box)
                    sender2.trackSent(
                        5, resync2[0], sessionGeneration = 1,
                        epoch = sender2.currentEpoch(),
                        currentText = box
                    )
                    sender2.trackSent(
                        6, generated2[0], sessionGeneration = 1,
                        epoch = sender2.currentEpoch()
                    )
                    order.forEach {
                        sender2.onAck(
                            it, ackBox, sessionGeneration = 1
                        )
                    }
                    assertDiverged(
                        sender2, pcResyncFirst, box, label2
                    )
                }
            }
        }

        // Other pending after the declaration: a direct key, a Live
        // continuation, and a second Compose, acked in order, out of order,
        // and by one cumulative ack.
        for (mode in listOf("key", "live", "compose2")) {
            val box = "abcpqqy"
            val otherBox = if (mode == "live") box + "z" else box
            val pc = when (mode) {
                "live" -> "abcpqqryz"
                "compose2" -> "abcpqqrys"
                else -> "abcpqqry"
            }
            for (ackBox in listOf<String?>(otherBox, null)) {
                for (order in listOf(
                    listOf(5L, 6L, 7L),
                    listOf(6L, 5L, 7L),
                    listOf(7L),
                    listOf(6L, 7L)
                )) {
                    val label =
                        "other $mode ack $order box $ackBox"
                    val (sender, generated) =
                        generatedComposeDebt()
                    val resync = sender.resyncMessages(box)
                    sender.trackSent(
                        5, generated[0], sessionGeneration = 1,
                        epoch = sender.currentEpoch()
                    )
                    sender.trackSent(
                        6, resync[0], sessionGeneration = 1,
                        epoch = sender.currentEpoch(),
                        currentText = box
                    )
                    val other = when (mode) {
                        "key" -> listOf(
                            sender.keyMessage(
                                "enter", 1, currentText = box
                            )
                        )
                        "live" ->
                            sender.onLiveTextChanged(otherBox)
                        else -> sender.composeMessages("s")
                    }
                    assertEquals(label, 1, other.size)
                    sender.trackSent(
                        7, other[0], sessionGeneration = 1,
                        epoch = sender.currentEpoch()
                    )
                    order.forEach {
                        sender.onAck(
                            it, ackBox, sessionGeneration = 1
                        )
                    }
                    assertDiverged(sender, pc, otherBox, label)
                }
            }
        }

        // Chunked Compose beside the declaration: declaration acked first and
        // cumulatively.
        for (order in listOf(
            listOf(7L, 5L, 6L), listOf(7L), listOf(5L, 6L, 7L)
        )) {
            val label = "chunked compose ack $order"
            val box = "abcpqqy"
            val (sender, epoch, diff) = exactClean()
            val generated =
                sender.composeMessages("r".repeat(2001))
            assertEquals(label, 2, generated.size)
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            assertTrue(
                label,
                sender.onLiveTextChanged("abcpqq").isEmpty()
            )
            val resync = sender.resyncMessages(box)
            generated.forEachIndexed { index, message ->
                sender.trackSent(
                    5L + index, message,
                    sessionGeneration = 1,
                    epoch = sender.currentEpoch()
                )
            }
            sender.trackSent(
                7, resync[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            order.forEach {
                sender.onAck(it, box, sessionGeneration = 1)
            }
            assertEquals(
                label, "abcpqq" + "r".repeat(2001) + "y",
                sender.ackedBaseline
            )
            assertTrue(label, sender.awaitingResync)
            val fix = sender.resyncMessages(box)
            assertTrue(label, fix.isNotEmpty())
            fix.forEachIndexed { index, message ->
                sender.trackSent(
                    20L + index, message,
                    sessionGeneration = 1,
                    epoch = sender.currentEpoch(),
                    currentText = box
                )
            }
            sender.onAck(
                20L + fix.lastIndex, box,
                sessionGeneration = 1
            )
            assertClean(sender, box, label)
        }

        // Orphan Compose across a reconnect: the declaration ack must not
        // tombstone it; its own ack folds beside the declaration.
        for (orphanFirst in listOf(true, false)) {
            val label = "orphan compose first=$orphanFirst"
            val box = "abcpqqy"
            val (sender, epoch, diff) = exactClean()
            val pending = sender.composeMessages("r")
            sender.trackSent(
                5, pending[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            assertTrue(
                label,
                sender.onLiveTextChanged("abcpqq").isEmpty()
            )
            sender.onDisconnect("abcpqq", sessionGeneration = 1)
            sender.onReconnect("abcpqq", sessionGeneration = 2)
            sender.clearReclaim()
            val resync = sender.resyncMessages(box)
            assertEquals(label, 1, resync.size)
            sender.trackSent(
                6, resync[0], sessionGeneration = 2,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            if (orphanFirst) {
                sender.onAck(5, box, sessionGeneration = 1)
                sender.onAck(6, box, sessionGeneration = 2)
            } else {
                sender.onAck(6, null, sessionGeneration = 2)
                // Orphan outcome still unknown beside the exact declaration
                // landing: not clean until its own ack folds it.
                assertTrue(label, sender.awaitingResync)
                sender.onAck(5, box, sessionGeneration = 1)
            }
            assertDiverged(
                sender, "abcpqqry", box, label, generation = 2
            )
        }

        // Second Compose still generated at the declaration ack: the debt
        // defers armed, and its rejection / send failure leaves the armed
        // Resync to diff exactly, while its ack folds beside both landings.
        for (mode in listOf("rejected", "failed", "acked")) {
            val label = "deferred second compose $mode"
            val box = "abcpqqy"
            val (sender, generated) = generatedComposeDebt()
            val resync = sender.resyncMessages(box)
            val second = sender.composeMessages("s")
            sender.trackSent(
                5, generated[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.trackSent(
                6, resync[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            sender.onAck(6, null, sessionGeneration = 1)
            assertEquals(label, "abcpqqry", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            when (mode) {
                "rejected" -> {
                    sender.trackSent(
                        7, second[0], sessionGeneration = 1,
                        epoch = sender.currentEpoch()
                    )
                    sender.onRejected(7, sessionGeneration = 1)
                    assertDiverged(sender, "abcpqqry", box, label)
                }
                "failed" -> {
                    sender.onSendFailed(
                        sessionGeneration = 1,
                        failedMessages = second
                    )
                    assertDiverged(sender, "abcpqqry", box, label)
                }
                else -> {
                    sender.trackSent(
                        7, second[0], sessionGeneration = 1,
                        epoch = sender.currentEpoch()
                    )
                    sender.onAck(7, null, sessionGeneration = 1)
                    assertDiverged(
                        sender, "abcpqqrys", box, label
                    )
                }
            }
        }

        // Compose rejected / failed / partly applied beside the declaration:
        // nothing extra landed, the declaration ack (box reported or not)
        // discharges exact clean.
        for (mode in listOf("rejected", "failed", "partial")) {
            for (ackBox in listOf<String?>("abcpqqy", null)) {
                val label = "compose $mode ack box $ackBox"
                val box = "abcpqqy"
                val (sender, generated) = generatedComposeDebt()
                val resync = sender.resyncMessages(box)
                if (mode == "failed") {
                    sender.trackSent(
                        6, resync[0], sessionGeneration = 1,
                        epoch = sender.currentEpoch(),
                        currentText = box
                    )
                    sender.onSendFailed(
                        sessionGeneration = 1,
                        failedMessages = generated
                    )
                } else {
                    sender.trackSent(
                        5, generated[0], sessionGeneration = 1,
                        epoch = sender.currentEpoch()
                    )
                    sender.trackSent(
                        6, resync[0], sessionGeneration = 1,
                        epoch = sender.currentEpoch(),
                        currentText = box
                    )
                    if (mode == "rejected") {
                        sender.onRejected(
                            5, sessionGeneration = 1
                        )
                    } else {
                        sender.onRejected(
                            5, appliedText = "",
                            sessionGeneration = 1
                        )
                    }
                }
                sender.onAck(6, ackBox, sessionGeneration = 1)
                assertClean(sender, box, label)
            }
        }

        // No prior debt: a non-empty declaration beside a generated Compose
        // retains its box as the debt the same way.
        run {
            val label = "no prior debt declaration compose"
            val box = "abcpqqy"
            val (sender, _, _) = exactClean()
            val generated = sender.composeMessages("r")
            val resync = sender.resyncMessages(box)
            sender.trackSent(
                5, generated[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.trackSent(
                6, resync[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            sender.onAck(6, null, sessionGeneration = 1)
            assertDiverged(sender, "abcpqqry", box, label)
        }

        // Declaration rejected / failed beside the compose ack: only the
        // compose landed, awaiting arms and Resync diffs exactly.
        for (mode in listOf("rejected", "failed")) {
            val label = "declaration $mode compose ack"
            val box = "abcpqqy"
            val (sender, generated) = generatedComposeDebt()
            val resync = sender.resyncMessages(box)
            sender.trackSent(
                5, generated[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            if (mode == "failed") {
                sender.onSendFailed(
                    sessionGeneration = 1,
                    failedMessages = resync
                )
            } else {
                sender.trackSent(
                    6, resync[0], sessionGeneration = 1,
                    epoch = sender.currentEpoch(),
                    currentText = box
                )
                sender.onRejected(6, sessionGeneration = 1)
            }
            sender.onAck(5, box, sessionGeneration = 1)
            assertDiverged(sender, "abcpqqr", box, label)
        }

        // Compose ack racing its track beside the declaration: awaiting holds
        // at the declaration ack, the late track reveals the compose effect
        // beside it exactly.
        run {
            val label = "compose early ack declaration"
            val box = "abcpqqy"
            val (sender, generated) = generatedComposeDebt()
            val resync = sender.resyncMessages(box)
            sender.onAck(5, box, sessionGeneration = 1)
            sender.trackSent(
                6, resync[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            sender.onAck(6, box, sessionGeneration = 1)
            assertTrue(label, sender.awaitingResync)
            sender.trackSent(
                5, generated[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            assertDiverged(sender, "abcpqqry", box, label)
        }
    }

    @Test
    fun probeRound42ComposeEarlyFullDeclarationAck() {
        // Exact clean on "abcpqq", a Compose "r" generated beside the moved-
        // box debt, a Resync declaration to "abcpqqy", the Compose full
        // rejection racing ahead of its track, and the declaration ack
        // reporting no box.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }
        fun exactClean():
            Triple<KeyboardSender, Long, List<KeyboardMessage>> {
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val marked = sender.composeMessages("pq")
            sender.trackSent(
                3, marked[0], sessionGeneration = 1,
                epoch = epoch
            )
            sender.onRejected(
                3, appliedText = "p", sessionGeneration = 1
            )
            val diff = sender.resyncMessages("abcpqq")
            sender.onRejected(
                4, appliedText = "q", sessionGeneration = 1
            )
            sender.onAck(3, "abcpqq", sessionGeneration = 1)
            assertEquals("abcpqq", sender.ackedBaseline)
            assertFalse(sender.awaitingResync)
            return Triple(sender, epoch, diff)
        }
        fun generatedComposeDebt():
            Pair<KeyboardSender, List<KeyboardMessage>> {
            val (sender, epoch, diff) = exactClean()
            val generated = sender.composeMessages("r")
            assertEquals(1, generated.size)
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            assertTrue(
                sender.onLiveTextChanged("abcpqq").isEmpty()
            )
            assertEquals("abcpqq", sender.ackedBaseline)
            assertFalse(sender.awaitingResync)
            return sender to generated
        }
        fun assertClean(
            sender: KeyboardSender, box: String, label: String
        ) {
            assertEquals(label, box, sender.ackedBaseline)
            assertEquals(label, box, sender.baseline)
            assertFalse(label, sender.awaitingResync)
            assertTrue(
                label, sender.resyncMessages(box).isEmpty()
            )
            assertFalse(label, sender.awaitingResync)
        }
        fun resyncAndClean(
            sender: KeyboardSender, box: String, label: String
        ) {
            val acked = sender.ackedBaseline
            val resync = sender.resyncMessages(box)
            assertEquals(label, 1, resync.size)
            val expected = KeyboardDiff.diff(acked, box)
            assertEquals(
                label,
                EditPayload(expected.backspaces, expected.text),
                (resync[0] as KeyboardMessage.Edit).payload
            )
            sender.trackSent(
                20, resync[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            sender.onAck(20, box, sessionGeneration = 1)
            assertClean(sender, box, label)
        }
        fun assertLiveZExact(
            sender: KeyboardSender, label: String
        ) {
            val live = sender.onLiveTextChanged("abcpqqyz")
            assertEquals(label, 1, live.size)
            assertEquals(
                label, EditPayload(0, "z"),
                (live[0] as KeyboardMessage.Edit).payload
            )
            sender.trackSent(
                21, live[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = "abcpqqyz"
            )
            sender.onAck(21, "abcpqqyz", sessionGeneration = 1)
            assertClean(sender, "abcpqqyz", label)
        }

        // Main ordering, with and without the prior debt, ack box reported or
        // not, late track box reported or not, and the appliedText form of a
        // full rejection.
        for (debt in listOf(true, false)) {
            for (ackBox in listOf<String?>("abcpqqy", null)) {
                for (trackBox in listOf<String?>("abcpqqy", null)) {
                    for (applied in listOf<String?>(null, "")) {
                        val label = "main debt=$debt ack=$ackBox " +
                            "track=$trackBox applied=$applied"
                        val box = "abcpqqy"
                        val (sender, generated) = if (debt) {
                            generatedComposeDebt()
                        } else {
                            val (clean, _, _) = exactClean()
                            clean to clean.composeMessages("r")
                        }
                        val resync = sender.resyncMessages(box)
                        assertEquals(label, 1, resync.size)
                        sender.trackSent(
                            6, resync[0], sessionGeneration = 1,
                            epoch = sender.currentEpoch(),
                            currentText = box
                        )
                        if (applied == null) {
                            sender.onRejected(
                                5, sessionGeneration = 1
                            )
                        } else {
                            sender.onRejected(
                                5, appliedText = applied,
                                sessionGeneration = 1
                            )
                        }
                        sender.onAck(
                            6, ackBox, sessionGeneration = 1
                        )
                        // The declaration ack recomputes the baseline to the
                        // acked text beside the early full rejection;
                        // awaiting holds only until the late track when no
                        // box was reported at the ack.
                        assertEquals(
                            label, box, sender.ackedBaseline
                        )
                        assertEquals(label, box, sender.baseline)
                        assertEquals(
                            label, ackBox == null,
                            sender.awaitingResync
                        )
                        sender.trackSent(
                            5, generated[0],
                            sessionGeneration = 1,
                            epoch = sender.currentEpoch(),
                            currentText = trackBox
                        )
                        assertClean(sender, box, label)
                        assertLiveZExact(sender, label)
                    }
                }
            }
        }

        // Track orders: rejection after the declaration ack, declaration seq
        // before the Compose seq, and neither tracked before the rejection /
        // ack.
        for (ackBox in listOf<String?>("abcpqqy", null)) {
            val box = "abcpqqy"
            run {
                val label = "reject after decl ack $ackBox"
                val (sender, generated) = generatedComposeDebt()
                val resync = sender.resyncMessages(box)
                sender.trackSent(
                    6, resync[0], sessionGeneration = 1,
                    epoch = sender.currentEpoch(),
                    currentText = box
                )
                sender.onAck(6, ackBox, sessionGeneration = 1)
                sender.onRejected(5, sessionGeneration = 1)
                assertTrue(label, sender.awaitingResync)
                sender.trackSent(
                    5, generated[0], sessionGeneration = 1,
                    epoch = sender.currentEpoch(),
                    currentText = box
                )
                assertClean(sender, box, label)
                assertLiveZExact(sender, label)
            }
            run {
                val label = "decl seq first $ackBox"
                val (sender, generated) = generatedComposeDebt()
                val resync = sender.resyncMessages(box)
                sender.trackSent(
                    5, resync[0], sessionGeneration = 1,
                    epoch = sender.currentEpoch(),
                    currentText = box
                )
                sender.onRejected(6, sessionGeneration = 1)
                sender.onAck(5, ackBox, sessionGeneration = 1)
                assertEquals(label, box, sender.baseline)
                sender.trackSent(
                    6, generated[0], sessionGeneration = 1,
                    epoch = sender.currentEpoch(),
                    currentText = null
                )
                assertClean(sender, box, label)
                assertLiveZExact(sender, label)
            }
            run {
                val label = "nothing tracked $ackBox"
                val (sender, generated) = generatedComposeDebt()
                val resync = sender.resyncMessages(box)
                sender.onRejected(5, sessionGeneration = 1)
                sender.onAck(6, ackBox, sessionGeneration = 1)
                sender.trackSent(
                    6, resync[0], sessionGeneration = 1,
                    epoch = sender.currentEpoch(),
                    currentText = box
                )
                sender.trackSent(
                    5, generated[0], sessionGeneration = 1,
                    epoch = sender.currentEpoch(),
                    currentText = box
                )
                assertClean(sender, box, label)
                assertLiveZExact(sender, label)
            }
        }

        // Rejection before the declaration is even generated: Resync stays
        // blocked until the late track, then diffs exactly.
        run {
            val label = "reject before declaration"
            val (sender, generated) = generatedComposeDebt()
            sender.onRejected(5, sessionGeneration = 1)
            assertTrue(
                label, sender.resyncMessages("abcpqqy").isEmpty()
            )
            assertTrue(label, sender.awaitingResync)
            sender.trackSent(
                5, generated[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = "abcpqqy"
            )
            assertEquals(label, "abcpqq", sender.ackedBaseline)
            assertEquals(label, "abcpqq", sender.baseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqqy", label)
        }

        // Box moved past the declaration by the late track: baseline exact,
        // awaiting armed, Resync / Live diff only the move.
        for (moved in listOf("abcpqqyz", "abcpqqx")) {
            val label = "moved box $moved"
            val box = "abcpqqy"
            val (sender, generated) = generatedComposeDebt()
            val resync = sender.resyncMessages(box)
            sender.trackSent(
                6, resync[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            sender.onRejected(5, sessionGeneration = 1)
            sender.onAck(6, null, sessionGeneration = 1)
            sender.trackSent(
                5, generated[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = moved
            )
            assertEquals(label, box, sender.ackedBaseline)
            assertEquals(label, box, sender.baseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, moved, label)
        }

        // Plain early Compose, no declaration: exact box or no box at the
        // late track settles clean; a moved box stays awaiting for its exact
        // remainder.
        for (trackBox in listOf<String?>(
            "abcpqq", null, "abcpqqz"
        )) {
            val label = "plain early compose $trackBox"
            val (sender, _, _) = exactClean()
            val generated = sender.composeMessages("r")
            sender.onRejected(5, sessionGeneration = 1)
            assertTrue(label, sender.awaitingResync)
            sender.trackSent(
                5, generated[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = trackBox
            )
            assertEquals(label, "abcpqq", sender.ackedBaseline)
            assertEquals(label, "abcpqq", sender.baseline)
            if (trackBox == "abcpqqz") {
                assertTrue(label, sender.awaitingResync)
                resyncAndClean(sender, trackBox, label)
            } else {
                assertClean(sender, "abcpqq", label)
            }
        }

        // Plain early Live: box back at the acked text settles clean, box
        // ahead stays awaiting for the exact remainder, and a Live edit
        // beside the declaration settles exact at its late track either box
        // form.
        for (trackBox in listOf("abcpqq", "abcpqqr")) {
            val label = "plain early live $trackBox"
            val (sender, _, _) = exactClean()
            val live = sender.onLiveTextChanged("abcpqqr")
            sender.onRejected(5, sessionGeneration = 1)
            sender.trackSent(
                5, live[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = trackBox
            )
            assertEquals(label, "abcpqq", sender.baseline)
            if (trackBox == "abcpqq") {
                assertClean(sender, trackBox, label)
            } else {
                assertTrue(label, sender.awaitingResync)
                resyncAndClean(sender, trackBox, label)
            }
        }
        for (ackBox in listOf<String?>("abcpqqy", null)) {
            for (trackBox in listOf<String?>("abcpqqy", null)) {
                val label = "live beside decl ack=$ackBox " +
                    "track=$trackBox"
                val (sender, epoch, diff) = exactClean()
                val live = sender.onLiveTextChanged("abcpqqr")
                sender.trackSent(
                    4, diff[0], sessionGeneration = 1,
                    epoch = epoch, currentText = "abcpqq"
                )
                val box = "abcpqqy"
                val resync = sender.resyncMessages(box)
                sender.trackSent(
                    6, resync[0], sessionGeneration = 1,
                    epoch = sender.currentEpoch(),
                    currentText = box
                )
                sender.onRejected(5, sessionGeneration = 1)
                sender.onAck(6, ackBox, sessionGeneration = 1)
                assertEquals(label, box, sender.baseline)
                sender.trackSent(
                    5, live[0], sessionGeneration = 1,
                    epoch = sender.currentEpoch(),
                    currentText = trackBox
                )
                assertClean(sender, box, label)
                assertLiveZExact(sender, label)
            }
        }

        // A duplicate Compose rejection after the cumulative declaration ack
        // already confirmed the Compose landing must not erase it: acked
        // stays compose plus declaration, awaiting, Resync exact.
        for (trackBox in listOf<String?>("abcpqqy", null)) {
            val label = "duplicate reject after decl $trackBox"
            val box = "abcpqqy"
            val (sender, generated) = generatedComposeDebt()
            val resync = sender.resyncMessages(box)
            sender.trackSent(
                5, generated[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.trackSent(
                6, resync[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            sender.onAck(6, null, sessionGeneration = 1)
            assertEquals(
                label, "abcpqqry", sender.ackedBaseline
            )
            assertTrue(label, sender.awaitingResync)
            sender.onRejected(
                5, sessionGeneration = 1,
                currentText = trackBox
            )
            assertEquals(
                label, "abcpqqry", sender.ackedBaseline
            )
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, box, label)
        }

        // Pending direct key beside the late track: baseline exact, awaiting
        // holds for the key, its ack settles clean.
        run {
            val label = "pending key beside"
            val box = "abcpqqy"
            val (sender, generated) = generatedComposeDebt()
            val resync = sender.resyncMessages(box)
            sender.trackSent(
                6, resync[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            sender.onRejected(5, sessionGeneration = 1)
            sender.onAck(6, null, sessionGeneration = 1)
            val key = sender.keyMessage(
                "enter", 1, currentText = box
            )
            sender.trackSent(
                7, key, sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            sender.trackSent(
                5, generated[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            assertEquals(label, box, sender.baseline)
            assertTrue(label, sender.awaitingResync)
            sender.onAck(7, box, sessionGeneration = 1)
            assertClean(sender, box, label)
        }

        // Second Compose generated beside the declaration: the late track
        // keeps awaiting armed over the exact baseline with the box as debt;
        // its ack diverges exactly, its rejection settles clean.
        for (mode in listOf("acked", "rejected")) {
            val label = "second compose $mode"
            val box = "abcpqqy"
            val (sender, generated) = generatedComposeDebt()
            val resync = sender.resyncMessages(box)
            val second = sender.composeMessages("s")
            sender.trackSent(
                6, resync[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            sender.onRejected(5, sessionGeneration = 1)
            sender.onAck(6, null, sessionGeneration = 1)
            sender.trackSent(
                5, generated[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            assertEquals(label, box, sender.ackedBaseline)
            assertEquals(label, box, sender.baseline)
            assertTrue(label, sender.awaitingResync)
            sender.trackSent(
                7, second[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            if (mode == "acked") {
                sender.onAck(7, null, sessionGeneration = 1)
                assertEquals(
                    label, "abcpqqys", sender.ackedBaseline
                )
                assertTrue(label, sender.awaitingResync)
                resyncAndClean(sender, box, label)
            } else {
                sender.onRejected(
                    7, sessionGeneration = 1,
                    currentText = box
                )
                assertClean(sender, box, label)
                assertLiveZExact(sender, label)
            }
        }

        // Chunked Compose, first chunk early full-rejected beside the
        // declaration: the second chunk still standing keeps awaiting armed;
        // its rejection settles clean, its ack diverges exactly.
        for (mode in listOf("acked", "rejected")) {
            val label = "chunked compose $mode"
            val box = "abcpqqy"
            val (sender, epoch, diff) = exactClean()
            val generated =
                sender.composeMessages("r".repeat(2001))
            assertEquals(label, 2, generated.size)
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            assertTrue(
                label,
                sender.onLiveTextChanged("abcpqq").isEmpty()
            )
            val resync = sender.resyncMessages(box)
            sender.trackSent(
                7, resync[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            sender.onRejected(5, sessionGeneration = 1)
            if (mode == "rejected") {
                sender.onRejected(6, sessionGeneration = 1)
            }
            sender.onAck(7, null, sessionGeneration = 1)
            assertEquals(label, box, sender.baseline)
            sender.trackSent(
                5, generated[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            assertEquals(label, box, sender.ackedBaseline)
            assertEquals(label, box, sender.baseline)
            assertTrue(label, sender.awaitingResync)
            sender.trackSent(
                6, generated[1], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            if (mode == "acked") {
                sender.onAck(6, null, sessionGeneration = 1)
                assertEquals(
                    label, "abcpqqry", sender.ackedBaseline
                )
                assertTrue(label, sender.awaitingResync)
                resyncAndClean(sender, box, label)
            } else {
                assertClean(sender, box, label)
            }
        }
    }

    @Test
    fun probeRound43FinalDeclarationAckAfterLateTrack() {
        // An early full rejection late-tracked before the Resync declaration
        // finished, the final declaration ack reporting no box.
        fun ackedAbcSender(): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged("abc")
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, "abc", sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }
        fun exactClean():
            Triple<KeyboardSender, Long, List<KeyboardMessage>> {
            val sender = ackedAbcSender()
            val epoch = sender.currentEpoch()
            val marked = sender.composeMessages("pq")
            sender.trackSent(
                3, marked[0], sessionGeneration = 1,
                epoch = epoch
            )
            sender.onRejected(
                3, appliedText = "p", sessionGeneration = 1
            )
            val diff = sender.resyncMessages("abcpqq")
            sender.onRejected(
                4, appliedText = "q", sessionGeneration = 1
            )
            sender.onAck(3, "abcpqq", sessionGeneration = 1)
            assertEquals("abcpqq", sender.ackedBaseline)
            assertFalse(sender.awaitingResync)
            return Triple(sender, epoch, diff)
        }
        fun assertClean(
            sender: KeyboardSender, box: String, label: String
        ) {
            assertEquals(label, box, sender.ackedBaseline)
            assertEquals(label, box, sender.baseline)
            assertFalse(label, sender.awaitingResync)
            assertTrue(
                label, sender.resyncMessages(box).isEmpty()
            )
            assertFalse(label, sender.awaitingResync)
        }
        fun resyncAndClean(
            sender: KeyboardSender, box: String, label: String
        ) {
            val acked = sender.ackedBaseline
            val resync = sender.resyncMessages(box)
            assertEquals(label, 1, resync.size)
            val expected = KeyboardDiff.diff(acked, box)
            assertEquals(
                label,
                EditPayload(expected.backspaces, expected.text),
                (resync[0] as KeyboardMessage.Edit).payload
            )
            sender.trackSent(
                20, resync[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            sender.onAck(20, box, sessionGeneration = 1)
            assertClean(sender, box, label)
        }
        fun assertLiveZExact(
            sender: KeyboardSender, box: String, label: String
        ) {
            val live = sender.onLiveTextChanged(box + "z")
            assertEquals(label, 1, live.size)
            assertEquals(
                label, EditPayload(0, "z"),
                (live[0] as KeyboardMessage.Edit).payload
            )
            sender.trackSent(
                21, live[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box + "z"
            )
            sender.onAck(21, null, sessionGeneration = 1)
            assertClean(sender, box + "z", label)
        }
        // Generated "r" beside the moved-box debt, a declaration to [box]
        // tracked at seq 6.., the early full rejection, [trackPos]
        // declaration chunk acks, the late track reporting [trackBox].
        fun scenario(
            kind: String,
            chunks: Int,
            trackPos: Int,
            ackBox: String?,
            trackBox: String?
        ): Pair<KeyboardSender, String> {
            val (sender, epoch, diff) = exactClean()
            val generated = if (kind == "compose") {
                sender.composeMessages("r")
            } else {
                sender.onLiveTextChanged("abcpqqr")
            }
            assertEquals(1, generated.size)
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch,
                currentText = if (kind == "compose") {
                    "abcpqqx"
                } else {
                    "abcpqq"
                }
            )
            if (kind == "compose") {
                assertTrue(
                    sender.onLiveTextChanged("abcpqq").isEmpty()
                )
            }
            val box = "abcpqq" +
                "y".repeat(2000 * (chunks - 1) + 1)
            val resync = sender.resyncMessages(box)
            assertEquals(chunks, resync.size)
            resync.forEachIndexed { index, message ->
                sender.trackSent(
                    6L + index, message,
                    sessionGeneration = 1,
                    epoch = sender.currentEpoch(),
                    currentText = box
                )
            }
            sender.onRejected(5, sessionGeneration = 1)
            var ackedChunks = 0
            fun ackNext() {
                val index = ackedChunks++
                sender.onAck(
                    6L + index,
                    if (index == chunks - 1) ackBox else null,
                    sessionGeneration = 1
                )
            }
            repeat(trackPos) { ackNext() }
            sender.trackSent(
                5, generated[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = trackBox
            )
            while (ackedChunks < chunks) ackNext()
            return sender to box
        }

        // Main matrix: exact settle/clear at the final declaration ack, then
        // a Live edit diffs only its own tail.
        for (kind in listOf("compose", "live")) {
            for (chunks in 1..3) {
                for (trackPos in 0..chunks) {
                    for (ackBoxForm in listOf(false, true)) {
                        for (trackBoxForm in
                            listOf(false, true)) {
                            val label = "$kind chunks=$chunks " +
                                "trackPos=$trackPos " +
                                "ackBox=$ackBoxForm " +
                                "trackBox=$trackBoxForm"
                            val box = "abcpqq" +
                                "y".repeat(
                                    2000 * (chunks - 1) + 1
                                )
                            val (sender, declared) = scenario(
                                kind, chunks, trackPos,
                                if (ackBoxForm) box else null,
                                if (trackBoxForm) box else null
                            )
                            assertEquals(label, box, declared)
                            assertClean(sender, box, label)
                            assertLiveZExact(sender, box, label)
                        }
                    }
                }
            }
        }

        // Box moved past the declared box, reported at the late track or at
        // the final ack: the final ack must not clear, and Resync diffs acked
        // -> moved box exactly.
        for (kind in listOf("compose", "live")) {
            for (chunks in 1..2) {
                for (movedAt in listOf("track", "ack")) {
                    val label = "moved $kind chunks=$chunks " +
                        movedAt
                    val box = "abcpqq" +
                        "y".repeat(2000 * (chunks - 1) + 1)
                    val moved = box + "z"
                    val (sender, _) = scenario(
                        kind, chunks, 0,
                        if (movedAt == "ack") moved else null,
                        if (movedAt == "track") moved else box
                    )
                    assertEquals(
                        label, box, sender.ackedBaseline
                    )
                    assertEquals(label, box, sender.baseline)
                    assertTrue(label, sender.awaitingResync)
                    resyncAndClean(sender, moved, label)
                }
            }
        }

        // Second Compose generated beside the declaration and still untracked
        // at the final ack: awaiting holds over the exact baseline; its
        // rejection settles clean, its ack diverges exactly for a Resync.
        for (mode in listOf("acked", "rejected")) {
            val label = "second compose $mode"
            val (sender, epoch, diff) = exactClean()
            val generated = sender.composeMessages("r")
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqqx"
            )
            assertTrue(
                label,
                sender.onLiveTextChanged("abcpqq").isEmpty()
            )
            val box = "abcpqqy"
            val resync = sender.resyncMessages(box)
            val second = sender.composeMessages("s")
            sender.trackSent(
                6, resync[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            sender.onRejected(5, sessionGeneration = 1)
            sender.trackSent(
                5, generated[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            sender.onAck(6, null, sessionGeneration = 1)
            assertEquals(label, box, sender.ackedBaseline)
            assertEquals(label, box, sender.baseline)
            assertTrue(label, sender.awaitingResync)
            sender.trackSent(
                7, second[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            if (mode == "acked") {
                sender.onAck(7, null, sessionGeneration = 1)
                assertEquals(
                    label, "abcpqqys", sender.ackedBaseline
                )
                assertTrue(label, sender.awaitingResync)
                resyncAndClean(sender, box, label)
            } else {
                sender.onRejected(
                    7, sessionGeneration = 1,
                    currentText = box
                )
                assertClean(sender, box, label)
                assertLiveZExact(sender, box, label)
            }
        }

        // Pending direct key beside the final ack: awaiting holds for the
        // key, its ack settles clean over the exact box.
        run {
            val label = "pending key beside final ack"
            val (sender, epoch, diff) = exactClean()
            val generated = sender.onLiveTextChanged("abcpqqr")
            sender.trackSent(
                4, diff[0], sessionGeneration = 1,
                epoch = epoch, currentText = "abcpqq"
            )
            val box = "abcpqqy"
            val resync = sender.resyncMessages(box)
            sender.trackSent(
                6, resync[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            sender.onRejected(5, sessionGeneration = 1)
            sender.trackSent(
                5, generated[0], sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            val key = sender.keyMessage(
                "enter", 1, currentText = box
            )
            sender.trackSent(
                7, key, sessionGeneration = 1,
                epoch = sender.currentEpoch(),
                currentText = box
            )
            sender.onAck(6, null, sessionGeneration = 1)
            assertEquals(label, box, sender.ackedBaseline)
            assertEquals(label, box, sender.baseline)
            assertTrue(label, sender.awaitingResync)
            sender.onAck(7, box, sessionGeneration = 1)
            assertClean(sender, box, label)
        }
    }

    @Test
    fun probeRound44SecondResyncWhileDeclarationInFlight() {
        // A Resync declaration generated but not yet tracked (queued, not
        // pending) did not block a second Resync tap: the block checked
        // pending text only.
        fun ackedSender(text: String): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged(text)
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, text, sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }
        fun assertClean(
            sender: KeyboardSender, box: String, label: String
        ) {
            assertEquals(label, box, sender.ackedBaseline)
            assertEquals(label, box, sender.baseline)
            assertEquals(label, 0, sender.unackedCount())
            assertFalse(label, sender.awaitingResync)
            assertTrue(
                label, sender.resyncMessages(box).isEmpty()
            )
            assertFalse(label, sender.awaitingResync)
        }
        fun track(
            sender: KeyboardSender, seq: Long,
            message: KeyboardMessage, box: String?
        ) = sender.trackSent(
            seq, message, sessionGeneration = 1,
            epoch = sender.currentEpoch(), currentText = box
        )

        // Same box, declaration generated-untracked: the second tap sends no
        // duplicate, baseline stays on the declared box, and the first
        // declaration's ack settles clean.
        run {
            val label = "same generated"
            val sender = ackedSender("abc")
            val decl = sender.resyncMessages("abcpq")
            assertEquals(label, 1, decl.size)
            assertTrue(
                label, sender.resyncMessages("abcpq").isEmpty()
            )
            assertTrue(label, sender.awaitingResync)
            assertEquals(label, "abcpq", sender.baseline)
            assertEquals(label, "abc", sender.ackedBaseline)
            track(sender, 3, decl[0], "abcpq")
            assertEquals(label, 1, sender.unackedCount())
            // Pending form blocks too.
            assertTrue(
                label, sender.resyncMessages("abcpq").isEmpty()
            )
            sender.onAck(3, "abcpq", sessionGeneration = 1)
            assertClean(sender, "abcpq", label)
        }

        // Box moved past the declared box while the declaration is generated:
        // no duplicate diff to the moved box; after the declaration ack the
        // Resync sends only the moved tail.
        run {
            val label = "moved generated"
            val sender = ackedSender("abc")
            val decl = sender.resyncMessages("abcpq")
            assertTrue(
                label,
                sender.resyncMessages("abcpqz").isEmpty()
            )
            assertEquals(label, "abcpq", sender.baseline)
            track(sender, 3, decl[0], "abcpqz")
            sender.onAck(3, "abcpqz", sessionGeneration = 1)
            assertEquals(label, "abcpq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            val resync = sender.resyncMessages("abcpqz")
            assertEquals(label, 1, resync.size)
            assertEquals(
                label, EditPayload(0, "z"),
                (resync[0] as KeyboardMessage.Edit).payload
            )
            track(sender, 4, resync[0], "abcpqz")
            sender.onAck(4, "abcpqz", sessionGeneration = 1)
            assertClean(sender, "abcpqz", label)
        }

        // Shrink declaration, then the box shrinks further / back to the
        // acked text while it is generated: a noop-looking second tap must
        // not roll the baseline back under the in-flight deletion.
        run {
            val label = "shrink generated"
            val sender = ackedSender("abcpq")
            val decl = sender.resyncMessages("abc")
            assertEquals(
                label, EditPayload(2, ""),
                (decl[0] as KeyboardMessage.Edit).payload
            )
            assertTrue(
                label, sender.resyncMessages("ab").isEmpty()
            )
            assertTrue(
                label, sender.resyncMessages("abcpq").isEmpty()
            )
            assertEquals(label, "abc", sender.baseline)
            assertEquals(label, "abcpq", sender.ackedBaseline)
            track(sender, 3, decl[0], "ab")
            sender.onAck(3, "ab", sessionGeneration = 1)
            assertEquals(label, "abc", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            val resync = sender.resyncMessages("ab")
            assertEquals(
                label, EditPayload(1, ""),
                (resync[0] as KeyboardMessage.Edit).payload
            )
            track(sender, 4, resync[0], "ab")
            sender.onAck(4, "ab", sessionGeneration = 1)
            assertClean(sender, "ab", label)
        }

        // Chunked declaration: first chunk acked, second still generated-
        // untracked (pending empty) — the second tap still blocks; the final
        // ack settles clean.
        run {
            val label = "chunked generated tail"
            val sender = ackedSender("abc")
            val box = "abc" + "y".repeat(2001)
            val decl = sender.resyncMessages(box)
            assertEquals(label, 2, decl.size)
            assertTrue(
                label, sender.resyncMessages(box).isEmpty()
            )
            track(sender, 3, decl[0], box)
            sender.onAck(3, null, sessionGeneration = 1)
            assertEquals(label, 0, sender.unackedCount())
            assertTrue(
                label, sender.resyncMessages(box).isEmpty()
            )
            assertEquals(label, box, sender.baseline)
            track(sender, 4, decl[1], box)
            sender.onAck(4, box, sessionGeneration = 1)
            assertClean(sender, box, label)
        }

        // Final ack races ahead of the late tracks: the second tap blocks on
        // the generated chunks, the late tracks reconcile against the
        // retained ack, nothing pending is lost and the baseline never rolls
        // back.
        run {
            val label = "chunked early final ack"
            val sender = ackedSender("abc")
            val box = "abc" + "y".repeat(2001)
            val decl = sender.resyncMessages(box)
            assertEquals(label, 2, decl.size)
            sender.onAck(4, box, sessionGeneration = 1)
            assertTrue(
                label, sender.resyncMessages(box).isEmpty()
            )
            track(sender, 3, decl[0], box)
            track(sender, 4, decl[1], box)
            assertClean(sender, box, label)
        }

        // Live edit generated beside the declaration: the second tap blocks
        // on the declaration, and the cumulative ack settles exact.
        run {
            val label = "live beside declaration"
            val sender = ackedSender("abc")
            val decl = sender.resyncMessages("abcpq")
            val live = sender.onLiveTextChanged("abcpqz")
            assertEquals(label, 1, live.size)
            assertTrue(
                label,
                sender.resyncMessages("abcpqz").isEmpty()
            )
            track(sender, 3, decl[0], "abcpqz")
            track(sender, 4, live[0], "abcpqz")
            sender.onAck(4, "abcpqz", sessionGeneration = 1)
            assertClean(sender, "abcpqz", label)
        }

        // Direct key generated beside the declaration: same block, key ack
        // settles.
        run {
            val label = "key beside declaration"
            val sender = ackedSender("abc")
            val decl = sender.resyncMessages("abcpq")
            val key = sender.keyMessage(
                "enter", 1, currentText = "abcpq"
            )
            assertTrue(
                label, sender.resyncMessages("abcpq").isEmpty()
            )
            track(sender, 3, decl[0], "abcpq")
            track(sender, 4, key, "abcpq")
            sender.onAck(3, null, sessionGeneration = 1)
            sender.onAck(4, "abcpq", sessionGeneration = 1)
            assertClean(sender, "abcpq", label)
        }

        // No deadlock: a declaration that fails to send, or is rejected in
        // full, lifts the block and the next Resync re-sends the exact diff
        // once.
        run {
            val label = "send failure lifts block"
            val sender = ackedSender("abc")
            val decl = sender.resyncMessages("abcpq")
            assertTrue(
                label, sender.resyncMessages("abcpq").isEmpty()
            )
            sender.onSendFailed(
                sessionGeneration = 1, failedMessages = decl
            )
            val resync = sender.resyncMessages("abcpq")
            assertEquals(label, 1, resync.size)
            assertEquals(
                label, EditPayload(0, "pq"),
                (resync[0] as KeyboardMessage.Edit).payload
            )
            track(sender, 3, resync[0], "abcpq")
            sender.onAck(3, "abcpq", sessionGeneration = 1)
            assertClean(sender, "abcpq", label)
        }
        run {
            val label = "full rejection lifts block"
            val sender = ackedSender("abc")
            val decl = sender.resyncMessages("abcpq")
            track(sender, 3, decl[0], "abcpq")
            assertTrue(
                label, sender.resyncMessages("abcpq").isEmpty()
            )
            sender.onRejected(
                3, sessionGeneration = 1,
                currentText = "abcpq"
            )
            val resync = sender.resyncMessages("abcpq")
            assertEquals(label, 1, resync.size)
            assertEquals(
                label, EditPayload(0, "pq"),
                (resync[0] as KeyboardMessage.Edit).payload
            )
            track(sender, 4, resync[0], "abcpq")
            sender.onAck(4, "abcpq", sessionGeneration = 1)
            assertClean(sender, "abcpq", label)
        }

        // Boundary forms: a declaration generated before a disconnect still
        // blocks until its queued batch fails not-sent, then Resync re-sends
        // exact.
        run {
            val label = "generated across disconnect"
            val sender = ackedSender("abc")
            val decl = sender.resyncMessages("abcpq")
            sender.onDisconnect(
                "abcpq", sessionGeneration = 2
            )
            sender.onReconnect(
                "abcpq", sessionGeneration = 3
            )
            assertTrue(
                label, sender.resyncMessages("abcpq").isEmpty()
            )
            sender.onSendFailed(
                sessionGeneration = 1, failedMessages = decl
            )
            val resync = sender.resyncMessages("abcpq")
            assertEquals(label, 1, resync.size)
            assertEquals(
                label, EditPayload(0, "pq"),
                (resync[0] as KeyboardMessage.Edit).payload
            )
        }
        run {
            val label = "orphaned declaration"
            val sender = ackedSender("abc")
            val decl = sender.resyncMessages("abcpq")
            track(sender, 3, decl[0], "abcpq")
            sender.onDisconnect(
                "abcpq", sessionGeneration = 2
            )
            sender.onReconnect(
                "abcpq", sessionGeneration = 3
            )
            val resync = sender.resyncMessages("abcpq")
            assertEquals(label, 1, resync.size)
            assertEquals(
                label, EditPayload(0, "pq"),
                (resync[0] as KeyboardMessage.Edit).payload
            )
        }
    }
    @Test
    fun probeRound45DeclarationBesideGeneratedLive() {
        // A Live fragment chained on a Resync declaration's box ("abcpq"
        // declared, Live "+z" toward "abcpqz") acked false-clean when the
        // declaration failed in full, partly.
        fun ackedSender(text: String): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged(text)
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, text, sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }
        fun assertClean(
            sender: KeyboardSender, box: String, label: String
        ) {
            assertEquals(label, box, sender.ackedBaseline)
            assertEquals(label, box, sender.baseline)
            assertEquals(label, 0, sender.unackedCount())
            assertFalse(label, sender.awaitingResync)
            assertTrue(
                label, sender.resyncMessages(box).isEmpty()
            )
            assertFalse(label, sender.awaitingResync)
        }
        fun track(
            sender: KeyboardSender, seq: Long,
            message: KeyboardMessage, box: String?
        ) = sender.trackSent(
            seq, message, sessionGeneration = 1,
            epoch = sender.currentEpoch(), currentText = box
        )
        // After a broken fragment settles on the real PC text, one Resync
        // diffs it to the box exactly and its ack settles clean.
        fun resyncAndClean(
            sender: KeyboardSender, box: String,
            label: String, seq: Long
        ) {
            val acked = sender.ackedBaseline
            val resync = sender.resyncMessages(box)
            assertEquals(label, 1, resync.size)
            val expected = KeyboardDiff.diff(acked, box)
            assertEquals(
                label,
                EditPayload(expected.backspaces, expected.text),
                (resync[0] as KeyboardMessage.Edit).payload
            )
            track(sender, seq, resync[0], box)
            sender.onAck(seq, box, sessionGeneration = 1)
            assertClean(sender, box, label)
        }

        // Tap beside a generated Live chain carrying the tail: no duplicate
        // declaration, baseline stays on the chain end, the Live ack settles
        // clean.
        run {
            val label = "tap generated live"
            val sender = ackedSender("abc")
            val live1 = sender.onLiveTextChanged("abcpq")
            val live2 = sender.onLiveTextChanged("abcpqz")
            assertTrue(
                label, sender.resyncMessages("abcpqz").isEmpty()
            )
            assertTrue(label, sender.awaitingResync)
            assertEquals(label, "abcpqz", sender.baseline)
            assertEquals(label, "abc", sender.ackedBaseline)
            track(sender, 3, live1[0], "abcpqz")
            track(sender, 4, live2[0], "abcpqz")
            sender.onAck(4, "abcpqz", sessionGeneration = 1)
            assertClean(sender, "abcpqz", label)
        }
        run {
            val label = "tap pending live"
            val sender = ackedSender("abc")
            val live = sender.onLiveTextChanged("abcpq")
            track(sender, 3, live[0], "abcpqz")
            assertTrue(
                label, sender.resyncMessages("abcpqz").isEmpty()
            )
            assertTrue(label, sender.awaitingResync)
            sender.onAck(3, "abcpqz", sessionGeneration = 1)
            assertEquals(label, "abcpq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqz", label, 4)
        }
        // Tap with no Live beside it: the declaration goes out once and acks
        // clean (control), and a divergent generated Live fragment is an
        // independent chain the tap does not block.
        run {
            val label = "tap no live"
            val sender = ackedSender("abc")
            val decl = sender.resyncMessages("abcpqz")
            assertEquals(label, 1, decl.size)
            assertEquals(
                label, EditPayload(0, "pqz"),
                (decl[0] as KeyboardMessage.Edit).payload
            )
            track(sender, 3, decl[0], "abcpqz")
            sender.onAck(3, "abcpqz", sessionGeneration = 1)
            assertClean(sender, "abcpqz", label)
        }
        run {
            val label = "tap divergent live"
            val sender = ackedSender("abc")
            val live = sender.onLiveTextChanged("abcd")
            val decl = sender.resyncMessages("abcxy")
            assertEquals(label, 1, decl.size)
            track(sender, 3, decl[0], "abcxy")
            sender.onAck(3, "abcxy", sessionGeneration = 1)
            track(sender, 4, live[0], "abcxy")
            sender.onAck(4, "abcxy", sessionGeneration = 1)
            // Both effects landed in wire order; the acked text is the real
            // PC text, awaiting for the exact remainder, never the box
            // declared over the divergent landing.
            assertEquals(label, "abcxyd", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcxy", label, 5)
        }

        // Declaration first, Live fragment beside it, declaration outcome x
        // fragment form.
        for (outcome in listOf(
            "full", "partial", "sendfail", "ack"
        )) {
            for (form in listOf("generated", "pending")) {
                // A send failure means the declaration batch never went out,
                // and the serial queue sends the fragment batch only after
                // it: pending fragment beside a send-failed declaration
                // cannot occur.
                if (outcome == "sendfail" &&
                    form == "pending"
                ) {
                    continue
                }
                val label = "decl $outcome live $form"
                val sender = ackedSender("abc")
                val decl = sender.resyncMessages("abcpq")
                val live = sender.onLiveTextChanged("abcpqz")
                assertEquals(label, 1, decl.size)
                assertEquals(label, 1, live.size)
                if (form == "pending") {
                    track(sender, 3, decl[0], "abcpqz")
                    track(sender, 4, live[0], "abcpqz")
                }
                when (outcome) {
                    "full" -> {
                        if (form == "generated") {
                            track(sender, 3, decl[0], "abcpqz")
                        }
                        sender.onRejected(
                            3, sessionGeneration = 1,
                            currentText = "abcpqz"
                        )
                    }
                    "partial" -> {
                        if (form == "generated") {
                            track(sender, 3, decl[0], "abcpqz")
                        }
                        sender.onRejected(
                            3, sessionGeneration = 1,
                            currentText = "abcpqz",
                            appliedText = "p"
                        )
                    }
                    "sendfail" -> sender.onSendFailed(
                        sessionGeneration = 1,
                        failedMessages = decl
                    )
                    "ack" -> {
                        if (form == "generated") {
                            track(sender, 3, decl[0], "abcpqz")
                            track(sender, 4, live[0], "abcpqz")
                        }
                        sender.onAck(
                            4, "abcpqz", sessionGeneration = 1
                        )
                    }
                }
                if (outcome == "ack") {
                    assertClean(sender, "abcpqz", label)
                    continue
                }
                val pcText = if (outcome == "partial") {
                    "abcp"
                } else {
                    "abc"
                }
                assertEquals(label, pcText, sender.ackedBaseline)
                assertTrue(label, sender.awaitingResync)
                if (form == "generated") {
                    // Queued fragment cancels at the send moment; its batch
                    // fails not-sent and the Resync diffs pc -> box.
                    assertNull(
                        label,
                        sender.owedCopiesBeforeSend(live[0])
                    )
                    sender.onSendFailed(
                        sessionGeneration = 1,
                        failedMessages = live
                    )
                    assertEquals(
                        label, pcText, sender.ackedBaseline
                    )
                    assertTrue(label, sender.awaitingResync)
                    resyncAndClean(sender, "abcpqz", label, 5)
                } else {
                    // Sent fragment acks by its wire effect onto the real PC
                    // text.
                    sender.onAck(
                        4, "abcpqz", sessionGeneration = 1
                    )
                    assertEquals(
                        label, pcText + "z",
                        sender.ackedBaseline
                    )
                    assertEquals(
                        label, pcText + "z", sender.baseline
                    )
                    assertTrue(label, sender.awaitingResync)
                    resyncAndClean(sender, "abcpqz", label, 5)
                }
            }
        }

        // No Live beside the declaration: every failure outcome lifts the
        // block and the next tap re-sends the exact diff (control).
        for (outcome in listOf("full", "partial", "sendfail")) {
            val label = "decl $outcome no live"
            val sender = ackedSender("abc")
            val decl = sender.resyncMessages("abcpq")
            when (outcome) {
                "full" -> {
                    track(sender, 3, decl[0], "abcpq")
                    sender.onRejected(
                        3, sessionGeneration = 1,
                        currentText = "abcpq"
                    )
                }
                "partial" -> {
                    track(sender, 3, decl[0], "abcpq")
                    sender.onRejected(
                        3, sessionGeneration = 1,
                        currentText = "abcpq",
                        appliedText = "p"
                    )
                }
                else -> sender.onSendFailed(
                    sessionGeneration = 1, failedMessages = decl
                )
            }
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpq", label, 4)
        }

        // Fragment ack recorded before the declaration failure arrives: the
        // failure recomputes the acked baseline from the fragment effect.
        for (outcome in listOf("full", "partial")) {
            val label = "ack first decl $outcome"
            val sender = ackedSender("abc")
            val decl = sender.resyncMessages("abcpq")
            val live = sender.onLiveTextChanged("abcpqz")
            track(sender, 3, decl[0], "abcpqz")
            track(sender, 4, live[0], "abcpqz")
            sender.onAck(4, "abcpqz", sessionGeneration = 1)
            assertEquals(label, "abcpqz", sender.ackedBaseline)
            if (outcome == "full") {
                sender.onRejected(
                    3, sessionGeneration = 1,
                    currentText = "abcpqz"
                )
                assertEquals(label, "abcz", sender.ackedBaseline)
            } else {
                sender.onRejected(
                    3, sessionGeneration = 1,
                    currentText = "abcpqz", appliedText = "p"
                )
                assertEquals(
                    label, "abcpz", sender.ackedBaseline
                )
            }
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqz", label, 5)
        }

        // Declaration rejection racing ahead of its track (early full /
        // partial), pending fragment acking before the late track.
        for (outcome in listOf("full", "partial")) {
            val label = "early decl $outcome pending live"
            val sender = ackedSender("abc")
            val decl = sender.resyncMessages("abcpq")
            val live = sender.onLiveTextChanged("abcpqz")
            track(sender, 4, live[0], "abcpqz")
            if (outcome == "full") {
                sender.onRejected(
                    3, sessionGeneration = 1,
                    currentText = "abcpqz"
                )
            } else {
                sender.onRejected(
                    3, sessionGeneration = 1,
                    currentText = "abcpqz", appliedText = "p"
                )
            }
            sender.onAck(4, "abcpqz", sessionGeneration = 1)
            val pcText = if (outcome == "full") {
                "abcz"
            } else {
                "abcpz"
            }
            assertEquals(label, pcText, sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            track(sender, 3, decl[0], "abcpqz")
            assertEquals(label, pcText, sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqz", label, 5)
        }

        // Fragment ack racing ahead of its track after the declaration
        // failed: the late track reveals the fragment effect, not the chain
        // end.
        run {
            val label = "untracked fragment ack"
            val sender = ackedSender("abc")
            val decl = sender.resyncMessages("abcpq")
            val live = sender.onLiveTextChanged("abcpqz")
            track(sender, 3, decl[0], "abcpqz")
            sender.onRejected(
                3, sessionGeneration = 1,
                currentText = "abcpqz"
            )
            sender.onAck(4, "abcpqz", sessionGeneration = 1)
            track(sender, 4, live[0], "abcpqz")
            assertEquals(label, "abcz", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqz", label, 5)
        }

        // Chunked declaration, second chunk failing beside a pending
        // fragment: the fragment lands on the first chunk's exact prefix.
        run {
            val label = "chunked decl fail live pending"
            val sender = ackedSender("abc")
            val box = "abc" + "y".repeat(2001)
            val decl = sender.resyncMessages(box)
            assertEquals(label, 2, decl.size)
            val live = sender.onLiveTextChanged(box + "z")
            track(sender, 3, decl[0], box + "z")
            sender.onAck(3, null, sessionGeneration = 1)
            track(sender, 4, decl[1], box + "z")
            track(sender, 5, live[0], box + "z")
            sender.onRejected(
                4, sessionGeneration = 1,
                currentText = box + "z"
            )
            sender.onAck(5, box + "z", sessionGeneration = 1)
            assertEquals(
                label, "abc" + "y".repeat(2000) + "z",
                sender.ackedBaseline
            )
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, box + "z", label, 6)
        }

        // Direct key beside a failing declaration: the key ack confirms no
        // text and the declaration remainder stays awaiting.
        run {
            val label = "key beside decl fail"
            val sender = ackedSender("abc")
            val decl = sender.resyncMessages("abcpq")
            val key = sender.keyMessage(
                "enter", 1, currentText = "abcpq"
            )
            track(sender, 3, decl[0], "abcpq")
            track(sender, 4, key, "abcpq")
            sender.onRejected(
                3, sessionGeneration = 1,
                currentText = "abcpq"
            )
            sender.onAck(4, "abcpq", sessionGeneration = 1)
            assertEquals(label, "abc", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpq", label, 5)
        }
    }

    @Test
    fun probeRound46BrokenChainOrphanBlocksResyncAndLive() {
        // S: a declaration failing beside its pending Live fragment left that
        // fragment orphaned in the same generation, and a Resync tap beside
        // it queued a duplicate-fragment declaration.
        fun ackedSender(text: String): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged(text)
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, text, sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }
        fun assertClean(
            sender: KeyboardSender, box: String, label: String
        ) {
            assertEquals(label, box, sender.ackedBaseline)
            assertEquals(label, box, sender.baseline)
            assertEquals(label, 0, sender.unackedCount())
            assertFalse(label, sender.awaitingResync)
            assertTrue(
                label, sender.resyncMessages(box).isEmpty()
            )
            assertFalse(label, sender.awaitingResync)
        }
        fun track(
            sender: KeyboardSender, seq: Long,
            message: KeyboardMessage, box: String?,
            generation: Long = 1
        ) = sender.trackSent(
            seq, message, sessionGeneration = generation,
            epoch = sender.currentEpoch(), currentText = box
        )
        fun resyncAndClean(
            sender: KeyboardSender, box: String,
            label: String, seq: Long, generation: Long = 1
        ) {
            val acked = sender.ackedBaseline
            val resync = sender.resyncMessages(box)
            assertEquals(label, 1, resync.size)
            val expected = KeyboardDiff.diff(acked, box)
            assertEquals(
                label,
                EditPayload(expected.backspaces, expected.text),
                (resync[0] as KeyboardMessage.Edit).payload
            )
            track(sender, seq, resync[0], box, generation)
            sender.onAck(seq, box, sessionGeneration = generation)
            assertClean(sender, box, label)
        }
        // Tap and Live generation both block beside the broken fragment,
        // baseline unmoved.
        fun assertBlocked(
            sender: KeyboardSender, box: String,
            movedBox: String, label: String
        ) {
            val acked = sender.ackedBaseline
            val baseline = sender.baseline
            assertTrue(
                label, sender.resyncMessages(box).isEmpty()
            )
            assertTrue(
                label,
                sender.onLiveTextChanged(movedBox).isEmpty()
            )
            assertEquals(label, acked, sender.ackedBaseline)
            assertEquals(label, baseline, sender.baseline)
            assertTrue(label, sender.awaitingResync)
        }

        // Declaration full / partial failure, pending fragment orphaned by
        // the claim error that follows: tap and Live block, the fragment ack
        // lands by wire effect, then one Resync diffs the exact remainder.
        for (outcome in listOf("full", "partial")) {
            val label = "decl $outcome orphan fragment"
            val sender = ackedSender("abc")
            val decl = sender.resyncMessages("abcpq")
            val live = sender.onLiveTextChanged("abcpqz")
            track(sender, 3, decl[0], "abcpqz")
            track(sender, 4, live[0], "abcpqz")
            sender.onRejected(
                3, sessionGeneration = 1,
                currentText = "abcpqz",
                appliedText = if (outcome == "partial") {
                    "p"
                } else {
                    ""
                }
            )
            sender.onRejected(null, sessionGeneration = 1)
            val pcText = if (outcome == "partial") {
                "abcp"
            } else {
                "abc"
            }
            assertEquals(label, pcText, sender.ackedBaseline)
            assertBlocked(sender, "abcpqz", "abcpqzw", label)
            sender.onAck(4, "abcpqz", sessionGeneration = 1)
            assertEquals(
                label, pcText + "z", sender.ackedBaseline
            )
            assertTrue(label, sender.awaitingResync)
            // Live generation lifts with the outcome: one cumulative diff to
            // the moved box.
            val liveAfter = sender.onLiveTextChanged("abcpqzw")
            assertEquals(label, 1, liveAfter.size)
            val expected = KeyboardDiff.diff(
                pcText + "z", "abcpqzw"
            )
            assertEquals(
                label,
                EditPayload(expected.backspaces, expected.text),
                (liveAfter[0] as KeyboardMessage.Edit).payload
            )
            track(sender, 5, liveAfter[0], "abcpqzw")
            sender.onAck(5, "abcpqzw", sessionGeneration = 1)
            assertClean(sender, "abcpqzw", label)
        }

        // Generic Live predecessor full / partial rejection: the later
        // fragment orphans, blocks tap and Live, and acks by wire effect
        // instead of the chain end false-clean.
        for (outcome in listOf("full", "partial")) {
            val label = "generic $outcome orphan fragment"
            val sender = ackedSender("abc")
            val first = sender.onLiveTextChanged(
                if (outcome == "partial") "abcpq" else "abcp"
            )
            val live = sender.onLiveTextChanged(
                if (outcome == "partial") "abcpqz" else "abcpq"
            )
            val box = if (outcome == "partial") {
                "abcpqz"
            } else {
                "abcpq"
            }
            track(sender, 3, first[0], box)
            track(sender, 4, live[0], box)
            sender.onRejected(
                3, sessionGeneration = 1, currentText = box,
                appliedText = if (outcome == "partial") {
                    "p"
                } else {
                    ""
                }
            )
            val pcText = if (outcome == "partial") {
                "abcp"
            } else {
                "abc"
            }
            assertEquals(label, pcText, sender.ackedBaseline)
            assertBlocked(sender, box, box + "w", label)
            sender.onAck(4, box, sessionGeneration = 1)
            assertEquals(
                label,
                pcText + if (outcome == "partial") "z" else "q",
                sender.ackedBaseline
            )
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, box, label, 5)
        }

        // Early generic rejection racing its track, partial and full: the
        // orphan / pending fragment still acks by wire effect once the late
        // track settles the predecessor.
        run {
            val label = "early partial orphan fragment"
            val sender = ackedSender("abc")
            val first = sender.onLiveTextChanged("abcpq")
            val live = sender.onLiveTextChanged("abcpqz")
            track(sender, 4, live[0], "abcpqz")
            sender.onRejected(
                3, sessionGeneration = 1,
                currentText = "abcpqz", appliedText = "p"
            )
            assertBlocked(sender, "abcpqz", "abcpqzw", label)
            sender.onAck(4, "abcpqz", sessionGeneration = 1)
            assertEquals(label, "abcpz", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            track(sender, 3, first[0], "abcpqz")
            assertEquals(label, "abcpz", sender.ackedBaseline)
            resyncAndClean(sender, "abcpqz", label, 5)
        }
        run {
            val label = "early full pending fragment"
            val sender = ackedSender("abc")
            val first = sender.onLiveTextChanged("abcp")
            val live = sender.onLiveTextChanged("abcpq")
            track(sender, 4, live[0], "abcpq")
            sender.onRejected(
                3, sessionGeneration = 1, currentText = "abcpq"
            )
            assertBlocked(sender, "abcpq", "abcpqw", label)
            track(sender, 3, first[0], "abcpq")
            assertBlocked(sender, "abcpq", "abcpqw", label)
            sender.onAck(4, "abcpq", sessionGeneration = 1)
            assertEquals(label, "abcq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpq", label, 5)
        }

        // Fragment ack recorded before the generic predecessor failure
        // arrives, tracked and early forms: the failure recomputes the acked
        // baseline from the fragment effect.
        for (outcome in listOf("full", "partial")) {
            val label = "ack first generic $outcome"
            val sender = ackedSender("abc")
            val first = sender.onLiveTextChanged(
                if (outcome == "partial") "abcpq" else "abcp"
            )
            val live = sender.onLiveTextChanged(
                if (outcome == "partial") "abcpqz" else "abcpq"
            )
            val box = if (outcome == "partial") {
                "abcpqz"
            } else {
                "abcpq"
            }
            track(sender, 3, first[0], box)
            track(sender, 4, live[0], box)
            sender.onAck(4, box, sessionGeneration = 1)
            assertEquals(label, box, sender.ackedBaseline)
            sender.onRejected(
                3, sessionGeneration = 1, currentText = box,
                appliedText = if (outcome == "partial") {
                    "p"
                } else {
                    ""
                }
            )
            assertEquals(
                label,
                if (outcome == "partial") "abcpz" else "abcq",
                sender.ackedBaseline
            )
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, box, label, 5)
        }
        run {
            val label = "ack first early generic"
            val sender = ackedSender("abc")
            val first = sender.onLiveTextChanged("abcp")
            val live = sender.onLiveTextChanged("abcpq")
            track(sender, 4, live[0], "abcpq")
            sender.onAck(4, "abcpq", sessionGeneration = 1)
            sender.onRejected(
                3, sessionGeneration = 1, currentText = "abcpq"
            )
            track(sender, 3, first[0], "abcpq")
            assertEquals(label, "abcq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpq", label, 5)
        }

        // Send-failed generic predecessor, fragment still generated: it
        // cancels at the send moment, tap and Live block beside it, and its
        // own send failure lifts the block.
        run {
            val label = "sendfail predecessor generated fragment"
            val sender = ackedSender("abc")
            val first = sender.onLiveTextChanged("abcp")
            val live = sender.onLiveTextChanged("abcpq")
            sender.onSendFailed(
                sessionGeneration = 1, failedMessages = first
            )
            assertNull(label, sender.owedCopiesBeforeSend(live[0]))
            assertBlocked(sender, "abcpq", "abcpqw", label)
            sender.onSendFailed(
                sessionGeneration = 1, failedMessages = live
            )
            assertEquals(label, "abc", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpq", label, 3)
        }

        // Fragment outcome settling by rejection lifts the block the same
        // way.
        run {
            val label = "orphan fragment rejects"
            val sender = ackedSender("abc")
            val decl = sender.resyncMessages("abcpq")
            val live = sender.onLiveTextChanged("abcpqz")
            track(sender, 3, decl[0], "abcpqz")
            track(sender, 4, live[0], "abcpqz")
            sender.onRejected(
                3, sessionGeneration = 1, currentText = "abcpqz"
            )
            assertBlocked(sender, "abcpqz", "abcpqzw", label)
            sender.onRejected(
                4, sessionGeneration = 1, currentText = "abcpqz"
            )
            assertEquals(label, "abc", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqz", label, 5)
        }

        // Mode-switch reset orphaning the broken fragment in the same
        // generation: Live blocks until its ack lands by wire effect.
        run {
            val label = "reset orphan fragment"
            val sender = ackedSender("abc")
            val decl = sender.resyncMessages("abcpq")
            val live = sender.onLiveTextChanged("abcpqz")
            track(sender, 3, decl[0], "abcpqz")
            track(sender, 4, live[0], "abcpqz")
            sender.onRejected(
                3, sessionGeneration = 1, currentText = "abcpqz"
            )
            sender.resetBaseline("abcpqz")
            assertTrue(
                label,
                sender.onLiveTextChanged("abcpqzw").isEmpty()
            )
            sender.onAck(4, "abcpqz", sessionGeneration = 1)
            assertEquals(label, "abcz", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqz", label, 5)
        }

        // Reconnect tap beside the old outcome: the older generation's broken
        // orphan does not block the user's declaration, and its late ack
        // lands cumulatively beside it, awaiting for the exact remainder.
        run {
            val label = "reconnect decl orphan old outcome"
            val sender = ackedSender("abc")
            val decl = sender.resyncMessages("abcpq")
            val live = sender.onLiveTextChanged("abcpqz")
            track(sender, 3, decl[0], "abcpqz")
            track(sender, 4, live[0], "abcpqz")
            sender.onRejected(
                3, sessionGeneration = 1, currentText = "abcpqz"
            )
            sender.onDisconnect("abcpqz", sessionGeneration = 2)
            sender.onReconnect("abcpqz", sessionGeneration = 3)
            val tap = sender.resyncMessages("abcpqz")
            assertEquals(label, 1, tap.size)
            assertEquals(
                label, EditPayload(0, "pqz"),
                (tap[0] as KeyboardMessage.Edit).payload
            )
            sender.onAck(4, "abcpqz", sessionGeneration = 1)
            assertEquals(label, "abcz", sender.ackedBaseline)
            track(sender, 2, tap[0], "abcpqz", generation = 3)
            sender.onAck(2, "abcpqz", sessionGeneration = 3)
            assertEquals(
                label, "abczpqz", sender.ackedBaseline
            )
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(
                sender, "abcpqz", label, 3, generation = 3
            )
        }
        run {
            val label = "reconnect generic orphan old outcome"
            val sender = ackedSender("abc")
            val first = sender.onLiveTextChanged("abcp")
            val live = sender.onLiveTextChanged("abcpq")
            track(sender, 3, first[0], "abcpq")
            track(sender, 4, live[0], "abcpq")
            sender.onRejected(
                3, sessionGeneration = 1, currentText = "abcpq"
            )
            sender.onDisconnect("abcpq", sessionGeneration = 2)
            sender.onReconnect("abcpq", sessionGeneration = 3)
            val tap = sender.resyncMessages("abcpq")
            assertEquals(label, 1, tap.size)
            sender.onAck(4, "abcpq", sessionGeneration = 1)
            assertEquals(label, "abcq", sender.ackedBaseline)
            track(sender, 2, tap[0], "abcpq", generation = 3)
            sender.onAck(2, "abcpq", sessionGeneration = 3)
            assertEquals(
                label, "abcqpq", sender.ackedBaseline
            )
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(
                sender, "abcpq", label, 3, generation = 3
            )
        }
    }

    @Test
    fun probeRound47OldOrphanAckAfterTapChunkComposeLive() {
        // An older generation's broken-chain fragment (and an ordinary orphan
        // text edit the same way) whose late ack arrived AFTER the reconnect
        // declaration / chunk / Compose / Live ack was tombstoned by that ack
        // and.
        fun ackedSender(text: String): KeyboardSender {
            val sender = KeyboardSender()
            sender.onReconnect("", sessionGeneration = 1)
            val first = sender.onLiveTextChanged(text)
            sender.trackSent(
                2, first[0], sessionGeneration = 1,
                epoch = sender.currentEpoch()
            )
            sender.onAck(2, text, sessionGeneration = 1)
            assertFalse(sender.awaitingResync)
            sender.clearReclaim()
            return sender
        }
        fun assertClean(
            sender: KeyboardSender, box: String, label: String
        ) {
            assertEquals(label, box, sender.ackedBaseline)
            assertEquals(label, box, sender.baseline)
            assertEquals(label, 0, sender.unackedCount())
            assertFalse(label, sender.awaitingResync)
            assertTrue(
                label, sender.resyncMessages(box).isEmpty()
            )
            assertFalse(label, sender.awaitingResync)
        }
        fun track(
            sender: KeyboardSender, seq: Long,
            message: KeyboardMessage, box: String?,
            generation: Long = 1
        ) = sender.trackSent(
            seq, message, sessionGeneration = generation,
            epoch = sender.currentEpoch(), currentText = box
        )
        fun resyncAndClean(
            sender: KeyboardSender, box: String,
            label: String, seq: Long, generation: Long = 3
        ) {
            val acked = sender.ackedBaseline
            val resync = sender.resyncMessages(box)
            assertTrue(label, resync.isNotEmpty())
            val expected = KeyboardDiff.diff(acked, box)
            if (expected.backspaces <= 2000 &&
                expected.text.length <= 2000
            ) {
                assertEquals(
                    label,
                    EditPayload(
                        expected.backspaces, expected.text
                    ),
                    (resync[0] as KeyboardMessage.Edit).payload
                )
            }
            resync.forEachIndexed { index, message ->
                track(sender, seq + index, message, box, generation)
            }
            sender.onAck(
                seq + resync.lastIndex, box,
                sessionGeneration = generation
            )
            assertClean(sender, box, label)
        }
        // Broken-chain fragment "z" orphaned in generation 1 (seq 4);
        // reconnected in generation 3 with box "abcpqz", acked "abc",
        // awaiting for the declaration.
        fun brokenOrphan(): KeyboardSender {
            val sender = ackedSender("abc")
            val decl = sender.resyncMessages("abcpq")
            val live = sender.onLiveTextChanged("abcpqz")
            track(sender, 3, decl[0], "abcpqz")
            track(sender, 4, live[0], "abcpqz")
            sender.onRejected(
                3, sessionGeneration = 1,
                currentText = "abcpqz"
            )
            sender.onDisconnect("abcpqz", sessionGeneration = 2)
            sender.onReconnect("abcpqz", sessionGeneration = 3)
            sender.clearReclaim()
            assertEquals("abc", sender.ackedBaseline)
            assertTrue(sender.awaitingResync)
            return sender
        }
        // Ordinary orphan text orphaned in generation 1 (seq 3); reconnected
        // in generation 3 with the retained box.
        fun ordinaryOrphan(box: String): KeyboardSender {
            val sender = ackedSender("abc")
            val live = sender.onLiveTextChanged(box)
            track(sender, 3, live[0], box)
            sender.onDisconnect(box, sessionGeneration = 2)
            sender.onReconnect(box, sessionGeneration = 3)
            sender.clearReclaim()
            assertEquals("abc", sender.ackedBaseline)
            assertTrue(sender.awaitingResync)
            return sender
        }

        // Tap declaration ack first, old ack after: broken fragment and
        // ordinary orphan.
        run {
            val label = "tap ack then broken orphan ack"
            val sender = brokenOrphan()
            val tap = sender.resyncMessages("abcpqz")
            assertEquals(label, 1, tap.size)
            track(sender, 2, tap[0], "abcpqz", generation = 3)
            sender.onAck(2, "abcpqz", sessionGeneration = 3)
            assertEquals(label, "abcpqz", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            sender.onAck(4, "abcpqz", sessionGeneration = 1)
            assertEquals(label, "abczpqz", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqz", label, 3)
        }
        run {
            val label = "tap ack then ordinary orphan ack"
            val sender = ordinaryOrphan("abcp")
            val tap = sender.resyncMessages("abcp")
            assertEquals(label, 1, tap.size)
            track(sender, 2, tap[0], "abcp", generation = 3)
            sender.onAck(2, "abcp", sessionGeneration = 3)
            assertEquals(label, "abcp", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            sender.onAck(3, "abcp", sessionGeneration = 1)
            assertEquals(label, "abcpp", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcp", label, 3)
        }
        // Tap ack first, old rejection after: full discharges exact clean,
        // partial folds its applied part beside the declaration.
        run {
            val label = "tap ack then broken orphan reject"
            val sender = brokenOrphan()
            val tap = sender.resyncMessages("abcpqz")
            track(sender, 2, tap[0], "abcpqz", generation = 3)
            sender.onAck(2, "abcpqz", sessionGeneration = 3)
            assertTrue(label, sender.awaitingResync)
            sender.onRejected(
                4, sessionGeneration = 1,
                currentText = "abcpqz"
            )
            assertClean(sender, "abcpqz", label)
        }
        run {
            val label = "tap ack then ordinary orphan partial"
            val sender = ordinaryOrphan("abcpq")
            val tap = sender.resyncMessages("abcpq")
            track(sender, 2, tap[0], "abcpq", generation = 3)
            sender.onAck(2, "abcpq", sessionGeneration = 3)
            assertTrue(label, sender.awaitingResync)
            sender.onRejected(
                3, sessionGeneration = 1,
                currentText = "abcpq", appliedText = "p"
            )
            assertEquals(label, "abcppq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpq", label, 3)
        }

        // Chunked declaration: old ack after the interim chunk ack and after
        // the final chunk ack, broken and ordinary.
        for (interim in listOf(true, false)) {
            val label = "chunk ack interim=$interim broken ack"
            val box = "abcpqz" + "y".repeat(2001)
            val sender = brokenOrphan()
            val tap = sender.resyncMessages(box)
            assertEquals(label, 2, tap.size)
            track(sender, 2, tap[0], box, generation = 3)
            track(sender, 3, tap[1], box, generation = 3)
            sender.onAck(2, box, sessionGeneration = 3)
            assertTrue(label, sender.awaitingResync)
            if (!interim) {
                sender.onAck(3, box, sessionGeneration = 3)
                assertEquals(label, box, sender.ackedBaseline)
                assertTrue(label, sender.awaitingResync)
            }
            sender.onAck(4, box, sessionGeneration = 1)
            assertEquals(
                label,
                "abczpqz" + "y".repeat(if (interim) 1997 else 2001),
                sender.ackedBaseline
            )
            assertTrue(label, sender.awaitingResync)
            if (interim) {
                sender.onAck(3, box, sessionGeneration = 3)
                assertEquals(
                    label, "abczpqz" + "y".repeat(2001),
                    sender.ackedBaseline
                )
                assertTrue(label, sender.awaitingResync)
            }
            resyncAndClean(sender, box, label, 4)
        }
        run {
            val label = "chunk ack then ordinary orphan ack"
            val box = "abcp" + "y".repeat(2001)
            val sender = ordinaryOrphan("abcp")
            val tap = sender.resyncMessages(box)
            assertEquals(label, 2, tap.size)
            track(sender, 2, tap[0], box, generation = 3)
            track(sender, 3, tap[1], box, generation = 3)
            sender.onAck(2, box, sessionGeneration = 3)
            assertTrue(label, sender.awaitingResync)
            sender.onAck(3, box, sessionGeneration = 1)
            sender.onAck(3, box, sessionGeneration = 3)
            assertEquals(
                label, "abcpp" + "y".repeat(2001),
                sender.ackedBaseline
            )
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, box, label, 4)
        }

        // Compose ack first, old ack / rejection after: broken and ordinary.
        run {
            val label = "compose ack then broken orphan ack"
            val sender = brokenOrphan()
            val compose = sender.composeMessages("y")
            assertEquals(label, 1, compose.size)
            track(sender, 2, compose[0], "abcpqz", generation = 3)
            sender.onAck(2, "abcpqz", sessionGeneration = 3)
            assertEquals(label, "abcy", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            sender.onAck(4, "abcpqz", sessionGeneration = 1)
            assertEquals(label, "abczy", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqz", label, 3)
        }
        run {
            val label = "compose ack then ordinary orphan ack"
            val sender = ordinaryOrphan("abcp")
            val compose = sender.composeMessages("y")
            track(sender, 2, compose[0], "abcp", generation = 3)
            sender.onAck(2, "abcp", sessionGeneration = 3)
            assertEquals(label, "abcy", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            sender.onAck(3, "abcp", sessionGeneration = 1)
            assertEquals(label, "abcpy", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcp", label, 3)
        }
        run {
            val label = "compose ack then broken orphan reject"
            val sender = brokenOrphan()
            val compose = sender.composeMessages("y")
            track(sender, 2, compose[0], "abcpqz", generation = 3)
            sender.onAck(2, "abcpqz", sessionGeneration = 3)
            sender.onRejected(
                4, sessionGeneration = 1,
                currentText = "abcpqz"
            )
            assertEquals(label, "abcy", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqz", label, 3)
        }

        // Live ack first: a Live fragment beside the declaration, both acked,
        // then the old ack; and a fresh Live remainder diff after a mode-
        // switch reset beside the ordinary orphan.
        run {
            val label = "live ack then broken orphan ack"
            val sender = brokenOrphan()
            val tap = sender.resyncMessages("abcpqz")
            val live = sender.onLiveTextChanged("abcpqzw")
            assertEquals(label, 1, live.size)
            track(sender, 2, tap[0], "abcpqzw", generation = 3)
            track(sender, 3, live[0], "abcpqzw", generation = 3)
            sender.onAck(2, "abcpqzw", sessionGeneration = 3)
            sender.onAck(3, "abcpqzw", sessionGeneration = 3)
            assertEquals(label, "abcpqzw", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            sender.onAck(4, "abcpqzw", sessionGeneration = 1)
            assertEquals(label, "abczpqzw", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqzw", label, 4)
        }
        run {
            val label = "live ack then broken orphan reject"
            val sender = brokenOrphan()
            val tap = sender.resyncMessages("abcpqz")
            val live = sender.onLiveTextChanged("abcpqzw")
            track(sender, 2, tap[0], "abcpqzw", generation = 3)
            track(sender, 3, live[0], "abcpqzw", generation = 3)
            sender.onAck(3, "abcpqzw", sessionGeneration = 3)
            assertTrue(label, sender.awaitingResync)
            sender.onRejected(
                4, sessionGeneration = 1,
                currentText = "abcpqzw"
            )
            assertClean(sender, "abcpqzw", label)
        }
        // Null box at the declaration ack and at the old ack, one cumulative
        // ack covering declaration + Live, a chunked Compose, a rejection
        // after an interim chunk ack.
        run {
            val label = "tap ack null box orphan ack null"
            val sender = brokenOrphan()
            val tap = sender.resyncMessages("abcpqz")
            track(sender, 2, tap[0], "abcpqz", generation = 3)
            sender.onAck(2, null, sessionGeneration = 3)
            assertEquals(label, "abcpqz", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            sender.onAck(4, null, sessionGeneration = 1)
            assertEquals(label, "abczpqz", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqz", label, 3)
        }
        run {
            val label = "cumulative decl live ack orphan ack"
            val sender = brokenOrphan()
            val tap = sender.resyncMessages("abcpqz")
            val live = sender.onLiveTextChanged("abcpqzw")
            track(sender, 2, tap[0], "abcpqzw", generation = 3)
            track(sender, 3, live[0], "abcpqzw", generation = 3)
            sender.onAck(3, "abcpqzw", sessionGeneration = 3)
            assertEquals(label, "abcpqzw", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            sender.onAck(4, "abcpqzw", sessionGeneration = 1)
            assertEquals(label, "abczpqzw", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqzw", label, 4)
        }
        run {
            val label = "compose chunk ack orphan ack"
            val sender = brokenOrphan()
            val compose = sender.composeMessages("y".repeat(2001))
            assertEquals(label, 2, compose.size)
            track(sender, 2, compose[0], "abcpqz", generation = 3)
            track(sender, 3, compose[1], "abcpqz", generation = 3)
            sender.onAck(2, "abcpqz", sessionGeneration = 3)
            assertTrue(label, sender.awaitingResync)
            sender.onAck(4, "abcpqz", sessionGeneration = 1)
            assertEquals(
                label, "abcz" + "y".repeat(2000),
                sender.ackedBaseline
            )
            assertTrue(label, sender.awaitingResync)
            sender.onAck(3, "abcpqz", sessionGeneration = 3)
            assertEquals(
                label, "abcz" + "y".repeat(2001),
                sender.ackedBaseline
            )
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqz", label, 4)
        }
        run {
            val label = "chunk ack orphan reject final ack"
            val box = "abcpqz" + "y".repeat(2001)
            val sender = brokenOrphan()
            val tap = sender.resyncMessages(box)
            track(sender, 2, tap[0], box, generation = 3)
            track(sender, 3, tap[1], box, generation = 3)
            sender.onAck(2, box, sessionGeneration = 3)
            assertTrue(label, sender.awaitingResync)
            sender.onRejected(
                4, sessionGeneration = 1, currentText = box
            )
            sender.onAck(3, box, sessionGeneration = 3)
            assertClean(sender, box, label)
        }
        run {
            val label = "tap ack two orphans reverse ack"
            val sender = ackedSender("abc")
            val first = sender.onLiveTextChanged("abcp")
            val second = sender.onLiveTextChanged("abcpq")
            track(sender, 3, first[0], "abcpq")
            track(sender, 4, second[0], "abcpq")
            sender.onDisconnect("abcpq", sessionGeneration = 2)
            sender.onReconnect("abcpq", sessionGeneration = 3)
            sender.clearReclaim()
            val tap = sender.resyncMessages("abcpq")
            track(sender, 2, tap[0], "abcpq", generation = 3)
            sender.onAck(2, "abcpq", sessionGeneration = 3)
            assertTrue(label, sender.awaitingResync)
            // The seq-4 ack covers both orphans of its generation
            // cumulatively; the seq-3 ack after it is a duplicate.
            sender.onAck(4, "abcpq", sessionGeneration = 1)
            assertEquals(label, "abcpqpq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            sender.onAck(3, "abcpq", sessionGeneration = 1)
            assertEquals(label, "abcpqpq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpq", label, 3)
        }
        // Awaiting retains across a boundary and a mode-switch reset beside
        // the recorded declaration landing: neither declares the orphan
        // superseded clean while its outcome is still unknown.
        run {
            val label = "tap ack boundary orphan ack"
            val sender = brokenOrphan()
            val tap = sender.resyncMessages("abcpqz")
            track(sender, 2, tap[0], "abcpqz", generation = 3)
            sender.onAck(2, "abcpqz", sessionGeneration = 3)
            assertTrue(label, sender.awaitingResync)
            sender.onDisconnect("abcpqz", sessionGeneration = 4)
            assertTrue(label, sender.awaitingResync)
            sender.onReconnect("abcpqz", sessionGeneration = 5)
            assertTrue(label, sender.awaitingResync)
            sender.onAck(4, "abcpqz", sessionGeneration = 1)
            assertEquals(label, "abczpqz", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(
                sender, "abcpqz", label, 2, generation = 5
            )
        }
        run {
            val label = "tap ack reset orphan ack"
            val sender = brokenOrphan()
            val tap = sender.resyncMessages("abcpqz")
            track(sender, 2, tap[0], "abcpqz", generation = 3)
            sender.onAck(2, "abcpqz", sessionGeneration = 3)
            sender.resetBaseline("abcpqz")
            assertTrue(label, sender.awaitingResync)
            sender.onAck(4, "abcpqz", sessionGeneration = 1)
            assertEquals(label, "abczpqz", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpqz", label, 3)
        }
        // Live continuation of the orphan's own chain (mode-switch reset
        // orphaning the predecessor): its same-generation ack covers the
        // predecessor seq.
        run {
            val label = "live continuation then orphan ack"
            val sender = ackedSender("abc")
            val first = sender.onLiveTextChanged("abcp")
            track(sender, 3, first[0], "abcp")
            sender.resetBaseline("abcp")
            val live = sender.onLiveTextChanged("abcpq")
            assertEquals(label, 1, live.size)
            track(sender, 4, live[0], "abcpq")
            sender.onAck(4, "abcpq", sessionGeneration = 1)
            assertEquals(label, "abcpq", sender.ackedBaseline)
            sender.onAck(3, "abcpq", sessionGeneration = 1)
            assertClean(sender, "abcpq", label)
        }
        run {
            val label = "live continuation then orphan reject"
            val sender = ackedSender("abc")
            val first = sender.onLiveTextChanged("abcp")
            track(sender, 3, first[0], "abcp")
            sender.resetBaseline("abcp")
            val live = sender.onLiveTextChanged("abcpq")
            track(sender, 4, live[0], "abcpq")
            sender.onAck(4, "abcpq", sessionGeneration = 1)
            sender.onRejected(
                3, sessionGeneration = 1,
                currentText = "abcpq"
            )
            assertEquals(label, "abcq", sender.ackedBaseline)
            assertTrue(label, sender.awaitingResync)
            resyncAndClean(sender, "abcpq", label, 5, generation = 1)
        }
    }

}
