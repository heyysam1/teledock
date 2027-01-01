package com.teledock.app.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.util.Base64

/**
 * QR payload shown by the desktop: {v, host, port, token, code, pc_name,
 * pc_pubkey_b64, fingerprint}.
 */
@Serializable
data class PairingPayload(
    val v: Int,
    val host: String,
    val port: Int,
    val token: String,
    val code: String,
    @SerialName("pc_name") val pcName: String,
    @SerialName("pc_pubkey_b64") val pcPubkeyB64: String,
    val fingerprint: String
) {
    fun pcPublicKey(): ByteArray = Base64.getDecoder().decode(pcPubkeyB64)

    companion object {
        /** Parse a scanned QR string; null when it is not a Tele Dock code. */
        fun parse(raw: String): PairingPayload? = runCatching {
            val payload = EnvelopeCodec.json.decodeFromString<PairingPayload>(raw.trim())
            require(payload.v == Protocol.VERSION)
            require(payload.port in 1..65535)
            require(payload.code.length == 6 && payload.code.all { it.isDigit() })
            require(payload.pcPublicKey().size == 32)
            // The QR carries the full 64-hex fingerprint; it must match the
            // key it carries.
            require(payload.fingerprint == fingerprintFull(payload.pcPublicKey()))
            payload
        }.getOrNull()

        /** Full fingerprint: SHA-256 hex, 64 lowercase chars. */
        fun fingerprintFull(publicKey: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(publicKey)
            return digest.joinToString("") { "%02x".format(it) }
        }

        /** Short human-checkable form for display, e.g. a1b2-c3d4-e5f6-0718. */
        fun fingerprintShort(publicKey: ByteArray): String =
            fingerprintShortFromHex(fingerprintFull(publicKey))

        fun fingerprintShortFromHex(hex: String): String =
            hex.take(16).chunked(4).joinToString("-")
    }
}
