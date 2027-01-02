package com.teledock.app.protocol

import com.teledock.app.data.Transport
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.encodeToJsonElement

/** Payloads. */

@Serializable
data class HelloPayload(
    @SerialName("device_name") val deviceName: String,
    @SerialName("app_version") val appVersion: String,
    @SerialName("protocol_version") val protocolVersion: Int = Protocol.VERSION,
    val features: Map<String, Boolean> = emptyMap()
)

/**
 * Pair_request body, sent as the first transport message on every path (QR
 * token, typed code, or neither for reconnect).
 */
@Serializable
data class PairRequestPayload(
    val token: String? = null,
    val code: String? = null,
    @SerialName("phone_name") val phoneName: String,
    @SerialName("phone_id") val phoneId: String,
    /** User-selected path claim ("usb" / "bluetooth"),. */
    val transport: String? = null
)

/** Text_insert: {text} — Compose send / chunked long text. */
@Serializable
data class TextInsertPayload(val text: String) {
    fun validate(): Boolean =
        KeyboardDiff.graphemeCount(text) <= KeyboardDiff.MAX_TEXT_GRAPHEMES
}

/** Key: {key, count} — key is "backspace" | "enter" | "tab". */
@Serializable
data class KeyPayload(val key: String, val count: Int = 1) {
    fun validate(): Boolean = key in setOf("backspace", "enter", "tab") && count in 1..2000
}

/** Edit: {backspaces, text} — one atomic Live-mode diff step. */
@Serializable
data class EditPayload(val backspaces: Int, val text: String) {
    fun validate(): Boolean = backspaces in 0..2000 &&
        KeyboardDiff.graphemeCount(text) <= KeyboardDiff.MAX_TEXT_GRAPHEMES
}

@Serializable
data class PairResultPayload(
    val ok: Boolean,
    @SerialName("pc_name") val pcName: String = "",
    @SerialName("pc_pubkey_b64") val pcPubkeyB64: String = "",
    val error: String? = null
)

@Serializable
data class PingPayload(
    @SerialName("sent_at_ms") val sentAtMs: Long
)

@Serializable
data class AckPayload(
    @SerialName("acked_seq") val ackedSeq: Long
)

@Serializable
data class FeatureStatePayload(
    val feature: String, // keyboard | microphone | webcam
    val on: Boolean,
    val mode: String? = null
)

/**
 * Desktop -> phone keyboard box replacement; empty text is Clear All. The
 * Live diff is held until the next local edit: Tele Dock is the foreground
 * window while the desktop box is used, so injecting immediately would
 * land in Tele Dock, not the target app, and desync the baseline.
 */
@Serializable
data class KeyboardSetTextPayload(
    val text: String
)

@Serializable
data class ConnectionStatePayload(
    val active: Transport,
    @SerialName("latency_ms") val latencyMs: Long? = null
)

@Serializable
data class ErrorPayload(
    val code: String,
    val message: String,
    /** Seq of the rejected message, when answering one. */
    val seq: Long? = null,
    /**
     * Partial injection only: how much of the rejected message already landed
     * on the PC, so only the remainder is resent.
     */
    @SerialName("applied_backspaces") val appliedBackspaces: Int? = null,
    @SerialName("applied_text") val appliedText: String? = null,
    @SerialName("applied_keys") val appliedKeys: Int? = null
)

/** Build an envelope with a typed payload. */
inline fun <reified T> envelopeOf(type: MessageType, seq: Long, payload: T): Envelope =
    Envelope(
        type = type.wire,
        seq = seq,
        ts = System.currentTimeMillis(),
        payload = EnvelopeCodec.json.encodeToJsonElement(payload)
    )

inline fun <reified T> Envelope.payloadAs(): T =
    EnvelopeCodec.json.decodeFromJsonElement(
        kotlinx.serialization.serializer<T>(),
        payload as JsonElement
    )
