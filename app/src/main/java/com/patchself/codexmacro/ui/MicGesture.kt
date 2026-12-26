package com.patchself.codexmacro.ui

/** Down starts capture immediately; every normal release ends the same capture. */
enum class MicTouch { Down, Up, Cancel }

/** Main-thread ownership of one press; availability remains owned by PhoneMic. */
internal class MicGesture {
    private enum class Press { None, Started, Rejected }
    private var press = Press.None

    fun down(recording: Boolean, start: () -> Boolean) {
        if (press != Press.None) return
        press = if (!recording && start()) Press.Started else Press.Rejected
    }

    fun up(stop: () -> Unit) {
        val owned = press == Press.Started
        press = Press.None
        if (owned) stop()
    }

    fun cancel(abort: () -> Unit) {
        val owned = press == Press.Started
        press = Press.None
        if (owned) abort()
    }

    fun reset() { press = Press.None }
}
