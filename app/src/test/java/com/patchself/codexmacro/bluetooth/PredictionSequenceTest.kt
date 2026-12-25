package com.patchself.codexmacro.bluetooth

import org.junit.Assert.*
import org.junit.Test

class PredictionSequenceTest {
    @Test
    fun exactFourReportsUseHidAltLReleaseTabReleaseAndNeverEnter() {
        val sequence = PredictionSequence()
        var step: PredictionSequence.Step? = PredictionSequence.Step.FocusDown
        val reports = mutableListOf<List<Byte>>()
        while (step != null) {
            assertTrue(sequence.maySend(step, eligible = true))
            reports.add(step.report().toList())
            step = sequence.completed(step, success = true, eligible = true)
        }
        assertEquals(listOf(
            byteArrayOf(4, 0, 0x0f, 0, 0, 0, 0, 0).toList(),
            ByteArray(8).toList(),
            byteArrayOf(0, 0, 0x2b, 0, 0, 0, 0, 0).toList(),
            ByteArray(8).toList(),
        ), reports)
    }

    @Test
    fun cancellationBeforeFirstPressAndAfterFocusReleaseNeverSendsTab() {
        val sequence = PredictionSequence()
        assertFalse(sequence.maySend(PredictionSequence.Step.FocusDown, eligible = false))
        sequence.cancel()
        assertFalse(sequence.maySend(PredictionSequence.Step.FocusDown, eligible = true))
        assertFalse(sequence.maySend(PredictionSequence.Step.TabDown, eligible = true))
        assertNull(sequence.completed(PredictionSequence.Step.FocusUp, success = true, eligible = true))
        // A reconnect must use a new sequence, not restart an old cancelled one.
        assertTrue(PredictionSequence().maySend(PredictionSequence.Step.FocusDown, eligible = true))
    }

    @Test
    fun readinessLossOrCancelAfterEitherDownOnlyReleases() {
        for (step in listOf(PredictionSequence.Step.FocusDown, PredictionSequence.Step.TabDown)) {
            val sequence = PredictionSequence()
            val next = sequence.completed(step, success = true, eligible = false)
            assertEquals(PredictionSequence.Step.RecoveryRelease, next)
            assertArrayEquals(ByteArray(8), next!!.report())
            assertTrue(sequence.maySend(next, eligible = false))
            assertNull(sequence.completed(next, success = true, eligible = true))
            val cancelled = PredictionSequence().apply { cancel() }
            assertEquals(PredictionSequence.Step.RecoveryRelease,
                cancelled.completed(step, success = true, eligible = true))
        }
    }

    @Test
    fun failedRecoveryBlocksEveryProducerUntilDisconnectReset() {
        val barrier = PredictionReleaseBarrier()
        assertTrue(barrier.canNotify)
        barrier.requireDisconnect()
        repeat(4) { assertFalse(barrier.canNotify) }
        // A repeated disconnect request must not unlock the current peer.
        barrier.requireDisconnect()
        assertFalse(barrier.canNotify)
        barrier.reset()
        assertTrue(barrier.canNotify)
    }

    @Test
    fun rejectedPressDidNotReachHostSoNoRecoveryOrReconnectIsNeeded() {
        for (step in listOf(PredictionSequence.Step.FocusDown, PredictionSequence.Step.TabDown)) {
            val sequence = PredictionSequence()
            assertNull(sequence.completed(step, success = false, eligible = true, enqueueRejected = true))
            assertFalse(sequence.maySend(PredictionSequence.Step.TabDown, eligible = true))
        }
    }

    @Test
    fun failedNotificationNeverAdvancesToAnotherPressAndRecoveryIsNotRetriedBlindly() {
        for (step in PredictionSequence.Step.entries.filter { it != PredictionSequence.Step.RecoveryRelease }) {
            val sequence = PredictionSequence()
            val next = sequence.completed(step, success = false, eligible = true)
            assertEquals(PredictionSequence.Step.RecoveryRelease, next)
            assertFalse(sequence.maySend(PredictionSequence.Step.TabDown, eligible = true))
            assertNull(sequence.completed(next!!, success = false, eligible = true))
        }
    }
}
