package com.patchself.codexmacro.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class MicGestureTest {
    private class Harness {
        val gesture = MicGesture()
        val events = mutableListOf<String>()
        var active = false
        fun down(allowStart: Boolean = true) = gesture.down(active, {
            events += "start"
            active = allowStart
            active
        })
        fun up() = gesture.up(::stop)
        fun stop() { events += "stop"; active = false }
        fun cancel() = gesture.cancel { events += "abort"; active = false }
        fun externalAbort() { events += "abort"; active = false; gesture.reset() }
    }

    @Test fun shortPressEndsOnReleaseNeverLatches() {
        val h = Harness()
        h.down(); assertEquals(listOf("start"), h.events)
        h.up(); assertEquals(false, h.active)
        h.down(); h.up()
        assertEquals(listOf("start", "stop", "start", "stop"), h.events)
    }

    @Test fun longPressStartsImmediatelyAndReleaseStopsOnce() {
        val h = Harness()
        h.down(); assertEquals(listOf("start"), h.events)
        h.down()
        h.up(); h.up(); h.cancel()
        assertEquals(listOf("start", "stop"), h.events)
    }

    @Test fun canceledFreshTouchDoesNotFinish() {
        val h = Harness()
        h.down(); h.cancel(); h.up()
        assertEquals(listOf("start", "abort"), h.events)
        assertEquals(false, h.active)
    }

    @Test fun unsuccessfulStartNeverStopsOrAbortsOnRelease() {
        val h = Harness()
        h.down(false); h.up(); h.cancel()
        h.down(false); h.cancel()
        assertEquals(listOf("start", "start"), h.events)
    }

    @Test fun lifecycleAbortInvalidatesLateReleaseAndNextGestureRecovers() {
        val h = Harness()
        h.down(); h.externalAbort(); h.up(); h.cancel()
        h.down(); h.up()
        assertEquals(listOf("start", "abort", "start", "stop"), h.events)
    }

    @Test fun alreadyActiveCaptureCannotBeStoppedOrRestartedByForeignPress() {
        val h = Harness()
        h.active = true
        h.down(); h.cancel(); h.up()
        assertEquals(emptyList<String>(), h.events)
        assertEquals(true, h.active)
    }
    @Test fun speechSendOwnsBothEdgesEvenAfterCaptureFinishes() {
        val key = SpeechSendKey()
        var requests = 0
        val request = { requests++; Unit }
        assertEquals(false, key.consume("ACT12", 1, false, request))
        assertEquals(false, key.consume("ACT12", 0, false, request))
        assertEquals(true, key.consume("ACT12", 1, true, request))
        assertEquals(true, key.consume("ACT12", 1, true, request))
        assertEquals(1, requests)
        assertEquals(true, key.consume("ACT12", 0, false, request))
        assertEquals(false, key.consume("ACT12", 1, false, request))
        assertEquals(false, key.consume("ACT12", 0, false, request))
        assertEquals(false, key.consume("ACT08", 1, true, request))
        assertEquals(1, requests)
    }
}
