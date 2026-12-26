package com.patchself.codexmacro.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Application handshake over the existing encrypted audio characteristics (no GATT schema changes).
 * HELLO [0, epoch:i32, probe:i32, payload:u16], ACK notification [0, epoch, probe],
 * payload bit 15 selects text-only (no native audio), lower 15 bits are actual ATT capacity.
 * Legacy receivers send the original unflagged native mode; legacy phones reject the flagged capacity.
 * COMMIT [5, epoch, probe]. A new epoch cancels the old audio stream; renewals do not.
 * Serialized by the service handler. No recording is started by these control messages.
 */
internal class MicLinkHandshake(private val now: () -> Long, private val leaseMs: Long = 15000L) {
    internal data class Probe(val epoch: Int, val sequence: Int, val payload: Int, val nativeAudio: Boolean = true) {
        fun ack(): ByteArray = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
            .put(0.toByte()).putInt(epoch).putInt(sequence).array()
    }
    private var pending: Probe? = null
    private var committed: Probe? = null
    private var until = 0L
    private val retired = LinkedHashSet<Int>()
    var subscribed = false
        private set
    val remainingMs: Long get() = if (subscribed && committed != null) (until - now()).coerceAtLeast(0) else 0
    // General committed link capacity is shared by Clear and X-ASR text. Native audio
    // readiness remains zero in a text-only receiver session without VB-CABLE.
    val payload: Int get() = if (remainingMs > 0) committed?.payload ?: 0 else 0
    val audioPayload: Int get() = if (committed?.nativeAudio == true) payload else 0
    val epoch: Int get() = if (remainingMs > 0) committed?.epoch ?: 0 else 0
    fun invalidate() {
        (pending ?: committed)?.epoch?.let { retired += it }
        if (retired.size > 64) retired.remove(retired.first())
        pending = null; committed = null; until = 0L
    }
    fun subscription(enabled: Boolean) {
        if (!enabled) invalidate()
        subscribed = enabled
    }
    fun disconnect() { invalidate(); subscribed = false; retired.clear() }
    fun isNewEpoch(p: Probe): Boolean = (pending ?: committed)?.epoch?.let { it != p.epoch } ?: false
    /** HELLO ACK is sent only for an accepted probe. Old probes cannot roll back state. */
    fun hello(p: Probe): ByteArray? {
        if (committed != null && remainingMs == 0L) invalidate()
        if (!subscribed || p.epoch <= 0 || p.sequence <= 0 || p.payload !in 120..512 || p.epoch in retired) return null
        val previous = pending ?: committed
        if (previous != null && previous.epoch == p.epoch) {
            if (p.sequence < previous.sequence || p.payload != previous.payload ||
                p.nativeAudio != previous.nativeAudio) return null
        } else if (previous != null) {
            // Retire the previous session before accepting this new receiver process.
            invalidate()
        }
        pending = p
        return p.ack()
    }
    fun commit(epoch: Int, sequence: Int): Boolean {
        // A delayed renewal must not resurrect an expired epoch if the watchdog is delayed.
        if (committed != null && remainingMs == 0L) { invalidate(); return false }
        val p = pending ?: return false
        if (!subscribed || p.epoch != epoch || p.sequence != sequence) return false
        if (committed == p) return remainingMs > 0 // idempotent duplicate, never extends lease
        committed = p
        until = now() + leaseMs
        return true
    }
    companion object {
        fun hello(value: ByteArray): Probe? {
            if (value.size != 11 || value[0] != 0.toByte()) return null
            val b = ByteBuffer.wrap(value).order(ByteOrder.LITTLE_ENDIAN); b.get()
            val epoch = b.int; val probe = b.int; val capacity = b.short.toInt() and 0xffff
            return Probe(epoch, probe, capacity and 0x7fff, capacity and 0x8000 == 0)
        }
        fun commit(value: ByteArray): Pair<Int, Int>? {
            if (value.size != 9 || value[0] != 5.toByte()) return null
            val b = ByteBuffer.wrap(value).order(ByteOrder.LITTLE_ENDIAN); b.get()
            return b.int to b.int
        }
    }
}
