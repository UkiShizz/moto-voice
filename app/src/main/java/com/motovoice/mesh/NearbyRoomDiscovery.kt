package com.motovoice.mesh

import android.content.Context
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Strategy
import com.motovoice.model.DiscoveredRoom
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class NearbyRoomDiscovery(context: Context) {
    private val client = Nearby.getConnectionsClient(context.applicationContext)
    private val found = ConcurrentHashMap<String, DiscoveredRoom>()
    private val _rooms = MutableStateFlow<List<DiscoveredRoom>>(emptyList())
    val rooms: StateFlow<List<DiscoveredRoom>> = _rooms.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()
    private var running = false

    private val callback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            EndpointAdvertisement.decode(info.endpointName)?.let { ad ->
                found[endpointId] = DiscoveredRoom(
                    roomId = ad.roomId,
                    name = ad.roomName,
                    hostName = ad.hostName,
                    locked = ad.locked,
                    hostAddress = "",
                    port = 0,
                    gatewayEndpointId = endpointId,
                    hops = ad.hops,
                )
                _error.value = null
                publish()
            }
        }

        override fun onEndpointLost(endpointId: String) {
            found.remove(endpointId)
            publish()
        }
    }

    fun start() {
        if (running) return
        running = true
        _error.value = null
        client.startDiscovery(
            SERVICE_ID,
            callback,
            DiscoveryOptions.Builder()
                .setStrategy(Strategy.P2P_CLUSTER)
                .setLowPower(false)
                .build(),
        ).addOnFailureListener {
            running = false
            _error.value = "Nearby не запустил поиск: ${it.localizedMessage ?: it.javaClass.simpleName}"
        }
    }

    fun stop() {
        if (!running) return
        running = false
        client.stopDiscovery()
        found.clear()
        publish()
    }

    private fun publish() {
        _rooms.value = found.values
            .groupBy { it.roomId }
            .mapNotNull { (_, gateways) -> gateways.minByOrNull { it.hops } }
            .sortedWith(compareBy<DiscoveredRoom> { it.hops }.thenBy { it.name.lowercase() })
    }

    companion object {
        const val SERVICE_ID = "com.motovoice.mesh.v1"
    }
}

data class EndpointAdvertisement(
    val roomId: String,
    val locked: Boolean,
    val hops: Int,
    val participantId: String,
    val roomName: String,
    val hostName: String,
) {
    fun encode(): String = listOf(
        PREFIX,
        roomId.uuidCompact(),
        if (locked) "1" else "0",
        hops.coerceIn(0, 99).toString(),
        participantId.uuidCompact(),
        roomName.b64(ROOM_NAME_BYTES),
        hostName.b64(HOST_NAME_BYTES),
    ).joinToString("|")

    companion object {
        private const val PREFIX = "MV2"
        private const val ROOM_NAME_BYTES = 18
        private const val HOST_NAME_BYTES = 12

        fun decode(value: String): EndpointAdvertisement? = runCatching {
            val parts = value.split('|')
            require(parts.size == 7 && parts[0] == PREFIX)
            EndpointAdvertisement(
                roomId = parts[1].uuidFromCompact(),
                locked = parts[2] == "1",
                hops = parts[3].toInt(),
                participantId = parts[4].uuidFromCompact(),
                roomName = parts[5].unb64(),
                hostName = parts[6].unb64(),
            )
        }.getOrNull()

        private fun String.b64(maxBytes: Int): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(takeUtf8(maxBytes).toByteArray())

        private fun String.unb64(): String = Base64.getUrlDecoder().decode(this).decodeToString()

        private fun String.uuidCompact(): String {
            val uuid = UUID.fromString(this)
            val bytes = ByteBuffer.allocate(16)
                .putLong(uuid.mostSignificantBits)
                .putLong(uuid.leastSignificantBits)
                .array()
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        private fun String.uuidFromCompact(): String {
            val bytes = Base64.getUrlDecoder().decode(this)
            require(bytes.size == 16)
            val buffer = ByteBuffer.wrap(bytes)
            return UUID(buffer.long, buffer.long).toString()
        }

        private fun String.takeUtf8(maxBytes: Int): String {
            val result = StringBuilder()
            for (character in this) {
                if ((result.toString() + character).toByteArray().size > maxBytes) break
                result.append(character)
            }
            return result.toString()
        }
    }
}
