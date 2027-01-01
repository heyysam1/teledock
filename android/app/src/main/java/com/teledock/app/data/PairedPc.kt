package com.teledock.app.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The paired PC as stored on the phone. [publicKeyB64] is the PC's static
 * X25519 public key from the QR payload; reconnects use Noise IK against it
 * and accept no other key.
 */
@Serializable
data class PairedPc(
    val id: String,
    val name: String,
    @SerialName("public_key") val publicKeyB64: String,
    @SerialName("paired_at") val pairedAt: Long,
    @SerialName("last_connected_at") val lastConnectedAt: Long? = null,
    @SerialName("last_connection") val lastConnection: Transport? = null,
    val host: String? = null,
    val port: Int? = null
)

/** This phone's stable identity and static Noise keypair (Base64). */
data class PhoneIdentity(
    val id: String,
    val privateKeyB64: String,
    val publicKeyB64: String
)

/** The stored phone_id, or a fresh one when it is missing or blank. */
fun resolvePhoneId(
    stored: String?,
    generate: () -> String = { java.util.UUID.randomUUID().toString() }
): String = stored?.takeIf { it.isNotBlank() } ?: generate()

/** Feature on/off as last reported by the PC (feature_state messages). */
@Serializable
data class FeatureStates(
    val keyboard: Boolean = false,
    val microphone: Boolean = false,
    val webcam: Boolean = false
)

/**
 * Live connection state shown on Home. Measured ping latency is kept in a
 * separate State in the UI layer, not here: it changes every 2s and must
 * not recompose the whole app shell.
 */
sealed interface ConnectionState {
    data object Disconnected : ConnectionState
    data object Connecting : ConnectionState
    data class Connected(
        val pcName: String,
        val transport: Transport
    ) : ConnectionState
}
