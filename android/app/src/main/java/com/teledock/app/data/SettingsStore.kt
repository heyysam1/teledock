package com.teledock.app.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "tele_dock")

/**
 * Local persistence (DataStore). Settings and the paired PC are stored as
 * JSON.
 */
class SettingsStore(context: Context) {

    private val store = context.applicationContext.dataStore
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private object Keys {
        val SETTINGS = stringPreferencesKey("settings_json")
        val PAIRED_PC = stringPreferencesKey("paired_pc_json")
        val PHONE_ID = stringPreferencesKey("phone_id")
        val PHONE_STATIC_PRIVATE = stringPreferencesKey("phone_static_private_b64")
        val PHONE_STATIC_PRIVATE_ENC = stringPreferencesKey("phone_static_private_enc")
        val PHONE_STATIC_PUBLIC = stringPreferencesKey("phone_static_public_b64")
    }

    // Decode off the main thread, and drop re-emissions where the value did
    // not change (DataStore emits on any key change, so saving the paired
    // PC would otherwise re-emit equal settings into the UI).
    val settings: Flow<Settings> = store.data.map { prefs ->
        prefs[Keys.SETTINGS]?.let { runCatching { json.decodeFromString<Settings>(it) }.getOrNull() }
            ?: Settings()
    }.distinctUntilChanged().flowOn(Dispatchers.Default)

    val pairedPc: Flow<PairedPc?> = store.data.map { prefs ->
        prefs[Keys.PAIRED_PC]?.let { runCatching { json.decodeFromString<PairedPc>(it) }.getOrNull() }
    }.distinctUntilChanged().flowOn(Dispatchers.Default)

    suspend fun saveSettings(settings: Settings) {
        store.edit { it[Keys.SETTINGS] = json.encodeToString(settings) }
    }

    /** Reset returns settings to defaults; pairing is kept. */
    suspend fun resetSettings(): Settings {
        val reset = settings.first().resetToDefaults()
        saveSettings(reset)
        return reset
    }

    suspend fun savePairedPc(pc: PairedPc?) {
        store.edit { prefs ->
            if (pc == null) prefs.remove(Keys.PAIRED_PC)
            else prefs[Keys.PAIRED_PC] = json.encodeToString(pc)
        }
    }

    /** Stable phone identity, created on first pairing attempt. */
    suspend fun phoneIdentity(): PhoneIdentity {
        var identity: PhoneIdentity? = null
        store.edit { prefs ->
            // A blank stored phone_id is corrupt, not an identity: the
            // desktop rejects empty phone_ids, so keeping it would loop every
            // pairing/reconnect into the same rejection.
            val storedId = prefs[Keys.PHONE_ID]
            val id = resolvePhoneId(storedId)
            if (id != storedId) prefs[Keys.PHONE_ID] = id
            val pub = prefs[Keys.PHONE_STATIC_PUBLIC]
            val enc = prefs[Keys.PHONE_STATIC_PRIVATE_ENC]
            val plain = prefs[Keys.PHONE_STATIC_PRIVATE]
            val privateB64 = when {
                enc != null -> KeystoreCrypto.decrypt(enc)?.let {
                    java.util.Base64.getEncoder().encodeToString(it)
                }
                plain != null -> {
                    // Migrate legacy plain storage into the Keystore wrap.
                    val wrapped = runCatching {
                        KeystoreCrypto.encrypt(java.util.Base64.getDecoder().decode(plain))
                    }.getOrNull()
                    if (wrapped != null) {
                        prefs[Keys.PHONE_STATIC_PRIVATE_ENC] = wrapped
                        prefs.remove(Keys.PHONE_STATIC_PRIVATE)
                    }
                    plain
                }
                else -> null
            }
            // Both halves must be one real keypair, not just well-formed: a
            // mismatched pair regenerates (phone pairs again) instead of
            // failing every handshake against its own advertised key.
            identity = if (privateB64 != null && pub != null &&
                com.teledock.app.protocol.NoiseKeys.isValidKeypair(privateB64, pub)
            ) {
                PhoneIdentity(id, privateB64, pub)
            } else {
                val keypair = com.teledock.app.protocol.NoiseKeys.generateStaticKeypair()
                PhoneIdentity(
                    id = id,
                    privateKeyB64 = keypair.privateKeyB64,
                    publicKeyB64 = keypair.publicKeyB64
                ).also {
                    prefs[Keys.PHONE_ID] = it.id
                    prefs[Keys.PHONE_STATIC_PUBLIC] = it.publicKeyB64
                    val wrapped = runCatching {
                        KeystoreCrypto.encrypt(
                            java.util.Base64.getDecoder().decode(it.privateKeyB64)
                        )
                    }.getOrNull()
                    if (wrapped != null) {
                        prefs[Keys.PHONE_STATIC_PRIVATE_ENC] = wrapped
                        prefs.remove(Keys.PHONE_STATIC_PRIVATE)
                    } else {
                        // Keystore unavailable: plain fallback (README note).
                        prefs[Keys.PHONE_STATIC_PRIVATE] = it.privateKeyB64
                        prefs.remove(Keys.PHONE_STATIC_PRIVATE_ENC)
                    }
                }
            }
        }
        return identity!!
    }
}
