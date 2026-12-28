package com.jarvis.glasses

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Test

class StreamParsingTest {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun splitsUnitsWithLongAndShortStartCodes() {
        val data = bytes(
            0, 0, 0, 1, 32 shl 1, 1, 9, // VPS, 4-byte start code
            0, 0, 1, 33 shl 1, 1, // SPS, 3-byte start code
            0, 0, 0, 1, 19 shl 1, 1, 7, 7, // key frame
        )
        assertEquals(
            listOf(NalUnit(32, 0, 7), NalUnit(33, 7, 12), NalUnit(19, 12, 20)),
            splitNalUnits(data),
        )
    }

    @Test
    fun findsNothingWithoutAStartCode() {
        assertEquals(emptyList<NalUnit>(), splitNalUnits(bytes(1, 2, 3, 4, 5)))
        assertEquals(emptyList<NalUnit>(), splitNalUnits(ByteArray(0)))
    }

    @Test
    fun loudnessReadsLittleEndianSamples() {
        val pcm = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        repeat(4) { pcm.putShort(if (it % 2 == 0) 16384 else -16384) }
        pcm.flip()
        assertEquals(0.5f, loudness(pcm), 0.001f)
        assertEquals("the buffer is left unread", 8, pcm.remaining())
        assertEquals(0f, loudness(ByteBuffer.allocate(0)), 0f)
    }
}
