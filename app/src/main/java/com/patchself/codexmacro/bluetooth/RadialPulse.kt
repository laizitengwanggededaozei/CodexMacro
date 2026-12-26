package com.patchself.codexmacro.bluetooth

import com.patchself.codexmacro.protocol.CodexProtocol
import java.util.ArrayDeque

/** Each selection is one cardinal vendor report followed by one neutral report.
 * Both fit a single existing native frame. No analog coalescing or time-based hold. */
internal class RadialPulse(val angle: Double, val epoch: Long) {
    init { require(angle in listOf(0.0, .25, .5, .75)) }
    enum class Step { Direction, Neutral }
    enum class Completion { SendNeutral, Done, Disconnect }

    fun report(step: Step): ByteArray {
        val a = if (step == Step.Direction) angle else 0.0
        val d = if (step == Step.Direction) 1.0 else 0.0
        return CodexProtocol.frame("""{"method":"v.oai.rad","params":{"a":$a,"d":$d}}""").single()
    }

    /** A possible direction cannot wait behind unrelated queued actions. */
    fun <T> prioritizeNeutral(queue: ArrayDeque<T>, notification: (ByteArray) -> T) {
        queue.addFirst(notification(report(Step.Neutral)))
    }

    fun mayStart(eligible: Boolean, currentEpoch: Long) = eligible && epoch == currentEpoch

    fun completed(step: Step, success: Boolean, enqueueRejected: Boolean, subscribed: Boolean): Completion = when (step) {
        Step.Direction -> when {
            enqueueRejected -> Completion.Done // No report accepted by GATT.
            !subscribed -> Completion.Disconnect
            else -> Completion.SendNeutral // Even a failed completion may have reached the host.
        }
        Step.Neutral -> if (success) Completion.Done else Completion.Disconnect
    }
}
