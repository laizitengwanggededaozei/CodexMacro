package com.patchself.codexmacro.ui

import com.patchself.codexmacro.bluetooth.CustomKeyBinding
import com.patchself.codexmacro.bluetooth.KeyboardKey
import com.patchself.codexmacro.protocol.ControllerPhase
import com.patchself.codexmacro.protocol.ControllerReadiness
import com.patchself.codexmacro.protocol.ControllerState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class ThumbDeckInputTest {
    @Test
    fun keyboardOnlyLinkCanCycleToCustomLayerBeforeVendorHandshake() {
        assertTrue(ThumbDeckInput.canCycleLayer(ControllerState(
            phase = ControllerPhase.ADVERTISING,
            readiness = ControllerReadiness(bluetoothLinked = true, keyboardReady = true),
        )))
        assertFalse(ThumbDeckInput.canCycleLayer(ControllerState()))
    }

    @Test
    fun sixAgentSlotsKeepTheirNativeIdsAndIndices() {
        val events = mutableListOf<Triple<String, Int, Int?>>()
        val emit: (String, Int, Int?) -> Unit = { key, action, agent -> events.add(Triple(key, action, agent)) }
        repeat(6) { index ->
            ThumbDeckInput.agent(index, true, emit)
            ThumbDeckInput.agent(index, false, emit)
        }
        assertEquals((0..5).flatMap { index ->
            listOf(Triple("AG0$index", 1, index), Triple("AG0$index", 0, index))
        }, events)
    }

    @Test
    fun allCommandCapsIncludeMicAndCodexWithoutAct11() {
        val events = mutableListOf<Pair<String, Int>>()
        val emit: (String, Int, Int?) -> Unit = { key, action, _ -> events.add(key to action) }
        repeat(6) { index ->
            ThumbDeckInput.command(index, true, emit)
            ThumbDeckInput.command(index, false, emit)
        }
        assertEquals(listOf("ACT06", "ACT07", "ACT08", "ACT09", "ACT10", "ACT12").flatMap {
            listOf(it to 1, it to 0)
        }, events)
    }

    @Test
    fun dialMatchesOriginalDirectionAndCenterHold() {
        val events = mutableListOf<Pair<String, Int>>()
        val emit: (String, Int, Int?) -> Unit = { key, action, _ -> events.add(key to action) }
        ThumbDeckInput.dial(clockwise = false, emit = emit)
        ThumbDeckInput.dialCenter(true, emit)
        ThumbDeckInput.dialCenter(false, emit)
        ThumbDeckInput.dial(clockwise = true, emit = emit)
        assertEquals(listOf("ENC_CW" to 2, "ENC" to 1, "ENC" to 0, "ENC_CC" to 2), events)
    }

    @Test
    fun directionTargetsUseOriginalRadialConventionAndReleaseToNeutral() {
        val events = mutableListOf<Pair<Double, Double>>()
        val emit: (Double, Double) -> Unit = { angle, distance -> events.add(angle to distance) }
        ThumbDeckInput.Direction.entries.forEach {
            ThumbDeckInput.direction(it, true, emit)
            ThumbDeckInput.direction(it, false, emit)
        }
        assertEquals(listOf(0.5, 0.75, 0.25, 0.0).flatMap {
            listOf(it to 1.0, 0.0 to 0.0)
        }, events)
    }

    @Test
    fun discretePulseReleasesEvenIfPressThrows() {
        val states = mutableListOf<Boolean>()
        runCatching {
            ThumbDeckInput.pulse { pressed ->
                states.add(pressed)
                if (pressed) error("transport error")
            }
        }
        assertEquals(listOf(true, false), states)
    }

    @Test
    fun tabIsExactlyOneModifierFreePressAndRelease() {
        val events = mutableListOf<Pair<CustomKeyBinding, Boolean>>()
        ThumbDeckInput.tab { binding, pressed -> events.add(binding to pressed) }
        assertEquals(2, events.size)
        assertEquals(listOf(true, false), events.map { it.second })
        events.forEach { (binding, _) ->
            assertEquals(KeyboardKey.Tab, binding.key)
            assertEquals(0x2B, binding.key.usage)
            assertEquals(0, binding.modifiers)
        }
    }
}
