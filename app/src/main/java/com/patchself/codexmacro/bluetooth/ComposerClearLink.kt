package com.patchself.codexmacro.bluetooth

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Optional exact clear operation over the existing encrypted, committed receiver
 * session. Only a deliberate new request may be committed. No text or generic
 * key codes cross this link. All access is on the service's main handler.
 */
internal class ComposerClearLink(private val now: () -> Long) {
    enum class Stage(val code: Int) {
        Request(1), Ready(2), Commit(3), Cleared(4), Blocked(5), Empty(6), Unconfirmed(7);
    }
    data class Packet(val epoch: Int, val serial: Int, val stage: Stage) {
        fun bytes(): ByteArray = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
            .put(7).putInt(epoch).putInt(serial).put(stage.code.toByte()).array()
    }
    private var epoch = 0
    private var serial = 0
    private var pending: Packet? = null
    private var expiresAt = 0L
    private var commitQueued = false
    private var requestSent = false
    private var commitSent = false
    val dispatchedCommit get() = commitSent
    fun matches(packet: Packet) = pending?.let { it.epoch == packet.epoch && it.serial == packet.serial } == true

    fun available(committedEpoch: Int) = epoch > 0 && epoch == committedEpoch
    val busy: Boolean get() = pending != null && now() < expiresAt

    fun negotiate(requestedEpoch: Int, committedEpoch: Int): Boolean {
        if (requestedEpoch <= 0 || requestedEpoch != committedEpoch) return false
        if (epoch != requestedEpoch) {
            reset()
            epoch = requestedEpoch
        }
        return true
    }
    fun reset() {
        epoch = 0
        serial = 0
        cancel()
    }
    fun cancel() {
        pending = null
        expiresAt = 0
        commitQueued = false
        requestSent = false
        commitSent = false
    }
    fun request(committedEpoch: Int): Packet? {
        if (!available(committedEpoch) || busy || serial == Int.MAX_VALUE) return null
        cancel()
        val packet = Packet(epoch, ++serial, Stage.Request)
        pending = packet
        expiresAt = now() + 1_500
        return packet
    }
    fun mayNotify(packet: Packet, committedEpoch: Int): Boolean {
        val current = pending ?: return false
        return available(committedEpoch) && busy && current.epoch == packet.epoch &&
            current.serial == packet.serial &&
            (packet.stage == Stage.Request && !requestSent && !commitQueued || packet.stage == Stage.Commit && commitQueued && !commitSent)
    }
    fun takeNotification(packet: Packet, committedEpoch: Int): Boolean {
        if (!mayNotify(packet, committedEpoch)) return false
        if (packet.stage == Stage.Request) requestSent = true else commitSent = true
        return true
    }
    fun ready(packet: Packet, committedEpoch: Int): Packet? {
        val current = pending ?: return null
        if (packet.stage != Stage.Ready || !available(committedEpoch) || !busy || !requestSent || commitQueued ||
            packet.epoch != current.epoch || packet.serial != current.serial) return null
        commitQueued = true
        return packet.copy(stage = Stage.Commit)
    }
    fun finish(packet: Packet, committedEpoch: Int): Stage? {
        val current = pending ?: return null
        if (!available(committedEpoch) || !busy || current.epoch != packet.epoch || current.serial != packet.serial) return null
        if (packet.stage !in listOf(Stage.Cleared, Stage.Blocked, Stage.Empty, Stage.Unconfirmed) ||
            !requestSent || (packet.stage == Stage.Cleared || packet.stage == Stage.Unconfirmed) && !commitSent) return null
        cancel()
        return packet.stage
    }
    fun expire(request: Packet): Boolean {
        if (pending != request || busy) return false
        cancel()
        return true
    }

    companion object {
        fun capability(bytes: ByteArray): Int? =
            if (bytes.size == 5 && bytes[0].toInt() == 6)
                ByteBuffer.wrap(bytes, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int else null
        fun parse(bytes: ByteArray): Packet? {
            if (bytes.size != 10 || bytes[0].toInt() != 7) return null
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            buffer.get()
            val epoch = buffer.int
            val serial = buffer.int
            val stage = Stage.entries.firstOrNull { it.code == buffer.get(9).toInt() } ?: return null
            return if (epoch > 0 && serial > 0) Packet(epoch, serial, stage) else null
        }
    }
}
