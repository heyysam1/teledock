package com.teledock.app.protocol

import java.text.BreakIterator
import java.util.IdentityHashMap
import java.util.Locale

/**
 * Grapheme-cluster segmentation (chunking / size limits / the phone
 * box's own Backspace button) and the Live-mode diff, whose backspace
 * unit is [editUnits].
 */
object KeyboardDiff {
    const val MAX_TEXT_GRAPHEMES = 2000

    fun graphemes(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
        iterator.setText(text)
        val raw = mutableListOf<String>()
        var start = iterator.first()
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            raw.add(text.substring(start, end))
            start = end
            end = iterator.next()
        }
        val out = mutableListOf<String>()
        for (cluster in raw) {
            val prev = out.lastOrNull()
            val joinPrev = prev != null && (
                prev.endsWith('\u09CD') || // Bengali virama: conjunct forming
                    prev.endsWith('\u200D') || // ZWJ joins forward
                    cluster == "\u200C" || // lone ZWNJ belongs to the left
                    cluster.startsWith('\u200D') ||
                    startsWithCombiningMark(cluster) ||
                    isEmojiModifier(cluster) ||
                    isVariationSelector(cluster) ||
                    (isRegionalIndicator(cluster) && endsWithSingleRegionalIndicator(prev))
                )
            if (joinPrev) {
                out[out.lastIndex] = prev + cluster
            } else {
                out.add(cluster)
            }
        }
        return out
    }

    fun graphemeCount(text: String): Int = graphemes(text).size

    /**
     * Split into Live-edit units: what one Backspace press in the target
     * app (Chrome / Windows edit controls) actually deletes. That is one
     * code point — a Bengali vowel sign or virama is its own unit, so
     * টা -> টাই is a plain insert of ই and আমি -> আম is one backspace —
     * except that an emoji sequence deletes as one: an emoji modifier, a
     * variation selector, a ZWJ and the code point after it, and a
     * regional-indicator pair all join the previous unit. The Rust
     * `grapheme::edit_units` implements the identical rule; the two must
     * never drift.
     */
    fun editUnits(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val out = mutableListOf<String>()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val part = text.substring(i, i + Character.charCount(cp))
            val prev = out.lastOrNull()
            val joinPrev = prev != null && (
                isEmojiModifier(part) ||
                    isVariationSelector(part) ||
                    cp == 0x200D || // ZWJ joins the previous unit
                    prev.codePointBefore(prev.length) == 0x200D ||
                    (isRegionalIndicator(part) &&
                        endsWithSingleRegionalIndicator(prev))
                )
            if (joinPrev) {
                out[out.lastIndex] = prev + part
            } else {
                out.add(part)
            }
            i += Character.charCount(cp)
        }
        return out
    }

    /**
     * Vowel signs and other combining marks (া ি ী ং ্...) belong to the
     * previous cluster.
     */
    private fun startsWithCombiningMark(cluster: String): Boolean {
        if (cluster.isEmpty()) return false
        return when (Character.getType(cluster.codePointAt(0))) {
            Character.NON_SPACING_MARK.toInt(),
            Character.COMBINING_SPACING_MARK.toInt(),
            Character.ENCLOSING_MARK.toInt() -> true
            else -> false
        }
    }

    private fun isEmojiModifier(cluster: String): Boolean {
        if (cluster.isEmpty()) return false
        val cp = cluster.codePointAt(0)
        return cp in 0x1F3FB..0x1F3FF
    }

    private fun isVariationSelector(cluster: String): Boolean {
        if (cluster.isEmpty()) return false
        val cp = cluster.codePointAt(0)
        return cp in 0xFE00..0xFE0F || cp in 0xE0100..0xE01EF
    }

    private fun isRegionalIndicator(cluster: String): Boolean {
        if (cluster.isEmpty()) return false
        val cp = cluster.codePointAt(0)
        return cp in 0x1F1E6..0x1F1FF && cluster.codePointCount(0, cluster.length) == 1
    }

    private fun endsWithSingleRegionalIndicator(cluster: String): Boolean {
        // Count trailing regional indicators; an odd count pairs up.
        var count = 0
        var i = cluster.length
        while (i > 0) {
            val cp = cluster.codePointBefore(i)
            if (cp in 0x1F1E6..0x1F1FF) {
                count++
                i -= Character.charCount(cp)
            } else break
        }
        return count % 2 == 1
    }

    data class Edit(val backspaces: Int, val text: String) {
        val isNoop: Boolean get() = backspaces == 0 && text.isEmpty()
    }

    /**
     * Diff old -> new as one edit at the PC cursor (which mirrors the end of
     * the phone text): keep the common edit-unit prefix, delete the rest of
     * the old text, insert the new tail. Counted in [editUnits] so the
     * backspaces match what the target app deletes per press.
     */
    fun diff(old: String, new: String): Edit {
        if (old == new) return Edit(0, "")
        val oldG = editUnits(old)
        val newG = editUnits(new)
        var prefix = 0
        while (prefix < oldG.size && prefix < newG.size && oldG[prefix] == newG[prefix]) {
            prefix++
        }
        return Edit(
            backspaces = oldG.size - prefix,
            text = newG.subList(prefix, newG.size).joinToString("")
        )
    }

    /** Split into chunks of at most [maxGraphemes] clusters. */
    fun chunkText(text: String, maxGraphemes: Int = MAX_TEXT_GRAPHEMES): List<String> {
        if (text.isEmpty()) return emptyList()
        val max = maxGraphemes.coerceAtLeast(1)
        return graphemes(text).chunked(max).map { it.joinToString("") }
    }

    /**
     * Remove the last grapheme cluster. Only for the phone box's own
     * Backspace button, where the user's intent is "delete the visible
     * cluster"; the Live diff then translates that into however many
     * edit-unit backspaces the PC needs. Never use this to apply a
     * backspace count that came from / goes to the PC.
     */
    fun dropLastGrapheme(text: String): String {
        val clusters = graphemes(text)
        if (clusters.isEmpty()) return text
        return clusters.dropLast(1).joinToString("")
    }

    /**
     * Remove the last [count] edit units: applying a backspace count to
     * a string the way the target app would.
     */
    fun dropLastEditUnits(text: String, count: Int): String {
        if (count <= 0) return text
        val units = editUnits(text)
        if (count >= units.size) return ""
        return units.dropLast(count).joinToString("")
    }
}

/**
 * One keyboard message the sender wants on the wire, in order.
 * [resultingText] is the local text as it stands after this single message
 * lands.
 */
/**
 * Identity of one owed-direct-key debt and of the surfacing that produced
 * this copy of it.
 */
data class OwedKeyTag(val debtId: Long, val surfacingId: Long)

sealed interface KeyboardMessage {
    val resultingText: String
    data class Edit(
        val payload: EditPayload,
        override val resultingText: String = ""
    ) : KeyboardMessage
    data class Insert(
        val payload: TextInsertPayload,
        override val resultingText: String = ""
    ) : KeyboardMessage
    data class Key(
        val payload: KeyPayload,
        override val resultingText: String = "",
        /** Set only on copies surfaced from an owed-key debt. */
        val owedTag: OwedKeyTag? = null
    ) : KeyboardMessage
}

/**
 * Direct-key accumulator: rapid Backspace presses inside one 60ms coalesce
 * window must not collapse into a single key.
 */
class DirectKeyAccumulator {
    private val runs = mutableListOf<Pair<String, Int>>()

    fun add(key: String) {
        val last = runs.lastOrNull()
        if (last != null && last.first == key) {
            runs[runs.lastIndex] = key to last.second + 1
        } else {
            runs.add(key to 1)
        }
    }

    fun isEmpty(): Boolean = runs.isEmpty()

    /** Drain as counted key messages (chunked at the wire limit). */
    fun drain(currentText: String = ""): List<KeyboardMessage> {
        val messages = mutableListOf<KeyboardMessage>()
        for ((key, count) in runs) {
            var left = count
            while (left > 0) {
                val chunk = minOf(left, KeyboardDiff.MAX_TEXT_GRAPHEMES)
                messages.add(
                    KeyboardMessage.Key(KeyPayload(key = key, count = chunk), currentText)
                )
                left -= chunk
            }
        }
        runs.clear()
        return messages
    }
}

/** Sender state machine (pure, unit-tested) with recovery. */
class KeyboardSender {
    var baseline: String = ""
        private set
        @Synchronized get() = field
    var ackedBaseline: String = ""
        private set
        @Synchronized get() = field
    var lastAckedSeq: Long = 0
        private set
        @Synchronized get() = field
    /** True when sent/retained text is not confirmed on the PC. */
    var awaitingResync: Boolean = false
        private set
        @Synchronized get() = field
    /**
     * True after a rejection / send failure / disconnect: the PC rejects
     * further keyboard messages until the phone explicitly re-claims, so the
     * next batch must send the claim first.
     */
    var needsReclaim: Boolean = false
        private set
        @Synchronized get() = field

    /** Message order across epochs; seqs restart per session. */
    private data class Order(val epoch: Long, val seq: Long) :
        Comparable<Order> {
        override fun compareTo(other: Order): Int =
            compareValuesBy(this, other, Order::epoch, Order::seq)
    }

    private data class Pending(
        val resultingText: String,
        val message: KeyboardMessage?,
        val sessionGeneration: Long,
        val epoch: Long,
        /** Acked baseline this message was computed against. */
        var baseAckedText: String
    )

    /** Partial-application info from a rejection that raced ahead. */
    private data class EarlyRejection(
        val appliedBackspaces: Int,
        val appliedText: String,
        val appliedKeys: Int,
        val sessionGeneration: Long,
        val epochAtReceipt: Long,
        /** Applied text already folded into the acked baseline. */
        var folded: Boolean = false,
        /**
         * Identity of the generated message this rejection belongs to,
         * captured at receipt from the messages still untracked in its
         * generation (oldest whose payload is consistent with the applied
         * part.
         */
        val message: KeyboardMessage? = null,
        /** Several identities were consistent at capture. */
        val identityAmbiguous: Boolean = false,
        /**
         * PC text the applied part folded onto (the cumulative origin when
         * recorded beside siblings, the fold base otherwise), set when it
         * folds.
         */
        var foldedOrigin: String? = null,
        /**
         * Early full text rejection in the current generation with no reset
         * capture to revert from: nothing landed, but the remainder is only
         * sized exactly at the late track.
         */
        var blocksDiffUntilTrack: Boolean = false,
        /**
         * A same-seq ack arrived while a Resync declaration over this record
         * was still incomplete: the full message landed after all.
         */
        var ackReceived: Boolean = false
    )

    private data class MessageKey(
        val sessionGeneration: Long,
        val epoch: Long,
        val seq: Long
    )

    /** Direct keys known not applied, owed to the PC. */
    private data class OwedKey(
        val id: Long,
        val message: KeyboardMessage.Key,
        /** Session generation they were last surfaced for. */
        var surfacedSessionGeneration: Long?,
        /** Surfacing that produced the latest copy, if any. */
        var lastSurfacingId: Long? = null,
        /** Surfacing whose copy claimed the debt at send time. */
        var claimedSurfacingId: Long? = null,
        /** Copy handed out by the latest surfacing, if any. */
        var lastCopy: KeyboardMessage.Key? = null
    )

    private val pending = sortedMapOf<Long, Pending>()
    /** Unacked entries retained across a boundary, by (gen, seq). */
    private val orphanPending = mutableMapOf<Pair<Long, Long>, Pending>()
    private val earlyRejections =
        mutableMapOf<Pair<Long, Long>, EarlyRejection>()
    /** Highest acked seq per session, retained across boundaries. */
    private val earlyAckedSeqBySession = mutableMapOf<Long, Long>()
    /** Ack seqs whose message is not tracked yet, by session. */
    private val untrackedAckSeqsBySession =
        mutableMapOf<Long, MutableSet<Long>>()
    /** Epoch at receipt of an untracked ack, by session. */
    private val untrackedAckEpochBySession = mutableMapOf<Long, Long>()
    /**
     * Messages handed out by this sender (or claimed at the send moment)
     * whose [trackSent] has not landed yet, by identity with the generation
     * they were generated in.
     */
    private val generatedUntracked =
        IdentityHashMap<KeyboardMessage, Long>()
    /**
     * Generation order of each registered identity, so an early rejection can
     * capture the oldest untracked message consistent with its applied part
     * (the queue sends in generation order) instead of an arbitrary.
     */
    private val generatedOrder =
        IdentityHashMap<KeyboardMessage, Long>()
    private var nextGeneratedOrder: Long = 0
    /**
     * Compose inserts by identity, with the PC text they insert onto (the
     * chain base / acked baseline at generation).
     */
    private val composeBaseByIdentity =
        IdentityHashMap<KeyboardMessage, String>()
    /** Text chain each generated message belongs to, by identity. */
    private val textChainByIdentity =
        IdentityHashMap<KeyboardMessage, Long>()
    private var nextTextChainId: Long = 0
    /** Chain the baseline currently ends (Live diffs join it). */
    private var currentTextChainId: Long = ++nextTextChainId
    /** Folded early rejections a later ack superseded, by (gen, seq). */
    private val ackSupersededFolded = mutableSetOf<Pair<Long, Long>>()
    /** Tombstones of messages whose outcome is already resolved. */
    private val resolvedKeys = mutableSetOf<MessageKey>()
    /** Base acked text per orphan group, by (gen, epoch). */
    private val groupBaseAcked = mutableMapOf<Pair<Long, Long>, String>()
    /**
     * Last epoch each session generation lived in, recorded at its boundary.
     */
    private val epochByGeneration = mutableMapOf<Long, Long>()
    /** First epoch each session generation lived in. */
    private val epochAtGenerationStart =
        mutableMapOf<Long, Long>(0L to 0L)
    private val owedKeys = mutableListOf<OwedKey>()

    private var currentSessionGeneration: Long = 0
    private var epoch: Long = 0
    private var nextOwedId: Long = 0
    private var nextSurfacingId: Long = 0
    private var connected: Boolean = false
    /** Highest seq [trackSent] has seen in the current session. */
    private var highestTrackedSeq: Long = 0
    private var resyncArmed: Boolean = false
    /**
     * Box text that moved past an exact declaration landing while a Live /
     * Compose text was still pending toward some other text: the moved-box
     * re-arm at the declaration's late track cannot settle yet (the pending.
     */
    private var movedBoxDebtText: String? = null
    /** Order of the message the acked baseline last advanced from. */
    private var ackedMessageOrder = Order(0, 0)
    /**
     * Epoch at which the acked baseline was declared (mode-switch reset /
     * clean reconnect) rather than confirmed: orphan acks from before it do
     * not un-declare it while the declaration still matches the unknown.
     */
    private var declaredEpoch: Long? = null
    /**
     * The baseline was declared away from the chain end (a mode-switch reset
     * with a changed box) while a message outcome was still unknown:
     * generated but not yet tracked.
     */
    private var resetDivergedUnknownOutcome: Boolean = false
    private var resetDivergedChainBase: String? = null
    private var resetDivergedDeclaredBox: String? = null
    /**
     * One chain's landing has already been folded into the capture by
     * [advanceAcked]: later chunks / a sibling chain land on top of that
     * confirmed text, never restart from the declared box or the chain base.
     */
    private var resetLandingConfirmed: Boolean = false
    /**
     * Wire effects already folded into the capture's cumulative landing, with
     * the PC text they land on ([cumulativeOrigin]).
     */
    private data class CumulativeEffect(
        val key: MessageKey,
        val message: KeyboardMessage?,
        val baseAckedText: String,
        val resultingText: String,
        /**
         * Applied part of a partial rejection, not the message's full effect:
         * a same-seq ack proving the message landed after all replaces it.
         */
        val partial: Boolean = false,
        /**
         * Text chain the original message belonged to: a partial breaks its
         * chain, so a later ack covering that chain's orphan entries
         * supersedes them instead of recording their effects beside the
         * partial applied part a.
         */
        val chainId: Long? = null
    )
    private val cumulativeEffects = mutableListOf<CumulativeEffect>()
    private var cumulativeOrigin: String? = null

    /**
     * A text-only early rejection that settled (acked baseline confirmed
     * equal to the box, record removed, tombstone standing), partial or full:
     * a full rejection's applied part is empty.
     */
    private data class SettledEarlyPartial(
        val early: EarlyRejection,
        val settledAckedBaseline: String,
        var trackedMessage: KeyboardMessage? = null,
        var trackedEpoch: Long? = null,
        var ackReceived: Boolean = false,
        var consumed: Boolean = false,
        var snapshotOrigin: String? = null,
        var snapshotEffects: List<CumulativeEffect> = emptyList(),
        var snapshotLanding: String? = null,
        var snapshotOrder: Order = Order(0, 0),
        /**
         * Retained from a tracked rejection, whose outcome is known exactly:
         * ordinary settled state for a reset declaration (clean until its
         * same-seq ack re-arms it).
         */
        var trackedRejection: Boolean = false
    )
    private val settledEarlyPartials =
        mutableMapOf<Pair<Long, Long>, SettledEarlyPartial>()
    /**
     * Resync diff messages by identity, until their own outcome (ack,
     * rejection, send failure) resolves them.
     */
    private val resyncMessageIdentities =
        IdentityHashMap<KeyboardMessage, Long>()
    /**
     * Text-only early rejection records standing when a Resync diff was
     * generated, by that diff's identity: the diff was computed from the
     * acked baseline their applied part already folded into.
     */
    private val resyncSupersededEarlyKeys =
        IdentityHashMap<KeyboardMessage, Set<Pair<Long, Long>>>()

    /**
     * One Resync declaration: every chunk of one diff, the settled / early
     * records standing when it was generated (its remainder already carries
     * theirs).
     */
    private data class DeclarationGroup(
        val messages: List<KeyboardMessage>,
        val boxText: String,
        /** Acked text the declaration diff was computed from. */
        val baseText: String = "",
        val markedSettledKeys: MutableSet<Pair<Long, Long>>,
        val markedEarlyKeys: Set<Pair<Long, Long>>,
        val ackedMarkedKeys: MutableSet<Pair<Long, Long>> =
            mutableSetOf(),
        /** Chunks confirmed landed in full, by identity. */
        val landedMessages: MutableList<KeyboardMessage> =
            mutableListOf(),
        /** Chunks partly folded, by identity. */
        val foldedMessages: MutableList<KeyboardMessage> =
            mutableListOf(),
        /** Chunks rejected in full / failed, by identity. */
        val failedMessages: MutableList<KeyboardMessage> =
            mutableListOf(),
        var resolved: Boolean = false
    )
    private val declarationGroups = mutableListOf<DeclarationGroup>()
    private val declarationGroupByMessage =
        IdentityHashMap<KeyboardMessage, DeclarationGroup>()
    /**
     * Marked records a completed declaration superseded, or whose marked ack
     * already revealed and consumed them: a later same-seq ack is stale and
     * must not re-arm awaiting over the declared / revealed text.
     */
    private val staleMarkedAckKeys =
        mutableSetOf<Pair<Long, Long>>()
    /**
     * Live text fragments generated beside an unresolved Resync declaration,
     * by identity: the fragment diff was computed from the declared box.
     */
    private val declarationDependentMessages =
        IdentityHashMap<KeyboardMessage, DeclarationGroup>()
    private val brokenDeclarationChainMessages =
        IdentityHashMap<KeyboardMessage, Unit>()
    private val dependentAckedOrders =
        IdentityHashMap<KeyboardMessage, Order>()
    /**
     * A generic Live fragment that acked while an earlier same-chain
     * predecessor's outcome was still unknown (covered by the fragment ack's
     * seq.
     */
    private data class ChainDependentAck(
        val order: Order,
        val predecessors: MutableList<KeyboardMessage>,
        /** Real PC text before the fragment effects. */
        var baseText: String,
        /** Acked baseline this record stands behind. */
        var expectedAcked: String
    )
    private val chainDependentAcked =
        IdentityHashMap<KeyboardMessage, ChainDependentAck>()
    /**
     * Chain-dependent predecessors a fragment ack consumed (its seq covered
     * theirs), by (generation, seq): the predecessor's own rejection arriving
     * after that ack finds no pending entry.
     */
    private val chainDependentPredecessorBySeq =
        mutableMapOf<Pair<Long, Long>, KeyboardMessage>()
    /**
     * Declaration chunks a later ack consumed (a Live fragment ack covering
     * the chunk's seq), by (generation, seq): the chunk's own rejection
     * arriving after that ack finds no pending entry.
     */
    private val declarationChunkBySeq =
        mutableMapOf<Pair<Long, Long>, KeyboardMessage>()

    // Caller holds the sender lock. A declaration chunk did not land in full:
    // every Live fragment chained on its declared box is broken from here on
    // (see [declarationDependentMessages]).
    private fun markBrokenDeclarationChain(
        group: DeclarationGroup
    ) {
        declarationDependentMessages.entries
            .filter { it.value === group }
            .forEach {
                brokenDeclarationChainMessages[it.key] = Unit
            }
        val chainId = group.messages.firstOrNull()
            ?.let { textChainByIdentity[it] } ?: return
        markBrokenChainFragments(chainId, except = null)
    }

    // Caller holds the sender lock. A same-chain predecessor did not land in
    // full: every Live fragment of that chain still generated / pending /
    // orphaned is broken (see [brokenDeclarationChainMessages]).
    private fun markBrokenChainFragments(
        chainId: Long,
        except: KeyboardMessage?,
        predecessorSeq: Long? = null,
        predecessorGeneration: Long? = null,
        predecessorGeneratedOrder: Long? = null
    ) {
        fun isFragment(message: KeyboardMessage?): Boolean =
            message != null &&
                message !== except &&
                message !is KeyboardMessage.Key &&
                declarationGroupByMessage[message] == null &&
                !composeBaseByIdentity.containsKey(message) &&
                textChainByIdentity[message] == chainId
        // Only fragments after the failed predecessor are broken: an earlier
        // same-chain entry still standing acked by its own resulting text
        // exactly, and marking it would cancel a queued copy that carries
        // real text.
        val predecessorOrder = predecessorGeneratedOrder
            ?: except?.let { generatedOrder[it] }
        generatedUntracked.keys.forEach { message ->
            val afterPredecessor =
                if (predecessorOrder != null &&
                    generatedOrder[message] != null
                ) {
                    generatedOrder[message]!! >
                        predecessorOrder
                } else if (except != null) {
                    // The predecessor already tracked, so its generation
                    // order is gone: a fragment after it is the message whose
                    // payload takes the predecessor's resulting text to its
                    // own.
                    applyCumulativeEffect(
                        except.resultingText,
                        CumulativeEffect(
                            MessageKey(
                                currentSessionGeneration,
                                epoch, 0
                            ),
                            message,
                            except.resultingText,
                            message.resultingText
                        )
                    ) == message.resultingText
                } else {
                    true
                }
            if (isFragment(message) && afterPredecessor) {
                brokenDeclarationChainMessages[message] = Unit
            }
        }
        pending.entries.forEach { (seq, entry) ->
            val afterPredecessor =
                predecessorSeq == null ||
                    predecessorGeneration !=
                        currentSessionGeneration ||
                    seq > predecessorSeq
            if (isFragment(entry.message) &&
                afterPredecessor
            ) {
                brokenDeclarationChainMessages[
                    entry.message!!
                ] = Unit
            }
        }
        orphanPending.entries.forEach { (key, entry) ->
            val afterPredecessor =
                predecessorSeq == null ||
                    predecessorGeneration != key.first ||
                    key.second > predecessorSeq
            if (isFragment(entry.message) &&
                afterPredecessor
            ) {
                brokenDeclarationChainMessages[
                    entry.message!!
                ] = Unit
            }
        }
    }

    // Caller holds the sender lock. Mark the same-chain fragments of one
    // failed generic Live predecessor, by its identity.
    private fun markBrokenChainOf(
        predecessor: KeyboardMessage?,
        predecessorSeq: Long? = null,
        predecessorGeneration: Long? = null,
        predecessorGeneratedOrder: Long? = null
    ) {
        if (predecessor == null ||
            predecessor is KeyboardMessage.Key ||
            declarationGroupByMessage[predecessor] != null ||
            composeBaseByIdentity.containsKey(predecessor)
        ) {
            return
        }
        val chainId = textChainByIdentity[predecessor]
            ?: return
        markBrokenChainFragments(
            chainId, predecessor,
            predecessorSeq, predecessorGeneration,
            predecessorGeneratedOrder
        )
    }

    /**
     * A broken-chain Live fragment still stands in the current generation,
     * pending, orphaned by a rejection / claim error / reset.
     */
    private fun hasSameGenerationBrokenChainText(): Boolean =
        pending.values.any { entry ->
            entry.sessionGeneration ==
                currentSessionGeneration &&
                entry.message?.let { message ->
                    brokenDeclarationChainMessages
                        .containsKey(message)
                } == true
        } || orphanPending.entries.any { (key, entry) ->
            key.first == currentSessionGeneration &&
                entry.message?.let { message ->
                    brokenDeclarationChainMessages
                        .containsKey(message)
                } == true
        } || generatedUntracked.entries.any {
            (message, generation) ->
            generation == currentSessionGeneration &&
                brokenDeclarationChainMessages
                    .containsKey(message)
        }

    // Caller holds the sender lock.
    private fun recomputeDependentAcked(
        group: DeclarationGroup,
        appliedBackspaces: Int,
        appliedText: String,
        orphan: Boolean = false,
        failedChunk: KeyboardMessage? = null
    ): Boolean {
        val dependentAcked = declarationDependentMessages
            .entries
            .filter { it.value === group }
            .mapNotNull { (message, _) ->
                dependentAckedOrders[message]
                    ?.let { message to it }
            }
            .sortedBy { it.second }
        if (dependentAcked.isEmpty() ||
            dependentAcked.last().second !=
                ackedMessageOrder ||
            dependentAcked.last().first.resultingText !=
                ackedBaseline
        ) {
            return false
        }
        // Chunks already landed in full are PC state the applied part landed
        // on; only the failed chunk's remainder is missing.
        val declBase = group.landedMessages
            .lastOrNull { it !== failedChunk }
            ?.resultingText ?: group.baseText
        var landing = KeyboardDiff.dropLastEditUnits(
            declBase, appliedBackspaces
        ) + appliedText
        dependentAcked.forEach { (message, order) ->
            landing = applyCumulativeEffect(
                landing,
                CumulativeEffect(
                    MessageKey(
                        currentSessionGeneration,
                        order.epoch, order.seq
                    ),
                    message,
                    group.baseText,
                    message.resultingText
                )
            )
            declarationDependentMessages.remove(message)
            dependentAckedOrders.remove(message)
            brokenDeclarationChainMessages.remove(message)
        }
        ackedBaseline = landing
        baseline = ackedBaseline
        awaitingResync = true
        needsReclaim = true
        if (orphan) resyncArmed = true
        return true
    }

    // Caller holds the sender lock.
    private fun recomputeChainDependentAcked(
        predecessor: KeyboardMessage?,
        appliedBackspaces: Int,
        appliedText: String,
        orphan: Boolean = false
    ): Boolean {
        if (predecessor == null) return false
        val fragments = chainDependentAcked.entries
            .filter { (_, record) ->
                record.predecessors.any { it === predecessor }
            }
            .sortedBy { it.value.order }
        if (fragments.isEmpty() ||
            fragments.last().value.order !=
                ackedMessageOrder ||
            fragments.last().value.expectedAcked !=
                ackedBaseline
        ) {
            return false
        }
        val base = KeyboardDiff.dropLastEditUnits(
            fragments.first().value.baseText,
            appliedBackspaces
        ) + appliedText
        var landing = base
        fragments.forEach { (message, record) ->
            landing = applyCumulativeEffect(
                landing,
                CumulativeEffect(
                    MessageKey(
                        currentSessionGeneration,
                        record.order.epoch, record.order.seq
                    ),
                    message,
                    record.baseText,
                    message.resultingText
                )
            )
            record.baseText = base
            record.expectedAcked = landing
            record.predecessors.removeAll {
                it === predecessor
            }
            brokenDeclarationChainMessages.remove(message)
        }
        fragments.forEach { (message, record) ->
            if (record.predecessors.isEmpty()) {
                chainDependentAcked.remove(message)
            }
        }
        ackedBaseline = landing
        baseline = ackedBaseline
        awaitingResync = true
        needsReclaim = true
        if (orphan) resyncArmed = true
        return true
    }

    /**
     * A generated-but-untracked Live text message still stands: a Resync tap
     * beside it would diff acked -> box over the same tail the Live chain
     * already carries.
     */
    private fun hasGeneratedLiveText(
        currentText: String
    ): Boolean {
        // A reset capture already owns the unknown chains beside it (the
        // diverged guard blocks the diff, a same-end declaration is the
        // user's superseding declaration).
        if (resetDivergedChainBase != null) return false
        return generatedUntracked.entries.any {
            (message, generation) ->
            generation == currentSessionGeneration &&
                message !is KeyboardMessage.Key &&
                declarationGroupByMessage[message] == null &&
                !composeBaseByIdentity.containsKey(message) &&
                earlyRejections.values.none {
                    it.message === message
                } &&
                settledEarlyPartials.values.none {
                    it.early.message === message ||
                        it.trackedMessage === message
                } &&
                applyCumulativeEffect(
                    ackedBaseline,
                    CumulativeEffect(
                        MessageKey(generation, epoch, 0),
                        message,
                        ackedBaseline,
                        message.resultingText
                    )
                ).let { applied ->
                    applied != ackedBaseline &&
                        currentText.startsWith(applied)
                }
        }
    }

    private fun MutableList<KeyboardMessage>.containsIdentity(
        message: KeyboardMessage
    ): Boolean = any { it === message }

    private fun MutableList<KeyboardMessage>.addIdentity(
        message: KeyboardMessage
    ) {
        if (!containsIdentity(message)) add(message)
    }

    private fun DeclarationGroup.allResolved(): Boolean =
        messages.all { message ->
            landedMessages.containsIdentity(message) ||
                foldedMessages.containsIdentity(message) ||
                failedMessages.containsIdentity(message)
        }

    // Every chunk acked in full once [extra] also acks: only then is the
    // declaration complete enough to supersede the records it marked.
    private fun DeclarationGroup.fullyLandedWith(
        extra: Collection<KeyboardMessage>,
        folded: Boolean = false
    ): Boolean = !folded &&
        failedMessages.isEmpty() &&
        foldedMessages.isEmpty() &&
        messages.all { message ->
            landedMessages.containsIdentity(message) ||
                extra.any { it === message }
        }

    private fun resolveDeclarationGroupIfDone(
        group: DeclarationGroup
    ) {
        if (group.allResolved()) group.resolved = true
    }

    /**
     * An unresolved declaration group with a chunk still pending or
     * generated-untracked: the declaration is in flight toward its box, so a
     * second Resync must not diff acked -> box again.
     */
    private fun hasDeclarationInFlight(): Boolean =
        declarationGroups.any { group ->
            !group.resolved &&
                ackedBaseline != group.boxText &&
                group.messages.any { message ->
                pending.values.any {
                    it.message === message
                } || (generatedUntracked.containsKey(message) &&
                    !group.landedMessages
                        .containsIdentity(message) &&
                    !group.foldedMessages
                        .containsIdentity(message) &&
                    !group.failedMessages
                        .containsIdentity(message) &&
                    earlyRejections.values.none {
                        it.message === message
                    } &&
                    settledEarlyPartials.values.none {
                        it.early.message === message ||
                            it.trackedMessage === message
                    })
            }
        }

    // Caller holds the sender lock.
    private fun resolveDeclarationChunkOutcome(
        message: KeyboardMessage,
        failed: Boolean
    ): DeclarationGroup? {
        resyncMessageIdentities.remove(message)
        val group = declarationGroupByMessage[message]
        if (group == null) {
            resyncSupersededEarlyKeys.remove(message)
            return null
        }
        if (!group.landedMessages.containsIdentity(message)) {
            // Not a full landing: Live fragments chained on the declared box
            // are broken (see [declarationDependentMessages]).
            markBrokenDeclarationChain(group)
            if (failed) {
                if (!group.foldedMessages
                        .containsIdentity(message)
                ) {
                    group.failedMessages.addIdentity(message)
                }
            } else if (!group.failedMessages
                    .containsIdentity(message)
            ) {
                group.foldedMessages.addIdentity(message)
            }
        }
        resolveDeclarationGroupIfDone(group)
        if (group.resolved) {
            group.messages.forEach {
                resyncSupersededEarlyKeys.remove(it)
            }
        }
        return group
    }

    private fun failDeclarationChunk(
        message: KeyboardMessage
    ): DeclarationGroup? =
        resolveDeclarationChunkOutcome(message, failed = true)

    private fun foldDeclarationChunk(
        message: KeyboardMessage
    ): DeclarationGroup? =
        resolveDeclarationChunkOutcome(message, failed = false)

    /**
     * The acked baseline is confirmed PC text, not a box merely declared over
     * an unknown outcome: the recorded cumulative effects rebuild to exactly
     * it.
     */
    private fun ackedBaselineConfirmedLanding(): Boolean =
        rebuildCumulativeLanding() == ackedBaseline ||
            declarationGroups.any {
                it.ackedMarkedKeys.isNotEmpty() &&
                    it.boxText == ackedBaseline
            }

    /** Pending Live / Compose texts (direct keys excluded). */
    private fun pendingTextEntries(): List<Pending> =
        pending.values.filter {
            it.message !is KeyboardMessage.Key
        }

    /**
     * PC text a pending entry lands on: a compose insert's resulting text is
     * the compose text alone, so its chain end is its recorded base plus that
     * fragment.
     */
    private fun pendingChainEnd(entry: Pending): String =
        entry.message
            ?.let { composeBaseByIdentity[it] }
            ?.plus(entry.resultingText)
            ?: entry.resultingText

    /**
     * An independent Compose chain whose outcome is still unknown: a compose
     * insert pending, generated but not yet tracked, or retained as an
     * orphan.
     */
    private fun hasIndependentComposeChain(): Boolean =
        pending.values.any { entry ->
            entry.message?.let {
                composeBaseByIdentity.containsKey(it)
            } == true
        } || orphanPending.values.any { entry ->
            entry.message?.let {
                composeBaseByIdentity.containsKey(it)
            } == true
        } || generatedUntracked.keys.any {
            composeBaseByIdentity.containsKey(it)
        }

    /**
     * An independent Compose chain still unknown whose landing is not the
     * acked baseline: a pending, orphan, or generated-untracked compose
     * insert whose chain end (recorded base plus resulting text) differs from
     * the.
     */
    private fun hasComposeChainLandingElsewhere(): Boolean =
        (pending.values + orphanPending.values).any { entry ->
            entry.message
                ?.let { composeBaseByIdentity[it] }
                ?.plus(entry.resultingText)
                ?.let { it != ackedBaseline } == true
        } || generatedUntracked.keys.any { message ->
            composeBaseByIdentity[message]
                ?.plus(message.resultingText)
                ?.let { it != ackedBaseline } == true
        }

    /**
     * A declaration group just resolved (every chunk landed, folded, failed,
     * or rejected) exactly on the box, with no outcome still unknown: the
     * session is clean.
     */
    private fun clearAwaitingIfDeclarationResolvedExact(
        group: DeclarationGroup?,
        currentText: String? = null
    ) {
        if (group == null || !group.resolved) return
        if (baseline != ackedBaseline ||
            (currentText != null &&
                currentText != ackedBaseline) ||
            (ackedBaseline != group.boxText &&
                currentText != ackedBaseline)
        ) {
            return
        }
        if (hasUnknownOutcome() ||
            hasAckedMarkedIncompleteGroup() ||
            hasPendingMarkedReveal() ||
            hasUnsettledKeys() ||
            divergedResetBlocksDiff()
        ) {
            return
        }
        awaitingResync = false
        resyncArmed = false
        // The exact landing discharges a moved-box debt only when no Live /
        // Compose text is still pending toward some other text (or the
        // pending chain already ends on this exact box): erasing it beside a
        // pending text.
        val pendingText = pendingTextEntries()
        if (pendingText.isEmpty() ||
            pendingChainEnd(pendingText.last()) == ackedBaseline
        ) {
            movedBoxDebtText = null
        }
    }

    /**
     * A full text rejection is known to have landed nothing, so once its
     * outcome is applied the baseline is the acked baseline exactly.
     */
    private fun settleFullRejectionExact(
        message: KeyboardMessage?,
        currentText: String?,
        earlyTrack: Boolean,
        order: Order? = null
    ) {
        if (message == null ||
            message is KeyboardMessage.Key
        ) {
            return
        }
        // Retain a reported box ahead of / away from the acked text as the
        // moved-box debt before the unknown-outcome guards below return: a
        // declaration still in flight toward some other box (or toward this
        // very box.
        if (currentText != null &&
            currentText != ackedBaseline
        ) {
            movedBoxDebtText = currentText
        }
        if (pendingTextEntries().isNotEmpty() ||
            generatedUntracked.keys.any {
                it is KeyboardMessage.Edit &&
                    earlyRejections.values.none { early ->
                        early.message === it
                    }
            } ||
            hasUntrackedAck() ||
            hasUnknownOrphanText() ||
            divergedResetBlocksDiff()
        ) {
            return
        }
        baseline = ackedBaseline
        if (generatedUntracked.keys.any {
                it is KeyboardMessage.Insert
            }
        ) {
            movedBoxDebtText = currentText
                ?: movedBoxDebtText ?: ackedBaseline
            awaitingResync = true
            return
        }
        if (currentText != null &&
            currentText != ackedBaseline
        ) {
            awaitingResync = true
            return
        }
        val declarationExact = order != null &&
            ackedMessageOrder > order &&
            declarationGroups.any {
                it.resolved && it.boxText == ackedBaseline
            }
        val boxExact = currentText == ackedBaseline ||
            (currentText == null &&
                (declarationExact ||
                    (earlyTrack &&
                        message is KeyboardMessage.Insert)) &&
                (movedBoxDebtText == null ||
                    movedBoxDebtText == ackedBaseline))
        if (boxExact &&
            !hasUnsettledKeys() &&
            !hasEarlyOwedKeyRemainder() &&
            !hasUnresolvedEarlyPartial() &&
            !hasEarlyFullTextRejection() &&
            !hasAckedMarkedIncompleteGroup() &&
            !hasPendingMarkedReveal()
        ) {
            awaitingResync = false
            resyncArmed = false
            movedBoxDebtText = null
        }
    }

    /**
     * A marked ack arrived and its declaration is still incomplete: the
     * queued chunks will duplicate the marked remainder.
     */
    private fun hasAckedMarkedIncompleteGroup(): Boolean =
        declarationGroups.any {
            !it.resolved && it.ackedMarkedKeys.isNotEmpty()
        }

    /**
     * A marked ack arrived and its full effect has not revealed yet (the late
     * track is still to come), whatever the declaration itself has since
     * done: the PC text is ahead of the acked baseline.
     */
    private fun hasPendingMarkedReveal(): Boolean {
        val ackedMarked = declarationGroups
            .flatMap { it.ackedMarkedKeys }.toSet()
        if (ackedMarked.isEmpty()) return false
        return settledEarlyPartials.entries.any {
            (key, settled) ->
                key in ackedMarked && !settled.consumed &&
                    settled.ackReceived &&
                    settled.trackedMessage == null
        } || earlyRejections.entries.any {
            (key, early) ->
                key in ackedMarked && early.ackReceived
        }
    }

    // Caller holds the sender lock.
    private fun markDeclarationAck(
        key: Pair<Long, Long>
    ): Boolean {
        var marked = false
        for (group in declarationGroups) {
            if (!group.resolved &&
                (key in group.markedSettledKeys ||
                    key in group.markedEarlyKeys)
            ) {
                group.ackedMarkedKeys.add(key)
                marked = true
            }
        }
        if (marked) awaitingResync = true
        return marked
    }

    // Caller holds the sender lock.
    private fun applyCumulativeEffect(
        text: String,
        effect: CumulativeEffect
    ): String = when (val message = effect.message) {
        is KeyboardMessage.Edit ->
            KeyboardDiff.dropLastEditUnits(
                text, message.payload.backspaces
            ) + message.payload.text
        is KeyboardMessage.Insert -> text + message.payload.text
        is KeyboardMessage.Key -> text
        null -> {
            val diff = KeyboardDiff.diff(
                effect.baseAckedText, effect.resultingText
            )
            KeyboardDiff.dropLastEditUnits(
                text, diff.backspaces
            ) + diff.text
        }
    }

    // Caller holds the sender lock.
    private fun rebuildCumulativeLanding(): String? {
        val origin = cumulativeOrigin ?: return null
        if (cumulativeEffects.isEmpty()) return null
        return rebuildLanding(origin, cumulativeEffects)
    }

    // Caller holds the sender lock. One origin + effect set rebuilt in wire
    // order, as above.
    private fun rebuildLanding(
        origin: String,
        effects: List<CumulativeEffect>
    ): String {
        var text = origin
        for (effect in effects.sortedWith(
            compareBy(
                { it.key.sessionGeneration }, { it.key.seq }
            )
        )) {
            text = applyCumulativeEffect(text, effect)
        }
        return text
    }

    // Caller holds the sender lock. Record one confirmed effect once per
    // (generation, seq), however often its ack / late track / rejection is
    // duplicated: re-applying it would duplicate the insert.
    private fun recordCumulativeEffect(effect: CumulativeEffect) {
        val existing = cumulativeEffects.indexOfFirst {
            it.key.sessionGeneration ==
                effect.key.sessionGeneration &&
                it.key.seq == effect.key.seq
        }
        if (existing < 0) {
            cumulativeEffects.add(effect)
        } else if (cumulativeEffects[existing].partial &&
            !effect.partial
        ) {
            cumulativeEffects[existing] = effect
        }
    }

    // Caller holds the sender lock.
    private fun cumulativeContextCurrent(): Boolean {
        val recordedLanding = rebuildCumulativeLanding()
            ?: return false
        return recordedLanding == ackedBaseline ||
            (ackedBaseline == resetDivergedDeclaredBox &&
                recordedLanding == resetDivergedChainBase)
    }

    // Caller holds the sender lock. The recorded partial effect of one
    // settled partial is in the live set.
    private fun hasRecordedPartial(
        key: Pair<Long, Long>
    ): Boolean = cumulativeEffects.any {
        it.partial && it.key.sessionGeneration == key.first &&
            it.key.seq == key.second
    }

    // Caller holds the sender lock.
    private fun mergeCumulativeEffects(
        effects: Iterable<CumulativeEffect>
    ): List<CumulativeEffect> {
        val merged = mutableListOf<CumulativeEffect>()
        for (effect in effects) {
            val existing = merged.indexOfFirst {
                it.key.sessionGeneration ==
                    effect.key.sessionGeneration &&
                    it.key.seq == effect.key.seq
            }
            if (existing < 0) {
                merged.add(effect)
            } else if (merged[existing].partial &&
                !effect.partial
            ) {
                merged[existing] = effect
            }
        }
        return merged
    }

    // Caller holds the sender lock. The applied-part effect one settled
    // record contributes to a shared cumulative context, a full rejection's
    // empty applied part included.
    private fun settledPartialEffect(
        key: Pair<Long, Long>,
        early: EarlyRejection,
        origin: String
    ): CumulativeEffect = CumulativeEffect(
        MessageKey(key.first, early.epochAtReceipt, key.second),
        KeyboardMessage.Edit(
            EditPayload(
                early.appliedBackspaces, early.appliedText
            ),
            early.appliedText
        ),
        origin,
        early.appliedText,
        partial = true,
        chainId = early.message?.takeUnless {
            early.identityAmbiguous
        }?.let { textChainByIdentity[it] }
    )

    // Caller holds the sender lock.
    private fun snapshotSettledPartials() {
        val origin = cumulativeOrigin ?: return
        if (cumulativeEffects.isEmpty() ||
            settledEarlyPartials.isEmpty()
        ) {
            return
        }
        val landing = rebuildLanding(origin, cumulativeEffects)
        for ((key, settled) in settledEarlyPartials) {
            if (!settled.consumed && hasRecordedPartial(key)) {
                settled.snapshotOrigin = origin
                settled.snapshotEffects = cumulativeEffects.toList()
                settled.snapshotLanding = landing
                settled.snapshotOrder = ackedMessageOrder
            }
        }
    }

    // Caller holds the sender lock.
    private fun settledPartialAckApplicable(
        key: Pair<Long, Long>,
        settled: SettledEarlyPartial
    ): Boolean {
        if (settled.consumed) return false
        if (cumulativeContextCurrent() &&
            hasRecordedPartial(key)
        ) {
            return true
        }
        if (resetDivergedChainBase != null &&
            ackedBaseline == resetDivergedDeclaredBox &&
            (settled.snapshotOrigin ==
                resetDivergedChainBase ||
                settled.snapshotLanding ==
                    resetDivergedChainBase)
        ) {
            return true
        }
        val landing = settled.snapshotLanding
            ?: settled.settledAckedBaseline
        return ackedBaseline == landing &&
            ackedMessageOrder <= settled.snapshotOrder
    }

    // Caller holds the sender lock.
    private fun reseedSettledPartial(
        key: Pair<Long, Long>,
        settled: SettledEarlyPartial
    ) {
        if (cumulativeContextCurrent() &&
            hasRecordedPartial(key)
        ) {
            return
        }
        val origin = settled.snapshotOrigin ?: return
        if (settled.snapshotEffects.isEmpty()) return
        val captureBase = resetDivergedChainBase
        val declaredBox = resetDivergedDeclaredBox
        val seed = settledSnapshotSeed(
            ackedBaseline, captureBase, declaredBox
        )
        val merged = mergeCumulativeEffects(
            (seed?.effects ?: emptyList()) +
                settled.snapshotEffects +
                settledPartialEffect(key, settled.early, origin)
        )
        val origins = listOfNotNull(
            seed?.origin, origin, ackedBaseline, captureBase
        ).distinct()
        for (candidateOrigin in origins) {
            val landing = rebuildLanding(candidateOrigin, merged)
            if (landing == ackedBaseline ||
                (ackedBaseline == declaredBox &&
                    landing == captureBase)
            ) {
                cumulativeOrigin = candidateOrigin
                cumulativeEffects.clear()
                cumulativeEffects.addAll(merged)
                return
            }
        }
        val landing = rebuildLanding(
            origin, settled.snapshotEffects
        )
        if (landing == ackedBaseline ||
            (ackedBaseline == declaredBox &&
                (landing == captureBase ||
                    origin == captureBase))
        ) {
            cumulativeOrigin = origin
            cumulativeEffects.clear()
            cumulativeEffects.addAll(settled.snapshotEffects)
        }
    }

    // Caller holds the sender lock.
    private fun settledSnapshotDescribes(
        settled: SettledEarlyPartial,
        start: String,
        captureBase: String?,
        declaredBox: String?
    ): Boolean {
        val origin = settled.snapshotOrigin ?: return false
        if (settled.snapshotEffects.isEmpty()) return false
        val landing = settled.snapshotLanding
            ?: rebuildLanding(origin, settled.snapshotEffects)
        return landing == start || landing == captureBase ||
            origin == start ||
            (captureBase != null && origin == captureBase &&
                ackedBaseline == declaredBox)
    }

    private data class SettledSeed(
        val origin: String,
        val effects: List<CumulativeEffect>
    )

    // Caller holds the sender lock.
    private fun settledSnapshotSeed(
        start: String,
        captureBase: String?,
        declaredBox: String?
    ): SettledSeed? {
        val describing = settledEarlyPartials.entries.filter {
            (_, settled) ->
            !settled.consumed &&
                settledSnapshotDescribes(
                    settled, start, captureBase, declaredBox
                )
        }
        if (describing.isEmpty()) return null
        // All describing records seed together, whatever origin each snapshot
        // was taken from (a partial's fold origin beside a full rejection's
        // fallback origin at the landing).
        val merged = mergeCumulativeEffects(
            describing.flatMap { (key, settled) ->
                settled.snapshotEffects +
                    settledPartialEffect(
                        key, settled.early,
                        settled.snapshotOrigin ?: start
                    )
            }
        )
        val sharedLanding = describing
            .map { it.value.snapshotLanding }
            .distinct()
            .singleOrNull()
        val targets = listOfNotNull(
            start, captureBase, sharedLanding
        ).toSet()
        val origins = (describing.mapNotNull {
            it.value.snapshotOrigin
        } + listOfNotNull(start, captureBase)).distinct()
        for (origin in origins) {
            if (rebuildLanding(origin, merged) in targets) {
                return SettledSeed(origin, merged)
            }
        }
        // No merged context rebuilds to a described text: the snapshots are
        // alternative contexts, not one cumulative landing, so seed only the
        // records sharing the first snapshot's origin, as before.
        val firstOrigin = describing.first().value.snapshotOrigin
            ?: return null
        return SettledSeed(
            firstOrigin,
            mergeCumulativeEffects(
                describing.filter {
                    it.value.snapshotOrigin == firstOrigin
                }.flatMap { it.value.snapshotEffects }
            )
        )
    }

    // Caller holds the sender lock.
    private fun supersedeSettledPartialsForResync(
        start: String,
        captureBase: String?,
        declaredBox: String?,
        excludeKeys: Set<Pair<Long, Long>>
    ): Set<Pair<Long, Long>> {
        val superseded = settledEarlyPartials.entries
            .filter { (key, settled) ->
                key !in excludeKeys && !settled.consumed &&
                    (hasRecordedPartial(key) ||
                        settled.snapshotLanding ==
                            ackedBaseline ||
                        settledSnapshotDescribes(
                            settled, start, captureBase,
                            declaredBox
                        ))
            }
            .map { it.key }
        superseded.forEach { settledEarlyPartials.remove(it) }
        staleMarkedAckKeys.addAll(superseded)
        return superseded.toSet()
    }

    private fun isResyncMessage(
        message: KeyboardMessage?
    ): Boolean =
        message != null &&
            resyncMessageIdentities.containsKey(message)

    // Caller holds the sender lock.
    private fun supersedeMarkedEarlyRejections(
        messages: Collection<KeyboardMessage?>
    ) {
        for (message in messages) {
            if (message == null) continue
            val keys = resyncSupersededEarlyKeys.remove(message)
                ?: continue
            for (key in keys) {
                staleMarkedAckKeys.add(key)
                val early = earlyRejections.remove(key)
                    ?: continue
                resolvedKeys.add(
                    MessageKey(
                        key.first, early.epochAtReceipt,
                        key.second
                    )
                )
                val identity = early.message?.takeUnless {
                    early.identityAmbiguous
                }
                if (identity != null &&
                    generatedUntracked.containsKey(identity)
                ) {
                    val identityGeneration =
                        generatedUntracked.remove(identity)
                    generatedOrder.remove(identity)
                    if (identityGeneration != null &&
                        !hasGeneratedUntracked(identityGeneration)
                    ) {
                        untrackedAckSeqsBySession
                            .remove(identityGeneration)
                    }
                }
            }
        }
    }

    // Caller holds the sender lock.
    private fun supersedeDeclarationMarked(
        group: DeclarationGroup,
        excludeKeys: Set<Pair<Long, Long>> = emptySet()
    ) {
        for (key in group.markedSettledKeys) {
            if (key in excludeKeys) continue
            settledEarlyPartials.remove(key)
            staleMarkedAckKeys.add(key)
        }
        staleMarkedAckKeys.addAll(
            group.markedEarlyKeys - excludeKeys
        )
        supersedeMarkedEarlyRejections(group.messages)
    }

    // Caller holds the sender lock.
    private fun hasOtherUnknownTextOutcome(
        message: KeyboardMessage?,
        siblingOnly: Boolean
    ): Boolean {
        val chainId = message?.let { textChainByIdentity[it] }
        fun counts(other: KeyboardMessage?): Boolean {
            if (other is KeyboardMessage.Key) return false
            if (other != null && other === message) return false
            if (!siblingOnly) return true
            val otherChain = other?.let { textChainByIdentity[it] }
            return chainId == null || otherChain == null ||
                otherChain != chainId
        }
        return pending.values.any { counts(it.message) } ||
            orphanPending.values.any { counts(it.message) } ||
            generatedUntracked.keys.any { counts(it) } ||
            earlyRejections.values.any {
                it.message !== message &&
                    (it.appliedBackspaces > 0 ||
                        it.appliedText.isNotEmpty())
            }
    }

    /**
     * Fold a partial rejection's applied part into the acked baseline and
     * return the landing.
     */
    private fun foldPartialApplied(
        generation: Long,
        seq: Long,
        effectEpoch: Long,
        appliedBackspaces: Int,
        appliedText: String,
        foldBase: String,
        message: KeyboardMessage?
    ): Pair<String, String> {
        val captureBase = resetDivergedChainBase
        val declaredBox = resetDivergedDeclaredBox
        val recordedCurrent = cumulativeContextCurrent()
        val siblingUnknown =
            hasOtherUnknownTextOutcome(message, siblingOnly = false)
        // A Resync partial fold is never a completed declaration: part of the
        // diff did not land, so it supersedes nothing, however the group
        // resolves.
        val declarationGroup = message?.let {
            declarationGroupByMessage[it]
        }
        if (message != null) {
            resyncMessageIdentities.remove(message)
            if (declarationGroup != null) {
                // A partly folded declaration chunk breaks the Live fragments
                // chained on its box exactly as a full failure does.
                markBrokenDeclarationChain(declarationGroup)
                declarationGroup.foldedMessages
                    .addIdentity(message)
                resolveDeclarationGroupIfDone(declarationGroup)
            }
            if (declarationGroup == null ||
                declarationGroup.resolved
            ) {
                // No declaration, or a declaration that resolved without
                // every chunk acking (a chunk folded or failed): the marked
                // records stay ordinary / settled, never superseded or stale.
                declarationGroup?.messages?.forEach {
                    resyncSupersededEarlyKeys.remove(it)
                }
                resyncSupersededEarlyKeys.remove(message)
            }
        }
        if (!recordedCurrent && captureBase == null &&
            !siblingUnknown
        ) {
            // The acked baseline is the state the applied part landed on only
            // when a message before this one in the same epoch confirmed it
            // and no later declaration moved it: a declared box standing as
            // acked is not PC.
            val ackedConfirmedBeforePartial =
                ackedMessageOrder.epoch == effectEpoch &&
                    ackedMessageOrder.seq in 1 until seq &&
                    (declaredEpoch == null ||
                        declaredEpoch!! <= effectEpoch)
            val base = if (ackedConfirmedBeforePartial &&
                ackedBaseline != declaredBox &&
                !hasOtherUnknownTextOutcome(
                    message, siblingOnly = false
                ) && !hasUntrackedAck()
            ) {
                ackedBaseline
            } else {
                foldBase
            }
            run {
                // A settled snapshot describing this fold's base seeds beside
                // the applied part, even with no sibling unknown: folding
                // ordinary here cleared the snapshot's context and the
                // settled ack went stale over this.
                val seed = settledSnapshotSeed(
                    base, captureBase, declaredBox
                )
                if (seed != null) {
                    cumulativeOrigin = seed.origin
                    cumulativeEffects.clear()
                    cumulativeEffects.addAll(seed.effects)
                    recordCumulativeEffect(
                        CumulativeEffect(
                            MessageKey(
                                generation, effectEpoch, seq
                            ),
                            KeyboardMessage.Edit(
                                EditPayload(
                                    appliedBackspaces,
                                    appliedText
                                ),
                                appliedText
                            ),
                            seed.origin,
                            appliedText,
                            partial = true,
                            chainId = message?.let {
                                textChainByIdentity[it]
                            }
                        )
                    )
                    val landing = rebuildCumulativeLanding()
                        ?: (KeyboardDiff.dropLastEditUnits(
                            base, appliedBackspaces
                        ) + appliedText)
                    return landing to seed.origin
                }
            }
            return (KeyboardDiff.dropLastEditUnits(
                base, appliedBackspaces
            ) + appliedText) to base
        }
        if (!recordedCurrent) {
            // Origin is the PC text before every sibling effect: the
            // capture's chain base while no landing is confirmed into it,
            // else the standing acked text (the confirmed landing.
            snapshotSettledPartials()
            val start = when {
                captureBase != null &&
                    !resetLandingConfirmed -> captureBase
                ackedBaseline != declaredBox -> ackedBaseline
                captureBase != null -> captureBase
                else -> foldBase
            }
            val seed = settledSnapshotSeed(
                start, captureBase, declaredBox
            )
            cumulativeOrigin = seed?.origin ?: start
            cumulativeEffects.clear()
            if (seed != null) {
                cumulativeEffects.addAll(seed.effects)
            }
        }
        recordCumulativeEffect(
            CumulativeEffect(
                MessageKey(generation, effectEpoch, seq),
                KeyboardMessage.Edit(
                    EditPayload(appliedBackspaces, appliedText),
                    appliedText
                ),
                cumulativeOrigin ?: foldBase,
                appliedText,
                partial = true,
                chainId = message?.let {
                    textChainByIdentity[it]
                }
            )
        )
        val landing = rebuildCumulativeLanding()
            ?: (KeyboardDiff.dropLastEditUnits(
                foldBase, appliedBackspaces
            ) + appliedText)
        if (captureBase != null) {
            resetDivergedChainBase = landing
            resetDivergedDeclaredBox = landing
            resetLandingConfirmed = true
        }
        return landing to (cumulativeOrigin ?: foldBase)
    }

    /** Epoch to tag a batch enqueued now with (see [trackSent]). */
    @Synchronized
    fun currentEpoch(): Long = epoch

    @Synchronized
    fun clearReclaim() {
        needsReclaim = false
    }

    // Owed direct keys

    // Caller holds the sender lock.
    private fun drainOwedLocked(): List<KeyboardMessage> {
        val due = owedKeys.filter {
            it.surfacedSessionGeneration != currentSessionGeneration
        }
        return due.map { owed ->
            owed.surfacedSessionGeneration = currentSessionGeneration
            owed.lastSurfacingId = ++nextSurfacingId
            owed.message.copy(
                owedTag = OwedKeyTag(owed.id, owed.lastSurfacingId!!)
            ).also { owed.lastCopy = it }
        }
    }

    /** Owed keys not yet surfaced for this session (screen opened). */
    @Synchronized
    fun drainOwedKeys(): List<KeyboardMessage> =
        registerGenerated(drainOwedLocked())

    /** Unsurface owed keys (surfaced while the screen was closed). */
    @Synchronized
    fun deferOwedKeys() {
        owedKeys.forEach {
            if (it.surfacedSessionGeneration == currentSessionGeneration) {
                it.surfacedSessionGeneration = null
                // The copy handed out for the closed screen is discarded;
                // invalidate its tag so it can never claim the debt if it is
                // queued after all.
                it.lastSurfacingId = null
                unregisterGenerated(
                    it.lastCopy, currentSessionGeneration
                )
                it.lastCopy = null
            }
        }
    }

    private fun addOwed(message: KeyboardMessage.Key): List<KeyboardMessage> {
        // A debt exists from this moment, however it surfaced (rejection,
        // folded early rejection at a late track, superseded partial key):
        // the session is awaiting until the keys go out and ack.
        awaitingResync = true
        val owed = OwedKey(
            id = ++nextOwedId,
            message = message.copy(owedTag = null),
            surfacedSessionGeneration = currentSessionGeneration,
            lastSurfacingId = ++nextSurfacingId
        )
        owedKeys.add(owed)
        return listOf(
            owed.message.copy(
                owedTag = OwedKeyTag(owed.id, owed.lastSurfacingId!!)
            ).also { owed.lastCopy = it }
        )
    }

    /** Consumer send-moment revalidation of one queued message. */
    @Synchronized
    fun claimOwedForSend(message: KeyboardMessage): Boolean {
        val tag = (message as? KeyboardMessage.Key)?.owedTag
        if (tag == null) {
            // Fresh message at the send moment: register it as generated-
            // untracked even if it bypassed the sender's generation points
            // (direct-key accumulator), so its ack racing trackSent is
            // recognised as landed text.
            registerGeneratedIdentity(message)
            return true
        }
        val owed = owedKeys.firstOrNull { it.id == tag.debtId }
        if (owed == null) {
            // Debt already discharged by a tracked copy; this copy will never
            // track.
            unregisterGenerated(message, currentSessionGeneration)
            return false
        }
        if (owed.lastSurfacingId != tag.surfacingId) {
            unregisterGenerated(message, currentSessionGeneration)
            return false // superseded or deferred surfacing
        }
        if (owed.claimedSurfacingId != null) {
            // Another copy is in flight. Unsurface the debt so a later drain
            // resurfaces it if that copy's send fails instead of discharging
            // it; if it does discharge, the debt is gone and nothing
            // resurfaces.
            owed.surfacedSessionGeneration = null
            unregisterGenerated(message, currentSessionGeneration)
            return false
        }
        owed.claimedSurfacingId = tag.surfacingId
        registerGeneratedIdentity(message)
        return true
    }

    /**
     * A surfaced copy could not be sent after all: release it so the next
     * drain (flush / Resync / reconnect) surfaces a fresh copy that can claim
     * the debt.
     */
    @Synchronized
    fun releaseOwedClaim(message: KeyboardMessage) {
        val tag = (message as? KeyboardMessage.Key)?.owedTag ?: return
        // This copy will never track, whatever the debt state.
        unregisterGenerated(message, currentSessionGeneration)
        val owed = owedKeys.firstOrNull { it.id == tag.debtId } ?: return
        if (owed.claimedSurfacingId == tag.surfacingId) {
            owed.claimedSurfacingId = null
        }
        if (owed.lastSurfacingId == tag.surfacingId) {
            owed.surfacedSessionGeneration = null
            owed.lastSurfacingId = null
            if (owed.lastCopy === message) owed.lastCopy = null
        }
    }

    /**
     * Consumer send-moment revalidation, called immediately before [message]
     * goes on the wire.
     */
    @Synchronized
    fun owedCopiesBeforeSend(
        message: KeyboardMessage
    ): List<KeyboardMessage>? {
        val ownDebtId =
            (message as? KeyboardMessage.Key)?.owedTag?.debtId
        val declarationGroup = declarationGroupByMessage[message]
        if (message !is KeyboardMessage.Key &&
            (brokenDeclarationChainMessages
                .containsKey(message) ||
                hasEarlyOwedKeyRemainder() ||
                hasEarlyFullTextRejection() ||
                divergedResetBlocksDiff() ||
                (declarationGroup != null &&
                    !declarationGroup.resolved &&
                    (declarationGroup.ackedMarkedKeys
                        .isNotEmpty() ||
                        hasUntrackedAck())))
        ) {
            return null
        }
        val due = owedKeys.filter {
            it.id != ownDebtId && it.claimedSurfacingId == null
        }
        if (due.isEmpty()) return emptyList()
        awaitingResync = true
        return registerGenerated(due.map { owed ->
            owed.surfacedSessionGeneration =
                currentSessionGeneration
            owed.lastSurfacingId = ++nextSurfacingId
            owed.message.copy(
                owedTag = OwedKeyTag(owed.id, owed.lastSurfacingId!!)
            ).also { owed.lastCopy = it }
        })
    }

    /**
     * A direct key was sent and its outcome is still unknown (orphan watch
     * across a boundary).
     */
    private fun hasUnknownOrphanKey(): Boolean =
        orphanPending.values.any { it.message is KeyboardMessage.Key }

    /**
     * Direct keys not settled on the PC: still owed and unsent ([owedKeys]),
     * or sent with an unknown outcome ([hasUnknownOrphanKey]).
     */
    private fun hasUnsettledKeys(): Boolean =
        owedKeys.isNotEmpty() || hasUnknownOrphanKey()

    /**
     * A text edit/insert was sent and its outcome is still unknown (orphan
     * watch across a boundary), and no declared epoch has superseded it.
     */
    private fun hasUnknownOrphanText(): Boolean =
        orphanPending.values.any {
            it.message !is KeyboardMessage.Key &&
                (declaredEpoch == null || it.epoch >= declaredEpoch!!)
        }

    /**
     * An orphan text edit standing beside a recorded cumulative landing its
     * own effect is not part of: a newer ack (declaration, chunk, Compose,
     * Live) already landed beside it.
     */
    private fun hasOrphanBesideRecordedLanding(): Boolean =
        cumulativeContextCurrent() &&
            orphanPending.entries.any { (key, entry) ->
                entry.message !is KeyboardMessage.Key &&
                    (entry.message?.let { message ->
                        composeBaseByIdentity[message]
                    }?.plus(entry.resultingText)
                        ?: entry.resultingText) ==
                        ackedBaseline &&
                    cumulativeEffects.none { effect ->
                        effect.key.sessionGeneration == key.first &&
                            effect.key.seq == key.second
                    }
            }

    /**
     * A same-chain predecessor orphan a Live fragment already acked beside
     * (see [chainDependentAcked]): the fragment landing assumes the
     * predecessor landed.
     */
    private fun hasChainDependentOrphan(): Boolean =
        chainDependentAcked.values.any { record ->
            record.predecessors.any { predecessor ->
                orphanPending.values.any { entry ->
                    entry.message === predecessor
                }
            }
        }

    /**
     * The newest orphan text entry, in message order: the end of the unknown
     * text chain.
     */
    private fun latestOrphanTextEntry():
        Map.Entry<Pair<Long, Long>, Pending>? =
        orphanPending.entries
            .filter { it.value.message !is KeyboardMessage.Key }
            .maxByOrNull { Order(it.value.epoch, it.key.second) }

    /**
     * An early rejection that partly applied (text, backspaces or direct keys
     * landed) raced ahead of [trackSent]: the remainder is owed / not sent,
     * but its exact size needs the message.
     */
    private fun hasUnresolvedEarlyPartial(): Boolean =
        earlyRejections.values.any {
            it.appliedKeys > 0 || it.appliedBackspaces > 0 ||
                it.appliedText.isNotEmpty()
        }

    /**
     * An outcome arrived for a message [trackSent] has not recorded yet: an
     * ack whose landed text the sender does not know, or a partly-applied
     * early rejection whose remainder it does not know.
     */
    private fun hasUntrackedOutcome(): Boolean =
        hasUntrackedAck() || hasUnresolvedEarlyPartial()

    /** An ack landed text the sender has not tracked yet. */
    private fun hasUntrackedAck(): Boolean =
        untrackedAckSeqsBySession.values.any { it.isNotEmpty() }

    /**
     * An early partial rejection with keys applied: direct keys are still
     * owed, but the remainder count needs the message only the late track
     * brings.
     */
    private fun hasEarlyPartialKeys(): Boolean =
        earlyRejections.values.any { it.appliedKeys > 0 }

    /** An early partial rejection with text/backspaces applied. */
    private fun hasEarlyPartialText(): Boolean =
        earlyRejections.values.any {
            it.appliedBackspaces > 0 || it.appliedText.isNotEmpty()
        }

    /**
     * This early rejection is a direct-key rejection: keys partly applied, a
     * captured direct-key identity, or a full rejection with no captured
     * identity at all.
     */
    private fun EarlyRejection.isEarlyKey(): Boolean =
        appliedKeys > 0 || message is KeyboardMessage.Key ||
            (message == null && appliedBackspaces == 0 &&
                appliedText.isEmpty() && appliedKeys == 0)

    /**
     * This early rejection may still owe direct keys, sized only at the late
     * track: exactly the early-key classification above.
     */
    private fun EarlyRejection.mayOweKeys(): Boolean =
        isEarlyKey()

    /**
     * Direct keys owed by an early full/partial rejection but not yet
     * surfaced, because only the late track can size the remainder.
     */
    private fun hasEarlyOwedKeyRemainder(): Boolean =
        earlyRejections.values.any { it.mayOweKeys() }

    /**
     * An early full text rejection whose remainder only the late track can
     * size (see [EarlyRejection.blocksDiffUntilTrack]): a diff generated or
     * sent before that track is a fragment from the rejected message's.
     */
    private fun hasEarlyFullTextRejection(): Boolean =
        earlyRejections.values.any { it.blocksDiffUntilTrack }

    /**
     * A message generated in an older session generation whose outcome is
     * still unknown: generated but not yet tracked across a
     * disconnect/reconnect boundary, or an early rejection that may still owe
     * keys.
     */
    private fun hasGeneratedUnknownAcrossBoundary(): Boolean =
        hasEarlyOwedKeyRemainder() ||
            generatedUntracked.entries.any { (message, generation) ->
                generation != currentSessionGeneration &&
                    !(message is KeyboardMessage.Key &&
                        message.owedTag != null) &&
                    !supersededOldGeneration(generation) &&
                    earlyRejections.values.none { early ->
                        early.message === message &&
                            !early.mayOweKeys() &&
                            early.appliedBackspaces == 0 &&
                            early.appliedText.isEmpty()
                    }
            }

    /**
     * A message outcome the sender does not know yet, in any of its forms:
     * generated but not tracked, an untracked ack, tracked pending.
     */
    private fun hasUnknownOutcome(): Boolean =
        generatedUntracked.keys.any {
            !(it is KeyboardMessage.Key && it.owedTag != null)
        } || hasUntrackedAck() ||
            pending.values.any {
                !(it.message is KeyboardMessage.Key &&
                    it.message.owedTag != null)
            } || latestOrphanTextEntry() != null ||
            hasUnknownOrphanKey() ||
            hasUnresolvedEarlyPartial() ||
            hasEarlyOwedKeyRemainder() ||
            hasEarlyFullTextRejection()

    /**
     * A settled early rejection whose same-seq ack may still reveal its full
     * effect over the standing acked baseline (or over the capture base under
     * its declaration): an unknown outcome for a reset declaration.
     */
    private fun applicableSettledUnknownKeys():
        Set<Pair<Long, Long>> =
        settledEarlyPartials.entries
            .filter { (key, settled) ->
                !settled.trackedRejection &&
                    settledPartialAckApplicable(key, settled) &&
                    settledRemainderUnknown(settled)
            }
            .map { it.key }
            .toSet()

    // Caller holds the sender lock.
    private fun settledRemainderUnknown(
        settled: SettledEarlyPartial
    ): Boolean {
        val exact = settled.trackedMessage
            ?: settled.early.message?.takeUnless {
                settled.early.identityAmbiguous
            }
            ?: return true
        val early = settled.early
        return when (exact) {
            is KeyboardMessage.Edit ->
                exact.payload.backspaces >
                    early.appliedBackspaces ||
                    exact.payload.text != early.appliedText
            is KeyboardMessage.Insert ->
                exact.payload.text != early.appliedText
            is KeyboardMessage.Key -> false
        }
    }

    /**
     * Settled records a reset counted as its unknown outcome and armed the
     * guard over, by key.
     */
    private val resetGuardSettledKeys =
        mutableSetOf<Pair<Long, Long>>()

    private fun hasResetGuardSettledOutcome(): Boolean {
        resetGuardSettledKeys.removeAll { key ->
            settledEarlyPartials[key]?.consumed != false
        }
        return resetGuardSettledKeys.any { key ->
            settledEarlyPartials[key]?.let { settled ->
                settledPartialAckApplicable(key, settled)
            } == true
        }
    }

    /**
     * The diverged-reset guard: flag armed at a changed-box reset and an
     * outcome still unknown.
     */
    private fun divergedResetBlocksDiff(): Boolean =
        resetDivergedUnknownOutcome &&
            (hasUnknownOutcome() ||
                hasResetGuardSettledOutcome())

    // Caller holds the sender lock.
    private fun clearResetCapture() {
        // A settled partial's snapshot keeps the landing these effects
        // describe for its same-seq ack.
        snapshotSettledPartials()
        resetDivergedChainBase = null
        resetDivergedDeclaredBox = null
        resetLandingConfirmed = false
        cumulativeEffects.clear()
        cumulativeOrigin = null
    }

    private fun clearResetDivergedIfResolved() {
        // Also drops the safe-reset fold capture (chain base held without the
        // flag armed) once nothing is unknown, so a later declaration cannot
        // fold from a stale chain base.
        if (!hasUnknownOutcome() &&
            !(resetDivergedUnknownOutcome &&
                hasResetGuardSettledOutcome() &&
                // The guard holds only while the reset declaration still
                // stands as the acked baseline: once a revert / fold / reveal
                // moved the acked text off the declared box onto real PC
                // state.
                ackedBaseline == resetDivergedDeclaredBox)
        ) {
            resetDivergedUnknownOutcome = false
            resetGuardSettledKeys.clear()
            clearResetCapture()
        }
    }

    /**
     * An unknown outcome other than the early rejection at ([generation],
     * [seq]) itself: any generated-untracked message other than the exact
     * identity captured in that record (counting identities instead would
     * treat.
     */
    private fun hasUnknownOutcomeExceptEarly(
        generation: Long,
        seq: Long
    ): Boolean =
        generatedUntracked.keys.any {
            !(it is KeyboardMessage.Key && it.owedTag != null) &&
                it !== earlyRejections[generation to seq]?.message
        } || hasUntrackedAck() ||
            pending.values.any {
                !(it.message is KeyboardMessage.Key &&
                    it.message.owedTag != null)
            } || latestOrphanTextEntry() != null ||
            hasUnknownOrphanKey() ||
            earlyRejections.entries.any {
                it.key != (generation to seq) &&
                    (it.value.appliedKeys > 0 ||
                        it.value.appliedBackspaces > 0 ||
                        it.value.appliedText.isNotEmpty() ||
                        it.value.mayOweKeys() ||
                        it.value.blocksDiffUntilTrack)
            } ||
            // An applicable settled record beside this rejection is another
            // unknown outcome the guard was armed over at its reset.
            (resetDivergedUnknownOutcome &&
                hasResetGuardSettledOutcome() &&
                ackedBaseline == resetDivergedDeclaredBox)

    /**
     * Nothing of the unknown chain landed (full rejection / send failure): if
     * the acked baseline is still a reset declaration, the real PC text is
     * the captured chain base.
     */
    private fun revertDeclaredBoxToChainBase(): Boolean {
        val chainBase = resetDivergedChainBase ?: return false
        if (ackedBaseline != resetDivergedDeclaredBox) return false
        if (ackedBaselineConfirmedLanding()) return false
        if (!resetDivergedUnknownOutcome && hasUntrackedAck()) {
            return false
        }
        ackedBaseline = chainBase
        baseline = ackedBaseline
        declaredEpoch = null
        return true
    }

    // Caller holds the sender lock. Register messages handed out for sending;
    // [trackSent] (or a send failure, defer, release, or a skipped owed copy)
    // unregisters them.
    private fun assignTextChain(
        messages: List<KeyboardMessage>,
        chainId: Long
    ) {
        for (message in messages) {
            if (message !is KeyboardMessage.Key) {
                textChainByIdentity[message] = chainId
            }
        }
    }

    private fun registerGenerated(
        messages: List<KeyboardMessage>
    ): List<KeyboardMessage> {
        for (message in messages) {
            registerGeneratedIdentity(message)
            generatedUntracked[message] = currentSessionGeneration
        }
        return messages
    }

    // Register one identity if absent, keeping the generation and order of an
    // identity already registered (an owed copy claim-checked after a
    // boundary keeps the generation it surfaced in).
    private fun registerGeneratedIdentity(message: KeyboardMessage) {
        if (!generatedUntracked.containsKey(message)) {
            generatedUntracked[message] = currentSessionGeneration
            generatedOrder[message] = ++nextGeneratedOrder
        }
    }

    private fun hasGeneratedUntracked(generation: Long): Boolean =
        generatedUntracked.values.any { it == generation }

    // Caller holds the sender lock. Drop compose identities whose outcome is
    // resolved (neither generated-untracked nor pending/orphan watched), so
    // the map only ever holds compose inserts still unknown.
    private fun pruneComposeIdentities() {
        if (composeBaseByIdentity.isEmpty() &&
            textChainByIdentity.isEmpty()
        ) {
            return
        }
        // Identity-preserving lists, never equality sets: two identical
        // compose inserts (same payload and resulting text, different bases /
        // chains) are two identities.
        val live = generatedUntracked.keys.toList() +
            pending.values.mapNotNull { it.message } +
            orphanPending.values.mapNotNull { it.message }
        val stale = (composeBaseByIdentity.keys.toList() +
            textChainByIdentity.keys.toList()).filter { identity ->
            live.none { it === identity }
        }
        stale.forEach {
            composeBaseByIdentity.remove(it)
            textChainByIdentity.remove(it)
        }
    }

    // Caller holds the sender lock.
    private fun unregisterGenerated(
        message: KeyboardMessage?,
        generation: Long,
        resultingText: String? = null
    ) {
        // Identity only when a message is given: an equal but distinct
        // message still untracked must never be eaten by this accounting (its
        // outcome is still unknown, and eating it lifts the guard over it).
        val key = when {
            message != null && generatedUntracked.containsKey(message) ->
                message
            message != null -> null
            resultingText != null -> generatedUntracked.keys
                .filter {
                    generatedUntracked[it] == generation &&
                        it.resultingText == resultingText
                }
                .minByOrNull { generatedOrder[it] ?: Long.MAX_VALUE }
            else -> null
        }
        if (key != null) {
            val keyGeneration = generatedUntracked.remove(key)
            generatedOrder.remove(key)
            if (keyGeneration != null &&
                !hasGeneratedUntracked(keyGeneration)
            ) {
                untrackedAckSeqsBySession.remove(keyGeneration)
            }
        }
    }

    /**
     * A text outcome still unknown beside the records a settle just removed:
     * tracked pending / orphan text, a generated text message not yet
     * tracked, an untracked ack's landed text.
     */
    private fun hasRemainingUnknownTextOutcome(): Boolean =
        pending.values.any { it.message !is KeyboardMessage.Key } ||
            orphanPending.values.any {
                it.message !is KeyboardMessage.Key
            } ||
            generatedUntracked.keys.any {
                it !is KeyboardMessage.Key
            } ||
            hasUntrackedAck() ||
            earlyRejections.values.any {
                it.appliedBackspaces > 0 ||
                    it.appliedText.isNotEmpty() ||
                    it.blocksDiffUntilTrack
            }

    // Caller holds the sender lock.
    private fun retainSettledPartial(
        key: Pair<Long, Long>,
        early: EarlyRejection
    ) {
        val captureBase = resetDivergedChainBase
        val declaredBox = resetDivergedDeclaredBox
        val settled = SettledEarlyPartial(
            early, ackedBaseline,
            snapshotOrder = ackedMessageOrder
        )
        settledEarlyPartials[key] = settled
        val alreadyRecorded = hasRecordedPartial(key)
        if (alreadyRecorded) {
            snapshotSettledPartials()
        }
        val partialEffect = settledPartialEffect(
            key, early,
            early.foldedOrigin ?: captureBase ?: ackedBaseline
        )
        val peers = settledEarlyPartials.entries.filter {
            (peerKey, peer) ->
            peerKey != key && !peer.consumed &&
                peer.snapshotEffects.isNotEmpty() &&
                peer.snapshotOrder >= ackedMessageOrder &&
                (peer.snapshotLanding == ackedBaseline ||
                    (captureBase != null &&
                        ackedBaseline == declaredBox &&
                        (peer.snapshotLanding == captureBase ||
                            peer.snapshotOrigin == captureBase)))
        }
        val peerEffects = peers.flatMap { (peerKey, peer) ->
            peer.snapshotEffects + settledPartialEffect(
                peerKey, peer.early,
                peer.snapshotOrigin ?: ackedBaseline
            )
        }
        val variants = listOf(
            mergeCumulativeEffects(
                peerEffects + cumulativeEffects + partialEffect
            ),
            mergeCumulativeEffects(peerEffects + partialEffect),
            mergeCumulativeEffects(
                cumulativeEffects + partialEffect
            ),
            listOf(partialEffect)
        ).distinctBy { effects ->
            effects.map {
                it.key.sessionGeneration to it.key.seq
            }.toSet()
        }
        val origins = (listOfNotNull(
            cumulativeOrigin,
            early.foldedOrigin,
            captureBase,
            ackedBaseline.takeIf {
                early.appliedBackspaces == 0 &&
                    early.appliedText.isEmpty()
            }
        ) + peers.mapNotNull { it.value.snapshotOrigin })
            .distinct()
        for (effects in variants) {
            for (origin in origins) {
                val landing = rebuildLanding(origin, effects)
                if (landing == ackedBaseline ||
                    (captureBase != null &&
                        ackedBaseline == declaredBox &&
                        (origin == captureBase ||
                            landing == captureBase))
                ) {
                    cumulativeOrigin = origin
                    cumulativeEffects.clear()
                    cumulativeEffects.addAll(effects)
                    snapshotSettledPartials()
                    return
                }
            }
        }
        if (alreadyRecorded) return
        val origin = early.foldedOrigin ?: captureBase
            ?: ackedBaseline
        settled.snapshotOrigin = origin
        settled.snapshotEffects = listOf(partialEffect)
        settled.snapshotLanding =
            rebuildLanding(origin, settled.snapshotEffects)
    }

    /**
     * A text-only early partial rejection is settled once the acked baseline
     * is confirmed equal to the box: the remainder either landed or the box
     * moved to the applied state.
     */
    private fun settleEarlyTextRejections() {
        // An early full text rejection settles the same way once the acked
        // baseline is confirmed equal to the box: the remainder either landed
        // via a later message or the box moved back to the acked text.
        val settled = earlyRejections.entries.filter {
            it.value.appliedKeys == 0 &&
                (it.value.appliedBackspaces > 0 ||
                    it.value.appliedText.isNotEmpty() ||
                    it.value.blocksDiffUntilTrack ||
                    (it.value.message != null &&
                        it.value.message !is KeyboardMessage.Key))
        }
        for ((key, early) in settled) {
            resolvedKeys.add(
                MessageKey(key.first, early.epochAtReceipt, key.second)
            )
            earlyRejections.remove(key)
            // The settled message will never track into pending/orphan watch,
            // so its generated identity must be unregistered here: leaking it
            // makes a later divergent reset arm the guard over a message that
            // no longer exists.
            retainSettledPartial(key, early)
            val identity = early.message?.takeUnless {
                early.identityAmbiguous
            }
            if (identity != null &&
                generatedUntracked.containsKey(identity)
            ) {
                val identityGeneration =
                    generatedUntracked.remove(identity)
                generatedOrder.remove(identity)
                if (identityGeneration != null &&
                    !hasGeneratedUntracked(identityGeneration)
                ) {
                    untrackedAckSeqsBySession
                        .remove(identityGeneration)
                }
            }
        }
        if (settled.isNotEmpty()) {
            // The settled outcome is the one a safe-reset capture was held
            // for (acked baseline declared ahead of the chain base, flag
            // unarmed, or the declaration still standing as the acked text):
            // the capture is stale now.
            if ((!resetDivergedUnknownOutcome ||
                    ackedBaseline == resetDivergedDeclaredBox) &&
                !hasRemainingUnknownTextOutcome()
            ) {
                clearResetCapture()
            }
            clearResetDivergedIfResolved()
        }
    }

    /**
     * Capture the identity of the message an early rejection belongs to, at
     * receipt: the oldest generated-untracked message in its generation whose
     * payload is consistent with the applied part and that no other early.
     */
    private fun captureEarlyRejectionIdentity(
        generation: Long,
        appliedBackspaces: Int,
        appliedText: String,
        appliedKeys: Int
    ): Pair<KeyboardMessage?, Boolean> {
        val alreadyCaptured = earlyRejections.values
            .mapNotNull { it.message }
        val candidates = generatedUntracked.entries
            .filter { (message, messageGeneration) ->
                messageGeneration == generation &&
                    (message as? KeyboardMessage.Key)
                        ?.owedTag == null &&
                    alreadyCaptured.none { it === message } &&
                    when (message) {
                        is KeyboardMessage.Key ->
                            appliedBackspaces == 0 &&
                                appliedText.isEmpty() &&
                                (appliedKeys == 0 ||
                                    message.payload.count >=
                                        appliedKeys)
                        is KeyboardMessage.Edit ->
                            appliedKeys == 0 &&
                                message.payload.backspaces >=
                                    appliedBackspaces &&
                                message.payload.text
                                    .startsWith(appliedText)
                        is KeyboardMessage.Insert ->
                            appliedKeys == 0 &&
                                appliedBackspaces == 0 &&
                                message.payload.text
                                    .startsWith(appliedText)
                    }
            }
        val oldest = candidates.minByOrNull {
            generatedOrder[it.key] ?: Long.MAX_VALUE
        }?.key
        return oldest to (candidates.size > 1)
    }

    /**
     * The unknown text chain ends away from [currentText], declared-
     * superseded or not: the declaration that superseded it matched the chain
     * end then, so a box that has since moved makes the chain divergent
     * again.
     */
    private fun hasDivergentOrphanChain(currentText: String): Boolean =
        latestOrphanTextEntry()?.value?.resultingText
            ?.let { it != currentText } ?: false

    /**
     * A message from an older session generation is superseded once the acked
     * baseline advanced in an epoch after that generation ended: the
     * confirmed text is PC state from after the old message.
     */
    private fun supersededOldGeneration(generation: Long): Boolean {
        if (generation == currentSessionGeneration) return false
        val generationEpoch = epochByGeneration[generation]
            ?: (epoch - 1)
        return ackedMessageOrder.epoch > generationEpoch
    }

    // A tracked resend of owed keys discharges exactly its own debt (by
    // identity tag, never by key/count match, so a fresh press of the same
    // key cannot discharge it): from here the keys are ordinary
    // pending/orphan.
    private fun removeOwedForTracked(message: KeyboardMessage?) {
        val tag = (message as? KeyboardMessage.Key)?.owedTag ?: return
        owedKeys.removeAll { it.id == tag.debtId }
    }

    // Acked-baseline advancement

    private fun ackedSeqFor(sessionGeneration: Long): Long {
        val retained = earlyAckedSeqBySession[sessionGeneration] ?: 0
        return if (sessionGeneration == currentSessionGeneration) {
            maxOf(lastAckedSeq, retained)
        } else {
            retained
        }
    }

    /**
     * Advance the acked baseline to [entry]'s resulting text, unless that
     * would regress it: an out-of-order track/ack for an older message never
     * pulls the baseline back, and there is no chain exception.
     */
    private fun advanceAcked(
        entry: Pending,
        seq: Long,
        allowDeclaredOverride: Boolean = false,
        confirmedEntries: List<Pair<Long, Pending>> = emptyList()
    ): Boolean {
        if (entry.message is KeyboardMessage.Key) return false
        val declared = declaredEpoch
        val latestChain = latestOrphanTextEntry()
        // A compose insert's chain end is its base plus the resulting text,
        // never the resulting text alone.
        fun chainEndOf(pendingEntry: Pending): String =
            pendingEntry.message
                ?.let { composeBaseByIdentity[it] }
                ?.plus(pendingEntry.resultingText)
                ?: pendingEntry.resultingText
        val declarationStaleForChain = latestChain != null &&
            latestChain.key.second == seq &&
            latestChain.value.sessionGeneration ==
                entry.sessionGeneration &&
            latestChain.value.epoch == entry.epoch &&
            chainEndOf(latestChain.value) == chainEndOf(entry) &&
            chainEndOf(entry) != ackedBaseline
        val captureBase = resetDivergedChainBase
        val declaredBox = resetDivergedDeclaredBox
        // Under a reset capture every ack lands cumulatively, whatever the
        // reset box holds: the box need not be the chain end (a diverged box,
        // the compose text alone, or the chain base itself).
        val confirmed = (confirmedEntries.ifEmpty {
            listOf(seq to entry)
        }).filter {
            it.second.message !is KeyboardMessage.Key
        }
        // A predecessor acking in its own ack settles every chain-dependent
        // record waiting on it: the fragment ack beside it was exact after
        // all.
        confirmed.forEach { (confirmedSeq, confirmedEntry) ->
            val predecessor = confirmedEntry.message
                ?: return@forEach
            if (chainDependentPredecessorBySeq[
                    confirmedEntry.sessionGeneration to
                        confirmedSeq
                ] === predecessor &&
                chainDependentAcked.keys.none { fragment ->
                    confirmed.any {
                        it.second.message === fragment
                    }
                }
            ) {
                chainDependentPredecessorBySeq.remove(
                    confirmedEntry.sessionGeneration to
                        confirmedSeq
                )
            }
            chainDependentAcked.entries
                .filter { (fragment, _) ->
                    confirmed.none {
                        it.second.message === fragment
                    }
                }
                .forEach { (_, record) ->
                    record.predecessors.removeAll {
                        it === predecessor
                    }
                }
            chainDependentAcked.entries.removeAll {
                it.value.predecessors.isEmpty()
            }
        }
        // Capture generic Live fragments acking beside an earlier same-chain
        // predecessor whose outcome is still unknown: covered by this ack's
        // seq, still pending / orphaned.
        val chainDependentCaptures = mutableListOf<
            Triple<
                KeyboardMessage,
                List<Pair<KeyboardMessage, Long?>>,
                String
                >
            >()
        confirmed.forEach { (fragmentSeq, fragmentEntry) ->
            val fragment = fragmentEntry.message
                ?: return@forEach
            if (fragment is KeyboardMessage.Key ||
                declarationGroupByMessage[fragment] != null ||
                declarationDependentMessages
                    .containsKey(fragment) ||
                composeBaseByIdentity.containsKey(fragment) ||
                brokenDeclarationChainMessages
                    .containsKey(fragment)
            ) {
                return@forEach
            }
            val chainId = textChainByIdentity[fragment]
                ?: return@forEach
            fun predecessorKnown(
                message: KeyboardMessage
            ): Boolean =
                earlyRejections.values.any {
                    it.message === message
                } || settledEarlyPartials.values.any {
                    it.early.message === message ||
                        it.trackedMessage === message
                }
            fun isPredecessor(
                message: KeyboardMessage?,
                predecessorEntry: Pending? = null
            ): Boolean =
                message != null &&
                    message !== fragment &&
                    message !is KeyboardMessage.Key &&
                    declarationGroupByMessage[message] == null &&
                    !composeBaseByIdentity
                        .containsKey(message) &&
                    (textChainByIdentity[message] == chainId ||
                        // A mode-switch reset orphaning the predecessor
                        // starts the fragment on a new chain whose base is
                        // the declared box: the fragment landing still
                        // assumes the predecessor chain end.
                        (declaredEpoch != null &&
                            predecessorEntry != null &&
                            predecessorEntry.epoch <
                                declaredEpoch!! &&
                            chainEndOf(predecessorEntry) ==
                                fragmentEntry.baseAckedText)) &&
                    !predecessorKnown(message)
            val trackedPredecessors = (
                confirmed.filter {
                    it.first < fragmentSeq &&
                        it.second.sessionGeneration ==
                            fragmentEntry.sessionGeneration &&
                        isPredecessor(it.second.message, it.second)
                } + pending.entries.filter {
                    it.key < fragmentSeq &&
                        fragmentEntry.sessionGeneration ==
                            currentSessionGeneration &&
                        isPredecessor(it.value.message, it.value) &&
                        confirmed.none { confirmedEntry ->
                            confirmedEntry.second.message ===
                                it.value.message
                        }
                }.map { it.key to it.value } +
                    orphanPending.entries.filter {
                        it.key.first ==
                            fragmentEntry.sessionGeneration &&
                            it.key.second < fragmentSeq &&
                            isPredecessor(
                                it.value.message, it.value
                            ) &&
                            confirmed.none { confirmedEntry ->
                                confirmedEntry.second.message ===
                                    it.value.message
                            }
                    }.map { it.key.second to it.value }
                ).sortedBy { it.first }
            val generatedPredecessors =
                generatedUntracked.entries.filter {
                    (message, generation) ->
                    generation ==
                        fragmentEntry.sessionGeneration &&
                        isPredecessor(message) &&
                        trackedPredecessors.none {
                            it.second.message === message
                        } &&
                        (generatedOrder[message]?.let { order ->
                            generatedOrder[fragment]
                                ?.let { order < it }
                        } ?: (applyCumulativeEffect(
                            message.resultingText,
                            CumulativeEffect(
                                MessageKey(
                                    fragmentEntry
                                        .sessionGeneration,
                                    fragmentEntry.epoch,
                                    fragmentSeq
                                ),
                                fragment,
                                message.resultingText,
                                fragment.resultingText
                            )
                        ) == fragment.resultingText))
                }.map { it.key }
            val predecessors = trackedPredecessors
                .mapNotNull { (predecessorSeq, predecessorEntry) ->
                    predecessorEntry.message?.let {
                        it to predecessorSeq as Long?
                    }
                } + generatedPredecessors.map {
                    it to null as Long?
                }
            if (predecessors.isNotEmpty()) {
                chainDependentCaptures.add(
                    Triple(
                        fragment,
                        predecessors,
                        trackedPredecessors.firstOrNull()
                            ?.second?.baseAckedText
                            ?: ackedBaseline
                    )
                )
            }
        }
        val recordedCurrent = cumulativeContextCurrent()
        // Only an independent chain beside this ack (or an early partial
        // record) triggers the no-capture landing: a same-chain predecessor /
        // continuation is already accounted in this entry's resulting text
        // and base.
        val confirmedChainIds = confirmed.mapNotNull {
            it.second.message?.let { message ->
                textChainByIdentity[message]
            }
        }.toSet()
        fun independentChain(message: KeyboardMessage?): Boolean {
            if (message == null || message is KeyboardMessage.Key) {
                return false
            }
            if (confirmedChainIds.isEmpty()) return false
            val chainId = textChainByIdentity[message]
            return chainId == null || chainId !in confirmedChainIds
        }
        val otherUnknownBesideAck = declared == null && (
            pending.entries.any { (pendingSeq, pendingEntry) ->
                independentChain(pendingEntry.message) &&
                    confirmed.none {
                        it.first == pendingSeq &&
                            it.second.sessionGeneration ==
                            currentSessionGeneration
                    }
            } || orphanPending.entries.any { (orphanKey, orphanEntry) ->
                independentChain(orphanEntry.message) &&
                    confirmed.none {
                        it.first == orphanKey.second &&
                            it.second.sessionGeneration ==
                            orphanKey.first
                    }
            } || generatedUntracked.keys.any { message ->
                independentChain(message) &&
                    message !== entry.message &&
                    confirmed.none {
                        it.second.message === message
                    }
            } || earlyRejections.entries.any { (earlyKey, early) ->
                (early.appliedBackspaces > 0 ||
                    early.appliedText.isNotEmpty()) &&
                    confirmed.none {
                        it.first == earlyKey.second &&
                            it.second.sessionGeneration ==
                            earlyKey.first
                    }
            }
            )
        val captureLanding = captureBase != null &&
            declaredBox != null &&
            (resetDivergedUnknownOutcome ||
                ackedBaseline == declaredBox) &&
            (resetDivergedUnknownOutcome ||
                entry.epoch < (declared ?: epoch))
        // The text this landing records onto, and a settled snapshot
        // describing it: seeding that snapshot beside this ack (see
        // [settledSnapshotSeed]) is a cumulative landing even with no
        // capture.
        val start = if (ackedBaseline != declaredBox ||
            captureBase == null
        ) {
            ackedBaseline
        } else {
            captureBase
        }
        val confirmedMessages =
            confirmed.mapNotNull { it.second.message }
        val completingGroups = confirmedMessages
            .mapNotNull { declarationGroupByMessage[it] }
            .distinct()
            .filter { group ->
                group.ackedMarkedKeys.isEmpty() &&
                    group.fullyLandedWith(confirmedMessages)
            }
        val resyncDeclaration = completingGroups.isNotEmpty() ||
            confirmed.any {
                (confirmedSeq, confirmedEntry) ->
                    isResyncMessage(confirmedEntry.message) &&
                        confirmedEntry.message?.let { message ->
                            declarationGroupByMessage[message]
                        } == null &&
                        (confirmedEntry.sessionGeneration to
                            confirmedSeq) !in settledEarlyPartials
            }
        val settledSeed = if (resyncDeclaration) {
            null
        } else {
            settledSnapshotSeed(start, captureBase, declaredBox)
        }
        // An edit ack on the very chain a recorded partial broke supersedes
        // that chain by its resulting text, as an ordinary ack does: its
        // payload is a fragment computed against the chain's assumed
        // predecessor text.
        val recordedPartialChainIds = (cumulativeEffects +
            (settledSeed?.effects ?: emptyList()))
            .filter { effect ->
                effect.partial &&
                    (effect.key.sessionGeneration <
                        entry.sessionGeneration ||
                        (effect.key.sessionGeneration ==
                            entry.sessionGeneration &&
                            effect.key.seq < seq))
            }
            .mapNotNull { it.chainId }
            .toSet()
        // A declaration chunk is exempt: its payload is one chunk of a single
        // diff, and a sibling chunk that folded partly is an exact applied
        // part beside it.
        val brokenConfirmed = confirmed.any {
            it.second.message?.let { message ->
                brokenDeclarationChainMessages
                    .containsKey(message)
            } == true
        }
        val sameBrokenChainEdit = !brokenConfirmed &&
            (recordedCurrent ||
            settledSeed != null) &&
            (entry.sessionGeneration to seq) !in
                settledEarlyPartials &&
            !captureLanding &&
            entry.message is KeyboardMessage.Edit &&
            entry.message?.let {
                declarationGroupByMessage[it]
            } == null &&
            entry.message?.let { textChainByIdentity[it] }
                ?.let { it in recordedPartialChainIds } == true
        // One cumulative ack covering independent chains at once (a Compose
        // insert and a Resync declaration, a second Compose, a Live
        // continuation of the declaration): no other outcome is unknown
        // beside it.
        val confirmedIndependentChains =
            confirmedChainIds.size > 1 &&
                confirmedMessages.any { message ->
                    composeBaseByIdentity.containsKey(message) ||
                        declarationGroupByMessage
                            .containsKey(message)
                }
        // An older orphan text edit standing beside this ack, whose effect
        // this landing does not already carry, is the orphan-Compose
        // exception generalised to every orphan text chain and every newer
        // ack (Resync.
        val predecessorIdentities = chainDependentCaptures
            .flatMap { it.second.map { predecessor ->
                predecessor.first
            } }
        val olderOrphanBesideAck = orphanPending.entries.any {
            (orphanKey, orphanEntry) ->
            Order(orphanEntry.epoch, orphanKey.second) <
                Order(entry.epoch, seq) &&
                orphanEntry.message !is KeyboardMessage.Key &&
                confirmed.none { confirmedEntry ->
                    confirmedEntry.first == orphanKey.second &&
                        confirmedEntry.second
                            .sessionGeneration == orphanKey.first
                } &&
                predecessorIdentities.none { predecessor ->
                    predecessor === orphanEntry.message
                } &&
                !(chainEndOf(orphanEntry) ==
                    entry.baseAckedText &&
                    (orphanEntry.message?.let { message ->
                        textChainByIdentity[message]
                    }?.let { chainId ->
                        entry.message?.let { message ->
                            textChainByIdentity[message]
                        } == chainId
                    } == true ||
                        (declaredEpoch != null &&
                            ackedBaseline ==
                            chainEndOf(orphanEntry))))
        }
        val cumulativeLanding = !sameBrokenChainEdit &&
            (captureLanding || recordedCurrent ||
                otherUnknownBesideAck || settledSeed != null ||
                confirmedIndependentChains ||
                olderOrphanBesideAck ||
                // A broken declaration-chain fragment acks by its wire effect
                // onto the real acked text ("abc" + "z" = "abcz"), never by
                // its resulting text, which assumed the failed declaration
                // landed.
                brokenConfirmed)
        if (declared != null && entry.epoch < declared &&
            !allowDeclaredOverride && !declarationStaleForChain &&
            !captureLanding &&
            !((recordedCurrent || settledSeed != null) &&
                !sameBrokenChainEdit)
        ) {
            return false
        }
        val order = Order(entry.epoch, seq)
        if (order < ackedMessageOrder &&
            !captureLanding &&
            !((recordedCurrent || settledSeed != null) &&
                !sameBrokenChainEdit)
        ) {
            return false
        }
        if (resyncDeclaration) {
            supersedeSettledPartialsForResync(
                start, captureBase, declaredBox,
                confirmed.map {
                    it.second.sessionGeneration to it.first
                }.toSet()
            )
            // The same completed declaration over every record marked at the
            // diff's generation: the remainder is in the confirmed box, so
            // the record must not settle afterwards and reveal beside it.
            completingGroups.forEach { group ->
                supersedeDeclarationMarked(
                    group,
                    confirmed.map {
                        it.second.sessionGeneration to it.first
                    }.toSet()
                )
            }
            if (completingGroups.isEmpty()) {
                supersedeMarkedEarlyRejections(
                    confirmed.map { it.second.message } +
                        entry.message
                )
            }
        }
        if (cumulativeLanding) {
            // Earlier orphans record as confirmed only under a capture, where
            // this ack's seq covering them is the chain confirmation the
            // capture waits on.
            val earlierOrphans = if (!captureLanding) {
                emptyList()
            } else {
                orphanPending.entries
                    .filter {
                        it.key.first == entry.sessionGeneration &&
                            it.key.second < seq &&
                            it.value.message !is
                                KeyboardMessage.Key &&
                            confirmed.none { confirmedEntry ->
                                confirmedEntry.first == it.key.second
                            }
                    }
                    .map { it.key.second to it.value }
            }
            // The landing is rebuilt from the capture's origin applying every
            // confirmed effect in wire order, never the previous landing plus
            // this reveal: late tracks reveal acked siblings in any
            // permutation.
            if (!recordedCurrent) {
                snapshotSettledPartials()
                val seed = if (resyncDeclaration) {
                    null
                } else {
                    settledSnapshotSeed(
                        start, captureBase, declaredBox
                    )
                }
                cumulativeOrigin = seed?.origin ?: start
                cumulativeEffects.clear()
                if (seed != null) {
                    cumulativeEffects.addAll(seed.effects)
                }
            }
            for ((landingSeq, landingEntry) in
                confirmed + earlierOrphans) {
                // An entry on a chain a recorded partial broke, covered by
                // this ack's seq but not the acked entry itself, is
                // superseded by the confirmed diff: recording its effect
                // beside the partial applied part duplicates the.
                if (recordedCurrent && landingEntry !== entry &&
                    landingEntry.message?.let { message ->
                        brokenDeclarationChainMessages
                            .containsKey(message)
                    } != true &&
                    landingEntry.message?.let { message ->
                        declarationGroupByMessage[message]
                    } == null &&
                    landingEntry.message?.let { message ->
                        textChainByIdentity[message]
                    }?.let { it in recordedPartialChainIds } == true
                ) {
                    continue
                }
                recordCumulativeEffect(
                    CumulativeEffect(
                        MessageKey(
                            landingEntry.sessionGeneration,
                            landingEntry.epoch,
                            landingSeq
                        ),
                        landingEntry.message,
                        landingEntry.baseAckedText,
                        landingEntry.resultingText,
                        chainId = landingEntry.message?.let {
                            message -> textChainByIdentity[message]
                        }
                    )
                )
            }
            val landing = rebuildCumulativeLanding() ?: start
            ackedBaseline = landing
            // Only an existing capture moves to the landing: a no-capture
            // cumulative ack must not invent a declared box the next reset /
            // fold reverts to.
            if (captureBase != null) {
                resetDivergedChainBase = landing
                resetDivergedDeclaredBox = landing
                resetLandingConfirmed = true
            }
        } else {
            ackedBaseline = entry.resultingText
            // An ordinary confirmed advance supersedes any recorded
            // cumulative effects; a later capture must not rebuild them onto
            // its chain.
            snapshotSettledPartials()
            cumulativeEffects.clear()
            cumulativeOrigin = null
        }
        if (order > ackedMessageOrder) ackedMessageOrder = order
        // An older orphan text entry is superseded by this confirmation only
        // once its own effect is recorded in the cumulative landing: then its
        // outcome is already counted and the tombstone stops a duplicate ack
        // /.
        val supersededOrphans = orphanPending.entries.filter {
            Order(it.value.epoch, it.key.second) < order &&
                it.value.message !is KeyboardMessage.Key &&
                cumulativeEffects.any { effect ->
                    effect.key.sessionGeneration ==
                        it.key.first &&
                        effect.key.seq == it.key.second
                }
        }
        for ((orphanKey, orphanEntry) in supersededOrphans) {
            resolvedKeys.add(
                MessageKey(
                    orphanEntry.sessionGeneration, orphanEntry.epoch,
                    orphanKey.second
                )
            )
            orphanPending.remove(orphanKey)
        }
        if (declared != null && entry.epoch >= declared) {
            declaredEpoch = null
        }
        // This ack landed any Resync declaration chunk it covered.
        confirmed.forEach {
            it.second.message?.let { message ->
                resyncMessageIdentities.remove(message)
                val group = declarationGroupByMessage[message]
                if (group != null) {
                    group.landedMessages.addIdentity(message)
                    resolveDeclarationGroupIfDone(group)
                    if (group.resolved) {
                        group.messages.forEach { chunk ->
                            resyncSupersededEarlyKeys
                                .remove(chunk)
                        }
                    }
                } else {
                    resyncSupersededEarlyKeys.remove(message)
                }
            }
        }
        entry.message?.let { message ->
            resyncMessageIdentities.remove(message)
            val group = declarationGroupByMessage[message]
            if (group == null || group.resolved) {
                resyncSupersededEarlyKeys.remove(message)
            }
        }
        // A confirmed fragment's outcome is known: its broken marking is
        // spent.
        confirmed.forEach { confirmedEntry ->
            confirmedEntry.second.message?.let { message ->
                brokenDeclarationChainMessages.remove(message)
                // A declaration chunk consumed by this ack (its own, or a
                // later fragment ack covering its seq) keeps its seq recorded
                // while the group is unresolved.
                declarationGroupByMessage[message]
                    ?.let {
                        declarationChunkBySeq[
                            confirmedEntry.second
                                .sessionGeneration to
                                confirmedEntry.first
                        ] = message
                    }
                val group =
                    declarationDependentMessages[message]
                if (group == null) {
                    dependentAckedOrders.remove(message)
                } else {
                    // Recorded even when this ack resolved the group by
                    // covering the declaration chunk's seq: that coverage
                    // assumed the chunk landed.
                    dependentAckedOrders[message] =
                        Order(
                            confirmedEntry.second.epoch,
                            confirmedEntry.first
                        )
                }
            }
        }
        // A declaration resolving in this ack spends every dependent record
        // chained on it, acked fragments included: the declared box landed
        // (or failed and broke them above), so no later failure can recompute
        // over them.
        confirmed.mapNotNull {
            it.second.message?.let { message ->
                declarationGroupByMessage[message]
            }
        }.distinct().filter { it.resolved }
            .forEach { group ->
                // Acked dependent fragments and consumed chunk seqs stay
                // recorded: a chunk rejection after the ack that resolved
                // this group still recomputes from the fragment effect.
                declarationDependentMessages.entries
                    .filter {
                        it.value === group &&
                            !dependentAckedOrders
                                .containsKey(it.key)
                    }
                    .map { it.key }
                    .forEach { message ->
                        declarationDependentMessages
                            .remove(message)
                    }
            }
        // Generic chain-dependent fragments captured at this ack: their
        // predecessor outcome is still unknown, so a later predecessor
        // failure recomputes over their effects instead of leaving the chain
        // end standing.
        chainDependentCaptures.forEach {
            (fragment, predecessors, baseText) ->
            val fragmentEntry = confirmed.firstOrNull {
                it.second.message === fragment
            } ?: return@forEach
            chainDependentAcked[fragment] =
                ChainDependentAck(
                    order = Order(
                        fragmentEntry.second.epoch,
                        fragmentEntry.first
                    ),
                    predecessors = predecessors
                        .map { it.first }
                        .toMutableList(),
                    baseText = baseText,
                    expectedAcked = ackedBaseline
                )
            predecessors.forEach {
                (predecessor, predecessorSeq) ->
                if (predecessorSeq != null) {
                    chainDependentPredecessorBySeq[
                        fragmentEntry.second
                            .sessionGeneration to
                            predecessorSeq
                    ] = predecessor
                }
            }
        }
        return true
    }

    private fun recomputePendingBases() {
        // Same declared-box guard as [recomputeOrphanBases]: pending learned
        // only after a diverged reset folds from the chain base, not the
        // declared box.
        var base = resetDivergedChainBase?.takeIf {
            resetDivergedUnknownOutcome
        } ?: ackedBaseline
        for (entry in pending.values) {
            entry.baseAckedText = base
            base = entry.resultingText
        }
    }

    private fun recomputeOrphanBases(
        sessionGeneration: Long,
        entryEpoch: Long
    ) {
        val group = orphanPending.entries
            .filter {
                it.key.first == sessionGeneration &&
                    it.value.epoch == entryEpoch
            }
            .sortedBy { it.key.second }
        // While the diverged-reset flag is armed the acked baseline is the
        // declared box, not PC state: an orphan group with no recorded base
        // folds from the chain base captured at the reset, never from the
        // declared box.
        var base = groupBaseAcked[sessionGeneration to entryEpoch]
            ?.takeUnless {
                resetDivergedUnknownOutcome &&
                    it == resetDivergedDeclaredBox &&
                    resetDivergedChainBase != null
            }
            ?: resetDivergedChainBase?.takeIf {
                resetDivergedUnknownOutcome
            }
            ?: ackedBaseline
        for ((_, entry) in group) {
            entry.baseAckedText = base
            base = entry.resultingText
        }
    }

    /** Newest tracked entry before [seq] in one generation. */
    private fun predecessorEntry(
        sessionGeneration: Long,
        seq: Long
    ): Pending? =
        (pending.entries.map { it.key to it.value } +
            orphanPending.entries.map { it.key.second to it.value })
            .filter {
                it.second.sessionGeneration == sessionGeneration &&
                    it.first < seq
            }
            .maxByOrNull { it.first }?.second

    /**
     * Base acked text for a message tracked out of chain order, or for an
     * early rejection fold ([earlyFold], where [entryEpoch] is the receipt
     * epoch, not the message's).
     */
    private fun predecessorBase(
        sessionGeneration: Long,
        entryEpoch: Long,
        seq: Long,
        earlyFold: Boolean = false
    ): String =
        predecessorEntry(sessionGeneration, seq)?.resultingText
            ?: groupBaseAcked[sessionGeneration to entryEpoch]
                ?.takeUnless {
                    // A group base recorded as the declared box while the
                    // flag is armed is the declaration, not chain state; the
                    // chain base below wins.
                    resetDivergedUnknownOutcome &&
                        it == resetDivergedDeclaredBox &&
                        resetDivergedChainBase != null
                }
            ?: resetDivergedChainBase?.takeIf {
                resetDivergedUnknownOutcome ||
                    (earlyFold &&
                        ackedBaseline == resetDivergedDeclaredBox &&
                        !hasUntrackedAck()) ||
                    (declaredEpoch != null &&
                        entryEpoch < declaredEpoch!!)
            }
            ?: ackedBaseline

    // Acks

    @Synchronized
    fun onAck(
        seq: Long,
        currentText: String? = null,
        sessionGeneration: Long? = null
    ) {
        val generation = sessionGeneration ?: currentSessionGeneration
        if ((generation to seq) in staleMarkedAckKeys) {
            // A completed declaration superseded this record, or its marked
            // ack already revealed: this same-seq ack is stale and must not
            // re-arm awaiting over the declared text.
            return
        }
        val baselineBeforeAck = baseline
        // Ack for a message trackSent has not recorded yet (no pending/orphan
        // entry, not already resolved, past everything acked for the
        // generation.
        val settledPartial = settledEarlyPartials[generation to seq]
            ?.takeIf { !it.consumed }
        // A same-seq ack for a record an incomplete Resync declaration marked
        // is declaration-aware, never stale by seq alone (a declaration chunk
        // acking first has a higher seq in the same generation): it cancels
        // the.
        val markedDeclarationAck = declarationGroups.any {
            !it.resolved &&
                ((generation to seq) in it.markedSettledKeys ||
                    (generation to seq) in it.markedEarlyKeys)
        } && (settledPartial != null ||
            (generation to seq) in earlyRejections)
        val settledAckApplicable = settledPartial != null &&
            (settledPartialAckApplicable(
                generation to seq, settledPartial
            ) || markedDeclarationAck)
        val settledAckRetain = settledAckApplicable &&
            settledPartial?.trackedMessage == null &&
            settledPartial?.ackReceived == false
        val untrackedAck = (seq > ackedSeqFor(generation) &&
            !(generation == currentSessionGeneration &&
                pending.containsKey(seq)) &&
            !orphanPending.containsKey(generation to seq) &&
            resolvedKeys.none {
                it.sessionGeneration == generation && it.seq == seq
            } &&
            hasGeneratedUntracked(generation)) ||
            settledAckRetain
        if (generation == currentSessionGeneration) {
            if (seq < lastAckedSeq && !settledAckApplicable &&
                !markedDeclarationAck
            ) {
                return // stale duplicate ack
            }
            lastAckedSeq = maxOf(lastAckedSeq, seq)
        }
        if (markedDeclarationAck) {
            markDeclarationAck(generation to seq)
        }
        if (settledAckRetain) {
            settledPartial!!.ackReceived = true
            ackSupersededFolded.add(generation to seq)
        }
        earlyAckedSeqBySession[generation] = maxOf(
            earlyAckedSeqBySession[generation] ?: 0, seq
        )
        if (untrackedAck) {
            untrackedAckSeqsBySession
                .getOrPut(generation) { mutableSetOf() }.add(seq)
            untrackedAckEpochBySession[generation] = epoch
            // Landed text the sender cannot name yet: not clean, however the
            // box compares to the acked baseline, until the late track
            // reveals it.
            awaitingResync = true
        }
        // Only an ack for the same seq supersedes a remembered early
        // rejection: the PC confirmed that very message landed after all.
        val superseded = earlyRejections.keys.filter {
            it.first == generation && it.second == seq
        }
        for (key in superseded) {
            val early = earlyRejections[key]
            if (markedDeclarationAck && early != null &&
                early.appliedKeys == 0
            ) {
                // Declaration-aware: retain the marked record for the late
                // track's exact reveal beside the declaration, instead of
                // deleting it here and letting the reveal apply the full
                // effect over the folded applied part a.
                early.ackReceived = true
                if (early.folded) ackSupersededFolded.add(key)
            } else if (earlyRejections.remove(key)?.folded ==
                true
            ) {
                ackSupersededFolded.add(key)
            }
        }
        var advanced = false
        // True when this ack settled a direct key.
        var settledKey = false
        // Every entry this ack covers, pending and orphan together:
        // independent chains land cumulatively in wire order (see
        // [advanceAcked]).
        val pendingDone = if (
            generation == currentSessionGeneration
        ) {
            pending.entries.filter { it.key <= seq }
                .map { it.key to it.value }
        } else {
            emptyList()
        }
        // Orphan entries of this session (retained across a reset or a
        // session boundary) reconcile the same way, without touching the
        // current session's pending entries.
        val orphanDone = orphanPending.entries
            .filter { it.key.first == generation && it.key.second <= seq }
            .sortedBy { it.key.second }
        settledKey = (pendingDone.map { it.second } +
            orphanDone.map { it.value }).any {
            it.message is KeyboardMessage.Key
        }
        val confirmedText = (pendingDone +
            orphanDone.map { it.key.second to it.value })
            .filter { it.second.message !is KeyboardMessage.Key }
            .sortedBy { Order(it.second.epoch, it.first) }
        val lastConfirmed = confirmedText.lastOrNull()
        if (lastConfirmed != null) {
            advanced = advanceAcked(
                lastConfirmed.second, lastConfirmed.first,
                allowDeclaredOverride = orphanDone.any {
                    it.key in ackSupersededFolded
                },
                confirmedEntries = confirmedText
            )
        }
        pendingDone.forEach { (doneSeq, doneEntry) ->
            resolvedKeys.add(
                MessageKey(generation, doneEntry.epoch, doneSeq)
            )
        }
        pending.keys.removeAll(pendingDone.map { it.first }.toSet())
        if (pendingDone.isNotEmpty()) recomputePendingBases()
        orphanDone.forEach {
            resolvedKeys.add(
                MessageKey(generation, it.value.epoch, it.key.second)
            )
            orphanPending.remove(it.key)
        }
        // Settled partial whose late track already came: the tracked identity
        // is exact, so the full effect replaces the partial effect now,
        // cumulatively beside any sibling landing this ack also covered
        // above.
        if (settledAckApplicable &&
            settledPartial!!.trackedMessage != null &&
            !settledPartial.ackReceived
        ) {
            settledPartial.ackReceived = true
            reseedSettledPartial(generation to seq, settledPartial)
            val known = settledPartial.trackedMessage!!
            val knownEpoch = settledPartial.trackedEpoch
                ?: settledPartial.early.epochAtReceipt
            val settledAdvanced = advanceAcked(
                Pending(
                    known.resultingText, known, generation,
                    knownEpoch,
                    predecessorBase(generation, knownEpoch, seq)
                ),
                seq,
                allowDeclaredOverride = true
            )
            if (settledAdvanced) {
                advanced = true
                settledPartial.consumed = true
                settledEarlyPartials.remove(generation to seq)
                ackSupersededFolded.remove(generation to seq)
                if (markedDeclarationAck) {
                    staleMarkedAckKeys.add(generation to seq)
                }
            }
            awaitingResync = true
        }
        // Resolved tombstones are retained, never pruned here: pruning the
        // current generation's at its ack made a duplicate late track of a
        // cumulatively acked message unrecognisable as resolved.
        if (currentText != null && currentText == ackedBaseline &&
            (advanced || settledKey ||
                baseline == ackedBaseline) &&
            !divergedResetBlocksDiff()
        ) {
            settleEarlyTextRejections()
        }
        if (pending.isEmpty()) {
            if (hasUntrackedAck() || hasEarlyOwedKeyRemainder() ||
                hasEarlyFullTextRejection()
            ) {
                // An untracked ack landed text the sender cannot name, or an
                // early partial rejection still owes keys only its late track
                // can size: this ack, related or not.
                awaitingResync = true
                // An early full text rejection beside this ack landed
                // nothing, so the acked text this ack confirmed is the exact
                // baseline even though awaiting stays armed until its late
                // track: the early receipt rolled the.
                if (advanced && hasEarlyFullTextRejection() &&
                    !hasUntrackedAck() &&
                    !hasEarlyOwedKeyRemainder() &&
                    generatedUntracked.keys.none {
                        it is KeyboardMessage.Edit &&
                            earlyRejections.values.none { early ->
                                early.message === it
                            }
                    }
                ) {
                    baseline = ackedBaseline
                }
            } else if (baseline == ackedBaseline &&
                (advanced ||
                    (settledKey &&
                        currentText == ackedBaseline)) &&
                (currentText == null ||
                    currentText == ackedBaseline) &&
                !hasUnsettledKeys() && !hasUnknownOrphanText() &&
                !hasUnresolvedEarlyPartial() &&
                !divergedResetBlocksDiff() &&
                !hasGeneratedUnknownAcrossBoundary() &&
                !hasAckedMarkedIncompleteGroup()
            ) {
                // Only an ack that actually confirmed this state clears
                // resync; a same-seq ack from a new session confirming
                // nothing must leave it armed.
                awaitingResync = false
                resyncArmed = false
            } else if (awaitingResync &&
                (advanced || settledKey)
            ) {
                // Confirmed state moved: baseline follows the acked text, and
                // resync stays armed while the box differs from it or direct
                // keys / an orphan text edit are still unsettled.
                if (!hasDeclarationInFlight() ||
                    declarationGroups.any { group ->
                        !group.resolved &&
                            (group.markedSettledKeys
                                .isNotEmpty() ||
                                group.markedEarlyKeys
                                    .isNotEmpty())
                    }
                ) {
                    baseline = ackedBaseline
                }
                if (currentText != null) {
                    awaitingResync = currentText != ackedBaseline ||
                        hasUnsettledKeys() || hasUnknownOrphanText() ||
                        hasUnresolvedEarlyPartial() ||
                        hasEarlyFullTextRejection() ||
                        divergedResetBlocksDiff() ||
                        hasGeneratedUnknownAcrossBoundary() ||
                        hasAckedMarkedIncompleteGroup()
                    resyncArmed = awaitingResync && resyncArmed
                }
            }
        }
        // Moved-box debt from a declaration late track that ran while a Live
        // / Compose text was pending toward some other text: this ack emptied
        // pending.
        val interimDeclarationAck = confirmedText.any {
            it.second.message?.let { message ->
                declarationGroupByMessage[message]
            }?.resolved == false
        }
        if (pending.isEmpty() && movedBoxDebtText != null) {
            if (hasComposeChainLandingElsewhere()) {
                if (advanced || settledKey) {
                    if (currentText != null) {
                        movedBoxDebtText = currentText
                    }
                    awaitingResync = true
                }
            } else {
                val debt = movedBoxDebtText!!
                if (currentText == ackedBaseline ||
                    (currentText == null &&
                        debt == ackedBaseline)
                ) {
                    movedBoxDebtText = if (interimDeclarationAck) {
                        currentText ?: debt
                    } else {
                        null
                    }
                    // Exact discharge settles the session too when nothing
                    // else is unknown: a compose rejection beside the
                    // declaration rolled the baseline back and armed
                    // awaiting.
                    if ((advanced || settledKey) &&
                        !interimDeclarationAck &&
                        !hasUnknownOutcome() &&
                        !hasAckedMarkedIncompleteGroup() &&
                        !hasPendingMarkedReveal() &&
                        !divergedResetBlocksDiff()
                    ) {
                        baseline = ackedBaseline
                        awaitingResync = false
                        resyncArmed = false
                    }
                } else if (advanced || settledKey) {
                    // A box reported moved at this ack is retained as the
                    // debt, and the standing debt is retained while it still
                    // differs from the acked text.
                    movedBoxDebtText = currentText
                        ?.takeIf { it != ackedBaseline }
                        ?: debt
                    baseline = ackedBaseline
                    awaitingResync = true
                }
            }
        }
        // Final declaration ack landing exactly on the declared box settles
        // the session clean even when the early full rejection beside it was
        // already late-tracked (and its record deleted) before this ack.
        val finalDeclarationExact = confirmedText.any {
            it.second.message?.let { message ->
                declarationGroupByMessage[message]
            }?.let { group ->
                group.resolved &&
                    group.boxText == ackedBaseline
            } == true
        }
        if (finalDeclarationExact &&
            pendingTextEntries().isEmpty() &&
            (currentText == null ||
                currentText == ackedBaseline) &&
            (movedBoxDebtText == null ||
                movedBoxDebtText == ackedBaseline) &&
            generatedUntracked.keys.none {
                !(it is KeyboardMessage.Key &&
                    it.owedTag != null)
            } &&
            !hasUntrackedAck() &&
            latestOrphanTextEntry() == null &&
            !hasUnresolvedEarlyPartial() &&
            !hasEarlyOwedKeyRemainder() &&
            !hasEarlyFullTextRejection() &&
            !hasAckedMarkedIncompleteGroup() &&
            !hasPendingMarkedReveal() &&
            !divergedResetBlocksDiff()
        ) {
            baseline = ackedBaseline
            if (pending.isEmpty() &&
                !hasUnknownOutcome() &&
                !hasUnsettledKeys()
            ) {
                awaitingResync = false
                resyncArmed = false
                movedBoxDebtText = null
            } else {
                awaitingResync = true
            }
        }
        // A declaration landing exactly beside a marked full effect moves the
        // acked baseline to the real PC text, past the declared box: that
        // divergence is awaiting, never false-clean.
        val declarationLanded = confirmedText.any {
            it.second.message?.let { message ->
                declarationGroupByMessage[message]
            }?.resolved == true
        }
        if (pending.isEmpty() && advanced && declarationLanded &&
            currentText != null &&
            ackedBaseline != currentText &&
            baselineBeforeAck == currentText
        ) {
            awaitingResync = true
            baseline = ackedBaseline
        }
        if (hasAckedMarkedIncompleteGroup() ||
            hasPendingMarkedReveal()
        ) {
            awaitingResync = true
        }
        // An ack landing away from the reported box with nothing else
        // outstanding is divergence, however clean the session looked before
        // it: a divergent Live fragment landing beside a declaration acked
        // the exact PC text.
        if (advanced && pending.isEmpty() &&
            currentText != null &&
            ackedBaseline != currentText &&
            !hasDeclarationInFlight() &&
            generatedUntracked.keys.none {
                it !is KeyboardMessage.Key
            }
        ) {
            awaitingResync = true
            baseline = ackedBaseline
        }
        // Awaiting retains beside an orphan text edit whose outcome is still
        // unknown, however exact this ack's landing on the box looks (a
        // declaration ack landing on the declared box beside the orphan it
        // superseded for.
        if (hasUnknownOrphanText() ||
            hasOrphanBesideRecordedLanding() ||
            hasChainDependentOrphan()
        ) {
            awaitingResync = true
        } else if (pending.isEmpty() &&
            (pendingDone.isNotEmpty() ||
                orphanDone.isNotEmpty()) &&
            baseline == ackedBaseline &&
            currentText == ackedBaseline &&
            (movedBoxDebtText == null ||
                movedBoxDebtText == ackedBaseline) &&
            !hasUnknownOutcome() &&
            !hasUnsettledKeys() &&
            !hasAckedMarkedIncompleteGroup() &&
            !hasPendingMarkedReveal() &&
            !divergedResetBlocksDiff()
        ) {
            // This ack settled the last watched entry and the box it reports
            // is the acked text with nothing else unknown: discharge exact
            // clean.
            awaitingResync = false
            resyncArmed = false
            movedBoxDebtText = null
        }
        // Orphan ack-confirm is a resolution path for the diverged-reset
        // flag: once this ack leaves no unknown outcome, the guard lifts and
        // the next diff is cumulative from the revealed acked text.
        clearResetDivergedIfResolved()
    }

    // Tracking

    /**
     * Record a sent message and the local text it results in.
     * [sessionGeneration] and [epoch] are the tags captured when the batch
     * was enqueued.
     */
    @Synchronized
    fun trackSent(seq: Long, message: KeyboardMessage): List<KeyboardMessage> =
        trackSentLocked(seq, message.resultingText, message, null, null, null)

    /** Record a sent message by resulting text only. */
    @Synchronized
    fun trackSent(seq: Long, resultingText: String): List<KeyboardMessage> =
        trackSentLocked(seq, resultingText, null, null, null, null)

    @Synchronized
    fun trackSent(
        seq: Long,
        message: KeyboardMessage,
        sessionGeneration: Long? = null,
        epoch: Long,
        currentText: String? = null
    ): List<KeyboardMessage> = trackSentLocked(
        seq, message.resultingText, message,
        sessionGeneration, epoch, currentText
    )

    @Synchronized
    fun trackSent(
        seq: Long,
        resultingText: String,
        sessionGeneration: Long? = null,
        epoch: Long,
        currentText: String? = null
    ): List<KeyboardMessage> = trackSentLocked(
        seq, resultingText, null, sessionGeneration, epoch, currentText
    )

    // Caller holds the sender lock (all trackSent overloads do).
    private fun trackSentLocked(
        seq: Long,
        resultingText: String,
        message: KeyboardMessage?,
        taggedGeneration: Long?,
        taggedEpoch: Long?,
        currentText: String?
    ): List<KeyboardMessage> {
        val result = trackSentInner(
            seq, resultingText, message,
            taggedGeneration, taggedEpoch, currentText
        )
        clearResetDivergedIfResolved()
        return result
    }

    private fun trackSentInner(
        seq: Long,
        resultingText: String,
        message: KeyboardMessage?,
        taggedGeneration: Long?,
        taggedEpoch: Long?,
        currentText: String?
    ): List<KeyboardMessage> {
        // Untagged track: if a retained outcome for this seq exists from
        // before a boundary, this is that message's late track and reconciles
        // against it; otherwise it is a current-session send.
        val candidateGenerations = (
            earlyRejections.keys.filter { it.second == seq }.map { it.first } +
                orphanPending.keys.filter { it.second == seq }.map { it.first } +
                untrackedAckSeqsBySession.entries
                    .filter { seq in it.value }.map { it.key } +
                resolvedKeys.filter { it.seq == seq }
                    .map { it.sessionGeneration }
            ).distinct()
        val sessionGeneration = taggedGeneration
            ?: candidateGenerations.minOrNull()
            ?: currentSessionGeneration
        val messageEpoch = taggedEpoch
            ?: earlyRejections[sessionGeneration to seq]?.epochAtReceipt
            ?: orphanPending[sessionGeneration to seq]?.epoch
            ?: resolvedKeys.firstOrNull {
                it.sessionGeneration == sessionGeneration && it.seq == seq
            }?.epoch
            ?: untrackedAckEpochBySession[sessionGeneration]
            ?: epoch
        val key = sessionGeneration to seq
        val messageKey = MessageKey(sessionGeneration, messageEpoch, seq)
        // Duplicate track of an already-recorded or resolved message: the
        // first record stands.
        val duplicateTrack = resolvedKeys.any {
            it.sessionGeneration == sessionGeneration &&
                it.seq == seq
        } ||
            (sessionGeneration == currentSessionGeneration &&
                pending[seq]?.epoch == messageEpoch) ||
            orphanPending[key]?.epoch == messageEpoch
        // A settled partial's late track carries its exact identity, whatever
        // the capture guessed: retain it so a same-seq ack arriving after
        // this track can replace the partial effect with the full effect.
        val settledPartial = settledEarlyPartials[key]
            ?.takeIf { !it.consumed }
        if (settledPartial != null && message != null) {
            settledPartial.trackedMessage = message
            settledPartial.trackedEpoch = messageEpoch
        }
        if (duplicateTrack &&
            settledPartial?.ackReceived != true
        ) {
            if (message != null &&
                generatedUntracked.containsKey(message)
            ) {
                unregisterGenerated(
                    message, sessionGeneration, resultingText
                )
            }
            // A declaration chunk whose rejection raced ahead of this track
            // and was settled (by the marked ack revealing the exact box, a
            // boundary, or a reset) before the track arrived: the tombstone
            // above drops the track.
            val settledEarly = settledPartial?.early
            val declarationGroup = message?.let {
                declarationGroupByMessage[it]
            }
            val resolvedDuplicate = resolvedKeys.any {
                it.sessionGeneration == sessionGeneration &&
                    it.seq == seq
            }
            val stillWatched = message != null &&
                (pending.values.any {
                    it.message === message
                } || orphanPending.values.any {
                    it.message === message
                })
            if (message != null &&
                declarationGroup != null &&
                resolvedDuplicate && !stillWatched &&
                (settledEarly == null ||
                    settledEarly.appliedKeys == 0)
            ) {
                val group = if (
                    settledEarly == null ||
                    (settledEarly.appliedBackspaces == 0 &&
                        settledEarly.appliedText.isEmpty())
                ) {
                    failDeclarationChunk(message)
                } else {
                    foldDeclarationChunk(message)
                }
                // A reset at the exact box counted this settled record as its
                // unknown outcome and armed the diverged guard over it.
                if (group != null &&
                    ackedBaseline == group.boxText &&
                    baseline == ackedBaseline &&
                    resetDivergedDeclaredBox == ackedBaseline
                ) {
                    resetGuardSettledKeys.remove(key)
                    clearResetDivergedIfResolved()
                }
                clearAwaitingIfDeclarationResolvedExact(
                    group, currentText
                )
                // The group resolved exact but the box this track reports has
                // since moved, with nothing in flight toward it: the moved
                // remainder is not confirmed.
                if (group?.resolved == true &&
                    currentText != null
                ) {
                    val pendingText = pendingTextEntries()
                    if (pendingText.isNotEmpty() ||
                        hasComposeChainLandingElsewhere()
                    ) {
                        // A generated / orphan Compose chain landing
                        // elsewhere is the same unknown landing as a pending
                        // text: the exact box must not erase the debt beside
                        // it either.
                        movedBoxDebtText = currentText
                    } else if (currentText == ackedBaseline) {
                        movedBoxDebtText = null
                    } else if (baseline == ackedBaseline) {
                        awaitingResync = true
                    }
                }
            }
            return emptyList()
        }
        // This track accounts for one generated message and, if its ack raced
        // ahead, for that untracked ack seq specifically.
        val wasUntrackedAck =
            untrackedAckSeqsBySession[sessionGeneration]
                ?.remove(seq) == true
        if (untrackedAckSeqsBySession[sessionGeneration]
                ?.isEmpty() == true
        ) {
            untrackedAckSeqsBySession.remove(sessionGeneration)
        }
        unregisterGenerated(message, sessionGeneration, resultingText)
        if (sessionGeneration == currentSessionGeneration &&
            seq > highestTrackedSeq
        ) {
            highestTrackedSeq = seq
        }
        val orphan = sessionGeneration != currentSessionGeneration ||
            messageEpoch != epoch
        val entry = Pending(
            resultingText, message, sessionGeneration, messageEpoch,
            predecessorBase(sessionGeneration, messageEpoch, seq)
        )
        val early = earlyRejections.remove(key)
        if (early != null) {
            resolvedKeys.add(messageKey)
            // A text-only early rejection tracked now is retained as a
            // settled record with its exact identity, folded or not: a same-
            // seq ack after this track (or one already arrived while a
            // declaration over it was.
            if (early.appliedKeys == 0 && message != null &&
                message !is KeyboardMessage.Key &&
                (early.folded || early.ackReceived)
            ) {
                if (settledPartial == null) {
                    retainSettledPartial(key, early)
                }
                val retained = settledEarlyPartials[key]
                if (retained != null) {
                    retained.trackedMessage = message
                    retained.trackedEpoch = messageEpoch
                }
                if (early.ackReceived && retained != null) {
                    retained.ackReceived = true
                    reseedSettledPartial(key, retained)
                    val revealed = advanceAcked(
                        entry, seq,
                        allowDeclaredOverride = true
                    )
                    if (revealed) {
                        retained.consumed = true
                        settledEarlyPartials.remove(key)
                        staleMarkedAckKeys.add(key)
                    }
                    ackSupersededFolded.remove(key)
                    needsReclaim = true
                    awaitingResync =
                        hasAckedMarkedIncompleteGroup() ||
                            (currentText != null &&
                                currentText != ackedBaseline) ||
                            hasUntrackedAck() ||
                            hasUnsettledKeys() ||
                            hasUnknownOrphanText()
                    if (awaitingResync) {
                        baseline = ackedBaseline
                    }
                    return emptyList()
                }
            }
            // A tracked resend discharges its own owed debt in this branch
            // too, folded or not, whatever part applied: the remainder below
            // becomes a fresh debt.
            removeOwedForTracked(message)
            if (early.folded) {
                // Applied text already folded into the acked baseline at
                // receipt / the boundary; only the owed-key remainder was
                // unknowable until the message itself was tracked.
                if (resetDivergedUnknownOutcome &&
                    early.appliedKeys > 0 &&
                    early.appliedBackspaces == 0 &&
                    early.appliedText.isEmpty() &&
                    ackedBaseline == resetDivergedDeclaredBox &&
                    resetDivergedChainBase != null
                ) {
                    ackedBaseline = resetDivergedChainBase!!
                    baseline = ackedBaseline
                    declaredEpoch = null
                }
                needsReclaim = true
                // An early rejection folded before this track reconciles
                // here, not in applyRejection: a full rejection folded at a
                // boundary (foldEarlyRejections marks the full record
                // folded=true.
                val declarationGroup = if (message != null &&
                    early.appliedKeys == 0
                ) {
                    if (early.appliedBackspaces == 0 &&
                        early.appliedText.isEmpty()
                    ) {
                        failDeclarationChunk(message)
                    } else {
                        foldDeclarationChunk(message)
                    }
                } else {
                    null
                }
                val owed = owedFromPartialKey(entry, early.appliedKeys)
                if (owed.isEmpty() && pending.isEmpty()) {
                    // No keys owed: settle awaiting against the box (or,
                    // without it, against the rejected message's resulting
                    // text: a remainder still differs from the acked
                    // baseline).
                    awaitingResync = when {
                        hasUntrackedAck() || hasEarlyOwedKeyRemainder() ||
                            hasUnsettledKeys() ||
                            hasUnknownOrphanText() ||
                            hasAckedMarkedIncompleteGroup() -> true
                        currentText != null ->
                            currentText != ackedBaseline
                        message is KeyboardMessage.Key ->
                            hasUnresolvedEarlyPartial()
                        else -> resultingText != ackedBaseline ||
                            hasUnresolvedEarlyPartial()
                    }
                    if (!awaitingResync) {
                        baseline = ackedBaseline
                        resyncArmed = false
                    } else if (currentText != null &&
                        currentText == ackedBaseline
                    ) {
                        baseline = ackedBaseline
                    }
                }
                // Exact landing beside the marked ack, with nothing unknown
                // left: clean, as on the tracked-rejection path.
                clearAwaitingIfDeclarationResolvedExact(
                    declarationGroup, currentText
                )
                // A folded full text rejection settles the same exact way as
                // an unfolded one: the settle above keys awaiting on the
                // rejected resulting text when no box is reported.
                if (owed.isEmpty() &&
                    early.appliedBackspaces == 0 &&
                    early.appliedText.isEmpty() &&
                    early.appliedKeys == 0
                ) {
                    settleFullRejectionExact(
                        message, currentText,
                        earlyTrack = true,
                        order = Order(messageEpoch, seq)
                    )
                }
                return registerGenerated(owed)
            }
            return registerGenerated(
                applyRejection(
                    entry, seq,
                    early.appliedBackspaces, early.appliedText,
                    early.appliedKeys, orphan,
                    currentText = currentText
                )
            )
        }
        if (seq <= ackedSeqFor(sessionGeneration)) {
            // The ack raced ahead of tracking (possibly across a boundary):
            // already confirmed on the PC.
            resolvedKeys.add(messageKey)
            // A declaration made while this ack was untracked (reset with a
            // changed box) was made without knowing the landed text.
            removeOwedForTracked(message)
            // Settled partial superseded by its same-seq ack: re-install its
            // snapshot context first, so the full effect replaces the partial
            // effect in wire order beside any sibling landing, even after the
            // capture cleared.
            if (settledPartial?.ackReceived == true) {
                reseedSettledPartial(key, settledPartial)
            }
            val revealed = advanceAcked(
                entry, seq,
                allowDeclaredOverride = key in ackSupersededFolded ||
                    wasUntrackedAck
            )
            if (revealed && settledPartial?.ackReceived == true) {
                settledPartial.consumed = true
                settledEarlyPartials.remove(key)
                if (declarationGroups.any {
                        key in it.ackedMarkedKeys
                    }
                ) {
                    staleMarkedAckKeys.add(key)
                }
            }
            ackSupersededFolded.remove(key)
            // Settle even when awaiting was false: a reset may have declared
            // the box clean before this ack was known untracked.
            if (pending.isEmpty() &&
                (awaitingResync || wasUntrackedAck ||
                    resultingText != ackedBaseline)
            ) {
                if (currentText != null) {
                    if (currentText == ackedBaseline) {
                        settleEarlyTextRejections()
                    }
                    baseline = ackedBaseline
                    awaitingResync = currentText != ackedBaseline ||
                        hasUnsettledKeys() || hasUnknownOrphanText() ||
                        hasUntrackedAck() || hasEarlyOwedKeyRemainder() ||
                        divergedResetBlocksDiff() ||
                        hasAckedMarkedIncompleteGroup() ||
                        (hasUnresolvedEarlyPartial() &&
                            currentText != ackedBaseline)
                    resyncArmed = awaitingResync && resyncArmed
                } else if (resultingText != ackedBaseline &&
                    message !is KeyboardMessage.Key
                ) {
                    awaitingResync = true
                    baseline = ackedBaseline
                } else if (baseline == ackedBaseline &&
                    !hasUnsettledKeys() && !hasUnknownOrphanText() &&
                    !hasUntrackedAck() && !hasEarlyOwedKeyRemainder() &&
                    !hasUnresolvedEarlyPartial() &&
                    !divergedResetBlocksDiff() &&
                    !hasAckedMarkedIncompleteGroup()
                ) {
                    awaitingResync = false
                    resyncArmed = false
                } else if (orphan) {
                    if (wasUntrackedAck &&
                        baseline != ackedBaseline
                    ) {
                        awaitingResync = true
                    }
                    baseline = ackedBaseline
                }
            }
            return emptyList()
        }
        removeOwedForTracked(message)
        if (orphan) {
            // Sent before a boundary, outcome still unknown: watch it as an
            // orphan so its ack/rejection reconciles the acked baseline,
            // never as new-session pending a same-seq ack could falsely
            // confirm.
            if (!resetDivergedUnknownOutcome) {
                groupBaseAcked.putIfAbsent(
                    sessionGeneration to messageEpoch, ackedBaseline
                )
            }
            orphanPending[key] = entry
            recomputeOrphanBases(sessionGeneration, messageEpoch)
            // The unknown outcome only becomes known at this late track,
            // possibly after a clean reconnect already declared the session
            // clean; arm awaiting now so it is never declared-clean while
            // unsettled, key or text.
            if (message !is KeyboardMessage.Key &&
                declaredEpoch != null && messageEpoch < declaredEpoch!!
            ) {
                declaredEpoch = null
            }
            awaitingResync = true
            return emptyList()
        }
        pending[seq] = entry
        recomputePendingBases()
        return emptyList()
    }

    @Synchronized
    fun unackedCount(): Int = pending.size

    // Rejections

    /**
     * The PC rejected a message. [appliedBackspaces]/[appliedText]/
     * [appliedKeys] say how much of it already landed (partial injection):
     * the acked baseline advances by exactly that much.
     */
    @Synchronized
    fun onRejected(
        seq: Long?,
        appliedBackspaces: Int = 0,
        appliedText: String = "",
        appliedKeys: Int = 0,
        sessionGeneration: Long? = null,
        currentText: String? = null
    ): List<KeyboardMessage> {
        val generation = sessionGeneration ?: currentSessionGeneration
        if (seq == null) {
            // Claim/feature error: applies to the whole sender.
            movePendingToOrphan()
            baseline = ackedBaseline
            // Rolled back: the next diff is a new chain, not a continuation
            // of the rejected one.
            currentTextChainId = ++nextTextChainId
            awaitingResync = true
            needsReclaim = true
            return emptyList()
        }
        if (seq <= 0 || seq == ackedSeqFor(generation)) {
            // This very seq already acked: a duplicate rejection must not
            // roll the baseline back and duplicate confirmed text.
            return emptyList()
        }
        val entry = if (generation == currentSessionGeneration) {
            pending[seq] ?: orphanPending[generation to seq]
        } else {
            orphanPending[generation to seq]
        }
        if (entry != null) {
            // Rolled back below: the next diff is a new chain, not a
            // continuation of the rejected one.
            currentTextChainId = ++nextTextChainId
            return registerGenerated(
                applyRejection(
                    entry, seq, appliedBackspaces, appliedText,
                    appliedKeys,
                    orphan = generation != currentSessionGeneration ||
                        entry.epoch != epoch,
                    trackedRejection = true,
                    currentText = currentText
                )
            )
        }
        // A declaration chunk consumed by a dependent fragment's ack,
        // rejecting after that ack: no pending entry remains, but the
        // fragment ack confirmed only its effect on the real PC text.
        val consumedChunk =
            declarationChunkBySeq[generation to seq]
        val consumedGroup = consumedChunk
            ?.let { declarationGroupByMessage[it] }
        if (consumedChunk != null &&
            consumedGroup != null &&
            appliedKeys == 0
        ) {
            markBrokenDeclarationChain(consumedGroup)
            if (recomputeDependentAcked(
                    consumedGroup,
                    appliedBackspaces, appliedText,
                    orphan = generation !=
                        currentSessionGeneration,
                    failedChunk = consumedChunk
                )
            ) {
                currentTextChainId = ++nextTextChainId
                if (appliedBackspaces == 0 &&
                    appliedText.isEmpty()
                ) {
                    failDeclarationChunk(consumedChunk)
                } else {
                    foldDeclarationChunk(consumedChunk)
                }
                declarationChunkBySeq
                    .remove(generation to seq)
                clearResetDivergedIfResolved()
                return emptyList()
            }
        }
        // A generic Live predecessor consumed by a same-chain fragment's ack,
        // rejecting after that ack: no pending entry remains, but the
        // fragment ack confirmed only its effect on the real PC text.
        val consumedPredecessor =
            chainDependentPredecessorBySeq[generation to seq]
        if (consumedPredecessor != null &&
            appliedKeys == 0
        ) {
            markBrokenChainOf(
                consumedPredecessor, seq, generation
            )
            if (recomputeChainDependentAcked(
                    consumedPredecessor,
                    appliedBackspaces, appliedText,
                    orphan = generation !=
                        currentSessionGeneration
                )
            ) {
                chainDependentPredecessorBySeq
                    .remove(generation to seq)
                clearResetDivergedIfResolved()
                return emptyList()
            }
        }
        if (resolvedKeys.any {
                it.sessionGeneration == generation && it.seq == seq
            }
        ) {
            // Already tracked and resolved (stale/duplicate, or superseded by
            // a resync batch): acting on it would clear the resync batch's
            // pending entries and roll the baseline back.
            return emptyList()
        }
        if ((generation to seq) in earlyRejections) {
            // Duplicate of a rejection that already raced ahead of trackSent
            // (and may already have folded at a boundary): the first record
            // stands.
            return emptyList()
        }
        if (supersededOldGeneration(generation)) {
            // Untracked message from an older session, already superseded by
            // a later epoch's confirmed baseline: resolved, like a tombstoned
            // orphan.
            return emptyList()
        }
        // Not tracked yet: the rejection raced ahead of trackSent.
        val (capturedIdentity, identityAmbiguous) =
            captureEarlyRejectionIdentity(
                generation, appliedBackspaces, appliedText,
                appliedKeys
            )
        // Early full text rejection in this generation with no reset capture
        // standing: the remainder blocks diffs until the late track (see the
        // branch below).
        val blocksDiffUntilTrack = appliedBackspaces == 0 &&
            appliedText.isEmpty() && appliedKeys == 0 &&
            generation == currentSessionGeneration &&
            capturedIdentity != null &&
            capturedIdentity !is KeyboardMessage.Key &&
            !(resetDivergedChainBase != null &&
                ackedBaseline == resetDivergedDeclaredBox)
        earlyRejections[generation to seq] = EarlyRejection(
            appliedBackspaces, appliedText, appliedKeys,
            generation, epoch,
            message = capturedIdentity,
            identityAmbiguous = identityAmbiguous,
            blocksDiffUntilTrack = blocksDiffUntilTrack
        )
        // A declaration chunk rejected before its track breaks the Live
        // fragments chained on its box at receipt, not only at the late
        // track: a pending fragment's ack in between must apply its wire
        // effect onto the real.
        if (!identityAmbiguous) {
            capturedIdentity
                ?.let { declarationGroupByMessage[it] }
                ?.let { markBrokenDeclarationChain(it) }
            // A generic Live predecessor rejected before its track breaks its
            // same-chain fragments at receipt the same way: a pending /
            // orphan fragment acking before the late track applies only its
            // wire effect.
            markBrokenChainOf(
                capturedIdentity, seq, generation
            )
        }
        // The rejected chain is broken: a diff generated after this receipt
        // is a new chain beside any still-unknown messages of the rejected
        // one.
        currentTextChainId = ++nextTextChainId
        if (appliedKeys > 0 || appliedBackspaces > 0 ||
            appliedText.isNotEmpty()
        ) {
            // Partly applied: a remainder is owed / not sent even though its
            // exact size needs the message.
            val ackedBefore = ackedBaseline
            foldEarlyRejections(generation)
            if (generation == currentSessionGeneration) {
                val later = pending.entries.filter { it.key > seq }
                later.forEach { (laterSeq, laterEntry) ->
                    orphanPending[generation to laterSeq] = laterEntry
                }
                pending.keys.removeAll(later.map { it.key }.toSet())
            }
            // Roll back only when the fold was not superseded by a later
            // confirmed baseline: then the acked baseline already is the
            // confirmed state and the baseline must stay with it.
            if (ackedBaseline != ackedBefore ||
                ackedMessageOrder == Order(epoch, seq) ||
                generation != currentSessionGeneration
            ) {
                baseline = ackedBaseline
            } else if (appliedKeys > 0 &&
                generation == currentSessionGeneration &&
                pending.isEmpty()
            ) {
                // Key-only partial: no text folded, but the baseline must not
                // stay ahead of the acked text on the rejected chain's
                // account.
                baseline = ackedBaseline
            }
            awaitingResync = true
            needsReclaim = true
            if (generation != currentSessionGeneration) {
                // The boundary already passed: surface the not-sent state for
                // the user's Resync tap.
                baseline = ackedBaseline
                resyncArmed = true
            } else {
                // Same generation: a fresh Live edit may go out with the
                // corrected diff, as after a tracked rejection.
                resyncArmed = false
            }
            // Rejection is a resolution path for the diverged-reset flag when
            // text folded: the acked baseline is now the real applied PC
            // state (folded from the chain base, see [foldEarlyRejections]).
            if (resetDivergedUnknownOutcome &&
                (appliedBackspaces > 0 || appliedText.isNotEmpty()) &&
                !hasUnknownOutcomeExceptEarly(generation, seq)
            ) {
                resetDivergedUnknownOutcome = false
                clearResetCapture()
                declaredEpoch = null
            }
        } else if (resetDivergedChainBase != null &&
            ackedBaseline == resetDivergedDeclaredBox
        ) {
            // Full rejection before the late track, after a reset declared
            // the acked baseline ahead of the chain base (safe reset
            // included, flag not armed): nothing landed.
            val generatedKeys = generatedUntracked.entries.filter {
                it.value == generation &&
                    it.key is KeyboardMessage.Key &&
                    (it.key as KeyboardMessage.Key).owedTag == null
            }
            // An unregistered full key (no captured identity) may owe its
            // whole count too, under the same early-key classification as
            // [EarlyRejection.mayOweKeys].
            val mayOweKeys = generatedKeys.isNotEmpty() ||
                capturedIdentity == null
            val keyAtDeclaredBox = generatedKeys.isNotEmpty() &&
                generatedKeys.all {
                    it.key.resultingText ==
                        resetDivergedDeclaredBox
                }
            if (!keyAtDeclaredBox) {
                revertDeclaredBoxToChainBase()
            }
            awaitingResync = true
            needsReclaim = true
            resyncArmed = generation != currentSessionGeneration
            if (mayOweKeys ||
                hasUnknownOutcomeExceptEarly(generation, seq)
            ) {
                resetDivergedUnknownOutcome = true
            } else {
                resetDivergedUnknownOutcome = false
                clearResetCapture()
            }
        } else if (capturedIdentity == null ||
            (capturedIdentity as? KeyboardMessage.Key)
                ?.let { it.payload.count > appliedKeys } == true
        ) {
            // Full rejection of a direct key, before the late track: the
            // whole count is owed but only the track can surface it, exactly
            // as a partial key remainder.
            awaitingResync = true
            needsReclaim = true
            resyncArmed = generation != currentSessionGeneration
        } else if (blocksDiffUntilTrack) {
            // Early full text rejection, same generation, no reset capture:
            // nothing landed, so the baseline rolls back to the acked text at
            // receipt (never staying at the rejected message's resulting
            // text.
            baseline = ackedBaseline
            awaitingResync = true
            needsReclaim = true
            resyncArmed = false
        } else if (generation != currentSessionGeneration) {
            foldEarlyRejections(generation)
            baseline = ackedBaseline
            awaitingResync = true
            resyncArmed = true
            needsReclaim = true
        }
        return emptyList()
    }

    private fun owedFromPartialKey(
        entry: Pending,
        appliedKeys: Int
    ): List<KeyboardMessage> {
        val message = entry.message as? KeyboardMessage.Key
            ?: return emptyList()
        val remaining = message.payload.count - appliedKeys
        if (remaining <= 0) return emptyList()
        return addOwed(
            KeyboardMessage.Key(
                KeyPayload(message.payload.key, remaining),
                message.resultingText
            )
        )
    }

    // Caller holds the sender lock.
    private fun applyRejection(
        entry: Pending,
        seq: Long,
        appliedBackspaces: Int,
        appliedText: String,
        appliedKeys: Int,
        orphan: Boolean,
        trackedRejection: Boolean = false,
        currentText: String? = null
    ): List<KeyboardMessage> {
        resolvedKeys.add(
            MessageKey(entry.sessionGeneration, entry.epoch, seq)
        )
        // This message's own outcome is settling: its broken-chain marking is
        // spent, lifting the Resync / Live block beside it once the rejection
        // below has folded its applied part.
        entry.message?.let { message ->
            brokenDeclarationChainMessages.remove(message)
        }
        // A full Resync rejection confirms no declaration, so it supersedes
        // no settled snapshot; a partial fold below supersedes nothing
        // either, however the group resolves.
        val declarationGroup = if (
            appliedBackspaces == 0 && appliedText.isEmpty()
        ) {
            entry.message?.let { failDeclarationChunk(it) }
        } else {
            entry.message?.let {
                declarationGroupByMessage[it]
            }?.also { group ->
                // A partly applied declaration chunk breaks its dependent
                // Live fragments here too, before any superseded-ack return
                // below can skip the fold that would otherwise mark them.
                if (entry.message?.let { message ->
                        group.landedMessages
                            .containsIdentity(message)
                    } != true
                ) {
                    markBrokenDeclarationChain(group)
                }
            }
        }
        val resend = owedFromPartialKey(entry, appliedKeys)
        val order = Order(entry.epoch, seq)
        val declared = declaredEpoch
        // A newer recorded effect is not a superseding ack: beside a partial
        // sibling folded first (or an acked sibling recorded beside this
        // still-unknown message) this partial rebuilds in wire order.
        val newerMessageAcked = ackedMessageOrder > order &&
            (declared == null || ackedMessageOrder.epoch >= declared) &&
            !((appliedBackspaces > 0 ||
                appliedText.isNotEmpty()) &&
                cumulativeContextCurrent())
        // Remove the rejected entry wherever it lives; later entries of the
        // same chain stay watched as orphans.
        if (entry.sessionGeneration == currentSessionGeneration) {
            pending.remove(seq)
            val later = pending.entries.filter { it.key > seq }
            later.forEach { (laterSeq, laterEntry) ->
                orphanPending[entry.sessionGeneration to laterSeq] =
                    laterEntry
            }
            pending.keys.removeAll(later.map { it.key }.toSet())
        }
        orphanPending.remove(entry.sessionGeneration to seq)
        // A generic Live predecessor that did not land in full breaks its
        // same-chain fragments wherever they now stand (the later entries
        // just moved to orphan watch included): their ack applies only the
        // wire effect onto.
        if (declarationGroup == null) {
            markBrokenChainOf(
                entry.message, seq,
                entry.sessionGeneration
            )
            // A fragment that already acked beside this predecessor
            // recomputes from its effect instead of the chain end standing
            // false-clean over the missing remainder.
            if (recomputeChainDependentAcked(
                    entry.message,
                    appliedBackspaces, appliedText, orphan
                )
            ) {
                clearResetDivergedIfResolved()
                return resend
            }
        }
        if (newerMessageAcked) {
            // The newer ack may be a Live fragment chained on this
            // declaration's box, acked before the declaration's failure was
            // recorded: recompute from its fragment effect instead of leaving
            // the declared chain end.
            if (declarationGroup != null &&
                recomputeDependentAcked(
                    declarationGroup,
                    appliedBackspaces, appliedText, orphan,
                    failedChunk = entry.message
                )
            ) {
                clearResetDivergedIfResolved()
                return resend
            }
            // A later message already confirmed the full text; this partial
            // rejection is superseded and must not regress the acked baseline
            // or re-arm resync.
            if (resetDivergedUnknownOutcome) {
                baseline = ackedBaseline
            }
            // A full rejection superseded by that ack (a declaration landing
            // exactly beside an early Compose rejection, its late track
            // arriving after the declaration ack) still settles the baseline
            // / awaiting exactly.
            if (appliedBackspaces == 0 &&
                appliedText.isEmpty() && appliedKeys == 0
            ) {
                settleFullRejectionExact(
                    entry.message, currentText,
                    earlyTrack = !trackedRejection,
                    order = order
                )
            }
            clearResetDivergedIfResolved()
            return resend
        }
        // Fold from the chain base, never the declared box: an entry whose
        // recorded base is the diverged reset's declaration was reconstructed
        // after the reset, so its real base is the captured chain base.
        val foldBase = if (entry.message?.let { message ->
                brokenDeclarationChainMessages
                    .containsKey(message)
            } == true && !resetLandingConfirmed
        ) {
            ackedBaseline
        } else if (resetLandingConfirmed &&
            resetDivergedChainBase != null
        ) {
            resetDivergedChainBase!!
        } else if (entry.baseAckedText ==
                resetDivergedDeclaredBox &&
            resetDivergedChainBase != null &&
            (resetDivergedUnknownOutcome ||
                (ackedBaseline == resetDivergedDeclaredBox &&
                    !hasUntrackedAck()))
        ) {
            resetDivergedChainBase!!
        } else {
            entry.baseAckedText
        }
        var foldOrigin: String? = null
        when (entry.message) {
            is KeyboardMessage.Edit, null -> {
                if (appliedBackspaces > 0 || appliedText.isNotEmpty()) {
                    // Recorded as a cumulative effect beside an acked /
                    // unknown sibling, so the landing rebuilds in wire order
                    // however the reveals are permuted.
                    val folded = foldPartialApplied(
                        entry.sessionGeneration, seq, entry.epoch,
                        appliedBackspaces, appliedText,
                        foldBase, entry.message
                    )
                    ackedBaseline = folded.first
                    foldOrigin = folded.second
                    if (order > ackedMessageOrder) {
                        ackedMessageOrder = order
                    }
                }
            }
            is KeyboardMessage.Insert -> {
                if (appliedText.isNotEmpty()) {
                    val folded = foldPartialApplied(
                        entry.sessionGeneration, seq, entry.epoch,
                        0, appliedText, foldBase, entry.message
                    )
                    ackedBaseline = folded.first
                    foldOrigin = folded.second
                    if (order > ackedMessageOrder) {
                        ackedMessageOrder = order
                    }
                }
            }
            is KeyboardMessage.Key -> Unit // text baseline unchanged
        }
        // Nothing text-applied (full rejection, or a direct key): if the
        // acked baseline is still a reset's declared box, the real PC text is
        // the chain base.
        var revertedDeclared = false
        if (appliedBackspaces == 0 && appliedText.isEmpty()) {
            val keyAtDeclaredBox =
                entry.message is KeyboardMessage.Key &&
                    entry.resultingText == resetDivergedDeclaredBox
            val confirmedLanding =
                declarationGroup?.ackedMarkedKeys
                    ?.isNotEmpty() == true ||
                    ackedBaselineConfirmedLanding()
            if (!keyAtDeclaredBox && !confirmedLanding) {
                revertedDeclared = revertDeclaredBoxToChainBase()
            }
            if (!revertedDeclared && !confirmedLanding &&
                entry.message !is KeyboardMessage.Key &&
                ackedBaseline == entry.resultingText &&
                foldBase != ackedBaseline
            ) {
                ackedBaseline = foldBase
                baseline = ackedBaseline
                revertedDeclared = true
                if (resetDivergedChainBase == null) {
                    resetDivergedChainBase = foldBase
                    resetDivergedDeclaredBox = entry.resultingText
                }
            }
        }
        declaredEpoch = null
        // Later orphan entries of this chain were computed against the
        // rejected message's full result; their base is now the partial PC
        // state.
        val group = entry.sessionGeneration to entry.epoch
        groupBaseAcked[group] = ackedBaseline
        if (orphanPending.values.any {
                it.sessionGeneration == entry.sessionGeneration &&
                    it.epoch == entry.epoch
            }
        ) {
            recomputeOrphanBases(entry.sessionGeneration, entry.epoch)
        }
        baseline = ackedBaseline
        awaitingResync = true
        if (orphan) resyncArmed = true
        needsReclaim = true
        // Retain a tracked text rejection as a settled record with its exact
        // identity, as an early rejection settling does: a same-seq ack after
        // this rejection proves the full message landed and must replace the
        // applied.
        val rejectedMessage = entry.message
        if (rejectedMessage != null &&
            rejectedMessage !is KeyboardMessage.Key &&
            appliedKeys == 0 &&
            (entry.sessionGeneration to seq) !in
                settledEarlyPartials
        ) {
            retainSettledPartial(
                entry.sessionGeneration to seq,
                EarlyRejection(
                    appliedBackspaces, appliedText, 0,
                    entry.sessionGeneration, entry.epoch,
                    folded = true,
                    message = rejectedMessage,
                    foldedOrigin = foldOrigin ?: ackedBaseline
                )
            )
            settledEarlyPartials[
                entry.sessionGeneration to seq
            ]?.let { retained ->
                retained.trackedMessage = rejectedMessage
                retained.trackedEpoch = entry.epoch
                retained.trackedRejection = trackedRejection
            }
        }
        // A revert that leaves another outcome unknown arms the guard (a safe
        // capture had it unarmed): the baseline now sits at the chain base.
        if (revertedDeclared && hasUnknownOutcome()) {
            resetDivergedUnknownOutcome = true
        }
        // Rejection resolution path for the diverged-reset flag: clears once
        // no unknown outcome remains (later chain orphans keep it armed).
        clearResetDivergedIfResolved()
        // A full text rejection over the exact box (a Compose insert whose
        // text stays in the compose box, a Live edit whose box moved back to
        // the acked text.
        if (appliedBackspaces == 0 &&
            appliedText.isEmpty() && appliedKeys == 0
        ) {
            settleFullRejectionExact(
                entry.message, currentText,
                earlyTrack = !trackedRejection,
                order = order
            )
        }
        // This rejection resolved its declaration group exactly on the box (a
        // fold beside an earlier marked ack, or a full rejection over a
        // marked exact landing): clean, not stuck awaiting.
        clearAwaitingIfDeclarationResolvedExact(
            declarationGroup, currentText
        )
        return resend
    }

    /**
     * A batch could not be sent at all (no session, write failure, outbound
     * rate limit).
     */
    @Synchronized
    fun onSendFailed(
        sessionGeneration: Long? = null,
        failedMessages: List<KeyboardMessage> = emptyList()
    ) {
        // Failed messages will never track: unregister their generated
        // identities (already-tracked chunks are no longer registered, so a
        // partial batch cannot eat another batch's count).
        var wholeGenerationFailed: List<KeyboardMessage> =
            emptyList()
        val failedOrders =
            IdentityHashMap<KeyboardMessage, Long>()
        failedMessages.forEach { message ->
            generatedOrder[message]?.let {
                failedOrders[message] = it
            }
        }
        if (failedMessages.isEmpty()) {
            val generation = sessionGeneration
                ?: currentSessionGeneration
            val failedIdentities = generatedUntracked.entries
                .filter { it.value == generation }
                .map { it.key }
            wholeGenerationFailed = failedIdentities
            generatedUntracked.entries
                .removeAll { it.value == generation }
            failedIdentities.forEach { generatedOrder.remove(it) }
            untrackedAckSeqsBySession.remove(generation)
            // A failed Resync diff confirms no declaration: its marked
            // records stay ordinary settled / early records, never dropped at
            // generation.
            val failedResync = resyncMessageIdentities.entries
                .filter { it.value == generation }
                .map { it.key }
            resyncMessageIdentities.entries
                .removeAll { it.value == generation }
            failedResync.forEach { message ->
                resyncSupersededEarlyKeys.remove(message)
                declarationGroupByMessage[message]?.let { group ->
                    if (!group.landedMessages
                            .containsIdentity(message) &&
                        !group.foldedMessages
                            .containsIdentity(message)
                    ) {
                        // The declaration never landed: Live fragments
                        // chained on its box are broken, however their own
                        // batch fares.
                        markBrokenDeclarationChain(group)
                        group.failedMessages
                            .addIdentity(message)
                    }
                    resolveDeclarationGroupIfDone(group)
                }
            }
            // Fragments in the failed generation will never ack: their
            // dependent / broken markings are spent with the failure.
            failedIdentities.forEach { message ->
                declarationDependentMessages.remove(message)
                brokenDeclarationChainMessages.remove(message)
                dependentAckedOrders.remove(message)
            }
        } else {
            failedMessages.forEach { message ->
                unregisterGenerated(
                    message,
                    sessionGeneration ?: currentSessionGeneration
                )
                resyncMessageIdentities.remove(message)
                val group = declarationGroupByMessage[message]
                if (group != null) {
                    // A chunk already landed / folded stays landed: failing
                    // the batch that carried it (a later chunk cancelled at
                    // the send moment) must not un-land its prefix.
                    if (!group.landedMessages
                            .containsIdentity(message) &&
                        !group.foldedMessages
                            .containsIdentity(message)
                    ) {
                        // The declaration never landed: Live fragments
                        // chained on its box are broken (a queued one cancels
                        // at its send moment, a sent one acks by its fragment
                        // effect), never false-clean.
                        markBrokenDeclarationChain(group)
                        group.failedMessages
                            .addIdentity(message)
                    }
                    resolveDeclarationGroupIfDone(group)
                    if (group.resolved) {
                        group.messages.forEach {
                            resyncSupersededEarlyKeys.remove(it)
                        }
                    }
                } else {
                    resyncSupersededEarlyKeys.remove(message)
                }
                // A failed fragment will never ack: its dependent / broken
                // markings are spent.
                declarationDependentMessages.remove(message)
                brokenDeclarationChainMessages.remove(message)
                dependentAckedOrders.remove(message)
            }
        }
        // A generic Live predecessor that never went out breaks its same-
        // chain fragments still standing (a queued copy cancels at its send
        // moment, a sent copy acks by its wire effect).
        val failedOriginals = failedMessages.ifEmpty {
            wholeGenerationFailed
        }
        failedOriginals.forEach { message ->
            if (declarationGroupByMessage[message] == null) {
                val failedSeq = pending.entries
                    .firstOrNull {
                        it.value.message === message
                    }?.key ?: orphanPending.entries
                    .firstOrNull {
                        it.value.message === message
                    }?.key?.second
                markBrokenChainOf(
                    message, failedSeq,
                    sessionGeneration
                        ?: currentSessionGeneration,
                    failedOrders[message]
                )
                recomputeChainDependentAcked(
                    message, 0, "",
                    orphan = sessionGeneration != null &&
                        sessionGeneration !=
                            currentSessionGeneration
                )
            }
        }
        failedMessages.forEach { releaseOwedClaim(it) }
        // A blocking early full text rejection whose exact message failed to
        // send is resolved by the failure: no late track will come for it, so
        // retaining the record would block diffs forever.
        val resolvedEarly = mutableListOf<
            Pair<Pair<Long, Long>, KeyboardMessage.Key?>
            >()
        if (failedMessages.isEmpty()) {
            val generation = sessionGeneration
                ?: currentSessionGeneration
            for ((key, early) in earlyRejections) {
                if (early.sessionGeneration == generation &&
                    (early.blocksDiffUntilTrack ||
                        early.isEarlyKey())
                ) {
                    resolvedEarly.add(
                        key to
                            (early.message as?
                                KeyboardMessage.Key)
                    )
                }
            }
        } else {
            val generation = sessionGeneration
                ?: currentSessionGeneration
            val unmatchedFailedKeys = failedMessages
                .filterIsInstance<KeyboardMessage.Key>()
                .filter { it.owedTag == null }
                .toMutableList()
            // Captured identities match first, by identity or by key name +
            // count, so an unregistered record cannot steal the failed key a
            // captured record names.
            for ((key, early) in earlyRejections) {
                val captured = early.message ?: continue
                if (!early.blocksDiffUntilTrack &&
                    !early.isEarlyKey()
                ) {
                    continue
                }
                if (failedMessages.any { it === captured }) {
                    resolvedEarly.add(
                        key to
                            (captured as? KeyboardMessage.Key)
                    )
                    if (captured is KeyboardMessage.Key) {
                        unmatchedFailedKeys.removeAll {
                            it === captured
                        }
                    }
                } else if (captured is KeyboardMessage.Key &&
                    early.sessionGeneration == generation
                ) {
                    // Exact count or no settle: a smaller same-name key in
                    // the failed list is a different press, and settling the
                    // captured remainder from it owes only the smaller count
                    // and loses the rest.
                    val named = unmatchedFailedKeys.filter {
                        it.payload.key == captured.payload.key &&
                            it.payload.count ==
                                captured.payload.count
                    }
                    val failedKey = named.firstOrNull {
                        it.resultingText ==
                            captured.resultingText
                    } ?: named.firstOrNull()
                    if (failedKey != null) {
                        unmatchedFailedKeys.remove(failedKey)
                        resolvedEarly.add(key to failedKey)
                    }
                }
            }
            val unregistered = earlyRejections.entries
                .filter {
                    it.value.message == null &&
                        it.value.isEarlyKey() &&
                        it.value.sessionGeneration == generation
                }
                .sortedBy { it.key.second }
            for ((key, early) in unregistered) {
                val failedKey = unmatchedFailedKeys
                    .firstOrNull {
                        it.payload.count >= early.appliedKeys
                    }
                if (failedKey != null) {
                    unmatchedFailedKeys.remove(failedKey)
                    resolvedEarly.add(key to failedKey)
                }
            }
        }
        for ((key, keyMessage) in resolvedEarly) {
            val early = earlyRejections.remove(key) ?: continue
            resolvedKeys.add(
                MessageKey(
                    key.first, early.epochAtReceipt, key.second
                )
            )
            // A declaration chunk's text record resolved here is retained as
            // a settled record, as at an exact-box settle: the capture may be
            // ambiguous (a declaration's second chunk rejecting in full
            // captures the first.
            if (keyMessage == null &&
                early.appliedKeys == 0 &&
                early.message !is KeyboardMessage.Key &&
                (early.identityAmbiguous ||
                    early.message?.let {
                        declarationGroupByMessage
                            .containsKey(it)
                    } == true)
            ) {
                retainSettledPartial(key, early)
            }
            if (keyMessage != null && early.isEarlyKey()) {
                val remaining = keyMessage.payload.count -
                    early.appliedKeys
                if (remaining > 0) {
                    // A debt exists from this moment, as in [addOwed], but
                    // unsurfaced: no copy can be handed to the caller here,
                    // so the next drain surfaces it in wire order instead of
                    // a discarded copy leaving it surfaced-but-unsent.
                    awaitingResync = true
                    owedKeys.add(
                        OwedKey(
                            id = ++nextOwedId,
                            message = KeyboardMessage.Key(
                                KeyPayload(
                                    keyMessage.payload.key,
                                    remaining
                                ),
                                keyMessage.resultingText
                            ),
                            surfacedSessionGeneration = null
                        )
                    )
                }
            }
        }
        // Send-failure resolution path for the diverged-reset flag and the
        // safe-reset capture.
        val failedOriginal = failedMessages.isEmpty() ||
            failedMessages.any {
                !(it is KeyboardMessage.Key && it.owedTag != null)
            }
        if (failedOriginal) {
            // The failed chain is broken and the baseline rolls back: the
            // next diff is a new chain beside any still-unknown messages of
            // it.
            currentTextChainId = ++nextTextChainId
        }
        if ((resetDivergedUnknownOutcome ||
                resetDivergedChainBase != null) &&
            !hasUnknownOutcome() &&
            // A guard over a settled record does not block this clear when
            // the failure reverts the declared box to the chain base: the
            // acked baseline is real PC state again and the settled record
            // resumes ordinary settled.
            !(resetDivergedUnknownOutcome &&
                hasResetGuardSettledOutcome() &&
                !(failedOriginal &&
                    ackedBaseline ==
                        resetDivergedDeclaredBox &&
                    resetDivergedChainBase != null))
        ) {
            if (failedOriginal &&
                revertDeclaredBoxToChainBase()
            ) {
                awaitingResync = true
                needsReclaim = true
            }
            resetDivergedUnknownOutcome = false
            resetGuardSettledKeys.clear()
            clearResetCapture()
        } else if (failedOriginal &&
            resetDivergedChainBase != null &&
            ackedBaseline == resetDivergedDeclaredBox
        ) {
            // Another outcome is still unknown and the chain is broken by
            // this failure: block fresh diffs from the declared box until it
            // resolves.
            resetDivergedUnknownOutcome = true
        }
        // A stale-generation batch failing after a reconnect must not roll
        // back the new session's baseline; the boundary already set the not-
        // sent state for its text.
        if (sessionGeneration != null &&
            sessionGeneration != currentSessionGeneration
        ) {
            return
        }
        baseline = ackedBaseline
        awaitingResync = true
        needsReclaim = true
    }

    // Message generation

    /** Live-mode text change -> messages to send now (may be empty). */
    @Synchronized
    fun onLiveTextChanged(newText: String): List<KeyboardMessage> {
        // A resolution observed only here (outcome settled without a clear
        // path running) lifts the flag; the acked baseline was already
        // restored by that resolution, so the diff below is cumulative.
        clearResetDivergedIfResolved()
        if (divergedResetBlocksDiff()) {
            awaitingResync = true
            return registerGenerated(drainOwedLocked())
        }
        if (hasEarlyOwedKeyRemainder() ||
            hasEarlyFullTextRejection()
        ) {
            // Owed direct keys from an early full/partial rejection have not
            // surfaced yet (only the late track can size them): a diff now
            // would go on the wire ahead of them and the keys would act on
            // the wrong text.
            awaitingResync = true
            return registerGenerated(drainOwedLocked())
        }
        if (hasSameGenerationBrokenChainText()) {
            // A broken-chain fragment still stands in this generation
            // (pending, orphaned by its predecessor's failure, or generated
            // and cancelling at its send moment): a fresh Live diff from the
            // rolled-back baseline carries.
            awaitingResync = true
            return registerGenerated(drainOwedLocked())
        }
        if (awaitingResync && pending.isEmpty() && baseline == ackedBaseline &&
            newText != ackedBaseline && resyncArmed
        ) {
            // After a disconnect the retained text must not go out until the
            // user confirms Resync.
            return emptyList()
        }
        val from = baseline
        val edit = KeyboardDiff.diff(from, newText)
        baseline = newText
        // This diff (or the box returning to the baseline) supersedes any
        // moved-box debt only on a Live-only chain: the pending Live landing
        // plus this diff is exactly the box.
        if (hasIndependentComposeChain()) {
            if (movedBoxDebtText != null || awaitingResync) {
                movedBoxDebtText = newText
            }
        } else {
            movedBoxDebtText = null
        }
        val messages = if (edit.isNoop) {
            emptyList()
        } else {
            // A fresh edit does not settle owed/unknown-outcome direct keys,
            // an unknown-outcome orphan text edit, or an untracked outcome;
            // awaiting survives until their own outcome or a confirmation
            // that supersedes them.
            awaitingResync = hasUnsettledKeys() ||
                hasUnknownOrphanText() || hasUntrackedOutcome() ||
                hasGeneratedUnknownAcrossBoundary()
            editMessages(edit, from)
        }
        // Live diffs continue the chain the baseline ends.
        assignTextChain(messages, currentTextChainId)
        // A Live fragment generated beside an unresolved declaration on this
        // chain is chained on the declared box: mark it dependent so the
        // declaration failing breaks it (send cancel / fragment ack) instead
        // of its ack.
        declarationGroups.firstOrNull { group ->
            !group.resolved &&
                group.messages.firstOrNull()
                    ?.let { textChainByIdentity[it] } ==
                    currentTextChainId
        }?.let { group ->
            messages.forEach { message ->
                declarationDependentMessages[message] = group
            }
        }
        // Owed keys from before a boundary go first, in order.
        return registerGenerated(drainOwedLocked() + messages)
    }

    // Caller holds the sender lock.
    private fun earlyRecordsDescribeAcked(
        keys: Collection<Pair<Long, Long>>
    ): Boolean {
        if (keys.isEmpty()) return false
        val records = keys.mapNotNull { key ->
            earlyRejections[key]?.let { key to it }
        }
        if (records.size != keys.size) return false
        if (records.any { (_, early) ->
                early.appliedKeys > 0 ||
                    (!early.folded &&
                        (early.appliedBackspaces > 0 ||
                            early.appliedText.isNotEmpty()))
            }
        ) {
            return false
        }
        if (keys.all { hasRecordedPartial(it) } &&
            cumulativeContextCurrent()
        ) {
            return true
        }
        val partialEffects = records.map { (key, early) ->
            settledPartialEffect(
                key, early,
                early.foldedOrigin ?: ackedBaseline
            )
        }
        val peerEffects = settledEarlyPartials.entries
            .filter { (_, settled) ->
                !settled.consumed &&
                    settled.snapshotEffects.isNotEmpty()
            }
            .flatMap { (key, settled) ->
                settled.snapshotEffects + settledPartialEffect(
                    key, settled.early,
                    settled.snapshotOrigin ?: ackedBaseline
                )
            }
        val effectSets = listOf(
            partialEffects,
            cumulativeEffects + partialEffects,
            peerEffects + partialEffects,
            peerEffects + cumulativeEffects + partialEffects
        ).map { mergeCumulativeEffects(it) }
        val origins = (
            records.mapNotNull { it.second.foldedOrigin } +
                listOfNotNull(
                    cumulativeOrigin, resetDivergedChainBase,
                    ackedBaseline
                ) +
                settledEarlyPartials.values
                    .mapNotNull { it.snapshotOrigin }
            ).distinct()
        return effectSets.any { effects ->
            origins.any { origin ->
                val landing = rebuildLanding(origin, effects)
                landing == ackedBaseline ||
                    (ackedBaseline ==
                        resetDivergedDeclaredBox &&
                        landing == resetDivergedChainBase)
            }
        }
    }

    // Caller holds the sender lock.
    private fun convertEarlyToSettled(
        key: Pair<Long, Long>
    ): Boolean {
        val early = earlyRejections.remove(key) ?: return false
        resolvedKeys.add(
            MessageKey(key.first, early.epochAtReceipt, key.second)
        )
        retainSettledPartial(key, early)
        val identity = early.message?.takeUnless {
            early.identityAmbiguous
        }
        if (identity != null &&
            generatedUntracked.containsKey(identity)
        ) {
            val identityGeneration =
                generatedUntracked.remove(identity)
            generatedOrder.remove(identity)
            if (identityGeneration != null &&
                !hasGeneratedUntracked(identityGeneration)
            ) {
                untrackedAckSeqsBySession
                    .remove(identityGeneration)
            }
        }
        return true
    }

    /**
     * User-confirmed resync: diff acked baseline -> current text, plus owed
     * keys.
     */
    @Synchronized
    fun resyncMessages(currentText: String): List<KeyboardMessage> {
        clearResetDivergedIfResolved()
        var escapeSettledKeys = emptySet<Pair<Long, Long>>()
        if (divergedResetBlocksDiff() &&
            !hasUnknownOutcome() &&
            hasResetGuardSettledOutcome()
        ) {
            // The guard stands over an applicable settled record alone (a
            // reset counted it unknown): this Resync tap is the declaration
            // that supersedes it, and the only resolution left when its same-
            // seq ack never comes.
            escapeSettledKeys = resetGuardSettledKeys.toSet()
            resetGuardSettledKeys.clear()
            resetDivergedChainBase?.let {
                ackedBaseline = it
                baseline = it
            }
            resetDivergedUnknownOutcome = false
            clearResetCapture()
        }
        if (divergedResetBlocksDiff() || hasUntrackedAck() ||
            hasEarlyOwedKeyRemainder() ||
            hasEarlyFullTextRejection() ||
            hasDeclarationInFlight() ||
            hasGeneratedLiveText(currentText) ||
            hasSameGenerationBrokenChainText() ||
            pending.values.any {
                it.message !is KeyboardMessage.Key
            }
        ) {
            // Diverged reset: declared box is not PC state while the outcome
            // is unknown, diff would fragment over it.
            awaitingResync = true
            return registerGenerated(drainOwedLocked())
        }
        resyncArmed = false
        val from = ackedBaseline
        val edit = KeyboardDiff.diff(from, currentText)
        // A declaration that goes out supersedes any moved-box debt only when
        // no independent Compose chain stands beside it.
        val noopBesideComposeDebt = edit.isNoop &&
            movedBoxDebtText != null &&
            hasIndependentComposeChain()
        if (noopBesideComposeDebt) {
            // Debt retained as-is above.
        } else if (!edit.isNoop &&
            hasIndependentComposeChain()
        ) {
            movedBoxDebtText = currentText
        } else {
            movedBoxDebtText = null
        }
        baseline = currentText
        if (edit.isNoop) {
            // Box already equals the confirmed/applied state: a text-only
            // early partial remainder is settled.
            settleEarlyTextRejections()
        }
        val editMessages = if (edit.isNoop) {
            emptyList()
        } else {
            editMessages(edit, from)
        }
        // A Resync diff is its own chain (computed from the acked text, not
        // from a still-unknown Live chain's end); Live diffs after it
        // continue this chain.
        currentTextChainId = ++nextTextChainId
        assignTextChain(editMessages, currentTextChainId)
        // Tag the Resync diff itself (never the owed keys ahead of it) as one
        // declaration group: only its completion supersedes the records
        // marked here.
        val markedEarlyKeys = if (editMessages.isEmpty()) {
            emptySet()
        } else {
            earlyRejections.entries
                .filter { (_, early) ->
                    early.appliedKeys == 0 &&
                        (early.appliedBackspaces > 0 ||
                            early.appliedText.isNotEmpty() ||
                            early.blocksDiffUntilTrack ||
                            (early.message != null &&
                                early.message !is
                                    KeyboardMessage.Key))
                }
                .map { it.key }
                .toSet()
        }
        val markedSettledKeys = mutableSetOf<Pair<Long, Long>>()
        if (editMessages.isNotEmpty()) {
            markedSettledKeys.addAll(
                escapeSettledKeys.filter {
                    settledEarlyPartials[it]?.consumed == false
                }
            )
            // Convert the describing marked early records as a set first
            // (siblings rebuild together), then any describing record on its
            // own.
            val convertible = when {
                earlyRecordsDescribeAcked(markedEarlyKeys) ->
                    markedEarlyKeys
                else -> markedEarlyKeys.filter {
                    earlyRecordsDescribeAcked(setOf(it))
                }.toSet()
            }
            convertible.forEach { key ->
                if (convertEarlyToSettled(key)) {
                    markedSettledKeys.add(key)
                }
            }
            settledEarlyPartials.entries.forEach {
                (key, settled) ->
                if (!settled.consumed &&
                    settledRemainderUnknown(settled) &&
                    (hasRecordedPartial(key) ||
                        settled.snapshotLanding ==
                            ackedBaseline ||
                        settledSnapshotDescribes(
                            settled, ackedBaseline,
                            resetDivergedChainBase,
                            resetDivergedDeclaredBox
                        ))
                ) {
                    markedSettledKeys.add(key)
                }
            }
            val group = DeclarationGroup(
                messages = editMessages,
                boxText = currentText,
                baseText = from,
                markedSettledKeys = markedSettledKeys,
                markedEarlyKeys = markedEarlyKeys
            )
            declarationGroups.add(group)
            editMessages.forEach { message ->
                declarationGroupByMessage[message] = group
                resyncMessageIdentities[message] =
                    currentSessionGeneration
                if (markedEarlyKeys.isNotEmpty()) {
                    resyncSupersededEarlyKeys[message] =
                        markedEarlyKeys
                }
            }
        }
        val messages = drainOwedLocked() + editMessages
        awaitingResync = noopBesideComposeDebt ||
            hasUnsettledKeys() ||
            hasEarlyOwedKeyRemainder() || pending.isNotEmpty() ||
            hasAckedMarkedIncompleteGroup() ||
            (messages.isEmpty() &&
                (hasUnknownOrphanText() ||
                    hasUnresolvedEarlyPartial() ||
                    hasGeneratedUnknownAcrossBoundary()))
        return registerGenerated(messages)
    }

    private fun editMessages(
        edit: KeyboardDiff.Edit,
        fromBaseline: String
    ): List<KeyboardMessage> {
        // Backspaces chunk at 2000 like text: a huge deletion is several
        // edits, never one oversize message.
        val messages = mutableListOf<KeyboardMessage>()
        var backspacesLeft = edit.backspaces
        var current = fromBaseline
        val chunks = KeyboardDiff.chunkText(edit.text)
        if (backspacesLeft == 0 && chunks.isEmpty()) return messages
        while (backspacesLeft > KeyboardDiff.MAX_TEXT_GRAPHEMES) {
            current = KeyboardDiff.dropLastEditUnits(
                current, KeyboardDiff.MAX_TEXT_GRAPHEMES
            )
            messages.add(
                KeyboardMessage.Edit(
                    EditPayload(backspaces = KeyboardDiff.MAX_TEXT_GRAPHEMES, text = ""),
                    current
                )
            )
            backspacesLeft -= KeyboardDiff.MAX_TEXT_GRAPHEMES
        }
        current = KeyboardDiff.dropLastEditUnits(current, backspacesLeft) +
            (chunks.firstOrNull() ?: "")
        messages.add(
            KeyboardMessage.Edit(
                EditPayload(
                    backspaces = backspacesLeft,
                    text = chunks.firstOrNull() ?: ""
                ),
                current
            )
        )
        for (chunk in chunks.drop(1)) {
            current += chunk
            messages.add(KeyboardMessage.Insert(TextInsertPayload(text = chunk), current))
        }
        return messages
    }

    /** Compose Send: whole text, chunked at ~2000 graphemes. */
    @Synchronized
    fun composeMessages(text: String): List<KeyboardMessage> {
        // A capture/flag left over from an outcome that has since resolved
        // (settled early partial included) is stale: drop it before the
        // compose identities are registered.
        clearResetDivergedIfResolved()
        if (divergedResetBlocksDiff() ||
            hasEarlyOwedKeyRemainder() ||
            hasEarlyFullTextRejection() ||
            owedKeys.any {
                it.surfacedSessionGeneration !=
                    currentSessionGeneration
            }
        ) {
            // A compose insert must not jump ahead of owed direct keys on the
            // wire: an early full/partial rejection's remainder has not
            // surfaced yet (only its late track can size it).
            awaitingResync = true
            return emptyList()
        }
        pruneComposeIdentities()
        var current = ""
        val messages = KeyboardDiff.chunkText(text).map { chunk ->
            current += chunk
            KeyboardMessage.Insert(TextInsertPayload(chunk), current)
        }
        // Record the PC text these inserts land on: their resulting text is
        // the compose text alone, so the chain end a reconnect compares the
        // box against is this base plus the resulting text.
        val composeBase = resetDivergedChainBase ?: ackedBaseline
        messages.forEach { composeBaseByIdentity[it] = composeBase }
        // One chain per compose batch: chunks of this batch collapse to its
        // end, but a second batch inserting onto the same base is an
        // independent chain whose end must survive beside this one's at a
        // reset.
        assignTextChain(messages, ++nextTextChainId)
        // Owed keys are not folded into a compose batch: the compose tracker
        // must only track compose chunks.
        return registerGenerated(messages)
    }

    /** Direct key message (e.g. Backspace with an empty local box). */
    @Synchronized
    fun keyMessage(
        key: String,
        count: Int = 1,
        currentText: String = ""
    ): KeyboardMessage =
        KeyboardMessage.Key(
            KeyPayload(key = key, count = count), currentText
        ).also { registerGenerated(listOf(it)) }

    /** Apply an Enter/Backspace/Tab button to the local text. */
    @Synchronized
    fun applyKeyToLocalText(text: String, key: String): String? = when (key) {
        "backspace" -> if (text.isEmpty()) null else KeyboardDiff.dropLastGrapheme(text)
        "enter" -> text + "\n"
        "tab" -> text + "\t"
        else -> text
    }

    // Boundaries

    private fun movePendingToOrphan() {
        if (pending.isEmpty()) return
        recomputePendingBases()
        groupBaseAcked.putIfAbsent(
            currentSessionGeneration to epoch,
            pending.values.first().baseAckedText
        )
        for ((seq, entry) in pending) {
            orphanPending[currentSessionGeneration to seq] = entry
        }
        pending.clear()
    }

    /**
     * Fold remembered early rejections of one session into the acked
     * baseline: their applied part is real PC state, so a later Resync sends
     * only the remainder.
     */
    private fun foldEarlyRejections(sessionGeneration: Long): Boolean {
        val due = earlyRejections.entries
            .filter { it.key.first == sessionGeneration && !it.value.folded }
            .sortedBy { it.key.second }
        if (due.isEmpty()) return false
        for ((key, early) in due) {
            val order = Order(early.epochAtReceipt, key.second)
            // A newer confirmed message supersedes this partial application:
            // folding it now would regress/corrupt the acked baseline (a
            // duplicate fold appends its applied text a second time).
            val superseded = (order <= ackedMessageOrder &&
                !cumulativeContextCurrent()) ||
                supersededOldGeneration(sessionGeneration)
            if (!superseded &&
                (early.appliedBackspaces > 0 ||
                    early.appliedText.isNotEmpty())
            ) {
                // Chain base, never the declared box: while the diverged-
                // reset flag is armed the acked baseline is the reset's
                // declaration, and folding the applied part over it would
                // invent PC text ("x" declared.
                val base = predecessorBase(
                    sessionGeneration, early.epochAtReceipt, key.second,
                    earlyFold = true
                )
                // Beside an acked / unknown sibling the applied part records
                // as a cumulative effect and the landing rebuilds in wire
                // order (see [foldPartialApplied]).
                val foldMessage = early.message?.takeUnless {
                    early.identityAmbiguous
                }
                val cumulativeContext =
                    resetDivergedChainBase != null ||
                        cumulativeEffects.isNotEmpty() ||
                        hasOtherUnknownTextOutcome(
                            foldMessage, siblingOnly = false
                        )
                val (landing, origin) = foldPartialApplied(
                    sessionGeneration, key.second,
                    early.epochAtReceipt,
                    early.appliedBackspaces, early.appliedText,
                    base, foldMessage
                )
                ackedBaseline = landing
                early.foldedOrigin = origin
                // The receipt epoch is not the message epoch: a
                // reset/boundary between the send and the rejection inflates
                // it, and recording it as the acked order would order-block
                // the reveal of a later message from the same.
                val foldOrder = Order(
                    minOf(
                        early.epochAtReceipt,
                        epochAtGenerationStart[sessionGeneration]
                            ?: early.epochAtReceipt
                    ),
                    key.second
                )
                if (foldOrder > ackedMessageOrder) {
                    ackedMessageOrder = foldOrder
                }
                // Earlier chain entries landed for this partial application
                // to exist; they are superseded only on the ordinary fold,
                // whose predecessor base already includes them.
                val superseded = orphanPending.entries.filter {
                    it.key.first == sessionGeneration &&
                        it.key.second < key.second &&
                        !cumulativeContext
                }.map { it.key }
                superseded.forEach {
                    orphanPending.remove(it)?.let { entry ->
                        resolvedKeys.add(
                            MessageKey(sessionGeneration, entry.epoch, it.second)
                        )
                    }
                }
                groupBaseAcked[sessionGeneration to early.epochAtReceipt] =
                    ackedBaseline
            }
            early.folded = true
        }
        return true
    }

    private fun hasOrphanOutcome(sessionGeneration: Long): Boolean =
        orphanPending.keys.any { it.first == sessionGeneration } ||
            earlyRejections.keys.any { it.first == sessionGeneration } ||
            untrackedAckSeqsBySession[sessionGeneration]
                ?.isNotEmpty() == true

    /**
     * Shared session boundary: pending entries and untracked outcomes of the
     * old session are retained as orphans, early rejections fold.
     */
    private fun beginSessionBoundary(
        newSessionGeneration: Long?
    ): Long {
        // The boundary recomputes awaiting itself.
        movedBoxDebtText = null
        val oldGeneration = currentSessionGeneration
        groupBaseAcked.putIfAbsent(
            oldGeneration to epoch,
            // While the diverged-reset flag is armed the acked baseline is
            // the declared box; the chain base is the group's real base.
            resetDivergedChainBase?.takeIf {
                resetDivergedUnknownOutcome
            } ?: pending.values.firstOrNull()?.baseAckedText
                ?: ackedBaseline
        )
        movePendingToOrphan()
        foldEarlyRejections(oldGeneration)
        // An early full text rejection is a known outcome across the boundary
        // (nothing landed, baseline already rolled back at receipt): the
        // reconnect Resync diff from the acked text is exact.
        earlyRejections.values.forEach {
            if (it.sessionGeneration == oldGeneration) {
                it.blocksDiffUntilTrack = false
            }
        }
        earlyAckedSeqBySession[oldGeneration] = maxOf(
            earlyAckedSeqBySession[oldGeneration] ?: 0, lastAckedSeq
        )
        epochByGeneration[oldGeneration] = epoch
        epoch++
        currentSessionGeneration = newSessionGeneration
            ?: (oldGeneration + 1)
        epochByGeneration[currentSessionGeneration] = epoch
        epochAtGenerationStart.putIfAbsent(
            currentSessionGeneration, epoch
        )
        lastAckedSeq = 0
        highestTrackedSeq = 0
        // Diffs after the boundary are a new chain, never a continuation of a
        // pre-boundary unknown chain.
        currentTextChainId = ++nextTextChainId
        // ResolvedKeys tombstones are deliberately not pruned here: a
        // duplicate outcome from an older generation arriving after this
        // boundary must stay resolved.
        return oldGeneration
    }

    /**
     * Connection dropped. Unacked Live edits become an explicit not-sent
     * state awaiting user Resync; nothing is replayed.
     */
    @Synchronized
    fun onDisconnect(
        currentText: String,
        liveMode: Boolean = true,
        sessionGeneration: Long? = null
    ) {
        val pendingMoved = pending.isNotEmpty()
        val awaitingBefore = awaitingResync
        val oldGeneration = beginSessionBoundary(sessionGeneration)
        clearResetDivergedIfResolved()
        connected = false
        needsReclaim = true
        if (currentText == ackedBaseline) {
            settleEarlyTextRejections()
        }
        val unconfirmed = pendingMoved || owedKeys.isNotEmpty() ||
            (awaitingBefore && (currentText != ackedBaseline ||
                hasUntrackedOutcome() || hasUnknownOrphanKey() ||
                hasUnknownOrphanText())) ||
            currentText != ackedBaseline ||
            hasUnknownOrphanKey() || hasUnknownOrphanText() ||
            hasUntrackedOutcome() || divergedResetBlocksDiff() ||
            hasEarlyFullTextRejection() ||
            hasGeneratedUnknownAcrossBoundary() ||
            hasDivergentOrphanChain(currentText)
        when {
            unconfirmed -> {
                baseline = ackedBaseline
                awaitingResync = true
                resyncArmed = true
            }
            hasOrphanOutcome(oldGeneration) || owedKeys.isNotEmpty() -> {
                // Known PC state only; never declare the box acked while an
                // untracked outcome can still move it.
                baseline = ackedBaseline
                awaitingResync = owedKeys.isNotEmpty() ||
                    (liveMode && (currentText != ackedBaseline ||
                        untrackedAckSeqsBySession[oldGeneration]
                            ?.isNotEmpty() == true))
                resyncArmed = awaitingResync
            }
            else -> {
                // Reached only with nothing awaiting resync and the box equal
                // to the acked baseline, so declaring it acked loses nothing.
                awaitingResync = false
                resyncArmed = false
                baseline = currentText
                ackedBaseline = currentText
                declaredEpoch = epoch
            }
        }
    }

    /**
     * Reconnected (or session replaced without a disconnect being processed):
     * retained text stays unsent until Resync.
     */
    @Synchronized
    fun onReconnect(
        currentText: String,
        sessionGeneration: Long? = null
    ): List<KeyboardMessage> {
        if (sessionGeneration != null &&
            sessionGeneration == currentSessionGeneration && connected
        ) {
            return registerGenerated(drainOwedLocked())
        }
        beginSessionBoundary(sessionGeneration)
        clearResetDivergedIfResolved()
        connected = true
        needsReclaim = true
        if (currentText == ackedBaseline) {
            settleEarlyTextRejections()
        }
        // A generated-but-untracked text message, or a safe-reset capture
        // (acked baseline declared ahead of the chain base while its outcome
        // is unknown).
        pruneComposeIdentities()
        val earlyCaptured = earlyRejections.values
            .mapNotNull { it.message }
        val generatedUnknownText = generatedUntracked.keys.any {
            it !is KeyboardMessage.Key &&
                earlyCaptured.none { captured ->
                    captured === it
                }
        }
        val generatedUnknownKey = generatedUntracked.keys.any {
            it is KeyboardMessage.Key && it.owedTag == null &&
                earlyCaptured.none { captured ->
                    captured === it
                }
        }
        val unknownKeyOutcome = generatedUnknownKey ||
            hasUnknownOrphanKey() || hasEarlyPartialKeys() ||
            // An early full key rejection, unregistered included, owes a
            // remainder only its late track can size: same unknown key
            // outcome.
            hasEarlyOwedKeyRemainder()
        val safeCapture = resetDivergedChainBase != null &&
            !resetDivergedUnknownOutcome
        val unknownBeyondEarlyText = generatedUnknownText ||
            hasUntrackedAck() || hasUnknownOrphanText() ||
            // A tracked orphan chain a declaration superseded is still the
            // unknown outcome a safe capture was held for, declared epoch or
            // not.
            latestOrphanTextEntry() != null ||
            hasUnknownOrphanKey() || hasEarlyPartialKeys()
        val newestGeneratedText = generatedUntracked.keys
            .filter { it !is KeyboardMessage.Key }
            .maxByOrNull {
                generatedOrder[it] ?: Long.MIN_VALUE
            }
        val chainEnd = resetDivergedDeclaredBox
            ?: newestGeneratedText?.let { message ->
                composeBaseByIdentity[message]
                    ?.plus(message.resultingText)
                    ?: message.resultingText
            }
            ?: baseline
        val composeOrphanChainEnd = orphanPending.entries
            .filter { (_, entry) ->
                entry.message != null &&
                    composeBaseByIdentity.containsKey(entry.message)
            }
            .maxByOrNull { Order(it.value.epoch, it.key.second) }
            ?.let { (_, entry) ->
                composeBaseByIdentity[entry.message] +
                    entry.resultingText
            }
        val armGuardAtReconnect =
            (currentText != ackedBaseline &&
                currentText != chainEnd &&
                (generatedUnknownText ||
                    (safeCapture && unknownBeyondEarlyText))) ||
                (currentText != ackedBaseline &&
                    unknownKeyOutcome) ||
                (composeOrphanChainEnd != null &&
                    currentText != ackedBaseline &&
                    currentText != composeOrphanChainEnd) ||
                (currentText == ackedBaseline &&
                    hasGeneratedUnknownAcrossBoundary())
        if (armGuardAtReconnect) {
            // Keep a capture whose declaration still stands (safe capture, or
            // the flag already armed over this chain); a stale capture whose
            // declared box the acked text has moved away from describes a
            // resolved chain.
            if (resetDivergedChainBase == null ||
                (!resetDivergedUnknownOutcome &&
                    ackedBaseline != resetDivergedDeclaredBox)
            ) {
                resetDivergedChainBase = ackedBaseline
                resetDivergedDeclaredBox = baseline
                resetLandingConfirmed = false
            }
            resetDivergedUnknownOutcome = true
        }
        val potentialDivergence = owedKeys.isNotEmpty() ||
            armGuardAtReconnect ||
            hasGeneratedUnknownAcrossBoundary() ||
            hasEarlyFullTextRejection() ||
            hasUntrackedOutcome() || divergedResetBlocksDiff() ||
            hasDivergentOrphanChain(currentText) ||
            hasOrphanBesideRecordedLanding() ||
            orphanPending.values.any {
                // An orphan direct key's resulting text equals the box
                // whether or not the PC applied it, so text comparison alone
                // would declare the session clean and lose unknown-outcome
                // keys.
                it.message is KeyboardMessage.Key ||
                    (it.resultingText != currentText &&
                        (declaredEpoch == null ||
                            it.epoch >= declaredEpoch!!))
            }
        when {
            ackedBaseline == currentText && !potentialDivergence -> {
                awaitingResync = false
                resyncArmed = false
                baseline = currentText
                ackedBaseline = currentText
                declaredEpoch = epoch
            }
            awaitingResync || currentText != ackedBaseline ||
                potentialDivergence -> {
                baseline = ackedBaseline
                awaitingResync = true
                resyncArmed = true
            }
            else -> {
                baseline = currentText
                ackedBaseline = currentText
                declaredEpoch = epoch
            }
        }
        return registerGenerated(drainOwedLocked())
    }

    /** Mode switch to Live: baseline is whatever the box holds now. */
    @Synchronized
    fun resetBaseline(currentText: String) {
        // The reset recomputes awaiting itself.
        movedBoxDebtText = null
        val baselineBeforeReset = baseline
        val ackedBeforeReset = ackedBaseline
        groupBaseAcked.putIfAbsent(
            currentSessionGeneration to epoch,
            resetDivergedChainBase?.takeIf {
                resetDivergedUnknownOutcome
            } ?: pending.values.firstOrNull()?.baseAckedText
                ?: ackedBaseline
        )
        movePendingToOrphan()
        val folded = foldEarlyRejections(currentSessionGeneration)
        pruneComposeIdentities()
        val latestChain = latestOrphanTextEntry()?.value
        // A tracked compose orphan's resulting text is the compose text
        // alone, not cumulative PC text: its chain end is the base it inserts
        // onto plus the resulting text (see [composeBaseByIdentity]), as at
        // reconnect.
        val latestChainEnd = latestChain?.let { entry ->
            entry.message?.let { composeBaseByIdentity[it] }
                ?.plus(entry.resultingText)
                ?: entry.resultingText
        }
        val generatedComposeChainEnd = generatedUntracked.keys
            .filter { composeBaseByIdentity.containsKey(it) }
            .maxByOrNull {
                generatedOrder[it] ?: Long.MIN_VALUE
            }
            ?.let {
                composeBaseByIdentity[it] + it.resultingText
            }
        // Every independent unknown text chain's end, not any one of them: a
        // box equalling one chain end (first compose chunk tracked, second
        // still generated.
        val chainEndByKey =
            mutableMapOf<Any, Triple<String, Long, Boolean>>()
        fun offerChainEnd(
            key: Any,
            end: String,
            rank: Long,
            generated: Boolean,
            compose: Boolean
        ) {
            val existing = chainEndByKey[key]
            val replace = existing == null || if (compose) {
                // Compose chunks: the longest resulting text is the batch's
                // latest chunk, tracked or still generated.
                rank > existing.second
            } else {
                // A generated message is later in wire order than a tracked
                // one of the same chain; within either kind, the later order
                // is the end.
                (generated && !existing.third) ||
                    (generated == existing.third &&
                        rank > existing.second)
            }
            if (replace) {
                chainEndByKey[key] = Triple(end, rank, generated)
            }
        }
        for ((orphanKey, entry) in orphanPending) {
            if (entry.message is KeyboardMessage.Key) continue
            val composeBase = entry.message
                ?.let { composeBaseByIdentity[it] }
            offerChainEnd(
                key = entry.message
                    ?.let { textChainByIdentity[it] }
                    ?: "orphan:${entry.sessionGeneration}:" +
                        entry.epoch,
                end = composeBase?.plus(entry.resultingText)
                    ?: entry.resultingText,
                rank = if (composeBase != null) {
                    entry.resultingText.length.toLong()
                } else {
                    orphanKey.second
                },
                generated = false,
                compose = composeBase != null
            )
        }
        for ((message, generation) in generatedUntracked) {
            if (message is KeyboardMessage.Key) continue
            val composeBase = composeBaseByIdentity[message]
            offerChainEnd(
                key = textChainByIdentity[message]
                    ?: "generated:$generation:" +
                        System.identityHashCode(message),
                end = composeBase?.plus(message.resultingText)
                    ?: message.resultingText,
                rank = if (composeBase != null) {
                    message.resultingText.length.toLong()
                } else {
                    generatedOrder[message] ?: Long.MIN_VALUE
                },
                generated = true,
                compose = composeBase != null
            )
        }
        val unknownChainEnds =
            chainEndByKey.values.map { it.first }
        // Independent chains ending at the same text are still independent
        // unknown outcomes: two compose batches inserting "xy" onto the same
        // base can land neither, one, or both ("abc", "abcxy", "abcxyxy").
        val multipleIndependentChains =
            unknownChainEnds.size > 1
        val boxMatchesSomeChainEnd =
            unknownChainEnds.any { it == currentText }
        // No text chain end at all (key-only or untracked-ack unknown
        // outcome) also misses: there is no chain end the box could be ending
        // safely.
        val boxMissesSomeChainEnd =
            unknownChainEnds.isEmpty() ||
                unknownChainEnds.any { it != currentText }
        val composeChainMismatch =
            (latestChainEnd != null &&
                latestChain?.message?.let {
                    composeBaseByIdentity.containsKey(it)
                } == true &&
                latestChainEnd != baselineBeforeReset) ||
                (generatedComposeChainEnd != null &&
                    generatedComposeChainEnd != baselineBeforeReset)
        val divergentUnknownText =
            latestChainEnd?.let { it != currentText } ?: false
        val latestChainEpoch = latestChain?.epoch
        if (divergentUnknownText && latestChainEpoch != null &&
            declaredEpoch != null &&
            latestChainEpoch < declaredEpoch!!
        ) {
            // The previous declaration superseded this chain only because it
            // ended at the then-box text; the box has changed.
            declaredEpoch = latestChainEpoch
        }
        epoch++
        // Live diffs after the reset start a new chain: the declared box is
        // their base, not a pre-reset unknown chain's end.
        currentTextChainId = ++nextTextChainId
        // Every unknown-outcome form at the reset, not only an untracked ack:
        // a generated message not yet tracked and a pre-reset orphan (pending
        // just moved to orphan watch, or already orphaned) are equally
        // unknown.
        val settledUnknownKeysAtReset =
            applicableSettledUnknownKeys()
        val settledUnknownAtReset =
            settledUnknownKeysAtReset.isNotEmpty()
        val unknownOutcomeAtReset =
            settledUnknownAtReset ||
            generatedUntracked.keys.any {
                !(it is KeyboardMessage.Key && it.owedTag != null)
            } || hasUntrackedAck() || divergentUnknownText ||
                // A tracked orphan text chain ending exactly at the box is
                // still an unknown outcome: a safe reset over it must capture
                // the chain base before declaring the acked baseline ahead of
                // it.
                latestChain != null ||
                hasUnknownOrphanKey() ||
                hasUnresolvedEarlyPartial() ||
                // An early full key rejection with no captured identity has
                // no generated message or orphan entry above, but its owed
                // remainder is just as unknown: the reset must keep awaiting
                // (and the capture) over it instead.
                hasEarlyOwedKeyRemainder() ||
                hasEarlyFullTextRejection()
        // Arm (or keep armed) the diverged-reset flag, capturing the chain
        // base from before the first declaration: a second changed-box reset
        // while the outcome is still unknown must not recapture the declared
        // box as the.
        fun armResetDiverged() {
            if (resetDivergedChainBase == null ||
                ackedBeforeReset != resetDivergedDeclaredBox
            ) {
                resetDivergedChainBase = ackedBeforeReset
                resetLandingConfirmed = false
            }
            resetDivergedDeclaredBox = currentText
            resetDivergedUnknownOutcome = true
            // The settled records this reset counted keep the guard armed
            // until they reveal or a Resync declaration supersedes them.
            resetGuardSettledKeys.addAll(
                settledUnknownKeysAtReset
            )
        }
        if (!unknownOutcomeAtReset) {
            resetDivergedUnknownOutcome = false
            resetGuardSettledKeys.clear()
            clearResetCapture()
        }
        // The applied part may already have folded at receipt (same
        // generation), so `folded` alone no longer says a text remainder is
        // owed; the retained record does.
        if ((folded || hasEarlyPartialText()) &&
            ackedBaseline != currentText
        ) {
            if (unknownOutcomeAtReset &&
                (ackedBaseline != baselineBeforeReset ||
                    multipleIndependentChains ||
                    settledUnknownAtReset)
            ) {
                armResetDiverged()
            }
            baseline = ackedBaseline
            awaitingResync = true
            resyncArmed = true
            needsReclaim = true
        } else {
            // An unknown outcome with no text chain end of its own
            // (orphan/generated direct key, early partial) beside a matched
            // chain end is still another unknown outcome: matching the chain
            // end alone must not suppress the.
            val otherUnknownOutcome = hasUnknownOrphanKey() ||
                hasUnresolvedEarlyPartial() ||
                hasEarlyOwedKeyRemainder() ||
                // A settled record has no chain end in the list above either:
                // its full effect ends past its snapshot landing, wherever
                // the box stands.
                settledUnknownAtReset ||
                generatedUntracked.keys.any {
                    it is KeyboardMessage.Key && it.owedTag == null
                }
            if (unknownOutcomeAtReset &&
                (multipleIndependentChains ||
                    ((boxMissesSomeChainEnd ||
                        otherUnknownOutcome ||
                        // Guard already armed and the declared box moves
                        // again (even back to a chain end): re-arm so the
                        // capture's declared box follows it, or a full
                        // rejection cannot revert from the stale declaration.
                        (resetDivergedUnknownOutcome &&
                            currentText !=
                                baselineBeforeReset)) &&
                        (currentText != baselineBeforeReset ||
                            composeChainMismatch ||
                            boxMatchesSomeChainEnd ||
                            settledUnknownAtReset ||
                            hasGeneratedUnknownAcrossBoundary())))
            ) {
                // The declared box moved away from a chain end an unknown
                // outcome belongs to: fresh diffs from it would fragment over
                // the unknown chain text.
                armResetDiverged()
            } else if (unknownOutcomeAtReset &&
                ackedBeforeReset != currentText &&
                !resetDivergedUnknownOutcome
            ) {
                // Safe reset (box still ends the chain, fresh diff path stays
                // open), but the declaration still moves the acked baseline
                // ahead of the chain base while the outcome is unknown:
                // capture the chain base so a partial.
                if (resetDivergedChainBase == null ||
                    ackedBeforeReset != resetDivergedDeclaredBox
                ) {
                    resetDivergedChainBase = ackedBeforeReset
                        resetLandingConfirmed = false
                }
                resetDivergedDeclaredBox = currentText
            }
            if (ackedBaseline == currentText) {
                settleEarlyTextRejections()
            }
            // An orphan beside a recorded landing (a declaration / Compose /
            // Live ack already landed beside it) is not superseded by this
            // reset even when its chain ends exactly at the box: its landing
            // would duplicate text.
            val orphanBesideLanding =
                hasOrphanBesideRecordedLanding()
            baseline = currentText
            ackedBaseline = currentText
            if (!divergentUnknownText && !orphanBesideLanding) {
                declaredEpoch = epoch
            }
            // With divergent unknown text the declared epoch does not
            // supersede the chain (it was lowered to the chain above when a
            // previous declaration had superseded it).
            awaitingResync = hasUnsettledKeys() ||
                divergentUnknownText || orphanBesideLanding ||
                hasUntrackedOutcome() ||
                hasEarlyFullTextRejection() ||
                hasGeneratedUnknownAcrossBoundary() ||
                settledUnknownAtReset ||
                resetDivergedUnknownOutcome
            resyncArmed = false
        }
    }
}

/**
 * Small coalescing gate for Live edits: at most one flush per
 * [minIntervalMs], so fast typing does not flood the rate limit (200 messages
 * / 10 s) while still feeling live.
 */
class KeyboardSendGate(private val minIntervalMs: Long = 60) {
    private var lastSentMs: Long = Long.MIN_VALUE / 2

    /** True when a flush may go now; records the send time. */
    fun tryAcquire(nowMs: Long): Boolean {
        if (nowMs - lastSentMs >= minIntervalMs) {
            lastSentMs = nowMs
            return true
        }
        return false
    }

    /** Milliseconds until the next flush is allowed. */
    fun waitMs(nowMs: Long): Long =
        (minIntervalMs - (nowMs - lastSentMs)).coerceAtLeast(0)
}

/**
 * Flush scheduler used by every Live change AND key button: the delayed flush
 * must acquire the gate again (a timer firing early or a key press in between
 * can never produce two flushes inside 60ms).
 *
 * This is a leading-edge throttle, deliberately not a trailing debounce:
 * the first change after a pause flushes immediately (zero added latency,
 * so typing feels realtime and a half-finished word is already correct on
 * the PC because the diff is state-based), and changes inside the 60ms
 * window coalesce into one trailing flush that reads the latest box text.
 * Waiting for a typing pause before sending anything would add that pause
 * to every word and fix nothing: intermediate states are never queued
 * (ack-paced [LiveEditCoalescer] on the phone, net-compose on the desktop),
 * so there is no broken-word state to debounce away.
 */
class LiveFlushScheduler(private val gate: KeyboardSendGate = KeyboardSendGate()) {
    sealed interface Decision {
        data object FlushNow : Decision
        data class Schedule(val delayMs: Long) : Decision
        data object AlreadyScheduled : Decision
    }

    private var scheduled: Boolean = false

    fun onChange(nowMs: Long): Decision =
        if (gate.tryAcquire(nowMs)) {
            Decision.FlushNow
        } else if (scheduled) {
            Decision.AlreadyScheduled
        } else {
            scheduled = true
            Decision.Schedule(gate.waitMs(nowMs).coerceAtLeast(1))
        }

    /** Timer fired: acquire the gate again before flushing. */
    fun onTimer(nowMs: Long): Decision {
        scheduled = false
        return if (gate.tryAcquire(nowMs)) {
            Decision.FlushNow
        } else {
            scheduled = true
            Decision.Schedule(gate.waitMs(nowMs).coerceAtLeast(1))
        }
    }
}
