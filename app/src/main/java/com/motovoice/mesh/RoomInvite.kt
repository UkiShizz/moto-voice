package com.motovoice.mesh

import com.motovoice.model.DiscoveredRoom
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class RoomInvite(
    val roomId: String,
    val roomName: String,
    val hostName: String,
    val password: String = "",
    val version: Int = 1,
) {
    fun encode(): String {
        val body = Json.encodeToString(serializer(), this).toByteArray()
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(body)
    }

    fun applyTo(discovered: DiscoveredRoom): DiscoveredRoom = discovered.copy(
        name = roomName,
        hostName = hostName,
        locked = password.isNotBlank(),
    )

    companion object {
        private const val PREFIX = "motovoice://join/"

        fun decode(value: String): RoomInvite? = runCatching {
            require(value.startsWith(PREFIX))
            val bytes = Base64.getUrlDecoder().decode(value.removePrefix(PREFIX))
            Json.decodeFromString(serializer(), bytes.decodeToString()).also {
                require(it.version == 1 && it.roomId.isNotBlank())
            }
        }.getOrNull()
    }
}
