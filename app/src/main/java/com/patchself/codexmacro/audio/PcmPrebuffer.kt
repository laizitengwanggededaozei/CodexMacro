package com.patchself.codexmacro.audio

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Session-owned FIFO. Never overwrite the first words when startup/transport falls behind. */
internal class PcmPrebuffer(capacity: Int = 125) {
    private val frames = ArrayBlockingQueue<ByteArray>(capacity)
    private val failure = AtomicReference<Exception?>()
    @Volatile private var finished = false

    val failed: Boolean get() = failure.get() != null
    val drained: Boolean get() = finished && frames.isEmpty()

    fun offer(frame: ByteArray): Boolean {
        require(frame.size == 1920)
        if (failed || finished) return false
        if (frames.offer(frame)) return true
        fail(IllegalStateException("Microphone startup/transport buffer full"))
        return false
    }
    fun fail(error: Exception) { failure.compareAndSet(null, error) }
    fun throwFailure() { failure.get()?.let { throw it } }
    fun finish() { finished = true }
    fun poll(): ByteArray? = frames.poll(50, TimeUnit.MILLISECONDS)
    fun discard() { frames.clear() }
}
