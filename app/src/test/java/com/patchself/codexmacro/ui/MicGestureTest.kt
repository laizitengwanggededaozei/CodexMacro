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
        }, ::stop)
        fun up(long: Boolean) = gesture.up(long, ::stop)
        fun stop() { events += "stop"; active = false }
        fun cancel() = gesture.cancel { events += "abort"; active = false }
        fun externalAbort() { events += "abort"; active = false; gesture.reset() }
    }

    @Test fun shortPressStartsOnDownAndSecondDownStopsExactlyOnce() {
        val h = Harness()
        h.down(); assertEquals(listOf("start"), h.events)
        h.up(false); assertEquals(true, h.active)
        h.down(); assertEquals(listOf("start", "stop"), h.events)
        h.down(); h.up(true); h.up(false); h.cancel()
        assertEquals(listOf("start", "stop"), h.events)
    }

    @Test fun longPressStartsImmediatelyAndReleaseStopsOnce() {
        val h = Harness()
        h.down(); assertEquals(listOf("start"), h.events)
        h.down()
        h.up(true); h.up(true); h.cancel()
        assertEquals(listOf("start", "stop"), h.events)
    }

    @Test fun canceledFreshTouchDoesNotFinish() {
        val h = Harness()
        h.down(); h.cancel(); h.up(true)
        assertEquals(listOf("start", "abort"), h.events)
        assertEquals(false, h.active)
    }

    @Test fun unsuccessfulStartNeverStopsOrAbortsOnRelease() {
        val h = Harness()
        h.down(false); h.up(true); h.cancel()
        h.down(false); h.cancel()
        assertEquals(listOf("start", "start"), h.events)
    }

    @Test fun lifecycleAbortInvalidatesLateReleaseAndNextGestureRecovers() {
        val h = Harness()
        h.down(); h.externalAbort(); h.up(true); h.cancel()
        h.down(); h.up(true)
        assertEquals(listOf("start", "abort", "start", "stop"), h.events)
    }

    @Test fun canceledSecondTouchDoesNotRestartOrDoubleStop() {
        val h = Harness()
        h.down(); h.up(false); h.down(); h.cancel(); h.up(true)
        assertEquals(listOf("start", "stop"), h.events)
    }
}
