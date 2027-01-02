package com.teledock.app.data

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/**
 * Settings model, The same field names and values are used on desktop (Rust
 * core) and in settings_sync payloads, so the JSON names here are part of the
 * protocol, not a local detail.
 */
@Serializable
enum class ThemeMode {
    @SerialName("dark") DARK,
    @SerialName("light") LIGHT
}

/** The 15 UI languages. Native names are shown in the picker. */
@Serializable
enum class AppLanguage(val code: String, val nativeName: String, val isRtl: Boolean = false) {
    @SerialName("en") ENGLISH("en", "English"),
    @SerialName("bn") BENGALI("bn", "বাংলা"),
    @SerialName("hi") HINDI("hi", "हिन्दी"),
    @SerialName("ur") URDU("ur", "اردو", isRtl = true),
    @SerialName("ar") ARABIC("ar", "العربية", isRtl = true),
    @SerialName("es") SPANISH("es", "Español"),
    @SerialName("fr") FRENCH("fr", "Français"),
    @SerialName("de") GERMAN("de", "Deutsch"),
    @SerialName("pt") PORTUGUESE("pt", "Português"),
    @SerialName("ru") RUSSIAN("ru", "Русский"),
    @SerialName("zh") CHINESE("zh", "简体中文"),
    @SerialName("ja") JAPANESE("ja", "日本語"),
    @SerialName("ko") KOREAN("ko", "한국어"),
    @SerialName("id") INDONESIAN("id", "Bahasa Indonesia"),
    @SerialName("tr") TURKISH("tr", "Türkçe");

    companion object {
        fun fromCode(code: String?): AppLanguage =
            entries.firstOrNull { it.code == code } ?: ENGLISH
    }
}

@Serializable
enum class Transport {
    @SerialName("wifi") WIFI,
    @SerialName("usb") USB,
    @SerialName("bluetooth") BLUETOOTH
}

@Serializable
enum class KeyboardMode {
    @SerialName("live") LIVE,
    @SerialName("compose") COMPOSE
}

@Serializable
enum class NewlineBehavior {
    @SerialName("enter") ENTER,
    @SerialName("shift_enter") SHIFT_ENTER
}

@Serializable
enum class NcStrength {
    @SerialName("low") LOW,
    @SerialName("medium") MEDIUM,
    @SerialName("high") HIGH
}

@Serializable
enum class MicCodec {
    @SerialName("opus") OPUS,
    @SerialName("pcm") PCM
}

@Serializable
enum class WebcamResolution {
    @SerialName("480p") P480,
    @SerialName("720p") P720,
    @SerialName("1080p") P1080,
    @SerialName("1440p") P1440
}

@Serializable
enum class WebcamCamera {
    @SerialName("front") FRONT,
    @SerialName("back") BACK
}

@Serializable
data class MicrophoneSettings(
    @SerialName("noise_cancellation") val noiseCancellation: Boolean = true,
    @SerialName("nc_strength") val ncStrength: NcStrength = NcStrength.MEDIUM,
    @SerialName("gain_db") val gainDb: Double = 0.0,
    val muted: Boolean = false,
    val codec: MicCodec = MicCodec.OPUS,
    @SerialName("wpm_enabled") val wpmEnabled: Boolean = false
)

@Serializable
data class WebcamSettings(
    val resolution: WebcamResolution = WebcamResolution.P720,
    val fps: Int = 30,
    val camera: WebcamCamera = WebcamCamera.FRONT
)

@Serializable
enum class UpdatedBy {
    @SerialName("desktop") DESKTOP,
    @SerialName("android") ANDROID
}

@Serializable(with = SettingsSerializer::class)
data class Settings(
    @SerialName("schema_version") val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    /**
     * Device-only: each device keeps its own theme. Sync never overwrites
     * it and changing it does not bump the shared stamp. Kept in the
     * payload so old/new versions round-trip.
     */
    val theme: ThemeMode = ThemeMode.DARK,
    val language: AppLanguage = AppLanguage.ENGLISH,
    @SerialName("auto_reconnect") val autoReconnect: Boolean = true,
    val notifications: Boolean = true,
    /** Android-only; never overwritten by sync. */
    @SerialName("haptic_feedback") val hapticFeedback: Boolean = true,
    @SerialName("keyboard_mode") val keyboardMode: KeyboardMode = KeyboardMode.LIVE,
    @SerialName("keyboard_paste_long_text") val keyboardPasteLongText: Boolean = false,
    @SerialName("newline_behavior") val newlineBehavior: NewlineBehavior = NewlineBehavior.ENTER,
    val microphone: MicrophoneSettings = MicrophoneSettings(),
    val webcam: WebcamSettings = WebcamSettings(),
    @SerialName("connection_priority")
    val connectionPriority: List<Transport> = listOf(Transport.WIFI, Transport.USB, Transport.BLUETOOTH),
    // Desktop-only fields. Kept in the model so settings_sync round-trips
    // losslessly; Android never edits them and sync never overwrites them.
    @SerialName("start_with_windows") val startWithWindows: Boolean = false,
    @SerialName("minimize_to_tray") val minimizeToTray: Boolean = true,
    @SerialName("launch_minimized") val launchMinimized: Boolean = false,
    @SerialName("keyboard_per_app_enabled") val keyboardPerAppEnabled: Boolean = false,
    @SerialName("active_mic_preset_id") val activeMicPresetId: String = "flat",
    @SerialName("active_speaker_preset_id") val activeSpeakerPresetId: String = "flat",
    /** Advanced desktop-only: connection diagnostics on the PC. */
    @SerialName("debug_mode") val debugMode: Boolean = false,
    /** Advanced desktop-only: explicit adb path on the PC. */
    @SerialName("adb_path") val adbPath: String = "",
    /** Epoch milliseconds of the last change of any kind. */
    @SerialName("updated_at") val updatedAt: Long = 0L,
    /**
     * Last shared-field change; null in old files (falls back to updated_at).
     */
    @SerialName("shared_updated_at") val sharedUpdatedAt: Long? = null,
    @SerialName("updated_by") val updatedBy: UpdatedBy = UpdatedBy.ANDROID,
    /** Unknown fields from a newer app version: kept, not deleted on sync. */
    val extra: Map<String, JsonElement> = emptyMap()
) {
    val effectiveSharedUpdatedAt: Long get() = sharedUpdatedAt ?: updatedAt

    fun sharedFieldsEqual(other: Settings): Boolean =
        // Theme is device-only, deliberately not compared here.
        language == other.language &&
            autoReconnect == other.autoReconnect && notifications == other.notifications &&
            keyboardMode == other.keyboardMode &&
            keyboardPasteLongText == other.keyboardPasteLongText &&
            newlineBehavior == other.newlineBehavior &&
            microphone == other.microphone && webcam == other.webcam &&
            connectionPriority == other.connectionPriority

    /**
     * Clamp/repair values from the wire or an old file, incl. future stamps.
     */
    fun sanitized(nowMs: Long = System.currentTimeMillis()): Settings {
        val priority = (connectionPriority.distinct() +
            listOf(Transport.WIFI, Transport.USB, Transport.BLUETOOTH))
            .distinct().take(3)
        return copy(
            microphone = microphone.copy(gainDb = microphone.gainDb.coerceIn(-12.0, 24.0)),
            webcam = webcam.copy(fps = if (webcam.fps in listOf(25, 30, 60)) webcam.fps else 30),
            connectionPriority = priority,
            updatedAt = minOf(updatedAt, nowMs),
            sharedUpdatedAt = sharedUpdatedAt?.let { minOf(it, nowMs) }
        )
    }

    /**
     * Merge a settings_sync payload from the PC: shared fields follow last-
     * write-wins on updated_at; device-only fields (theme and haptic here,
     * Windows/EQ fields on desktop) are never taken from the other device.
     */
    fun mergedWith(
        remote: Settings,
        nowMs: Long = System.currentTimeMillis()
    ): Settings {
        // A remote clock in the future is clamped to now, never wins forever.
        val remoteShared = minOf(remote.effectiveSharedUpdatedAt, nowMs)
        if (remoteShared <= effectiveSharedUpdatedAt) return this
        return remote.copy(
            // Like the Rust merge: the merged result is written in this
            // version's schema, whatever the remote claimed.
            schemaVersion = CURRENT_SCHEMA_VERSION,
            theme = theme,
            hapticFeedback = hapticFeedback,
            startWithWindows = startWithWindows,
            minimizeToTray = minimizeToTray,
            launchMinimized = launchMinimized,
            keyboardPerAppEnabled = keyboardPerAppEnabled,
            activeMicPresetId = activeMicPresetId,
            activeSpeakerPresetId = activeSpeakerPresetId,
            debugMode = debugMode,
            adbPath = adbPath,
            updatedAt = maxOf(updatedAt, minOf(remote.updatedAt, nowMs)),
            sharedUpdatedAt = remoteShared,
            extra = extra + remote.extra
        ).sanitized(nowMs)
    }

    /**
     * Stamp a local change. A device-only change moves updated_at only; the
     * shared stamp moves only when a shared field actually changed.
     */
    fun touched(
        sharedChanged: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): Settings = if (sharedChanged) {
        copy(updatedAt = nowMs, sharedUpdatedAt = nowMs, updatedBy = UpdatedBy.ANDROID)
    } else {
        copy(
            updatedAt = nowMs,
            sharedUpdatedAt = sharedUpdatedAt ?: updatedAt,
            updatedBy = UpdatedBy.ANDROID
        )
    }

    /**
     * Reset to defaults, desktop-style: language is kept, and the result is
     * stamped like any other local change — updated_at always moves, the
     * shared stamp moves when a shared field actually changed.
     */
    fun resetToDefaults(nowMs: Long = System.currentTimeMillis()): Settings {
        // Carry the stamps over so a reset that changes no shared field keeps
        // the shared stamp instead of dropping it to zero.
        val defaults = Settings(
            language = language,
            extra = extra,
            updatedAt = updatedAt,
            sharedUpdatedAt = sharedUpdatedAt
        )
        return defaults.touched(
            sharedChanged = !defaults.sharedFieldsEqual(this),
            nowMs = nowMs
        )
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 1
    }
}

/** Wire shape of Settings without [Settings.extra]; see SettingsSerializer. */
@Serializable
private data class SettingsSurrogate(
    @SerialName("schema_version") val schemaVersion: Int = Settings.CURRENT_SCHEMA_VERSION,
    val theme: ThemeMode = ThemeMode.DARK,
    val language: AppLanguage = AppLanguage.ENGLISH,
    @SerialName("auto_reconnect") val autoReconnect: Boolean = true,
    val notifications: Boolean = true,
    @SerialName("haptic_feedback") val hapticFeedback: Boolean = true,
    @SerialName("keyboard_mode") val keyboardMode: KeyboardMode = KeyboardMode.LIVE,
    @SerialName("keyboard_paste_long_text") val keyboardPasteLongText: Boolean = false,
    @SerialName("newline_behavior") val newlineBehavior: NewlineBehavior = NewlineBehavior.ENTER,
    val microphone: MicrophoneSettings = MicrophoneSettings(),
    val webcam: WebcamSettings = WebcamSettings(),
    @SerialName("connection_priority")
    val connectionPriority: List<Transport> =
        listOf(Transport.WIFI, Transport.USB, Transport.BLUETOOTH),
    @SerialName("start_with_windows") val startWithWindows: Boolean = false,
    @SerialName("minimize_to_tray") val minimizeToTray: Boolean = true,
    @SerialName("launch_minimized") val launchMinimized: Boolean = false,
    @SerialName("keyboard_per_app_enabled") val keyboardPerAppEnabled: Boolean = false,
    @SerialName("active_mic_preset_id") val activeMicPresetId: String = "flat",
    @SerialName("active_speaker_preset_id") val activeSpeakerPresetId: String = "flat",
    @SerialName("debug_mode") val debugMode: Boolean = false,
    @SerialName("adb_path") val adbPath: String = "",
    @SerialName("updated_at") val updatedAt: Long = 0L,
    @SerialName("shared_updated_at") val sharedUpdatedAt: Long? = null,
    @SerialName("updated_by") val updatedBy: UpdatedBy = UpdatedBy.ANDROID
)

/**
 * Settings JSON with unknown-field preservation: keys this version does not
 * know land in [Settings.extra] and are written back untouched, so syncing
 * with a newer app never deletes its fields.
 */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
object SettingsSerializer : KSerializer<Settings> {
    private val surrogate = SettingsSurrogate.serializer()
    override val descriptor: SerialDescriptor = surrogate.descriptor

    override fun serialize(encoder: Encoder, value: Settings) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: error("Settings is only serializable as JSON")
        val known = jsonEncoder.json.encodeToJsonElement(
            surrogate,
            SettingsSurrogate(
                schemaVersion = value.schemaVersion,
                theme = value.theme,
                language = value.language,
                autoReconnect = value.autoReconnect,
                notifications = value.notifications,
                hapticFeedback = value.hapticFeedback,
                keyboardMode = value.keyboardMode,
                keyboardPasteLongText = value.keyboardPasteLongText,
                newlineBehavior = value.newlineBehavior,
                microphone = value.microphone,
                webcam = value.webcam,
                connectionPriority = value.connectionPriority,
                startWithWindows = value.startWithWindows,
                minimizeToTray = value.minimizeToTray,
                launchMinimized = value.launchMinimized,
                keyboardPerAppEnabled = value.keyboardPerAppEnabled,
                activeMicPresetId = value.activeMicPresetId,
                activeSpeakerPresetId = value.activeSpeakerPresetId,
                debugMode = value.debugMode,
                adbPath = value.adbPath,
                updatedAt = value.updatedAt,
                sharedUpdatedAt = value.sharedUpdatedAt,
                updatedBy = value.updatedBy
            )
        ) as JsonObject
        val merged = JsonObject(known + value.extra.filterKeys { it !in known })
        jsonEncoder.encodeJsonElement(merged)
    }

    override fun deserialize(decoder: Decoder): Settings {
        val jsonDecoder = decoder as? JsonDecoder
            ?: error("Settings is only deserializable from JSON")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: error("Settings must be a JSON object")
        val knownNames = (0 until surrogate.descriptor.elementsCount)
            .map { surrogate.descriptor.getElementName(it) }.toSet()
        val extra = obj.filterKeys { it !in knownNames }
        val s = jsonDecoder.json.decodeFromJsonElement(
            surrogate, JsonObject(obj.filterKeys { it in knownNames })
        )
        return Settings(
            schemaVersion = s.schemaVersion,
            theme = s.theme,
            language = s.language,
            autoReconnect = s.autoReconnect,
            notifications = s.notifications,
            hapticFeedback = s.hapticFeedback,
            keyboardMode = s.keyboardMode,
            keyboardPasteLongText = s.keyboardPasteLongText,
            newlineBehavior = s.newlineBehavior,
            microphone = s.microphone,
            webcam = s.webcam,
            connectionPriority = s.connectionPriority,
            startWithWindows = s.startWithWindows,
            minimizeToTray = s.minimizeToTray,
            launchMinimized = s.launchMinimized,
            keyboardPerAppEnabled = s.keyboardPerAppEnabled,
            activeMicPresetId = s.activeMicPresetId,
            activeSpeakerPresetId = s.activeSpeakerPresetId,
            debugMode = s.debugMode,
            adbPath = s.adbPath,
            updatedAt = s.updatedAt,
            sharedUpdatedAt = s.sharedUpdatedAt,
            updatedBy = s.updatedBy,
            extra = extra
        )
    }
}
