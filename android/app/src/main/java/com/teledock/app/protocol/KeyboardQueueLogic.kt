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
 * Ack-paced coalescing for Live edits.
 *
 * Voice typing revises the box many times a second. Generating a diff for
 * every partial advanced the sender baseline at generation time, long before
 * the PC injected anything: an unbounded queue of intermediate states was
 * physically typed and backspaced on the PC, lagging behind the phone, so
 * fast speech arrived broken, duplicated and tangled, and any interruption
 * mid-chain left text the baseline believed had landed.
 *
 * Instead at most one Live batch is in flight. Flush attempts while it is
 * unacked only mark the box dirty; when the batch settles (ack, rejection or
 * send failure) the latest box state goes out as a single diff computed from
 * the acked baseline. Intermediate partials are never generated, so the
 * baseline never runs ahead of injection by more than the one batch the PC
 * is applying right now.
 */
class LiveEditCoalescer {
    private var inFlight: Boolean = false
    private var deferred: Boolean = false

    /**
     * A flush wants to generate. True when nothing is in flight (the caller
     * generates now and reports via [onGenerated]); false when the attempt
     * was deferred behind the in-flight batch.
     */
    @Synchronized
    fun tryBeginFlush(): Boolean {
        if (inFlight) {
            deferred = true
            return false
        }
        return true
    }

    /** The flush generated [messageCount] messages (0 = nothing to ack). */
    @Synchronized
    fun onGenerated(messageCount: Int) {
        inFlight = messageCount > 0
        if (inFlight) deferred = false
    }

    /**
     * The in-flight batch may have settled. [chainSettled] is the sender
     * proof (baseline caught up with the acked baseline, or nothing left
     * unacked after a rejection / send failure). Returns true exactly once
     * when the gate reopens and a deferred box state is waiting to flush.
     */
    @Synchronized
    fun onSettled(chainSettled: Boolean, boxMoved: Boolean): Boolean {
        if (!inFlight || !chainSettled) return false
        inFlight = false
        val flushDeferred = deferred || boxMoved
        deferred = false
        return flushDeferred
    }

    /** Session boundary / mode switch: nothing is in flight any more. */
    @Synchronized
    fun reset() {
        inFlight = false
        deferred = false
    }

    @Synchronized
    fun isInFlight(): Boolean = inFlight
}

/**
 * One flush of the coalesce gate: accumulated direct keys in every mode
 * (Compose Backspace on an empty box must reach the PC). Live flushes are
 * ack-paced through [LiveEditCoalescer]: while a Live batch is unacked,
 * further flushes (direct keys included, so ordering holds) wait and only
 * the latest box state is sent when it settles.
 */
class KeyboardFlushCoordinator(
    private val sender: KeyboardSender,
    private val directKeys: DirectKeyAccumulator
) {
    private val coalescer = LiveEditCoalescer()

    fun flush(liveMode: Boolean, currentText: String): List<KeyboardMessage> {
        if (liveMode && !coalescer.tryBeginFlush()) {
            return emptyList()
        }
        val messages = mutableListOf<KeyboardMessage>()
        // Direct keys owed from before a boundary were pressed first, so they
        // go out before new keys and edits.
        messages.addAll(sender.drainOwedKeys())
        if (!directKeys.isEmpty()) {
            messages.addAll(directKeys.drain(currentText))
        }
        if (liveMode) {
            messages.addAll(sender.onLiveTextChanged(currentText))
            coalescer.onGenerated(messages.size)
        }
        return messages
    }

    /**
     * An ack / rejection / send-failure / late trackSent landed: if the
     * in-flight Live batch has settled and the box moved meanwhile, flush
     * the latest state as one diff from the acked baseline. [force] is for
     * rejection / send failure, where the sender's own guards (resync,
     * broken chain) decide what may go out next, so a baseline that cannot
     * catch up must not wedge the gate shut.
     */
    fun onSettled(
        liveMode: Boolean,
        currentText: String,
        force: Boolean = false
    ): List<KeyboardMessage> {
        if (!liveMode) return emptyList()
        val chainSettled = sender.unackedCount() == 0 &&
            (sender.baseline == sender.ackedBaseline || force)
        if (!coalescer.onSettled(
                chainSettled,
                boxMoved = currentText != sender.baseline
            )
        ) {
            return emptyList()
        }
        return flush(liveMode = true, currentText = currentText)
    }

    /** Disconnect / reconnect / mode switch: drop the in-flight gate. */
    fun resetCoalescer() = coalescer.reset()
}
