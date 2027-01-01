package com.teledock.app.protocol

import com.southernstorm.noise.protocol.CipherStatePair
import com.southernstorm.noise.protocol.HandshakeState
import com.southernstorm.noise.protocol.Noise
import java.io.IOException
import java.util.Base64

/** Noise transport, phone side. */
object NoiseKeys {
    data class StaticKeypair(val privateKeyB64: String, val publicKeyB64: String)

    fun generateStaticKeypair(): StaticKeypair {
        val handshake = HandshakeState(NoiseSession.IK_PROTOCOL, HandshakeState.INITIATOR)
        try {
            val local = handshake.localKeyPair
            local.generateKeyPair()
            val priv = ByteArray(32).also { local.getPrivateKey(it, 0) }
            val pub = ByteArray(32).also { local.getPublicKey(it, 0) }
            return StaticKeypair(
                Base64.getEncoder().encodeToString(priv),
                Base64.getEncoder().encodeToString(pub)
            )
        } finally {
            handshake.destroy()
        }
    }

    fun decodeB64(value: String): ByteArray = Base64.getDecoder().decode(value)
    fun encodeB64(value: ByteArray): String = Base64.getEncoder().encodeToString(value)

    /**
     * True when the stored private/public halves really are one X25519
     * keypair: the public half is re-derived from the private half and
     * compared.
     */
    fun isValidKeypair(privateKeyB64: String, publicKeyB64: String): Boolean {
        val priv = runCatching { decodeB64(privateKeyB64) }.getOrNull() ?: return false
        val pub = runCatching { decodeB64(publicKeyB64) }.getOrNull() ?: return false
        if (priv.size != 32 || pub.size != 32) return false
        val handshake = HandshakeState(NoiseSession.IK_PROTOCOL, HandshakeState.INITIATOR)
        return try {
            val local = handshake.localKeyPair
            local.setPrivateKey(priv, 0)
            val derived = ByteArray(32).also { local.getPublicKey(it, 0) }
            derived.contentEquals(pub)
        } catch (e: Exception) {
            false
        } finally {
            handshake.destroy()
        }
    }
}

/**
 * One Noise handshake as initiator (the phone always initiates), then the
 * split transport.
 */
class NoiseSession private constructor(
    private val handshake: HandshakeState
) {
    private var transport: CipherStatePair? = null

    val isComplete: Boolean get() = transport != null

    /** PC static public key: known upfront for IK, learned during XX. */
    fun remoteStaticPublicKey(): ByteArray? {
        val remote = handshake.remotePublicKey ?: return null
        if (!remote.hasPublicKey() || remote.isNullPublicKey) return null
        return ByteArray(32).also { remote.getPublicKey(it, 0) }
    }

    fun writeMessage(payload: ByteArray = ByteArray(0)): ByteArray {
        check(handshake.action == HandshakeState.WRITE_MESSAGE) { "not our turn to write" }
        val buffer = ByteArray(Noise.MAX_PACKET_LEN)
        val length = handshake.writeMessage(buffer, 0, payload, 0, payload.size)
        maybeSplit()
        return buffer.copyOf(length)
    }

    /** Returns the payload carried by the peer's handshake message. */
    fun readMessage(message: ByteArray): ByteArray {
        check(handshake.action == HandshakeState.READ_MESSAGE) { "not our turn to read" }
        val payload = ByteArray(Noise.MAX_PACKET_LEN)
        val length = try {
            handshake.readMessage(message, 0, message.size, payload, 0)
        } catch (e: Exception) {
            throw IOException("Noise handshake failed", e)
        }
        maybeSplit()
        return payload.copyOf(length)
    }

    private fun maybeSplit() {
        if (handshake.action == HandshakeState.SPLIT) {
            transport = handshake.split()
        }
    }

    fun encrypt(plaintext: ByteArray): ByteArray {
        val sender = checkNotNull(transport) { "handshake not complete" }.sender
        require(plaintext.size + sender.macLength <= Noise.MAX_PACKET_LEN) {
            "message too large for Noise transport"
        }
        val out = ByteArray(plaintext.size + sender.macLength)
        val length = sender.encryptWithAd(ByteArray(0), plaintext, 0, out, 0, plaintext.size)
        return out.copyOf(length)
    }

    fun decrypt(ciphertext: ByteArray): ByteArray {
        val receiver = checkNotNull(transport) { "handshake not complete" }.receiver
        val out = ByteArray(ciphertext.size)
        val length = try {
            receiver.decryptWithAd(ByteArray(0), ciphertext, 0, out, 0, ciphertext.size)
        } catch (e: Exception) {
            throw IOException("Noise transport decrypt failed", e)
        }
        return out.copyOf(length)
    }

    fun destroy() {
        transport?.destroy()
        handshake.destroy()
    }

    companion object {
        const val IK_PROTOCOL = "Noise_IK_25519_ChaChaPoly_SHA256"
        const val XX_PROTOCOL = "Noise_XX_25519_ChaChaPoly_SHA256"

        /** IK: PC static key is known from the QR code / stored pairing. */
        fun initiatorIk(localPrivateKey: ByteArray, remotePublicKey: ByteArray): NoiseSession {
            require(localPrivateKey.size == 32 && remotePublicKey.size == 32)
            val handshake = HandshakeState(IK_PROTOCOL, HandshakeState.INITIATOR)
            handshake.localKeyPair.setPrivateKey(localPrivateKey, 0)
            handshake.remotePublicKey.setPublicKey(remotePublicKey, 0)
            handshake.start()
            return NoiseSession(handshake)
        }

        /**
         * XX: code-only pairing; the PC static key is learned and checked by
         * fingerprint.
         */
        fun initiatorXx(localPrivateKey: ByteArray): NoiseSession {
            require(localPrivateKey.size == 32)
            val handshake = HandshakeState(XX_PROTOCOL, HandshakeState.INITIATOR)
            handshake.localKeyPair.setPrivateKey(localPrivateKey, 0)
            handshake.start()
            return NoiseSession(handshake)
        }
    }
}
