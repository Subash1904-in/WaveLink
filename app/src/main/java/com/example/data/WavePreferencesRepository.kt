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
import com.example.model.PhoneAudioSource
import com.example.model.StreamDirection
import com.example.model.TransportMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.waveDataStore: DataStore<Preferences> by preferencesDataStore(name = "wavelink_prefs")

data class SavedSettings(
    val savedWifiHost: DiscoveredHost? = null,
    val savedBluetoothHost: DiscoveredHost? = null,
    val savedPin: String = "",
    val latencyPreset: LatencyPreset = LatencyPreset.BALANCED,
    val phoneGain: Float = 1.0f,
    val transportMode: TransportMode = TransportMode.WIFI,
    val streamDirection: StreamDirection = StreamDirection.PC_TO_PHONE,
    val phoneAudioSource: PhoneAudioSource = PhoneAudioSource.MEDIA_AUDIO
) {
    fun hostFor(mode: TransportMode): DiscoveredHost? = when (mode) {
        TransportMode.WIFI -> savedWifiHost
        TransportMode.BLUETOOTH -> savedBluetoothHost
    }
}

class WavePreferencesRepository(private val context: Context) {

    private object Keys {
        val HOST_ID = stringPreferencesKey("host_id")
        val HOST_NAME = stringPreferencesKey("host_name")
        val HOST_IP = stringPreferencesKey("host_ip")
        val HOST_CTRL_PORT = intPreferencesKey("host_ctrl_port")
        val HOST_AUDIO_PORT = intPreferencesKey("host_audio_port")
        val HOST_PIN = stringPreferencesKey("host_pin")
        val BT_NAME = stringPreferencesKey("bt_name")
        val BT_ADDRESS = stringPreferencesKey("bt_address")
        val LATENCY_PRESET = stringPreferencesKey("latency_preset")
        val PHONE_GAIN = floatPreferencesKey("phone_gain")
        val TRANSPORT_MODE = stringPreferencesKey("transport_mode")
        val STREAM_DIRECTION = stringPreferencesKey("stream_direction")
        val PHONE_SOURCE = stringPreferencesKey("phone_source")
    }

    val settings: Flow<SavedSettings> = context.waveDataStore.data.map { prefs ->
        val ip = prefs[Keys.HOST_IP]
        val savedWifiHost = if (!ip.isNullOrBlank()) {
            DiscoveredHost(
                id = prefs[Keys.HOST_ID] ?: ip,
                name = prefs[Keys.HOST_NAME] ?: ip,
                ipAddress = ip,
                controlPort = prefs[Keys.HOST_CTRL_PORT] ?: 49201,
                audioPort = prefs[Keys.HOST_AUDIO_PORT] ?: 49202,
                transport = TransportMode.WIFI,
                osLabel = "Saved Windows PC",
                isSaved = true
            )
        } else {
            null
        }

        val btAddr = prefs[Keys.BT_ADDRESS]
        val savedBtHost = if (!btAddr.isNullOrBlank()) {
            DiscoveredHost(
                id = btAddr,
                name = prefs[Keys.BT_NAME] ?: btAddr,
                bluetoothAddress = btAddr,
                transport = TransportMode.BLUETOOTH,
                osLabel = "Bluetooth PC",
                isSaved = true
            )
        } else {
            null
        }

        val preset = prefs[Keys.LATENCY_PRESET]?.let { name ->
            LatencyPreset.entries.firstOrNull { it.name == name }
        } ?: LatencyPreset.BALANCED

        val transport = prefs[Keys.TRANSPORT_MODE]?.let { name ->
            TransportMode.entries.firstOrNull { it.name == name }
        } ?: TransportMode.WIFI

        val direction = prefs[Keys.STREAM_DIRECTION]?.let { name ->
            StreamDirection.entries.firstOrNull { it.name == name }
        } ?: StreamDirection.PC_TO_PHONE

        val source = prefs[Keys.PHONE_SOURCE]?.let { name ->
            PhoneAudioSource.entries.firstOrNull { it.name == name }
        } ?: PhoneAudioSource.MEDIA_AUDIO

        SavedSettings(
            savedWifiHost = savedWifiHost,
            savedBluetoothHost = savedBtHost,
            savedPin = prefs[Keys.HOST_PIN] ?: "",
            latencyPreset = preset,
            phoneGain = (prefs[Keys.PHONE_GAIN] ?: 1.0f).coerceIn(0f, 1.5f),
            transportMode = transport,
            streamDirection = direction,
            phoneAudioSource = source
        )
    }

    suspend fun savePairedHost(host: DiscoveredHost, pin: String) {
        context.waveDataStore.edit { prefs ->
            if (host.transport == TransportMode.BLUETOOTH) {
                prefs[Keys.BT_NAME] = host.name
                prefs[Keys.BT_ADDRESS] = host.bluetoothAddress
            } else {
                prefs[Keys.HOST_ID] = host.id
                prefs[Keys.HOST_NAME] = host.name
                prefs[Keys.HOST_IP] = host.ipAddress
                prefs[Keys.HOST_CTRL_PORT] = host.controlPort
                prefs[Keys.HOST_AUDIO_PORT] = host.audioPort
                prefs[Keys.HOST_PIN] = pin
            }
        }
    }

    suspend fun clearPairedHost(transportMode: TransportMode) {
        context.waveDataStore.edit { prefs ->
            if (transportMode == TransportMode.BLUETOOTH) {
                prefs.remove(Keys.BT_NAME)
                prefs.remove(Keys.BT_ADDRESS)
            } else {
                prefs.remove(Keys.HOST_ID)
                prefs.remove(Keys.HOST_NAME)
                prefs.remove(Keys.HOST_IP)
                prefs.remove(Keys.HOST_CTRL_PORT)
                prefs.remove(Keys.HOST_AUDIO_PORT)
                prefs.remove(Keys.HOST_PIN)
            }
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

    suspend fun saveTransportMode(mode: TransportMode) {
        context.waveDataStore.edit { prefs ->
            prefs[Keys.TRANSPORT_MODE] = mode.name
        }
    }

    suspend fun saveStreamDirection(direction: StreamDirection) {
        context.waveDataStore.edit { prefs ->
            prefs[Keys.STREAM_DIRECTION] = direction.name
        }
    }

    suspend fun savePhoneAudioSource(source: PhoneAudioSource) {
        context.waveDataStore.edit { prefs ->
            prefs[Keys.PHONE_SOURCE] = source.name
        }
    }
}
