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


/** Own the Codex down/up pair even if asynchronous speech completion wins the race with up. */
internal class SpeechSendKey {
    private var consumedPress = false

    fun consume(key: String, action: Int, speechBusy: Boolean, request: () -> Unit): Boolean {
        if (key != "ACT12") return false
        if (action == 1) {
            if (consumedPress) return true
            consumedPress = speechBusy
            if (consumedPress) request()
            return consumedPress
        }
        if (action == 0 && consumedPress) {
            consumedPress = false
            return true
        }
        return false
    }
}
