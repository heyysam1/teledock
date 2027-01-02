package com.teledock.app.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Wire protocol: JSON envelope {v, type, seq, ts, payload}, framed as a u32
 * big-endian length prefix over TCP, carried inside the Noise transport. caps
 * a message at 64 KiB.
 */
object Protocol {
    const val VERSION = 1
    /** Frame (ciphertext) cap, matching the Rust core MAX_MESSAGE_BYTES. */
    const val MAX_MESSAGE_BYTES = 64 * 1024
    /**
     * Envelope plaintext cap, matching the Rust core MAX_PLAINTEXT_BYTES:
     * Noise caps a packet at 65535 bytes and adds a 16-byte AEAD tag, so a
     * larger envelope could never be encrypted and sent.
     */
    const val MAX_PLAINTEXT_BYTES = 65535 - 16
    const val RATE_LIMIT_MESSAGES = 200
    const val RATE_LIMIT_WINDOW_MS = 10_000L
}

@Serializable
enum class MessageType(val wire: String) {
    HELLO("hello"),
    PAIR_REQUEST("pair_request"),
    PAIR_RESULT("pair_result"),
    TEXT_INSERT("text_insert"),
    KEY("key"),
    EDIT("edit"),
    PING("ping"),
    PONG("pong"),
    ACK("ack"),
    FEATURE_STATE("feature_state"),
    // Desktop -> phone: replace the keyboard box text (Clear All / mirror
    // selection delete / mirror paste). See KeyboardSetTextPayload.
    KEYBOARD_SET_TEXT("keyboard_set_text"),
    SETTINGS_SYNC("settings_sync"),
    CONNECTION_STATE("connection_state"),
    ERROR("error");

    companion object {
        fun fromWire(wire: String): MessageType? = entries.firstOrNull { it.wire == wire }
    }
}

@Serializable
data class Envelope(
    val v: Int = Protocol.VERSION,
    val type: String,
    val seq: Long,
    val ts: Long,
    val payload: JsonElement = JsonObject(emptyMap())
) {
    val messageType: MessageType? get() = MessageType.fromWire(type)
}

class ProtocolException(message: String) : IOException(message)

object EnvelopeCodec {
    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun encode(envelope: Envelope): ByteArray {
        val bytes = json.encodeToString(envelope).toByteArray(Charsets.UTF_8)
        require(bytes.size <= Protocol.MAX_PLAINTEXT_BYTES) { "message too large" }
        return bytes
    }

    fun decode(bytes: ByteArray): Envelope {
        // Decoded bytes are decrypted plaintext, so the plaintext cap applies
        // here too (the frame cap guards the ciphertext).
        if (bytes.size > Protocol.MAX_PLAINTEXT_BYTES) {
            throw ProtocolException("oversize message: ${bytes.size}")
        }
        val envelope = try {
            json.decodeFromString<Envelope>(bytes.toString(Charsets.UTF_8))
        } catch (e: Exception) {
            throw ProtocolException("malformed envelope: ${e.message}")
        }
        if (envelope.v != Protocol.VERSION) {
            throw ProtocolException("unknown protocol version: ${envelope.v}")
        }
        if (envelope.messageType == null) {
            throw ProtocolException("unknown message type: ${envelope.type}")
        }
        return envelope
    }
}

/** U32 big-endian length-prefixed framing for the TCP stream. */
object Framing {
    fun frame(payload: ByteArray): ByteArray {
        require(payload.size <= Protocol.MAX_MESSAGE_BYTES) { "message too large" }
        return ByteBuffer.allocate(4 + payload.size)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(payload.size)
            .put(payload)
            .array()
    }

    fun write(out: DataOutputStream, payload: ByteArray) {
        out.write(frame(payload))
        out.flush()
    }

    /** Returns null on clean EOF before a new frame starts. */
    fun read(input: DataInputStream): ByteArray? {
        val header = ByteArray(4)
        var read = 0
        while (read < 4) {
            val n = input.read(header, read, 4 - read)
            if (n < 0) {
                if (read == 0) return null
                throw ProtocolException("truncated frame header")
            }
            read += n
        }
        val length = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN).int
        if (length < 0 || length > Protocol.MAX_MESSAGE_BYTES) {
            throw ProtocolException("oversize frame: $length")
        }
        val payload = ByteArray(length)
        input.readFully(payload)
        return payload
    }
}

/**
 * Duplicate / replayed sequence guard, mirroring the Rust core SeqTracker: a
 * seq at or below the last accepted one is dropped, never delivered twice.
 */
class SeqTracker {
    private var lastSeen: Long? = null

    /** True if accepted (new), false if duplicate / out-of-order replay. */
    @Synchronized
    fun accept(seq: Long): Boolean {
        val last = lastSeen
        if (last != null && seq <= last) return false
        lastSeen = seq
        return true
    }
}

/** Sliding-window rate limit: more than 200 messages in 10 s. */
class RateLimiter(
    private val maxMessages: Int = Protocol.RATE_LIMIT_MESSAGES,
    private val windowMs: Long = Protocol.RATE_LIMIT_WINDOW_MS
) {
    private val timestamps = ArrayDeque<Long>()

    /** True if this message is allowed; false means reject/close. */
    @Synchronized
    fun allow(nowMs: Long = System.currentTimeMillis()): Boolean {
        while (timestamps.isNotEmpty() && nowMs - timestamps.first() >= windowMs) {
            timestamps.removeFirst()
        }
        if (timestamps.size >= maxMessages) return false
        timestamps.addLast(nowMs)
        return true
    }

    /** Milliseconds until the next message would be allowed. */
    @Synchronized
    fun waitMs(nowMs: Long = System.currentTimeMillis()): Long {
        while (timestamps.isNotEmpty() && nowMs - timestamps.first() >= windowMs) {
            timestamps.removeFirst()
        }
        if (timestamps.size < maxMessages) return 0
        return (timestamps.first() + windowMs - nowMs).coerceAtLeast(0)
    }
}
