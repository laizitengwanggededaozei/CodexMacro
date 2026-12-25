package com.patchself.codexmacro.audio

import org.junit.Assert.*
import org.junit.Test

class PcmPrebufferTest {
    @Test fun firstFramesRemainInOrderDespiteDelayedConsumerAndOverflowIsExplicit() {
        val buffer = PcmPrebuffer(2)
        val first = ByteArray(1920) { 1 }
        val second = ByteArray(1920) { 2 }
        assertTrue(buffer.offer(first))
        assertTrue(buffer.offer(second))
        assertFalse(buffer.offer(ByteArray(1920) { 3 }))
        assertTrue(buffer.failed)
        assertArrayEquals(first, buffer.poll())
        assertArrayEquals(second, buffer.poll())
        try { buffer.throwFailure(); fail("Overflow must fail rather than silently discard the prefix") }
        catch (_: IllegalStateException) {}
        buffer.finish()
        assertTrue(buffer.drained)
    }
    @Test fun normalFinishDrainsOldestBeforeEmptyAndCancellationCannotRetainData() {
        val buffer = PcmPrebuffer(4)
        val frames = (1..3).map { ByteArray(1920) { _ -> it.toByte() } }
        frames.forEach { assertTrue(buffer.offer(it)) }
        buffer.finish()
        assertFalse(buffer.offer(ByteArray(1920)))
        frames.forEach { assertArrayEquals(it, buffer.poll()) }
        assertTrue(buffer.drained)
        assertFalse(buffer.failed)
        val canceled = PcmPrebuffer(4)
        assertTrue(canceled.offer(frames.first()))
        canceled.finish()
        canceled.discard()
        assertTrue(canceled.drained)
        assertNull(canceled.poll())
    }
}
