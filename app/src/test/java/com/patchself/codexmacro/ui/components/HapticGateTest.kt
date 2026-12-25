package com.patchself.codexmacro.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

class HapticGateTest {
    @Test fun detentsCoalesceWithoutAffectingCallerReports() {
        var now = 100L
        var reports = 0
        val cues = mutableListOf<HapticCue>()
        val gate = ControllerHapticGate({ true }, { now }, cues::add)
        repeat(8) { reports++; gate.play(HapticCue.Detent) }
        assertEquals(8, reports)
        assertEquals(listOf(HapticCue.Detent), cues)
        now += 34
        reports++; gate.play(HapticCue.Detent)
        now++
        reports++; gate.play(HapticCue.Detent)
        assertEquals(10, reports)
        assertEquals(listOf(HapticCue.Detent, HapticCue.Detent), cues)
    }

    @Test fun existingGestureImmediatelyObservesQuietAndOffState() {
        var allow = true
        var now = 0L
        val cues = mutableListOf<HapticCue>()
        val gate = ControllerHapticGate({ allow }, { now }, cues::add)
        gate.play(HapticCue.Key)
        allow = false
        now += 100
        HapticCue.entries.forEach(gate::play)
        assertEquals(listOf(HapticCue.Key), cues)
        allow = true
        gate.play(HapticCue.DialClick)
        assertEquals(listOf(HapticCue.Key, HapticCue.DialClick), cues)
    }

    @Test fun stickCueIsIndependentAndBounded() {
        var now = 100L
        val cues = mutableListOf<HapticCue>()
        val gate = ControllerHapticGate({ true }, { now }, cues::add)
        gate.play(HapticCue.StickEntry)
        gate.play(HapticCue.StickEntry)
        gate.play(HapticCue.Detent)
        now += 89
        gate.play(HapticCue.StickEntry)
        now++
        gate.play(HapticCue.StickEntry)
        assertEquals(listOf(HapticCue.StickEntry, HapticCue.Detent, HapticCue.StickEntry), cues)
    }
}
