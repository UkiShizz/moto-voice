package com.motovoice.audio

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

object OpusBatchCodec {
    private const val MAX_FRAMES = 5
    private const val MAX_FRAME_BYTES = 512

    fun encode(frames: List<ByteArray>): ByteArray {
        require(frames.size in 1..MAX_FRAMES)
        return ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeByte(frames.size)
                frames.forEach { frame ->
                    require(frame.size in 1..MAX_FRAME_BYTES)
                    output.writeShort(frame.size)
                    output.write(frame)
                }
            }
            bytes.toByteArray()
        }
    }

    fun decode(batch: ByteArray): List<ByteArray> =
        DataInputStream(ByteArrayInputStream(batch)).use { input ->
            val count = input.readUnsignedByte()
            require(count in 1..MAX_FRAMES)
            List(count) {
                val size = input.readUnsignedShort()
                require(size in 1..MAX_FRAME_BYTES && size <= input.available())
                ByteArray(size).also(input::readFully)
            }.also { require(input.available() == 0) }
        }
}
