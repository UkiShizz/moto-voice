package com.motovoice.signaling

import com.motovoice.model.Participant
import org.junit.Assert.assertEquals
import org.junit.Test

class SignalCodecTest {
    @Test
    fun welcomeRoundTripsWithHostMetadata() {
        val original = SignalMessage.Welcome(
            participantId = "guest",
            participants = listOf(
                Participant("host", "Аня", isHost = true),
                Participant("guest", "Илья"),
            ),
        )

        assertEquals(original, SignalCodec.decode(SignalCodec.encode(original)))
    }

    @Test
    fun relayRoundTripsIceFields() {
        val original = SignalMessage.Relay(
            from = "a",
            to = "b",
            kind = RelayKind.ICE,
            payload = "candidate",
            sdpMid = "audio",
            sdpMLineIndex = 0,
        )

        assertEquals(original, SignalCodec.decode(SignalCodec.encode(original)))
    }
}
