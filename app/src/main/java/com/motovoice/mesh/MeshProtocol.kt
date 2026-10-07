package com.motovoice.mesh

import com.motovoice.model.Participant
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

enum class MeshPacketKind { HELLO, AUDIO, MUTE, LEAVE, PING }

data class MeshPacket(
    val messageId: String = UUID.randomUUID().toString(),
    val roomId: String,
    val originId: String,
    val kind: MeshPacketKind,
    val sequence: Long,
    val ttl: Int = 8,
    val hops: Int = 0,
    val sentAtMs: Long = System.currentTimeMillis(),
    val encryptedPayload: ByteArray,
)

object MeshPacketCodec {
    private const val MAGIC = 0x4D563031

    fun encode(packet: MeshPacket): ByteArray = ByteArrayOutputStream().use { bytes ->
        DataOutputStream(bytes).use { output ->
            output.writeInt(MAGIC)
            output.writeUTF(packet.messageId)
            output.writeUTF(packet.roomId)
            output.writeUTF(packet.originId)
            output.writeByte(packet.kind.ordinal)
            output.writeLong(packet.sequence)
            output.writeByte(packet.ttl)
            output.writeByte(packet.hops)
            output.writeLong(packet.sentAtMs)
            output.writeInt(packet.encryptedPayload.size)
            output.write(packet.encryptedPayload)
        }
        bytes.toByteArray()
    }

    fun decode(bytes: ByteArray): MeshPacket = DataInputStream(ByteArrayInputStream(bytes)).use { input ->
        require(input.readInt() == MAGIC) { "Not a Moto Voice mesh packet" }
        val messageId = input.readUTF()
        val roomId = input.readUTF()
        val originId = input.readUTF()
        val kind = MeshPacketKind.entries[input.readUnsignedByte()]
        val sequence = input.readLong()
        val ttl = input.readUnsignedByte()
        val hops = input.readUnsignedByte()
        val sentAt = input.readLong()
        val size = input.readInt()
        require(size in 0..MAX_PAYLOAD && size <= input.available()) { "Invalid payload size" }
        MeshPacket(
            messageId = messageId,
            roomId = roomId,
            originId = originId,
            kind = kind,
            sequence = sequence,
            ttl = ttl,
            hops = hops,
            sentAtMs = sentAt,
            encryptedPayload = ByteArray(size).also(input::readFully),
        )
    }

    fun forwarded(packet: MeshPacket): MeshPacket =
        packet.copy(ttl = packet.ttl - 1, hops = packet.hops + 1)

    private const val MAX_PAYLOAD = 64 * 1024
}

class MeshCrypto(roomId: String, password: String) {
    private val key: SecretKeySpec
    private val random = SecureRandom()

    init {
        val material = password.ifBlank { "open:$roomId" }
        val salt = ("MotoVoice:$roomId").toByteArray()
        val spec = PBEKeySpec(material.toCharArray(), salt, 120_000, 256)
        key = try {
            SecretKeySpec(
                SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded,
                "AES",
            )
        } finally {
            spec.clearPassword()
        }
    }

    fun seal(plain: ByteArray, aad: String): ByteArray {
        val nonce = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad.toByteArray())
        return nonce + cipher.doFinal(plain)
    }

    fun open(sealed: ByteArray, aad: String): ByteArray {
        require(sealed.size >= 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed.copyOfRange(0, 12)))
        cipher.updateAAD(aad.toByteArray())
        return cipher.doFinal(sealed, 12, sealed.size - 12)
    }
}

@Serializable
sealed interface MeshControl {
    @Serializable
    @SerialName("hello")
    data class Hello(
        val participant: Participant,
        val leaderId: String,
        val term: Long,
    ) : MeshControl

    @Serializable
    @SerialName("muted")
    data class Muted(val participantId: String, val muted: Boolean) : MeshControl
}

object MeshControlCodec {
    private val json = Json { classDiscriminator = "type"; ignoreUnknownKeys = true }
    fun encode(value: MeshControl): ByteArray =
        json.encodeToString(MeshControl.serializer(), value).toByteArray()
    fun decode(value: ByteArray): MeshControl =
        json.decodeFromString(MeshControl.serializer(), value.decodeToString())
}

fun MeshPacket.aad(): String = "$roomId:$messageId:$originId:${kind.name}:$sequence"

object HostElection {
    fun elect(aliveParticipantIds: Collection<String>, currentLeaderId: String): String? {
        if (currentLeaderId in aliveParticipantIds) return currentLeaderId
        return aliveParticipantIds.minOrNull()
    }
}
