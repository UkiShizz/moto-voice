package com.motovoice.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class OpusBatchCodecTest {
    @Test
    fun threeFramesRoundTrip() {
        val frames = listOf(
            byteArrayOf(1, 2, 3),
            byteArrayOf(4, 5),
            byteArrayOf(6, 7, 8, 9),
        )

        val decoded = OpusBatchCodec.decode(OpusBatchCodec.encode(frames))

        assertEquals(frames.size, decoded.size)
        frames.indices.forEach { assertArrayEquals(frames[it], decoded[it]) }
    }

    @Test
    fun malformedBatchIsRejected() {
        assertThrows(Exception::class.java) {
            OpusBatchCodec.decode(byteArrayOf(1, 0, 10, 1))
        }
    }
}
