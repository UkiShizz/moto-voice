package com.motovoice.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import com.motovoice.model.DiscoveredRoom
import com.motovoice.model.PROTOCOL_VERSION
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class RoomDiscovery(context: Context) {
    private val appContext = context.applicationContext
    private val nsd = appContext.getSystemService(NsdManager::class.java)
    private val wifi = appContext.getSystemService(WifiManager::class.java)
    private val found = ConcurrentHashMap<String, DiscoveredRoom>()
    private val _rooms = MutableStateFlow<List<DiscoveredRoom>>(emptyList())
    val rooms: StateFlow<List<DiscoveredRoom>> = _rooms.asStateFlow()

    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    fun startDiscovery() {
        if (discoveryListener != null) return
        multicastLock = wifi.createMulticastLock("motovoice-discovery").apply {
            setReferenceCounted(false)
            acquire()
        }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit

            override fun onServiceFound(service: NsdServiceInfo) {
                if (service.serviceType.startsWith(SERVICE_TYPE)) resolve(service)
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                found.remove(service.serviceName)
                publishRooms()
            }

            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "NSD start failed: $errorCode")
                stopDiscovery()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "NSD stop failed: $errorCode")
                discoveryListener = null
                releaseMulticastLock()
            }
        }
        discoveryListener = listener
        nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    @Suppress("DEPRECATION")
    private fun resolve(service: NsdServiceInfo) {
        nsd.resolveService(service, object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.d(TAG, "NSD resolve failed for ${serviceInfo.serviceName}: $errorCode")
            }

            override fun onServiceResolved(info: NsdServiceInfo) {
                val attrs = info.attributes.mapValues { (_, value) -> value.toString(Charsets.UTF_8) }
                val id = attrs["id"] ?: return
                val version = attrs["v"]?.toIntOrNull() ?: return
                if (version != PROTOCOL_VERSION) return
                val address = info.host?.hostAddress ?: return
                found[info.serviceName] = DiscoveredRoom(
                    roomId = id,
                    name = attrs["room"].orEmpty().ifBlank { "Комната" },
                    hostName = attrs["host"].orEmpty().ifBlank { "Хост" },
                    locked = attrs["locked"] == "1",
                    hostAddress = address,
                    port = info.port,
                    protocolVersion = version,
                )
                publishRooms()
            }
        })
    }

    fun advertise(room: DiscoveredRoom) {
        stopAdvertising()
        val info = NsdServiceInfo().apply {
            serviceName = "MotoVoice-${room.roomId.take(12)}"
            serviceType = SERVICE_TYPE
            port = room.port
            setAttribute("id", room.roomId)
            setAttribute("room", room.name.take(40))
            setAttribute("host", room.hostName.take(30))
            setAttribute("locked", if (room.locked) "1" else "0")
            setAttribute("v", PROTOCOL_VERSION.toString())
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD registration failed: $errorCode")
            }
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD unregister failed: $errorCode")
            }
        }
        registrationListener = listener
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    fun stopAdvertising() {
        registrationListener?.let {
            runCatching { nsd.unregisterService(it) }
            registrationListener = null
        }
    }

    fun stopDiscovery() {
        discoveryListener?.let {
            runCatching { nsd.stopServiceDiscovery(it) }
            discoveryListener = null
        }
        found.clear()
        publishRooms()
        releaseMulticastLock()
    }

    fun close() {
        stopAdvertising()
        stopDiscovery()
    }

    private fun publishRooms() {
        _rooms.value = found.values.sortedBy { it.name.lowercase() }
    }

    private fun releaseMulticastLock() {
        multicastLock?.let { if (it.isHeld) it.release() }
        multicastLock = null
    }

    companion object {
        const val SERVICE_TYPE = "_motovoice._tcp."
        private const val TAG = "RoomDiscovery"
    }
}
