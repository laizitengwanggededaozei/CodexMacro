package com.patchself.codexmacro.bluetooth

import java.util.ArrayDeque

/** Main-handler-only ownership of previously admitted native key presses. */
internal class HidStreamingInterlock {
    private val pressed = mutableSetOf<Pair<String, Int?>>()
    fun nativeAction(key: String, agent: Int?, action: Int) {
        when (action) {
            1 -> pressed.add(key to agent)
            0 -> pressed.remove(key to agent)
            // Native rotary detents are completed pulses, not held keys.
        }
    }
    fun canBegin(keyboardNeutral: Boolean, previousReportsPending: Boolean): Boolean =
        pressed.isEmpty() && keyboardNeutral && !previousReportsPending
    fun reset() = pressed.clear()
}

/** Select native control replies before pending speech reports without
 * bypassing the single GATT completion barrier or the speech report pace. */
internal class HidStreamingQueue<T> {
    sealed interface Choice<out T> {
        data class Ready<T>(val value: T): Choice<T>
        data class Wait(val delayMs: Long): Choice<Nothing>
        data object Empty: Choice<Nothing>
    }
    private val text = ArrayDeque<T>()
    fun add(value: T) { text.addLast(value) }
    fun clear() = text.clear()
    fun poll(control: ArrayDeque<T>, nowMs: Long, textReadyAtMs: Long): Choice<T> {
        control.pollFirst()?.let { return Choice.Ready(it) }
        if (text.isEmpty()) return Choice.Empty
        if (textReadyAtMs > nowMs) return Choice.Wait(textReadyAtMs - nowMs)
        return Choice.Ready(text.removeFirst())
    }
}
