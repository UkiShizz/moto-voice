package com.motovoice.mesh

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class MeshProtocolTest {
    @Test
    fun packetCanBeForwardedWithoutBreakingEncryption() {
        val crypto = MeshCrypto("room", "secret")
        val base = MeshPacket(
            roomId = "room",
            originId = "rider-a",
            kind = MeshPacketKind.AUDIO,
            sequence = 7,
            encryptedPayload = byteArrayOf(),
        )
        val packet = base.copy(encryptedPayload = crypto.seal("voice".toByteArray(), base.aad()))
        val forwarded = MeshPacketCodec.forwarded(MeshPacketCodec.decode(MeshPacketCodec.encode(packet)))

        assertEquals(7, forwarded.ttl)
        assertEquals(1, forwarded.hops)
        assertArrayEquals("voice".toByteArray(), crypto.open(forwarded.encryptedPayload, forwarded.aad()))
    }

    @Test
    fun wrongPasswordCannotOpenPacket() {
        val sender = MeshCrypto("room", "right")
        val receiver = MeshCrypto("room", "wrong")
        val packet = MeshPacket(
            roomId = "room",
            originId = "a",
            kind = MeshPacketKind.HELLO,
            sequence = 1,
            encryptedPayload = byteArrayOf(),
        )
        val sealed = sender.seal("hello".toByteArray(), packet.aad())

        assertThrows(Exception::class.java) { receiver.open(sealed, packet.aad()) }
    }

    @Test
    fun electionKeepsLiveLeaderOrChoosesStableMinimum() {
        assertEquals("b", HostElection.elect(listOf("a", "b", "c"), "b"))
        assertEquals("a", HostElection.elect(listOf("c", "a"), "lost"))
        assertNull(HostElection.elect(emptyList(), "lost"))
    }

    @Test
    fun roomInviteRoundTrips() {
        val invite = RoomInvite("room-1", "Поездка", "Лена", "1234")
        assertEquals(invite, RoomInvite.decode(invite.encode()))
    }

    @Test
    fun nearbyAdvertisementFitsEndpointLimitWithCyrillicNames() {
        val advertisement = EndpointAdvertisement(
            roomId = "123e4567-e89b-12d3-a456-426614174000",
            locked = true,
            hops = 8,
            participantId = "123e4567-e89b-12d3-a456-426614174001",
            roomName = "Очень длинное русское название комнаты",
            hostName = "Мотоциклист Александр",
        )
        val encoded = advertisement.encode()
        val decoded = EndpointAdvertisement.decode(encoded)

        assert(encoded.toByteArray().size <= 131)
        assertEquals(advertisement.roomId, decoded?.roomId)
        assertEquals(advertisement.participantId, decoded?.participantId)
    }
}
