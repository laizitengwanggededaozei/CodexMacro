package com.patchself.codexmacro.ui

import com.patchself.codexmacro.bluetooth.CustomKeyBinding
import com.patchself.codexmacro.bluetooth.KeyboardKey
import com.patchself.codexmacro.protocol.ControllerState

/**
 * The touch layout changes geometry, not the hardware protocol. Keep its command
 * slots in the same order as the original board (ACT11 is not a command key).
 */
internal object ThumbDeckInput {
    // Same local layer gate as the legacy board, even before vendor readiness.
    fun canCycleLayer(state: ControllerState): Boolean =
        state.isRunning && state.readiness.bluetoothLinked

    val commandIds = listOf("ACT06", "ACT07", "ACT08", "ACT09", "ACT10", "ACT12")

    fun agent(index: Int, pressed: Boolean, emit: (String, Int, Int?) -> Unit) {
        require(index in 0..5)
        emit("AG${index.toString().padStart(2, '0')}", if (pressed) 1 else 0, index)
    }

    fun command(index: Int, pressed: Boolean, emit: (String, Int, Int?) -> Unit) {
        emit(commandIds[index], if (pressed) 1 else 0, null)
    }

    fun dial(clockwise: Boolean, emit: (String, Int, Int?) -> Unit) {
        // Match DialControl's existing angle-to-detent convention.
        emit(if (clockwise) "ENC_CC" else "ENC_CW", 2, null)
    }

    fun dialCenter(pressed: Boolean, emit: (String, Int, Int?) -> Unit) {
        emit("ENC", if (pressed) 1 else 0, null)
    }

    enum class Direction(val angle: Double) {
        Left(0.5), Up(0.75), Down(0.25), Right(0.0)
    }

    fun direction(direction: Direction, pressed: Boolean, emit: (Double, Double) -> Unit) {
        if (pressed) emit(direction.angle, 1.0) else emit(0.0, 0.0)
    }

    /** Discrete commands fire only from a completed tap, never touch-down while scrolling. */
    fun pulse(emit: (Boolean) -> Unit) {
        try { emit(true) } finally { emit(false) }
    }

    /** One ordinary keyboard Tab; no Enter, submit or prediction-state claim. */
    fun tab(emit: (CustomKeyBinding, Boolean) -> Unit) {
        val binding = CustomKeyBinding(key = KeyboardKey.Tab, modifiers = 0)
        pulse { pressed -> emit(binding, pressed) }
    }
}
