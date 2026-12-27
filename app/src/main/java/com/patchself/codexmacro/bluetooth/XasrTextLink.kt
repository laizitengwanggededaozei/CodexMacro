package com.patchself.codexmacro.bluetooth

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/**
 * Optional, fixed ASR owned-suffix protocol v1 on the committed encrypted mic link.
 * Main handler owner only; one versioned mutation batch in flight, latest partial coalesced.
 * No retry after unknown outcome. Never expose draft or transcript in state/logs.
 */
internal class XasrTextLink(private val now: () -> Long) {
    enum class State { Idle, Connecting, Recording, Finishing, Cancelling, Finished, Cancelled, Blocked, Unconfirmed }
    enum class Op(val code: Int) {
        Begin(1), Update(2), Finish(3), Cancel(4),
        Ready(0x81), Applied(0x82), Finished(0x83), Cancelled(0x84), Blocked(0x85), Unconfirmed(0x86);
    }
    data class Frame(val epoch: Int, val session: Int, val revision: Int, val op: Op,
        val index: Int = 0, val count: Int = 1, val payload: ByteArray = ByteArray(0)) {
        fun bytes(): ByteArray = ByteBuffer.allocate(HEADER + payload.size).order(ByteOrder.LITTLE_ENDIAN)
            .put(9).put(1).put(op.code.toByte()).putInt(epoch).putInt(session).putInt(revision)
            .putShort(index.toShort()).putShort(count.toShort()).put(payload).array()
    }
    private data class Batch(val op: Op, val revision: Int, val text: String,
        val frames: List<Frame>, val deadline: Long, var next: Int = 0,
        var issued: Frame? = null)
    private var capabilityEpoch = 0
    private var limit = 0
    private var serial = 0
    private var serialEpoch = 0
    private var session = 0
    private var sessionDeadline = 0L
    private var acknowledged = 0
    private var acknowledgedText = ""
    private var latest: String? = null
    private var finalRequested = false
    private var cancelRequested = false
    private var batch: Batch? = null
    private var opened = false
    var state = State.Idle
        private set
    val active get() = session != 0

    fun available(epoch: Int, payloadLimit: Int): Boolean =
        capabilityEpoch > 0 && capabilityEpoch == epoch && payloadLimit == limit && payloadLimit in MIN_PAYLOAD..512
    fun negotiate(epoch: Int, committedEpoch: Int, payloadLimit: Int): Boolean {
        if (epoch <= 0 || epoch != committedEpoch || payloadLimit !in MIN_PAYLOAD..512) return false
        if (epoch != capabilityEpoch || limit != payloadLimit) {
            abort()
            capabilityEpoch = epoch
            limit = payloadLimit
        }
        if (serialEpoch != epoch) {
            serialEpoch = epoch
            serial = 0
        }
        return true
    }
    fun reset() {
        abort()
        capabilityEpoch = 0
        limit = 0
        // Preserve the serial when an existing epoch renews, preventing replay collisions.
    }
    fun start(epoch: Int, payloadLimit: Int): Boolean {
        if (active || !available(epoch, payloadLimit) || serial == Int.MAX_VALUE) return false
        session = ++serial
        sessionDeadline = now() + SESSION_MS
        acknowledged = 0
        acknowledgedText = ""
        latest = null
        finalRequested = false
        cancelRequested = false
        opened = false
        state = State.Connecting
        makeBatch(Op.Begin, 0, "")
        return true
    }
    fun offer(text: String, final: Boolean): Boolean {
        if (!active || expire() || cancelRequested || finalRequested) return false
        val encoded = encode(text)
        if (encoded == null || encoded.size > MAX_BYTES) {
            abort()
            return false
        }
        latest = text // Full current owned suffix; never queue an unbounded list of deltas.
        if (final) {
            finalRequested = true
            state = State.Finishing
        }
        settle()
        return true
    }
    /** Only explicit cancel requests may ask the receiver to remove its owned suffix. */
    fun cancel() {
        if (!active || expire()) return
        val current = batch
        if (!opened && current?.op == Op.Begin && current.issued == null && current.next == 0) {
            close(State.Cancelled)
            return
        }
        cancelRequested = true
        latest = null
        state = State.Cancelling
        settle() // If a batch is in flight, wait for the authoritative ACK before canceling.
    }
    /** On competing native action, disconnect or timeout, never retry or clear an unknown target. */
    fun abort() {
        if (!active) return
        val unknown = opened || batch?.let { it.issued != null || it.next > 0 } == true
        close(if (unknown) State.Unconfirmed else State.Blocked)
    }
    fun expire(): Boolean {
        if (!active) return false
        if (now() >= sessionDeadline || batch?.let { now() >= it.deadline } == true) {
            abort()
            return true
        }
        return false
    }

    /** Service may queue this one frame, then calls take immediately before its GATT notify. */
    fun nextFrame(): Frame? {
        if (!active || expire()) return null
        val b = batch ?: return null
        return if (b.issued == null) b.frames.getOrNull(b.next) else null
    }
    fun take(frame: Frame, committedEpoch: Int, payloadLimit: Int): Boolean {
        if (!available(committedEpoch, payloadLimit) || nextFrame() !== frame) return false
        batch!!.issued = frame
        return true
    }
    fun completed(frame: Frame, success: Boolean) {
        if (!active || frame.epoch != capabilityEpoch || frame.session != session) return
        if (!success) {
            abort()
            return
        }
        val b = batch ?: return
        if (b.issued !== frame) return // An earlier ACK may already have advanced the batch.
        b.issued = null
        b.next++
    }
    fun receive(frame: Frame, committedEpoch: Int, payloadLimit: Int): Boolean {
        if (!active || expire() || !available(committedEpoch, payloadLimit) ||
            frame.epoch != capabilityEpoch || frame.session != session ||
            frame.index != 0 || frame.count != 1 || frame.payload.isNotEmpty()) return false
        val b = batch ?: return false
        if (frame.revision != b.revision) return false
        val anyIssued = b.next > 0 || b.issued != null
        val allIssued = b.next == b.frames.size ||
            b.next == b.frames.lastIndex && b.issued === b.frames.last()
        if (!anyIssued) return false
        if (frame.op == Op.Blocked || frame.op == Op.Unconfirmed) {
            close(if (frame.op == Op.Blocked) State.Blocked else State.Unconfirmed)
            return true
        }
        if (!allIssued) return false
        val expected = when (b.op) {
            Op.Begin -> Op.Ready
            Op.Update -> Op.Applied
            Op.Finish -> Op.Finished
            Op.Cancel -> Op.Cancelled
            else -> return false
        }
        if (frame.op != expected) return false
        batch = null
        when (expected) {
            Op.Ready -> {
                opened = true
                if (!cancelRequested && !finalRequested) state = State.Recording
            }
            Op.Applied -> {
                acknowledged = b.revision
                acknowledgedText = b.text
            }
            Op.Finished -> close(State.Finished)
            Op.Cancelled -> close(State.Cancelled)
            else -> Unit
        }
        settle()
        return true
    }
    private fun settle() {
        if (!active || !opened || batch != null) return
        if (cancelRequested) {
            makeBatch(Op.Cancel, acknowledged, "")
            return
        }
        val desired = latest
        if (desired != null && desired != acknowledgedText) {
            if (acknowledged == Int.MAX_VALUE) { abort(); return }
            makeBatch(Op.Update, acknowledged + 1, desired)
        } else if (finalRequested) {
            makeBatch(Op.Finish, acknowledged, "")
        }
    }
    private fun makeBatch(op: Op, revision: Int, text: String) {
        val bytes = encode(text) ?: error("ASR text invalid")
        val size = limit - HEADER
        require(size > 0)
        val count = maxOf(1, (bytes.size + size - 1) / size)
        require(count <= MAX_CHUNKS)
        val frames = List(count) { i ->
            val from = minOf(i * size, bytes.size)
            val to = minOf(from + size, bytes.size)
            Frame(capabilityEpoch, session, revision, op, i, count, bytes.copyOfRange(from, to))
        }
        batch = Batch(op, revision, text, frames, now() + BATCH_MS)
    }
    private fun close(result: State) {
        session = 0
        batch = null
        latest = null
        acknowledgedText = ""
        acknowledged = 0
        opened = false
        finalRequested = false
        cancelRequested = false
        state = result
    }

    companion object {
        const val HEADER = 19
        const val MAX_BYTES = 4096
        const val MAX_CHUNKS = 64
        const val MIN_PAYLOAD = 120 // Existing mic handshake also rejects values below 120.
        const val BATCH_MS = 5_000L
        const val SESSION_MS = 130_000L
        fun capability(bytes: ByteArray): Int? =
            if (bytes.size == 6 && bytes[0].toInt() == 8 && bytes[5].toInt() == 1)
                ByteBuffer.wrap(bytes, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int.takeIf { it > 0 }
            else null
        fun parse(bytes: ByteArray): Frame? {
            if (bytes.size != HEADER || bytes[0].toInt() != 9 || bytes[1].toInt() != 1) return null
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            b.get(); b.get()
            val opCode = b.get().toInt() and 255
            val op = Op.entries.firstOrNull { it.code == opCode && it.code >= 0x80 } ?: return null
            val epoch = b.int; val session = b.int; val revision = b.int
            val index = b.short.toInt() and 65535; val count = b.short.toInt() and 65535
            return if (epoch > 0 && session > 0 && revision >= 0 && index == 0 && count == 1)
                Frame(epoch, session, revision, op) else null
        }
        internal fun encode(text: String): ByteArray? = runCatching {
            // Limit before allocating a large UTF-8 buffer; never replace malformed UTF-16 implicitly.
            require(text.length <= MAX_BYTES)
            val buffer = Charsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .encode(CharBuffer.wrap(text))
            ByteArray(buffer.remaining()).also { buffer.get(it) }
        }.getOrNull()
    }
}
