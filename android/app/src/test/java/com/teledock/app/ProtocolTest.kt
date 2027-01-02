package com.teledock.app

import com.teledock.app.data.AppLanguage
import com.teledock.app.data.Settings
import com.teledock.app.data.resolvePhoneId
import com.teledock.app.data.ThemeMode
import com.teledock.app.data.UpdatedBy
import com.teledock.app.protocol.EnvelopeCodec
import com.teledock.app.protocol.Framing
import com.teledock.app.protocol.MessageType
import com.teledock.app.protocol.PairRequestPayload
import com.teledock.app.protocol.PairingPayload
import com.teledock.app.protocol.Protocol
import com.teledock.app.protocol.ProtocolException
import com.teledock.app.protocol.HelloPayload
import com.teledock.app.protocol.PairResultPayload
import com.teledock.app.protocol.PingPayload
import com.teledock.app.protocol.RateLimiter
import com.teledock.app.protocol.SeqTracker
import com.teledock.app.protocol.XX_CONFIRM_TIMEOUT_MS
import com.teledock.app.protocol.envelopeOf
import com.teledock.app.protocol.payloadAs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.Base64

class ProtocolTest {

    @Test
    fun envelopeRoundTrip() {
        val envelope = envelopeOf(
            MessageType.PAIR_REQUEST, seq = 7,
            payload = PairRequestPayload(
                token = "tok", phoneName = "Pixel", phoneId = "id-1"
            )
        )
        val decoded = EnvelopeCodec.decode(EnvelopeCodec.encode(envelope))
        assertEquals(MessageType.PAIR_REQUEST, decoded.messageType)
        assertEquals(7L, decoded.seq)
        assertEquals("tok", decoded.payloadAs<PairRequestPayload>().token)
    }

    @Test
    fun unknownVersionRejected() {
        val raw = """{"v":99,"type":"ping","seq":1,"ts":0,"payload":{}}"""
        try {
            EnvelopeCodec.decode(raw.toByteArray())
            fail("expected ProtocolException")
        } catch (expected: ProtocolException) {
            // Expected
        }
    }

    @Test
    fun oversizeRejected() {
        try {
            EnvelopeCodec.decode(ByteArray(Protocol.MAX_PLAINTEXT_BYTES + 1))
            fail("expected ProtocolException")
        } catch (expected: ProtocolException) {
            // Expected
        }
    }

    @Test
    fun envelopeCapMatchesRustPlaintextCap() {
        // Rust core MAX_PLAINTEXT_BYTES = 65535 - 16 (Noise packet cap minus
        // the AEAD tag); the frame cap stays 64 KiB.
        assertEquals(65519, Protocol.MAX_PLAINTEXT_BYTES)
        assertEquals(64 * 1024, Protocol.MAX_MESSAGE_BYTES)
        // An envelope between the plaintext cap and the frame cap can never
        // be Noise-encrypted, so encoding it must fail here instead of at the
        // transport.
        val big = envelopeOf(
            MessageType.PING, seq = 1,
            payload = PingPayload(sentAtMs = 1)
        ).copy(
            payload = kotlinx.serialization.json.JsonPrimitive(
                "x".repeat(Protocol.MAX_PLAINTEXT_BYTES)
            )
        )
        try {
            EnvelopeCodec.encode(big)
            fail("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun framingRoundTripAndEof() {
        val out = ByteArrayOutputStream()
        val dataOut = DataOutputStream(out)
        Framing.write(dataOut, "hello".toByteArray())
        Framing.write(dataOut, ByteArray(0))
        val input = DataInputStream(ByteArrayInputStream(out.toByteArray()))
        assertEquals("hello", Framing.read(input)!!.toString(Charsets.UTF_8))
        assertEquals(0, Framing.read(input)!!.size)
        assertNull(Framing.read(input))
    }

    @Test
    fun rateLimiterClosesAfterLimit() {
        val limiter = RateLimiter(maxMessages = 3, windowMs = 10_000)
        assertTrue(limiter.allow(0))
        assertTrue(limiter.allow(1))
        assertTrue(limiter.allow(2))
        assertFalse(limiter.allow(3))
        assertTrue(limiter.allow(10_001))
    }

    @Test
    fun settingsSyncRoundTripAndMerge() {
        val local = Settings(theme = ThemeMode.DARK, hapticFeedback = false, updatedAt = 100)
        val remote = Settings(
            theme = ThemeMode.LIGHT,
            language = AppLanguage.BENGALI,
            hapticFeedback = true,
            updatedAt = 200
        )
        // Canonical: settings_sync payload is the Settings object itself.
        val envelope = envelopeOf(
            MessageType.SETTINGS_SYNC, seq = 1, payload = remote
        )
        val decoded = EnvelopeCodec.decode(EnvelopeCodec.encode(envelope))
            .payloadAs<Settings>()
        val merged = local.mergedWith(decoded)
        // Theme is device-only: the PC's light theme must not flip the
        // phone, while shared fields (language) still sync.
        assertEquals(ThemeMode.DARK, merged.theme)
        assertEquals(AppLanguage.BENGALI, merged.language)
        // Device-only field is never overwritten by sync.
        assertFalse(merged.hapticFeedback)
        // Older remote loses.
        assertEquals(ThemeMode.DARK, local.mergedWith(remote.copy(updatedAt = 50)).theme)
    }

    @Test
    fun pairingPayloadParseAndFingerprint() {
        val pubkey = ByteArray(32) { it.toByte() }
        val fingerprint = PairingPayload.fingerprintFull(pubkey)
        assertEquals(64, fingerprint.length)
        val raw = """
            {"v":1,"host":"192.168.1.5","port":4711,"token":"abc","code":"123456",
             "pc_name":"My PC","pc_pubkey_b64":"${Base64.getEncoder().encodeToString(pubkey)}",
             "fingerprint":"$fingerprint"}
        """.trimIndent()
        val parsed = PairingPayload.parse(raw)
        assertNotNull(parsed)
        assertEquals("My PC", parsed!!.pcName)
        assertNull(PairingPayload.parse("not a pairing code"))
        assertNull(PairingPayload.parse(raw.replace(fingerprint, "0000-0000")))
        // Short form is display-only and must not parse as a QR fingerprint.
        val short = PairingPayload.fingerprintShort(pubkey)
        assertNull(PairingPayload.parse(raw.replace(fingerprint, short)))
    }

    // Cross-implementation vectors (tests/cross_impl_vectors.json).
    // Strings below were encoded by tele-dock-core (Rust); Kotlin must decode
    // every one.
    private val rustQr = "{\"v\":1,\"host\":\"192.168.1.10\",\"port\":47110,\"token\":\"c43ccd42b3322b3de87bcf635829309410a004fcca7c14918be3d14943d3adff\",\"code\":\"267673\",\"pc_name\":\"DESKTOP-PC\",\"pc_pubkey_b64\":\"NGi9hfBstRj48GBCF/ZsDlIRYvlx+9jV+xPrWNki+DI=\",\"fingerprint\":\"410fe713b45695ff46ac1c83f092df519b39c913472e94f0606623238bb17650\"}"
    private val rustHello = "{\"v\":1,\"type\":\"hello\",\"seq\":1,\"ts\":1798723957000,\"payload\":{\"app_version\":\"0.1.0\",\"device_name\":\"DESKTOP-PC\",\"features\":{\"keyboard\":false,\"microphone\":false},\"protocol_version\":1}}"
    private val rustPing = "{\"v\":1,\"type\":\"ping\",\"seq\":2,\"ts\":1798723957000,\"payload\":{\"sent_at_ms\":4242}}"
    private val rustPairResult = "{\"v\":1,\"type\":\"pair_result\",\"seq\":1,\"ts\":1798723957000,\"payload\":{\"ok\":true,\"pc_name\":\"DESKTOP-PC\",\"pc_pubkey_b64\":\"AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=\"}}"
    private val rustPairRequest = "{\"v\":1,\"type\":\"pair_request\",\"seq\":1,\"ts\":1798723957000,\"payload\":{\"code\":\"123456\",\"phone_id\":\"phone-1\",\"phone_name\":\"Pixel\"}}"
    private val rustSettingsSync = "{\"v\":1,\"type\":\"settings_sync\",\"seq\":3,\"ts\":1798723957000,\"payload\":{\"active_mic_preset_id\":\"flat\",\"active_speaker_preset_id\":\"flat\",\"auto_reconnect\":true,\"connection_priority\":[\"wifi\",\"usb\",\"bluetooth\"],\"haptic_feedback\":true,\"keyboard_mode\":\"live\",\"keyboard_paste_long_text\":false,\"keyboard_per_app_enabled\":false,\"language\":\"en\",\"launch_minimized\":false,\"microphone\":{\"codec\":\"opus\",\"gain_db\":0.0,\"muted\":false,\"nc_strength\":\"medium\",\"noise_cancellation\":true,\"wpm_enabled\":false},\"minimize_to_tray\":true,\"newline_behavior\":\"enter\",\"notifications\":true,\"schema_version\":1,\"shared_updated_at\":200,\"start_with_windows\":false,\"theme\":\"light\",\"updated_at\":200,\"updated_by\":\"desktop\",\"webcam\":{\"camera\":\"front\",\"fps\":30,\"resolution\":\"720p\"}}}"

    @Test
    fun rustQrPayloadParsesInKotlin() {
        val parsed = PairingPayload.parse(rustQr)
        assertNotNull("Rust QR JSON must parse in Kotlin", parsed)
        assertEquals("DESKTOP-PC", parsed!!.pcName)
        assertEquals(47110, parsed.port)
        assertEquals(64, parsed.fingerprint.length)
    }

    @Test
    fun rustPayloadsDecodeInKotlin() {
        val hello = EnvelopeCodec.decode(rustHello.toByteArray())
            .payloadAs<HelloPayload>()
        assertEquals(false, hello.features["keyboard"])

        val ping = EnvelopeCodec.decode(rustPing.toByteArray())
            .payloadAs<PingPayload>()
        assertEquals(4242L, ping.sentAtMs)

        val result = EnvelopeCodec.decode(rustPairResult.toByteArray())
            .payloadAs<PairResultPayload>()
        assertTrue(result.ok)
        assertEquals("DESKTOP-PC", result.pcName)
        assertTrue(result.pcPubkeyB64.isNotEmpty())

        val request = EnvelopeCodec.decode(rustPairRequest.toByteArray())
            .payloadAs<PairRequestPayload>()
        assertEquals("123456", request.code)
        assertEquals("phone-1", request.phoneId)

        val settings = EnvelopeCodec.decode(rustSettingsSync.toByteArray())
            .payloadAs<Settings>()
        assertEquals(ThemeMode.LIGHT, settings.theme)
        assertEquals(200L, settings.sharedUpdatedAt)
        assertFalse(settings.microphone.wpmEnabled)
        assertEquals("flat", settings.activeMicPresetId)
    }

    @Test
    fun settingsMergePreservesDeviceOnlyUnknownAndClamps() {
        val now = 1_000_000L
        val localJson = """{"theme":"dark","updated_at":100,"shared_updated_at":100,
            "haptic_feedback":false,"keyboard_per_app_enabled":true,
            "future_field":{"x":1}}"""
        val local = EnvelopeCodec.json.decodeFromString<Settings>(localJson)
        assertTrue(local.extra.containsKey("future_field"))

        // Remote from a clock far in the future, carrying device-only values
        // and an out-of-range gain: clamped, sanitized, and the local device-
        // only + unknown fields survive.
        val remote = Settings(
            theme = ThemeMode.LIGHT,
            language = AppLanguage.BENGALI,
            hapticFeedback = true,
            keyboardPerAppEnabled = false,
            updatedAt = now + 10_000_000_000L,
            sharedUpdatedAt = now + 10_000_000_000L
        ).let {
            it.copy(microphone = it.microphone.copy(gainDb = 99.0), webcam = it.webcam.copy(fps = 24))
        }
        val merged = local.mergedWith(remote, nowMs = now)
        // Theme stays local (dark); shared language follows the remote.
        assertEquals(ThemeMode.DARK, merged.theme)
        assertEquals(AppLanguage.BENGALI, merged.language)
        assertFalse(merged.hapticFeedback)
        assertTrue(merged.keyboardPerAppEnabled)
        assertEquals(now, merged.effectiveSharedUpdatedAt)
        assertEquals(24.0, merged.microphone.gainDb, 0.001)
        assertEquals(30, merged.webcam.fps)
        assertTrue(merged.extra.containsKey("future_field"))
        // Unknown field round-trips back out.
        val encoded = EnvelopeCodec.json.encodeToString(
            Settings.serializer(), merged
        )
        assertTrue(encoded.contains("future_field"))

        // Device-only touch does not bump the shared stamp.
        val touched = local.touched(sharedChanged = false, nowMs = 500)
        assertEquals(500L, touched.updatedAt)
        assertEquals(100L, touched.effectiveSharedUpdatedAt)
    }

    // Regressions

    @Test
    fun seqTrackerDropsDuplicatesAndReplays() {
        val tracker = SeqTracker()
        assertTrue(tracker.accept(1))
        assertTrue(tracker.accept(2))
        assertFalse(tracker.accept(2)) // duplicate
        assertFalse(tracker.accept(1)) // replay
        assertTrue(tracker.accept(3))
    }

    @Test
    fun xxConfirmWindowHasSafetyMarginUnderDesktopTimeout() {
        // Desktop core DEFAULT_XX_CONFIRM_TIMEOUT is 60s and its clock starts
        // before message 2 reaches the phone, so the phone counts down 55s: a
        // tap at the phone deadline still arrives before the desktop stops
        // waiting.
        assertEquals(55_000L, XX_CONFIRM_TIMEOUT_MS)
        assertTrue(XX_CONFIRM_TIMEOUT_MS < 60_000L)
    }

    @Test
    fun blankStoredPhoneIdRegenerates() {
        // The desktop rejects an empty phone_id before the credential check,
        // so a blank stored value must never be reused.
        assertEquals("fresh", resolvePhoneId("") { "fresh" })
        assertEquals("fresh", resolvePhoneId("   ") { "fresh" })
        assertEquals("fresh", resolvePhoneId(null) { "fresh" })
        // A real stored id is kept, and no new one is generated.
        assertEquals("phone-1", resolvePhoneId("phone-1") {
            fail("must not regenerate a valid phone_id")
            "fresh"
        })
    }

    @Test
    fun settingsResetIsStampedAndKeepsLanguage() {
        val current = Settings(
            theme = ThemeMode.LIGHT,
            language = AppLanguage.BENGALI,
            hapticFeedback = false,
            updatedAt = 500,
            sharedUpdatedAt = 500
        )
        val reset = current.resetToDefaults(nowMs = 1_000)
        assertEquals(ThemeMode.DARK, reset.theme)
        assertEquals(AppLanguage.BENGALI, reset.language) // desktop keeps language
        assertTrue(reset.hapticFeedback)
        assertEquals(1_000L, reset.updatedAt)
        // Only device-only fields changed (theme, haptic; language is kept),
        // so the shared stamp does not move.
        assertEquals(500L, reset.effectiveSharedUpdatedAt)
        assertEquals(UpdatedBy.ANDROID, reset.updatedBy)
        assertEquals(Settings.CURRENT_SCHEMA_VERSION, reset.schemaVersion)
        // Even a newer PC snapshot cannot overwrite the phone's theme,
        // while its shared fields still win.
        val pcNewer = Settings(
            theme = ThemeMode.LIGHT,
            language = AppLanguage.ENGLISH,
            updatedAt = 1_500,
            sharedUpdatedAt = 1_500
        )
        val merged = reset.mergedWith(pcNewer, nowMs = 2_000)
        assertEquals(ThemeMode.DARK, merged.theme)
        assertEquals(AppLanguage.ENGLISH, merged.language)

        // Reset with shared fields already at defaults: updated_at moves, the
        // shared stamp is kept (not dropped to zero).
        val alreadyDefault = Settings(updatedAt = 500, sharedUpdatedAt = 500)
        val reset2 = alreadyDefault.resetToDefaults(nowMs = 1_000)
        assertEquals(1_000L, reset2.updatedAt)
        assertEquals(500L, reset2.effectiveSharedUpdatedAt)
    }

    @Test
    fun mergedWithStampsCurrentSchemaVersion() {
        val local = Settings(updatedAt = 100, sharedUpdatedAt = 100)
        val remote = Settings(
            schemaVersion = 99,
            theme = ThemeMode.LIGHT,
            language = AppLanguage.BENGALI,
            updatedAt = 200,
            sharedUpdatedAt = 200
        )
        val merged = local.mergedWith(remote, nowMs = 1_000)
        // Theme is device-only; shared language still syncs.
        assertEquals(ThemeMode.DARK, merged.theme)
        assertEquals(AppLanguage.BENGALI, merged.language)
        // Like the Rust merge: result is written in this version's schema.
        assertEquals(Settings.CURRENT_SCHEMA_VERSION, merged.schemaVersion)
    }

    @Test
    fun themeIsDeviceOnlyAndNeverSyncs() {
        // Phone light, PC dark with a newer shared change: shared fields
        // follow the PC, the phone keeps its own theme.
        val phone = Settings(
            theme = ThemeMode.LIGHT,
            updatedAt = 100,
            sharedUpdatedAt = 100
        )
        val pc = Settings(
            theme = ThemeMode.DARK,
            language = AppLanguage.BENGALI,
            updatedAt = 200,
            sharedUpdatedAt = 200
        )
        val merged = phone.mergedWith(pc, nowMs = 1_000)
        assertEquals(ThemeMode.LIGHT, merged.theme)
        assertEquals(AppLanguage.BENGALI, merged.language)

        // A theme-only difference is not a shared change, so it must not
        // bump the shared stamp (applySettings derives it from this).
        assertTrue(
            Settings(theme = ThemeMode.DARK)
                .sharedFieldsEqual(Settings(theme = ThemeMode.LIGHT))
        )
    }
}
