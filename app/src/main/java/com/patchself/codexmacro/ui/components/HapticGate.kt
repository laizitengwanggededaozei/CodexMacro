package com.patchself.codexmacro.ui.components

internal enum class HapticCue { Key, DialClick, Detent, StickEntry }

/** Tactile feedback is rate-limited, never controller input. */
internal class ControllerHapticGate(
    private val allowed: () -> Boolean,
    private val now: () -> Long,
    private val emit: (HapticCue) -> Unit,
) {
    private var previousDetent: Long? = null
    private var previousStick: Long? = null
    fun play(cue: HapticCue) {
        if (!allowed()) return
        val time = now()
        when (cue) {
            HapticCue.Detent -> {
                if (previousDetent?.let { time - it < 35 } == true) return
                previousDetent = time
            }
            HapticCue.StickEntry -> {
                if (previousStick?.let { time - it < 90 } == true) return
                previousStick = time
            }
            else -> Unit
        }
        emit(cue)
    }
}
