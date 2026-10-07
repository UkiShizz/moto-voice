package com.motovoice.model

import kotlinx.serialization.Serializable

const val PROTOCOL_VERSION = 1
const val MAX_PARTICIPANTS = 6

@Serializable
data class DiscoveredRoom(
    val roomId: String,
    val name: String,
    val hostName: String,
    val locked: Boolean,
    val hostAddress: String,
    val port: Int,
    val protocolVersion: Int = PROTOCOL_VERSION,
    val gatewayEndpointId: String? = null,
    val hops: Int = 0,
    val latencyMs: Long? = null,
)

@Serializable
data class Participant(
    val id: String,
    val name: String,
    val isHost: Boolean = false,
    val muted: Boolean = false,
)

data class RoomSession(
    val room: DiscoveredRoom,
    val localParticipantId: String,
    val participants: List<Participant>,
    val isMuted: Boolean = false,
    val isConnecting: Boolean = false,
)

sealed interface AppScreen {
    data object Lobby : AppScreen
    data object CreateRoom : AppScreen
    data class Password(val room: DiscoveredRoom) : AppScreen
    data object ActiveRoom : AppScreen
}
