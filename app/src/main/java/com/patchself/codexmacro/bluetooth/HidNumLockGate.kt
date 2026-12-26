package com.patchself.codexmacro.bluetooth

/**
 * Main-handler-only lock ownership for one connected peer. LED output is
 * absolute host state, not inferred from a key notification ACK.
 */
internal class HidNumLockGate {
    enum class Phase { Idle, Acquiring, Ready, Restoring }
    enum class Step { Down, Neutral }
    enum class Event { None, Ready, Restored, Conflict }
    enum class Status { Unknown, Off, On, Acquiring, Restoring, RestoreUnconfirmed }
    var observed: Boolean? = null
        private set
    var phase = Phase.Idle
        private set
    var ownsChange = false
        private set
    var dispatched = false
        private set
    private var targetSeen = false
    private var downAck = false
    private var neutralAck = false
    val pending get() = phase == Phase.Acquiring || phase == Phase.Restoring
    val possibleUnrestoredChange get() =
        (ownsChange && observed != false) || (phase == Phase.Acquiring && dispatched) ||
            (phase == Phase.Restoring && dispatched && observed != false)

    fun begin(): Boolean {
        if (phase != Phase.Idle || observed == null) return false
        ownsChange = false
        clearToggle()
        phase = if (observed == true) Phase.Ready else Phase.Acquiring
        return true
    }

    /** The owning handler calls this immediately before dispatching the sole press. */
    fun dispatchDown(): Boolean {
        if (!pending || dispatched || observed == target()) return false
        dispatched = true
        return true
    }

    fun observe(on: Boolean): Event {
        observed = on
        if (phase == Phase.Ready) return if (on) Event.None else Event.Conflict
        if (!pending) return Event.None
        val desired = target()
        if (!dispatched) {
            // An independent host action satisfied our intent before we sent
            // anything. Cancel the queued pair, don't claim its ownership.
            if (on == desired) return finishToggle(owned = false)
            return Event.None
        }
        if (on == desired) targetSeen = true
        else if (targetSeen) return Event.Conflict
        return maybeComplete()
    }

    fun ack(step: Step): Event {
        if (!pending || !dispatched) return Event.Conflict
        when (step) {
            Step.Down -> { if (downAck || neutralAck) return Event.Conflict; downAck = true }
            Step.Neutral -> { if (!downAck || neutralAck) return Event.Conflict; neutralAck = true }
        }
        return maybeComplete()
    }

    fun beginRestore(): Boolean {
        if (phase != Phase.Ready || !ownsChange || observed != true) return false
        clearToggle()
        phase = Phase.Restoring
        return true
    }

    /** Valid only before an acquisition press was dispatched. */
    fun endUnsentAcquisition(): Boolean {
        if (phase != Phase.Acquiring || dispatched) return false
        endSession()
        return true
    }

    private fun target() = phase == Phase.Acquiring
    private fun maybeComplete(): Event =
        if (downAck && neutralAck && targetSeen && observed == target()) finishToggle(owned = true) else Event.None

    private fun finishToggle(owned: Boolean): Event {
        val acquiring = phase == Phase.Acquiring
        clearToggle()
        if (acquiring) {
            phase = Phase.Ready
            ownsChange = owned
            return Event.Ready
        }
        endSession()
        return Event.Restored
    }

    private fun clearToggle() {
        dispatched = false
        targetSeen = false
        downAck = false
        neutralAck = false
    }
    fun endSession() {
        phase = Phase.Idle
        ownsChange = false
        clearToggle()
    }
    fun resetConnection() {
        endSession()
        observed = null
    }
    fun status(restoreUnconfirmed: Boolean): Status = when {
        restoreUnconfirmed -> Status.RestoreUnconfirmed
        phase == Phase.Acquiring -> Status.Acquiring
        phase == Phase.Restoring -> Status.Restoring
        observed == true -> Status.On
        observed == false -> Status.Off
        else -> Status.Unknown
    }
}

/** Only fresh same-host OFF proof clears a failed owned restoration. */
internal class HidLockRestoreWarning {
    private var owner: String? = null
    val active get() = owner != null
    fun mark(peer: String?) { if (peer != null) owner = peer }
    fun blocks(peer: String?) = owner != null && owner == peer
    fun observe(peer: String?, on: Boolean, canNotify: Boolean) {
        if (canNotify && !on && blocks(peer)) owner = null
    }
}
