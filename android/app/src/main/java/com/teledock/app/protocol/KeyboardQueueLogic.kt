package com.teledock.app.protocol

/**
 * Pure queue decisions for the Android keyboard sender (App.kt owns the
 * actual session/coroutine wiring).
 */

/** One ordered unit for the single keyboard send queue. */
data class QueuedKeyboardBatch(
    val messages: List<KeyboardMessage>,
    val compose: Boolean = false,
    /** Feature_state sends processed in order before messages. */
    val featureStates: List<Boolean> = emptyList(),
    /** Session generation at enqueue time (see [batchAction]). */
    val sessionGeneration: Long = 0,
    /**
     * Sender epoch at enqueue time: tags each message so a trackSent that
     * lands after a disconnect / reconnect / reset boundary reconciles
     * against the retained outcome instead of becoming false pending in the
     * new.
     */
    val senderEpoch: Long = 0
)

enum class BatchAction {
    /** Send on the current session. */
    SEND,

    /** Cannot send: surface not-sent/resync, keep the text. */
    FAIL_NOT_SENT,

    /** Nothing to send and nothing to fail (claim/release only). */
    DROP
}

/** Decide a queued batch against the live session. */
fun batchAction(
    batch: QueuedKeyboardBatch,
    currentGeneration: Long,
    hasSession: Boolean
): BatchAction {
    if (batch.sessionGeneration != currentGeneration || !hasSession) {
        return if (batch.messages.isNotEmpty()) {
            BatchAction.FAIL_NOT_SENT
        } else {
            BatchAction.DROP
        }
    }
    return BatchAction.SEND
}

/** Whether a claim must be sent before this batch. */
fun claimOwedBefore(
    batch: QueuedKeyboardBatch,
    claimNeeded: Boolean,
    needsReclaim: Boolean
): Boolean {
    if (!claimNeeded && !needsReclaim) return false
    if (batch.featureStates.any { it }) return false
    val releaseOnly = batch.messages.isEmpty() &&
        batch.featureStates.isNotEmpty() &&
        batch.featureStates.all { !it }
    return !releaseOnly
}

/**
 * Compose-mode send tracking: the box clears only after the whole batch was
 * handed to the session AND every chunk acked, with the box still holding
 * exactly the sent text.
 */
class ComposeSendTracker {
    private var sentText: String? = null
    private val pendingSeqs = mutableSetOf<Long>()
    private var fullySent: Boolean = false
    private var highestAckedSeq: Long = 0
    /** Rejections that raced ahead of [trackSent] for their seq. */
    private val earlyRejectedSeqs = mutableSetOf<Long>()
    private var highestTrackedSeq: Long = 0
    /** Session generation of the current session / compose batch. */
    private var sessionGeneration: Long = 0
    private var batchGeneration: Long = 0

    @Synchronized
    fun begin(text: String, sessionGeneration: Long? = null) {
        if (sessionGeneration != null) {
            this.sessionGeneration = sessionGeneration
        }
        batchGeneration = this.sessionGeneration
        sentText = text
        pendingSeqs.clear()
        fullySent = false
    }

    private fun stale(sessionGeneration: Long?): Boolean =
        sessionGeneration != null && sessionGeneration != batchGeneration

    /** One chunk handed to the session (its ack may already be in). */
    @Synchronized
    fun trackSent(seq: Long, sessionGeneration: Long? = null) {
        if (stale(sessionGeneration)) return
        if (seq > highestTrackedSeq) highestTrackedSeq = seq
        if (earlyRejectedSeqs.remove(seq)) {
            // Its rejection arrived before tracking: the batch did not fully
            // land, so the box must keep its text.
            cancel()
            return
        }
        if (seq > highestAckedSeq) pendingSeqs.add(seq)
    }

    /** Every chunk of the batch was handed to the session. */
    @Synchronized
    fun markFullySent(
        currentText: String,
        sessionGeneration: Long? = null
    ): Boolean {
        if (stale(sessionGeneration)) return false
        fullySent = true
        return consumeClearIfReady(currentText)
    }

    /** An ack arrived. Returns true when the box may clear now. */
    @Synchronized
    fun onAck(
        ackedSeq: Long,
        currentText: String,
        sessionGeneration: Long? = null
    ): Boolean {
        if (stale(sessionGeneration)) return false
        if (ackedSeq > highestAckedSeq) highestAckedSeq = ackedSeq
        pendingSeqs.removeAll { it <= ackedSeq }
        earlyRejectedSeqs.removeAll { it <= ackedSeq }
        return consumeClearIfReady(currentText)
    }

    /**
     * A chunk was rejected: cancel the pending clear so no later ack (of an
     * earlier chunk or an unrelated edit) wipes the box.
     */
    @Synchronized
    fun onRejected(seq: Long?, sessionGeneration: Long? = null) {
        if (seq == null || stale(sessionGeneration)) return
        if (seq in pendingSeqs) {
            cancel()
        } else if (seq > highestTrackedSeq && seq > highestAckedSeq) {
            earlyRejectedSeqs.add(seq)
        }
    }

    /** Send failure / disconnect: the box keeps its text. */
    @Synchronized
    fun cancel(batchGeneration: Long? = null) {
        if (stale(batchGeneration)) return
        sentText = null
        pendingSeqs.clear()
        fullySent = false
    }

    /** New session: seqs restart, nothing compose is outstanding. */
    @Synchronized
    fun resetForNewSession(sessionGeneration: Long? = null) {
        cancel()
        this.sessionGeneration = sessionGeneration
            ?: (this.sessionGeneration + 1)
        batchGeneration = this.sessionGeneration
        highestAckedSeq = 0
        highestTrackedSeq = 0
        earlyRejectedSeqs.clear()
    }

    private fun consumeClearIfReady(currentText: String): Boolean {
        val ready = fullySent && pendingSeqs.isEmpty() &&
            sentText != null && currentText == sentText
        if (ready) cancel()
        return ready
    }
}

/**
 * One flush of the coalesce gate: accumulated direct keys in every mode
 * (Compose Backspace on an empty box must reach the PC).
 */
class KeyboardFlushCoordinator(
    private val sender: KeyboardSender,
    private val directKeys: DirectKeyAccumulator
) {
    fun flush(liveMode: Boolean, currentText: String): List<KeyboardMessage> {
        val messages = mutableListOf<KeyboardMessage>()
        // Direct keys owed from before a boundary were pressed first, so they
        // go out before new keys and edits.
        messages.addAll(sender.drainOwedKeys())
        if (!directKeys.isEmpty()) {
            messages.addAll(directKeys.drain(currentText))
        }
        if (liveMode) {
            messages.addAll(sender.onLiveTextChanged(currentText))
        }
        return messages
    }
}
