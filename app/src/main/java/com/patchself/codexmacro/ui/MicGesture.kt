package com.patchself.codexmacro.ui

/** Touch duration determines release behavior, never the capture start time. */
enum class MicTouch { Down, ShortUp, LongUp, Cancel }

/** Main-thread gesture arbitration; recording availability remains owned by PhoneMic. */
internal class MicGesture {
    private enum class Press { None, Started, Stopped, Rejected }
    private var press = Press.None

    fun down(recording: Boolean, start: () -> Boolean, stop: () -> Unit) {
        if (press != Press.None) return
        if (recording) {
            // A second down is exclusively a stop. Its release must not start again.
            press = Press.Stopped
            stop()
        } else {
            press = if (start()) Press.Started else Press.Rejected
        }
    }

    fun up(long: Boolean, stop: () -> Unit) {
        val owned = press == Press.Started
        press = Press.None
        if (owned && long) stop()
    }

    fun cancel(abort: () -> Unit) {
        val owned = press == Press.Started
        press = Press.None
        if (owned) abort()
    }

    fun reset() { press = Press.None }
}
