package com.example.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import com.example.model.DiscoveredHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

class LanDiscoveryManager(private val context: Context) {

    companion object {
        const val BEACON_PORT = 49200
        const val NSD_SERVICE_TYPE = "_wavelink._tcp."
        private const val STALE_TIMEOUT_MS = 8000L
    }

    private val _hosts = MutableStateFlow<List<DiscoveredHost>>(emptyList())
    val hosts: StateFlow<List<DiscoveredHost>> = _hosts.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private var discoveryJob: Job? = null
    private var nsdManager: NsdManager? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private val hostMap = LinkedHashMap<String, DiscoveredHost>()
    private val mapLock = Any()

    fun startDiscovery(scope: CoroutineScope) {
        if (discoveryJob?.isActive == true) return
        _isScanning.value = true

        acquireMulticastLock()
        startNsd()

        discoveryJob = scope.launch(Dispatchers.IO) {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    soTimeout = 1000
                    bind(InetSocketAddress(BEACON_PORT))
                }
                val buf = ByteArray(1024)
                val packet = DatagramPacket(buf, buf.size)

                // Prune stale hosts periodically
                launch {
                    while (isActive) {
                        delay(2500)
                        pruneStaleHosts()
                    }
                }

                while (isActive) {
                    try {
                        socket.receive(packet)
                        val jsonStr = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        val senderIp = packet.address?.hostAddress ?: continue
                        parseBeacon(jsonStr, senderIp)?.let { upsertHost(it) }
                    } catch (_: SocketTimeoutException) {
                        // Keep polling while scanning
                    }
                }
            } catch (_: Exception) {
                // Socket bind may fail if offline or port busy; NSD continues in parallel
            } finally {
                try {
                    socket?.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    fun stopDiscovery() {
        _isScanning.value = false
        discoveryJob?.cancel()
        discoveryJob = null
        stopNsd()
        releaseMulticastLock()
    }

    private fun parseBeacon(raw: String, senderIp: String): DiscoveredHost? {
        return try {
            val json = JSONObject(raw)
            if (json.optString("proto") != "wavelink-v1") return null
            val id = json.optString("id").ifBlank { senderIp }
            val name = json.optString("name").ifBlank { senderIp }
            val os = json.optString("os").ifBlank { "Windows PC" }
            val ctrlPort = json.optInt("ctrlPort", 49201)
            val audioPort = json.optInt("audioPort", 49202)
            DiscoveredHost(
                id = id,
                name = name,
                ipAddress = senderIp,
                controlPort = ctrlPort,
                audioPort = audioPort,
                osLabel = os,
                lastSeenMs = System.currentTimeMillis()
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun upsertHost(host: DiscoveredHost) {
        synchronized(mapLock) {
            hostMap[host.ipAddress] = host
            _hosts.value = hostMap.values.sortedBy { it.name }
        }
    }

    private fun pruneStaleHosts() {
        val now = System.currentTimeMillis()
        synchronized(mapLock) {
            val iter = hostMap.entries.iterator()
            var changed = false
            while (iter.hasNext()) {
                val entry = iter.next()
                if (now - entry.value.lastSeenMs > STALE_TIMEOUT_MS) {
                    iter.remove()
                    changed = true
                }
            }
            if (changed) {
                _hosts.value = hostMap.values.sortedBy { it.name }
            }
        }
    }

    private fun startNsd() {
        try {
            val mgr = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
            nsdManager = mgr
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) {}
                override fun onServiceFound(service: NsdServiceInfo) {
                    if (service.serviceType.contains("_wavelink")) {
                        @Suppress("DEPRECATION")
                        mgr.resolveService(service, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
                            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                                @Suppress("DEPRECATION")
                                val hostIp = serviceInfo.host?.hostAddress ?: return
                                val ctrlPort = if (serviceInfo.port > 0) serviceInfo.port else 49201
                                upsertHost(
                                    DiscoveredHost(
                                        id = hostIp,
                                        name = serviceInfo.serviceName.ifBlank { hostIp },
                                        ipAddress = hostIp,
                                        controlPort = ctrlPort,
                                        audioPort = ctrlPort + 1,
                                        osLabel = "Windows PC (mDNS)",
                                        lastSeenMs = System.currentTimeMillis()
                                    )
                                )
                            }
                        })
                    }
                }

                override fun onServiceLost(service: NsdServiceInfo) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            }
            discoveryListener = listener
            mgr.discoverServices(NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Exception) {
        }
    }

    private fun stopNsd() {
        try {
            val mgr = nsdManager
            val listener = discoveryListener
            if (mgr != null && listener != null) {
                mgr.stopServiceDiscovery(listener)
            }
        } catch (_: Exception) {
        } finally {
            discoveryListener = null
        }
    }

    private fun acquireMulticastLock() {
        try {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wifi?.createMulticastLock("WaveLinkDiscoveryLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseMulticastLock() {
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (_: Exception) {
        } finally {
            multicastLock = null
        }
    }
}
