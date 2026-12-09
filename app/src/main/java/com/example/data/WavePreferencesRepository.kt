package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.model.DiscoveredHost
import com.example.model.LatencyPreset
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.waveDataStore: DataStore<Preferences> by preferencesDataStore(name = "wavelink_prefs")

data class SavedSettings(
    val savedHost: DiscoveredHost? = null,
    val savedPin: String = "",
    val latencyPreset: LatencyPreset = LatencyPreset.LOW,
    val phoneGain: Float = 1.0f
)

class WavePreferencesRepository(private val context: Context) {

    private object Keys {
        val HOST_ID = stringPreferencesKey("host_id")
        val HOST_NAME = stringPreferencesKey("host_name")
        val HOST_IP = stringPreferencesKey("host_ip")
        val HOST_CTRL_PORT = intPreferencesKey("host_ctrl_port")
        val HOST_AUDIO_PORT = intPreferencesKey("host_audio_port")
        val HOST_PIN = stringPreferencesKey("host_pin")
        val LATENCY_PRESET = stringPreferencesKey("latency_preset")
        val PHONE_GAIN = floatPreferencesKey("phone_gain")
    }

    val settings: Flow<SavedSettings> = context.waveDataStore.data.map { prefs ->
        val ip = prefs[Keys.HOST_IP]
        val savedHost = if (!ip.isNullOrBlank()) {
            DiscoveredHost(
                id = prefs[Keys.HOST_ID] ?: ip,
                name = prefs[Keys.HOST_NAME] ?: ip,
                ipAddress = ip,
                controlPort = prefs[Keys.HOST_CTRL_PORT] ?: 49201,
                audioPort = prefs[Keys.HOST_AUDIO_PORT] ?: 49202,
                osLabel = "Saved Windows PC",
                isSaved = true
            )
        } else {
            null
        }

        val preset = prefs[Keys.LATENCY_PRESET]?.let { name ->
            LatencyPreset.entries.firstOrNull { it.name == name }
        } ?: LatencyPreset.LOW

        SavedSettings(
            savedHost = savedHost,
            savedPin = prefs[Keys.HOST_PIN] ?: "",
            latencyPreset = preset,
            phoneGain = (prefs[Keys.PHONE_GAIN] ?: 1.0f).coerceIn(0f, 1.5f)
        )
    }

    suspend fun savePairedHost(host: DiscoveredHost, pin: String) {
        context.waveDataStore.edit { prefs ->
            prefs[Keys.HOST_ID] = host.id
            prefs[Keys.HOST_NAME] = host.name
            prefs[Keys.HOST_IP] = host.ipAddress
            prefs[Keys.HOST_CTRL_PORT] = host.controlPort
            prefs[Keys.HOST_AUDIO_PORT] = host.audioPort
            prefs[Keys.HOST_PIN] = pin
        }
    }

    suspend fun clearPairedHost() {
        context.waveDataStore.edit { prefs ->
            prefs.remove(Keys.HOST_ID)
            prefs.remove(Keys.HOST_NAME)
            prefs.remove(Keys.HOST_IP)
            prefs.remove(Keys.HOST_CTRL_PORT)
            prefs.remove(Keys.HOST_AUDIO_PORT)
            prefs.remove(Keys.HOST_PIN)
        }
    }

    suspend fun saveLatencyPreset(preset: LatencyPreset) {
        context.waveDataStore.edit { prefs ->
            prefs[Keys.LATENCY_PRESET] = preset.name
        }
    }

    suspend fun savePhoneGain(gain: Float) {
        context.waveDataStore.edit { prefs ->
            prefs[Keys.PHONE_GAIN] = gain.coerceIn(0f, 1.5f)
        }
    }
}
