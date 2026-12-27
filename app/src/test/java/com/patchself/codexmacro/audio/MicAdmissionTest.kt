package com.patchself.codexmacro.audio

import org.junit.Assert.*
import org.junit.Test

class MicAdmissionTest {
    @Test fun delayedButWithinTotalDeadlineCanEnqueueOnce() {
        var now = 0L; var sent = 0
        val admission = MicAdmission(700, { now })
        now = 400
        assertTrue(admission.run { sent++; true })
        assertFalse(admission.run { sent++; true })
        assertEquals(1, sent)
    }
    @Test fun expiredOrRevokedDispatchCannotEnqueue() {
        var now = 0L; var sent = 0
        val late = MicAdmission(700, { now }); now = 701
        assertFalse(late.run { sent++; true })
        val cancelled = MicAdmission(900, { now }); cancelled.cancel()
        assertFalse(cancelled.run { sent++; true })
        assertEquals(0, sent)
    }
}
