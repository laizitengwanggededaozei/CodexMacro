package com.patchself.codexmacro.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object MicPackets {
    const val START = 1
    const val DATA = 2
    const val END = 3
    const val CANCEL = 4
    const val HEADER = 9
    const val MIN_LINK_PAYLOAD = 120
    fun packet(type: Int, session: Int, sequence: Int = 0, frames: List<ByteArray> = emptyList()): ByteArray {
        require(type in START..CANCEL && (type == DATA) == frames.isNotEmpty())
        require(frames.size <= 4 && frames.all { it.isNotEmpty() && it.size <= 480 })
        val length = HEADER + frames.sumOf { 2 + it.size }
        require(length <= 512)
        return ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(type.toByte()); putInt(session); putInt(sequence)
            frames.forEach { putShort(it.size.toShort()); put(it) }
        }.array()
    }
    fun session(ack: ByteArray): Int = ByteBuffer.wrap(ack, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
}
