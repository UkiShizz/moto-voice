package com.motovoice.signaling

import com.motovoice.model.Participant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
sealed interface SignalMessage {
    @Serializable
    @SerialName("challenge")
    data class Challenge(
        val roomId: String,
        val salt: String,
        val nonce: String,
        val passwordRequired: Boolean,
    ) : SignalMessage

    @Serializable
    @SerialName("join")
    data class Join(
        val participantId: String,
        val name: String,
        val proof: String = "",
    ) : SignalMessage

    @Serializable
    @SerialName("welcome")
    data class Welcome(
        val participantId: String,
        val participants: List<Participant>,
    ) : SignalMessage

    @Serializable
    @SerialName("participant_joined")
    data class ParticipantJoined(val participant: Participant) : SignalMessage

    @Serializable
    @SerialName("participant_left")
    data class ParticipantLeft(val participantId: String) : SignalMessage

    @Serializable
    @SerialName("participant_muted")
    data class ParticipantMuted(val participantId: String, val muted: Boolean) : SignalMessage

    @Serializable
    @SerialName("relay")
    data class Relay(
        val from: String = "",
        val to: String,
        val kind: RelayKind,
        val payload: String,
        val sdpMid: String? = null,
        val sdpMLineIndex: Int? = null,
    ) : SignalMessage

    @Serializable
    @SerialName("set_muted")
    data class SetMuted(val muted: Boolean) : SignalMessage

    @Serializable
    @SerialName("error")
    data class Error(val code: String, val message: String) : SignalMessage
}

@Serializable
enum class RelayKind { OFFER, ANSWER, ICE }

object SignalCodec {
    val json = Json {
        classDiscriminator = "type"
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encode(message: SignalMessage): String =
        json.encodeToString(SignalMessage.serializer(), message)

    fun decode(text: String): SignalMessage =
        json.decodeFromString(SignalMessage.serializer(), text)
}
