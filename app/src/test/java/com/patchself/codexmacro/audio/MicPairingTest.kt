package com.patchself.codexmacro.audio

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MicPacketsTest {
    @Test fun fourFramesPreserveLengthSessionAndOrder() {
        val data = MicPackets.packet(MicPackets.DATA, -17, 7, List(4) { byteArrayOf((it + 1).toByte(), 9) })
        val input = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(2, input.get().toInt())
        assertEquals(-17, input.int)
        assertEquals(7, input.int)
        repeat(4) { assertEquals(2, input.short.toInt()); assertEquals(it + 1, input.get().toInt()); assertEquals(9, input.get().toInt()) }
        assertFalse(input.hasRemaining())
    }

    @Test fun startAndEndHaveFixedHeader() {
        assertEquals(9, MicPackets.packet(MicPackets.START, 1).size)
        assertEquals(9, MicPackets.packet(MicPackets.END, 1, 10).size)
        assertEquals(-17, MicPackets.session(byteArrayOf(1, -17, -1, -1, -1)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun oversizedPacketRejected() {
        MicPackets.packet(MicPackets.DATA, 7, 0, List(4) { ByteArray(150) })
    }
}
