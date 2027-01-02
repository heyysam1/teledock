package com.teledock.app.protocol

import com.teledock.app.data.PairedPc
import com.teledock.app.data.PhoneIdentity
import com.teledock.app.data.Transport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong

/** Fixed desktop port, so code-only pairing only needs the PC's IP. */
const val DEFAULT_PORT = 47110

/**
 * USB dial target: the phone's own loopback, forwarded to the PC by the
 * desktop's `adb reverse`. The user types no IP address for USB.
 */
const val USB_LOOPBACK_HOST = "127.0.0.1"

/**
 * How long the user gets to compare fingerprints on the XX path before
 * message 3 must be sent.
 */
const val XX_CONFIRM_TIMEOUT_MS = 55_000L

/** A live, authenticated session. */
class LiveSession internal constructor(
    private val socket: Socket?,
    private val input: DataInputStream,
    private val output: DataOutputStream,
    private val noise: NoiseSession,
    /** How this session is labelled in the pill. */
    val transport: Transport = Transport.WIFI,
    private val closeable: java.io.Closeable? = socket
) {
    private val seq = AtomicLong(1) // pair_request was seq 1
    private val rateLimiter = RateLimiter()
    // Outbound gate: EVERY message type (keyboard edit/insert/key, compose
    // chunks, resync, settings_sync, feature_state, ping, pong, hello) spends
    // from the same 200/10s budget the PC enforces.
    private val outboundLimiter = RateLimiter()
    private val seqTracker = SeqTracker()
    @Volatile var closed = false
        private set

    /** Send and return the envelope seq (keyboard ack tracking). */
    @Synchronized
    fun <T> send(
        type: MessageType,
        payload: T,
        serializer: kotlinx.serialization.KSerializer<T>
    ): Long {
        if (!outboundLimiter.allow()) {
            throw ProtocolException("outbound rate limit exceeded")
        }
        val mySeq = seq.incrementAndGet()
        val envelope = Envelope(
            type = type.wire,
            seq = mySeq,
            ts = System.currentTimeMillis(),
            payload = EnvelopeCodec.json.encodeToJsonElement(serializer, payload)
        )
        Framing.write(output, noise.encrypt(EnvelopeCodec.encode(envelope)))
        return mySeq
    }

    @Synchronized
    fun sendEnvelope(envelope: Envelope) {
        if (!outboundLimiter.allow()) {
            throw ProtocolException("outbound rate limit exceeded")
        }
        Framing.write(output, noise.encrypt(EnvelopeCodec.encode(envelope)))
    }

    /** Drop the auth-phase read timeout once the session is live. */
    fun clearReadTimeout() {
        runCatching { socket?.soTimeout = 0 }
    }

    /**
     * Next accepted envelope; throws IOException on EOF, oversize or rate
     * limit.
     */
    fun recv(): Envelope {
        while (true) {
            val frame = Framing.read(input) ?: throw IOException("connection closed")
            val envelope = EnvelopeCodec.decode(noise.decrypt(frame))
            if (!rateLimiter.allow()) {
                close()
                throw ProtocolException("rate limit exceeded")
            }
            if (seqTracker.accept(envelope.seq)) return envelope
        }
    }

    fun close() {
        closed = true
        runCatching { closeable?.close() }
        noise.destroy()
    }
}

/** Pairing + reconnect over Wi-Fi. */
class PairingClient {

    sealed interface Result {
        data class Success(val pc: PairedPc, val session: LiveSession) : Result
        data class Failure(val reason: String) : Result
    }

    /**
     * QR path: Noise IK against the PC key from the QR, token in
     * pair_request.
     */
    suspend fun pairWithQr(
        payload: PairingPayload,
        identity: PhoneIdentity,
        phoneName: String,
        selectedTransport: Transport? = null,
        // USB: dial loopback (adb reverse) while the QR's LAN address is
        // still what gets stored for later Wi-Fi reconnects.
        dialHost: String? = null
    ): Result = withContext(Dispatchers.IO) {
        runCatching {
            val dial = dialHost ?: payload.host
            val (socket, input, output) = connect(dial, payload.port)
            val session = NoiseSession.initiatorIk(
                NoiseKeys.decodeB64(identity.privateKeyB64),
                payload.pcPublicKey()
            )
            try {
                Framing.write(output, byteArrayOf(PATTERN_IK) + session.writeMessage())
                session.readMessage(Framing.read(input) ?: error("connection closed"))
                check(session.isComplete) { "handshake incomplete" }
                val transport = TransportClassify.classifyTcp(
                    dial, selectedTransport
                )
                val live = LiveSession(socket, input, output, session, transport)
                val result = authenticate(
                    live,
                    PairRequestPayload(
                        token = payload.token,
                        phoneName = phoneName,
                        phoneId = identity.id,
                        transport = TransportClassify.claimFor(selectedTransport, dial)
                    )
                )
                if (!result.ok) {
                    live.close()
                    Result.Failure(result.error ?: "pairing rejected")
                } else {
                    Result.Success(
                        PairedPc(
                            id = PairingPayload.fingerprintFull(payload.pcPublicKey()),
                            name = result.pcName.ifEmpty { payload.pcName },
                            publicKeyB64 = result.pcPubkeyB64.ifEmpty { payload.pcPubkeyB64 },
                            pairedAt = System.currentTimeMillis(),
                            lastConnectedAt = System.currentTimeMillis(),
                            lastConnection = transport,
                            host = payload.host,
                            port = payload.port
                        ),
                        live
                    )
                }
            } catch (e: Exception) {
                runCatching { socket.close() }
                session.destroy()
                throw e
            }
        }.getOrElse { Result.Failure(it.message ?: "connection failed") }
    }

    /**
     * Code-only path: Noise XX to the typed IP, then the code goes in the
     * first transport message.
     */
    suspend fun pairXx(
        host: String,
        port: Int,
        code: String,
        identity: PhoneIdentity,
        phoneName: String,
        confirmFingerprint: suspend (pcShort: String, phoneShort: String, deadlineMs: Long) -> Boolean,
        selectedTransport: Transport? = null,
        // USB: host stays empty (no IP typed) and the dial goes to
        // loopback; no LAN address is stored from a USB pairing.
        dialHost: String? = null
    ): Result = withContext(Dispatchers.IO) {
        runCatching {
            val dial = dialHost ?: host
            val (socket, input, output) = connect(dial, port)
            val session = NoiseSession.initiatorXx(NoiseKeys.decodeB64(identity.privateKeyB64))
            try {
                Framing.write(output, byteArrayOf(PATTERN_XX) + session.writeMessage())
                session.readMessage(Framing.read(input) ?: error("connection closed"))
                val pcKey = session.remoteStaticPublicKey() ?: error("no PC key learned")
                val phoneShort = PairingPayload.fingerprintShort(
                    NoiseKeys.decodeB64(identity.publicKeyB64)
                )
                val deadlineMs = System.currentTimeMillis() + XX_CONFIRM_TIMEOUT_MS
                val confirmed = withTimeoutOrNull(XX_CONFIRM_TIMEOUT_MS) {
                    confirmFingerprint(
                        PairingPayload.fingerprintShort(pcKey), phoneShort, deadlineMs
                    )
                } ?: false
                if (!confirmed) {
                    socket.close()
                    session.destroy()
                    return@runCatching Result.Failure("cancelled")
                }
                Framing.write(output, session.writeMessage())
                check(session.isComplete) { "handshake incomplete" }
                val transport = TransportClassify.classifyTcp(dial, selectedTransport)
                val live = LiveSession(socket, input, output, session, transport)
                val result = authenticate(
                    live,
                    PairRequestPayload(
                        code = code,
                        phoneName = phoneName,
                        phoneId = identity.id,
                        transport = TransportClassify.claimFor(selectedTransport, dial)
                    )
                )
                if (!result.ok) {
                    live.close()
                    Result.Failure(result.error ?: "pairing rejected")
                } else {
                    Result.Success(
                        PairedPc(
                            id = PairingPayload.fingerprintFull(pcKey),
                            name = result.pcName.ifEmpty { host },
                            publicKeyB64 = NoiseKeys.encodeB64(pcKey),
                            pairedAt = System.currentTimeMillis(),
                            lastConnectedAt = System.currentTimeMillis(),
                            lastConnection = transport,
                            host = host.takeIf { it.isNotEmpty() },
                            port = port
                        ),
                        live
                    )
                }
            } catch (e: Exception) {
                runCatching { socket.close() }
                session.destroy()
                throw e
            }
        }.getOrElse { Result.Failure(it.message ?: "connection failed") }
    }

    /**
     * Reconnect to the paired PC at its stored IP: Noise IK, no credential;
     * the desktop accepts only this phone's known static key.
     */
    suspend fun reconnect(
        pc: PairedPc,
        identity: PhoneIdentity,
        phoneName: String,
        selectedTransport: Transport? = null,
        // USB reconnect dials loopback and needs no stored address at
        // all; the paired key is still verified by Noise IK.
        dialHost: String? = null
    ): Result = withContext(Dispatchers.IO) {
        val host = dialHost ?: pc.host
            ?: return@withContext Result.Failure("no PC address stored")
        val port = pc.port ?: DEFAULT_PORT
        runCatching {
            val (socket, input, output) = connect(host, port)
            val session = NoiseSession.initiatorIk(
                NoiseKeys.decodeB64(identity.privateKeyB64),
                NoiseKeys.decodeB64(pc.publicKeyB64)
            )
            try {
                Framing.write(output, byteArrayOf(PATTERN_IK) + session.writeMessage())
                session.readMessage(Framing.read(input) ?: error("connection closed"))
                check(session.isComplete) { "handshake incomplete" }
                // A persisted USB label never becomes a claim on a Wi-Fi
                // dial: claimFor requires the tethering subnet.
                val selected = selectedTransport ?: pc.lastConnection
                    ?.takeIf { it == Transport.USB }
                val transport = TransportClassify.classifyTcp(host, selected)
                val live = LiveSession(socket, input, output, session, transport)
                val result = authenticate(
                    live,
                    PairRequestPayload(
                        phoneName = phoneName,
                        phoneId = identity.id,
                        transport = TransportClassify.claimFor(selected, host)
                    )
                )
                if (!result.ok) {
                    live.close()
                    Result.Failure(result.error ?: "reconnect rejected")
                } else {
                    Result.Success(
                        pc.copy(
                            name = result.pcName.ifEmpty { pc.name },
                            lastConnectedAt = System.currentTimeMillis(),
                            lastConnection = transport,
                            // A loopback dial must not overwrite the
                            // stored LAN address.
                            host = pc.host ?: host.takeIf {
                                !TransportClassify.isLoopbackIp(it)
                            },
                            port = port
                        ),
                        live
                    )
                }
            } catch (e: Exception) {
                runCatching { socket.close() }
                session.destroy()
                throw e
            }
        }.getOrElse { Result.Failure(it.message ?: "connection failed") }
    }


    /** Pair/reconnect over an already-connected Bluetooth RFCOMM stream. */
    /**
     * Framing.read with a deadline: closing the stream unblocks the reader
     * thread, so a silent RFCOMM peer cannot hang pairing.
     */
    /**
     * Run a blocking auth step with a deadline: on timeout the stream is
     * closed (unblocking the reader) and the step fails as an error instead
     * of hanging pairing forever.
     */
    internal suspend fun <T> withDeadlineOrClose(
        closeable: java.io.Closeable,
        timeoutMs: Long,
        block: () -> T
    ): T {
        // Detached IO job: a blocking stream read cannot be cancelled by
        // coroutine cancellation, only by closing the stream, and the caller
        // must not join it while it unwinds.
        val deferred = kotlinx.coroutines.CoroutineScope(Dispatchers.IO)
            .async { runCatching(block) }
        val result = withTimeoutOrNull(timeoutMs) { deferred.await() }
        if (result == null) {
            runCatching { closeable.close() }
            deferred.cancel()
            error("bluetooth authentication timed out")
        }
        return result.getOrThrow()
    }

    private suspend fun readWithTimeout(
        input: DataInputStream,
        closeable: java.io.Closeable,
        timeoutMs: Long = 15_000
    ): ByteArray? = withDeadlineOrClose(closeable, timeoutMs) {
        Framing.read(input)
    }

    suspend fun connectBluetooth(
        input: DataInputStream,
        output: DataOutputStream,
        closeable: java.io.Closeable,
        identity: PhoneIdentity,
        phoneName: String,
        code: String?,
        pairedPc: PairedPc?,
        confirmFingerprint: suspend (pcShort: String, phoneShort: String, deadlineMs: Long) -> Boolean
    ): Result = withContext(Dispatchers.IO) {
        if (code != null && !(code.length == 6 && code.all { it.isDigit() })) {
            runCatching { closeable.close() }
            return@withContext Result.Failure("code must be 6 digits")
        }
        runCatching {
            val session = if (code != null) {
                val xx = NoiseSession.initiatorXx(NoiseKeys.decodeB64(identity.privateKeyB64))
                try {
                    Framing.write(output, byteArrayOf(PATTERN_XX) + xx.writeMessage())
                    xx.readMessage(
                        readWithTimeout(input, closeable)
                            ?: error("connection closed")
                    )
                    val pcKey = xx.remoteStaticPublicKey() ?: error("no PC key learned")
                    val phoneShort = PairingPayload.fingerprintShort(
                        NoiseKeys.decodeB64(identity.publicKeyB64)
                    )
                    val deadlineMs = System.currentTimeMillis() + XX_CONFIRM_TIMEOUT_MS
                    val confirmed = withTimeoutOrNull(XX_CONFIRM_TIMEOUT_MS) {
                        confirmFingerprint(
                            PairingPayload.fingerprintShort(pcKey), phoneShort, deadlineMs
                        )
                    } ?: false
                    if (!confirmed) {
                        closeable.close()
                        xx.destroy()
                        return@runCatching Result.Failure("cancelled")
                    }
                    Framing.write(output, xx.writeMessage())
                    check(xx.isComplete) { "handshake incomplete" }
                    xx
                } catch (e: Exception) {
                    runCatching { closeable.close() }
                    xx.destroy()
                    throw e
                }
            } else {
                val pc = pairedPc ?: error("no paired PC for Bluetooth reconnect")
                val ik = NoiseSession.initiatorIk(
                    NoiseKeys.decodeB64(identity.privateKeyB64),
                    NoiseKeys.decodeB64(pc.publicKeyB64)
                )
                try {
                    Framing.write(output, byteArrayOf(PATTERN_IK) + ik.writeMessage())
                    ik.readMessage(
                        readWithTimeout(input, closeable)
                            ?: error("connection closed")
                    )
                    check(ik.isComplete) { "handshake incomplete" }
                    ik
                } catch (e: Exception) {
                    runCatching { closeable.close() }
                    ik.destroy()
                    throw e
                }
            }
            val live = LiveSession(
                socket = null,
                input = input,
                output = output,
                noise = session,
                transport = Transport.BLUETOOTH,
                closeable = closeable
            )
            // Pair_result wait is deadline-bound like the handshake reads: a
            // silent PC must error, never hang.
            val result = withDeadlineOrClose(closeable, AUTH_TIMEOUT_MS.toLong()) {
                authenticate(
                    live,
                    PairRequestPayload(
                        code = code,
                        phoneName = phoneName,
                        phoneId = identity.id,
                        transport = "bluetooth"
                    )
                )
            }
            if (!result.ok) {
                live.close()
                Result.Failure(result.error ?: "pairing rejected")
            } else {
                // A different PC key means a new PC: never reuse the old
                // PairedPc id/host for it.
                val base = pairedPc?.takeIf {
                    result.pcPubkeyB64.isEmpty() ||
                        it.publicKeyB64 == result.pcPubkeyB64
                }
                Result.Success(
                    PairedPc(
                        id = base?.id
                            ?: PairingPayload.fingerprintFull(
                                NoiseKeys.decodeB64(result.pcPubkeyB64)
                            ),
                        name = result.pcName.ifEmpty { base?.name ?: phoneName },
                        publicKeyB64 = result.pcPubkeyB64.ifEmpty {
                            base?.publicKeyB64 ?: ""
                        },
                        pairedAt = base?.pairedAt ?: System.currentTimeMillis(),
                        lastConnectedAt = System.currentTimeMillis(),
                        lastConnection = Transport.BLUETOOTH,
                        host = base?.host,
                        port = base?.port
                    ),
                    live
                )
            }
        }.getOrElse { Result.Failure(it.message ?: "connection failed") }
    }

    /** Send pair_request (seq 1) and wait for pair_result, incl. */
    private fun authenticate(live: LiveSession, request: PairRequestPayload): PairResultPayload {
        // LiveSession.send starts at seq 2; pair_request is seq 1.
        live.sendEnvelope(envelopeOf(MessageType.PAIR_REQUEST, seq = 1, payload = request))
        val envelope = live.recv()
        check(envelope.messageType == MessageType.PAIR_RESULT) { "unexpected reply" }
        val result = envelope.payloadAs<PairResultPayload>()
        if (result.ok) live.clearReadTimeout()
        return result
    }

    private fun connect(
        host: String,
        port: Int
    ): Triple<Socket, DataInputStream, DataOutputStream> {
        val socket = Socket()
        socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        // Covers the desktop confirmation tap; cleared by the caller once the
        // session is live (see LiveSession use in the app shell).
        socket.soTimeout = AUTH_TIMEOUT_MS
        return Triple(
            socket,
            DataInputStream(socket.getInputStream()),
            DataOutputStream(socket.getOutputStream())
        )
    }

    private companion object {
        const val PATTERN_IK: Byte = 0
        const val PATTERN_XX: Byte = 1
        const val CONNECT_TIMEOUT_MS = 5_000
        const val AUTH_TIMEOUT_MS = 70_000
    }
}

