package com.patchself.codexmacro.audio

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class MicKeyAdmissionTest {
    @Test fun queuedPostAfterDeadlineOrRemovalHasNoRouteReadAndNoDown() {
        var now = 0L
        var routeReads = 0
        var downs = 0
        val expired = MicKeyAdmission(800, { now })
        now = 801
        assertFalse(expired.run({ routeReads++; true }, { downs++; true }))
        val cancelled = MicKeyAdmission(1600, { now })
        cancelled.cancel()
        assertFalse(cancelled.run({ routeReads++; true }, { downs++; true }))
        assertEquals(0, routeReads)
        assertEquals(0, downs)
    }

    @Test fun timeoutOrCancellationDuringRouteVerificationPreventsLateDown() {
        var now = 0L
        var downs = 0
        val timedOut = MicKeyAdmission(800, { now })
        assertFalse(timedOut.run({ now = 801; true }, { downs++; true }))
        now = 0
        val cancelled = MicKeyAdmission(800, { now })
        assertFalse(cancelled.run({ cancelled.cancel(); true }, { downs++; true }))
        assertEquals(0, downs)
    }

    @Test fun workerCancelsWhilePostedRouteCheckIsInProgress() {
        val verifying = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val down = AtomicBoolean(false)
        val gate = MicKeyAdmission(800, { 100L })
        val posted = Thread {
            gate.run({
                verifying.countDown()
                resume.await(2, TimeUnit.SECONDS)
            }, { down.set(true); true })
        }
        posted.start()
        try {
            assertTrue(verifying.await(2, TimeUnit.SECONDS))
            gate.cancel()
        } finally {
            resume.countDown()
            posted.join(2000)
        }
        assertFalse(posted.isAlive)
        assertFalse(down.get())
    }

    @Test fun onlyOneVerifiedInDeadlineDownMayCommit() {
        var downs = 0
        val rejected = MicKeyAdmission(800, { 100 })
        assertFalse(rejected.run({ false }, { downs++; true }))
        val admitted = MicKeyAdmission(800, { 100 })
        assertTrue(admitted.run({ true }, { downs++; true }))
        admitted.cancel()
        assertFalse(admitted.run({ true }, { downs++; true }))
        assertEquals(1, downs)
    }
}
