package com.teledock.app

import com.southernstorm.noise.protocol.HandshakeState
import com.teledock.app.protocol.EnvelopeCodec
import com.teledock.app.protocol.Framing
import com.teledock.app.protocol.LiveSession
import com.teledock.app.protocol.MessageType
import com.teledock.app.protocol.NoiseKeys
import com.teledock.app.protocol.NoiseSession
import com.teledock.app.protocol.PingPayload
import com.teledock.app.protocol.envelopeOf
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.Socket
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Loopback handshake tests: the phone-side NoiseSession against a raw noise-
 * java responder, which is what the desktop (Rust snow) must interoperate
 * with on the same protocol names.
 */
class NoiseSessionTest {

    private fun responder(protocol: String, privateKey: ByteArray): HandshakeState {
        val handshake = HandshakeState(protocol, HandshakeState.RESPONDER)
        handshake.localKeyPair.setPrivateKey(privateKey, 0)
        handshake.start()
        return handshake
    }

    @Test
    fun ikHandshakeAndTransport() {
        val phone = NoiseKeys.generateStaticKeypair()
        val pc = NoiseKeys.generateStaticKeypair()

        val initiator = NoiseSession.initiatorIk(
            NoiseKeys.decodeB64(phone.privateKeyB64),
            NoiseKeys.decodeB64(pc.publicKeyB64)
        )
        val responder = responder(NoiseSession.IK_PROTOCOL, NoiseKeys.decodeB64(pc.privateKeyB64))

        // Message 1 carries the pairing token payload.
        val token = """{"token":"abc"}""".toByteArray()
        val msg1 = initiator.writeMessage(token)
        val payloadBuffer = ByteArray(65535)
        val payloadLength = responder.readMessage(msg1, 0, msg1.size, payloadBuffer, 0)
        assertArrayEquals(token, payloadBuffer.copyOf(payloadLength))

        // Message 2 completes the handshake on both sides.
        val msg2Buffer = ByteArray(65535)
        val msg2Length = responder.writeMessage(msg2Buffer, 0, ByteArray(0), 0, 0)
        initiator.readMessage(msg2Buffer.copyOf(msg2Length))
        assertTrue(initiator.isComplete)
        assertEquals(HandshakeState.SPLIT, responder.action)
        val responderTransport = responder.split()

        // Phone -> PC
        val hello = "hello pc".toByteArray()
        val ciphertext = initiator.encrypt(hello)
        val plainBuffer = ByteArray(ciphertext.size)
        val plainLength = responderTransport.receiver
            .decryptWithAd(ByteArray(0), ciphertext, 0, plainBuffer, 0, ciphertext.size)
        assertArrayEquals(hello, plainBuffer.copyOf(plainLength))

        // PC -> phone
        val reply = "hello phone".toByteArray()
        val replyCipher = ByteArray(reply.size + 16)
        val replyLength = responderTransport.sender
            .encryptWithAd(ByteArray(0), reply, 0, replyCipher, 0, reply.size)
        assertArrayEquals(reply, initiator.decrypt(replyCipher.copyOf(replyLength)))

        initiator.destroy()
        responderTransport.destroy()
        responder.destroy()
    }

    @Test
    fun xxHandshakeLearnsPcKey() {
        val phone = NoiseKeys.generateStaticKeypair()
        val pc = NoiseKeys.generateStaticKeypair()

        val initiator = NoiseSession.initiatorXx(NoiseKeys.decodeB64(phone.privateKeyB64))
        val responder = responder(NoiseSession.XX_PROTOCOL, NoiseKeys.decodeB64(pc.privateKeyB64))
        val buffer = ByteArray(65535)

        val msg1 = initiator.writeMessage()
        responder.readMessage(msg1, 0, msg1.size, buffer, 0)

        val msg2Length = responder.writeMessage(buffer, 0, ByteArray(0), 0, 0)
        initiator.readMessage(buffer.copyOf(msg2Length))

        val msg3 = initiator.writeMessage()
        responder.readMessage(msg3, 0, msg3.size, buffer, 0)

        assertTrue(initiator.isComplete)
        assertArrayEquals(
            NoiseKeys.decodeB64(pc.publicKeyB64),
            initiator.remoteStaticPublicKey()
        )
        initiator.destroy()
        responder.destroy()
    }

    @Test
    fun storedKeypairPairIsVerified() {
        val a = NoiseKeys.generateStaticKeypair()
        val b = NoiseKeys.generateStaticKeypair()
        assertTrue(NoiseKeys.isValidKeypair(a.privateKeyB64, a.publicKeyB64))
        // Halves from two identities, garbage, and wrong sizes all fail.
        assertFalse(NoiseKeys.isValidKeypair(a.privateKeyB64, b.publicKeyB64))
        assertFalse(NoiseKeys.isValidKeypair("!!!not-base64!!!", a.publicKeyB64))
        assertFalse(NoiseKeys.isValidKeypair(a.privateKeyB64, "AA=="))
        // A meaningful flipped scalar bit (clamping clears byte 0 low bits).
        val flipped = NoiseKeys.decodeB64(a.privateKeyB64)
        flipped[10] = (flipped[10].toInt() xor 0x40).toByte()
        assertFalse(
            NoiseKeys.isValidKeypair(
                Base64.getEncoder().encodeToString(flipped), a.publicKeyB64
            )
        )
    }

    @Test
    fun liveSessionDropsDuplicateAndReplayedSeq() {
        val phone = NoiseKeys.generateStaticKeypair()
        val pc = NoiseKeys.generateStaticKeypair()
        val initiator = NoiseSession.initiatorIk(
            NoiseKeys.decodeB64(phone.privateKeyB64),
            NoiseKeys.decodeB64(pc.publicKeyB64)
        )
        val responder = responder(NoiseSession.IK_PROTOCOL, NoiseKeys.decodeB64(pc.privateKeyB64))
        val buffer = ByteArray(65535)
        val msg1 = initiator.writeMessage()
        responder.readMessage(msg1, 0, msg1.size, buffer, 0)
        val msg2Length = responder.writeMessage(buffer, 0, ByteArray(0), 0, 0)
        initiator.readMessage(buffer.copyOf(msg2Length))
        assertTrue(initiator.isComplete)
        val responderTransport = responder.split()

        // Piped streams instead of a loopback socket pair: LiveSession only
        // needs the socket for close/timeout, and the pipe cannot hang the
        // suite on a sandbox networking quirk.
        val pipeIn = PipedInputStream(64 * 1024)
        val pipeOut = PipedOutputStream(pipeIn)
        try {
            val live = LiveSession(
                Socket(),
                DataInputStream(pipeIn),
                DataOutputStream(PipedOutputStream()),
                initiator
            )
            val peerOut = DataOutputStream(pipeOut)
            fun sendFromPc(seq: Long) {
                val plain = EnvelopeCodec.encode(
                    envelopeOf(MessageType.PING, seq = seq, payload = PingPayload(seq))
                )
                val cipher = ByteArray(plain.size + 16)
                val length = responderTransport.sender
                    .encryptWithAd(ByteArray(0), plain, 0, cipher, 0, plain.size)
                Framing.write(peerOut, cipher.copyOf(length))
            }
            // Seq 2, its duplicate, a replay of 1, then seq 3: only the first
            // 2 and the 3 may be delivered.
            sendFromPc(2)
            sendFromPc(2)
            sendFromPc(1)
            sendFromPc(3)
            assertEquals(2L, live.recv().seq)
            assertEquals(3L, live.recv().seq)
            live.close()
        } finally {
            runCatching { pipeOut.close() }
            runCatching { pipeIn.close() }
            responderTransport.destroy()
            responder.destroy()
        }
    }
}
