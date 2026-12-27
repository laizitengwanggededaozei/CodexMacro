package com.patchself.codexmacro.audio

import org.junit.Assert.*
import org.junit.Test

class CaptureTailTest {
    @Test fun localReleaseHasBoundedWindowAndCancellationOverridesIt() {
        val press = 1000L
        val limit = press + MAX_CAPTURE_MS
        val release = 2000L
        val cutoff = captureTailDeadline(limit, release)
        assertEquals(2600L, cutoff)
        assertEquals(600L, cutoff - release)
        assertTrue(captureMayRead(release, limit, false, cutoff, false, false))
        assertTrue(captureMayRead(cutoff - 1, limit, false, cutoff, false, false))
        assertFalse(captureMayRead(cutoff, limit, false, cutoff, false, false))
        assertFalse(captureMayRead(release, limit, false, cutoff, true, false))
        assertFalse(captureMayRead(release, limit, false, cutoff, false, true))
        // No window on immediate cancel, release before first sample, or native path.
        assertFalse(captureMayRead(release, limit, false, 0L, false, false))
    }

    @Test fun hardLimitIncludesStartupAndCannotBeExtendedByTail() {
        val limit = 1000L + MAX_CAPTURE_MS
        val cutoff = captureTailDeadline(limit, limit - 10)
        assertEquals(limit, cutoff)
        assertTrue(captureMayRead(limit - 1, limit, false, cutoff, false, false))
        assertFalse(captureMayRead(limit, limit, true, cutoff, false, false))
        assertFalse(captureMayRead(limit, limit, false, cutoff, false, false))
    }
}
