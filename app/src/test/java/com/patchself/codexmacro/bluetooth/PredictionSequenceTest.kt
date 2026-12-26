package com.patchself.codexmacro.bluetooth

import org.junit.Assert.*
import org.junit.Test

class PredictionSequenceTest {
    @Test
    fun exactFourReportsUseHidAltLReleaseTabReleaseAndNeverEnter() {
        var now = 0L
        val sequence = PredictionSequence { now }
        var step: PredictionSequence.Step? = PredictionSequence.Step.FocusDown
        val reports = mutableListOf<List<Byte>>()
        while (step != null) {
            if (step == PredictionSequence.Step.TabDown) {
                assertFalse(sequence.maySend(step, eligible = true))
                now += PredictionSequence.focusSettleMs
            }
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
    fun skydiveUsesOnlyLeftCtrlShiftSpaceAndNeutral() {
        var now = 0L
        val sequence = PredictionSequence(PredictionSequence.Kind.Skydive) { now }
        val down = sequence.firstStep
        assertEquals(PredictionSequence.Step.SkydiveDown, down)
        assertFalse(sequence.maySend(PredictionSequence.Step.FocusDown, true))
        assertFalse(sequence.maySend(PredictionSequence.Step.TabDown, true))
        assertFalse(sequence.maySend(PredictionSequence.Step.DotDown, true))
        assertFalse(sequence.maySend(down, false))
        assertArrayEquals(byteArrayOf(3,0,0x2c,0,0,0,0,0), down.report())
        assertTrue(sequence.maySend(down, true))
        val up = sequence.completed(down, true, true)!!
        assertEquals(PredictionSequence.Step.SkydiveUp, up)
        assertArrayEquals(ByteArray(8), up.report())
        assertFalse(sequence.maySend(down, true))
        assertNull(sequence.completed(up, true, true))
        val competing = PredictionSequence(PredictionSequence.Kind.Skydive) { now }
        competing.cancel()
        assertFalse(competing.maySend(competing.firstStep, true))
        assertEquals(PredictionSequence.Step.RecoveryRelease, competing.completed(competing.firstStep, true, false))
        val stale = PredictionSequence(PredictionSequence.Kind.Skydive) { now }
        now += 1001
        assertFalse(stale.maySend(stale.firstStep, true))
        val failed = PredictionSequence(PredictionSequence.Kind.Skydive) { now }
        assertEquals(PredictionSequence.Step.RecoveryRelease, failed.completed(failed.firstStep, false, true))
        assertFalse(failed.maySend(failed.firstStep, true))
    }

    @Test
    fun dotUsesExactlyOneCtrlPeriodPairAndNoFocusOrTabReports() {
        var now = 0L
        val sequence = PredictionSequence(PredictionSequence.Kind.Dot) { now }
        val down = sequence.firstStep
        assertEquals(PredictionSequence.Step.DotDown, down)
        assertFalse(sequence.maySend(PredictionSequence.Step.FocusDown, true))
        assertFalse(sequence.maySend(PredictionSequence.Step.TabDown, true))
        assertFalse(sequence.maySend(down, false))
        assertTrue(sequence.maySend(down, true))
        assertArrayEquals(byteArrayOf(1, 0, 0x37, 0, 0, 0, 0, 0), down.report())
        val up = sequence.completed(down, true, true)!!
        assertEquals(PredictionSequence.Step.DotUp, up)
        assertArrayEquals(ByteArray(8), up.report())
        assertFalse(sequence.maySend(down, true)) // no duplicate press
        now += 2_000L
        assertTrue(sequence.maySend(up, false)) // neutral always allowed
        assertNull(sequence.completed(up, true, false))
    }

    @Test
    fun differentAuxiliaryIntentCanSupersedeFocusWaitWithoutStaleTab() {
        var now = 0L
        val pending = PredictionSequence { now }
        val focusUp = pending.completed(pending.firstStep, true, true)!!
        assertEquals(PredictionSequence.Step.TabDown, pending.completed(focusUp, true, true))
        pending.cancel()
        val dot = PredictionSequence(PredictionSequence.Kind.Dot) { now }
        now += PredictionSequence.focusSettleMs
        assertFalse(pending.maySend(PredictionSequence.Step.TabDown, true))
        assertTrue(dot.maySend(dot.firstStep, true))
        assertEquals(PredictionSequence.Step.DotDown, dot.firstStep)
    }

    @Test
    fun dotRejectionCancellationAndFailedReleaseNeverRepeatTheModifier() {
        var now = 0L
        fun newDot() = PredictionSequence(PredictionSequence.Kind.Dot) { now }
        val down = PredictionSequence.Step.DotDown
        val neutral = PredictionSequence.Step.RecoveryRelease
        val rejected = newDot()
        assertNull(rejected.completed(down, false, true, enqueueRejected = true))
        assertFalse(rejected.maySend(down, true))
        val failedDown = newDot()
        assertEquals(neutral, failedDown.completed(down, false, true))
        assertTrue(failedDown.maySend(neutral, false))
        val failedUp = newDot()
        val up = failedUp.completed(down, true, true)!!
        assertEquals(neutral, failedUp.completed(up, false, true, enqueueRejected = true))
        assertFalse(failedUp.maySend(down, true))
        assertArrayEquals(ByteArray(8), neutral.report())
        assertNull(failedUp.completed(neutral, false, false))
        val barrier = PredictionReleaseBarrier()
        barrier.requireDisconnect() // exact service barrier on failed neutral completion
        assertFalse(barrier.canNotify)
        barrier.reset()
        assertTrue(barrier.canNotify)
        val cancelled = newDot()
        cancelled.cancel()
        assertEquals(neutral, cancelled.completed(down, true, false))
        assertFalse(cancelled.maySend(down, true))
        val late = newDot()
        now += 1_001L
        assertFalse(late.maySend(down, true))
        assertTrue(newDot().maySend(down, true))
    }

    @Test
    fun tabOnlyWithinBoundedNeutralWindowAndExactlyOnce() {
        var time = 500L
        val sequence = PredictionSequence { time }
        val focusDown = PredictionSequence.Step.FocusDown
        val focusUp = PredictionSequence.Step.FocusUp
        val tabDown = PredictionSequence.Step.TabDown
        val tabUp = PredictionSequence.Step.TabUp
        assertFalse(sequence.maySend(tabDown, eligible = true))
        assertEquals(focusUp, sequence.completed(focusDown, success = true, eligible = true))
        time += 50L
        assertEquals(tabDown, sequence.completed(focusUp, success = true, eligible = true))
        time += 199L
        assertFalse(sequence.maySend(tabDown, eligible = true))
        time++
        assertFalse(sequence.maySend(tabDown, eligible = false))
        assertTrue(sequence.maySend(tabDown, eligible = true))
        assertEquals(tabUp, sequence.completed(tabDown, success = true, eligible = true))
        assertFalse(sequence.maySend(tabDown, eligible = true))
        // Even a very late, disconnected key release remains neutral.
        time += 5_000L
        assertTrue(sequence.maySend(tabUp, eligible = false))
        assertNull(sequence.completed(tabUp, success = true, eligible = false))
        assertArrayEquals(ByteArray(8), tabUp.report())
    }

    @Test
    fun interruptedOrExpiredContinuationCannotAffectNewSession() {
        var time = 0L
        val old = PredictionSequence { time }
        val focusUp = PredictionSequence.Step.FocusUp
        val tabDown = PredictionSequence.Step.TabDown
        assertEquals(tabDown, old.completed(focusUp, success = true, eligible = true))
        old.cancel() // competing action or disconnection
        time += PredictionSequence.focusSettleMs
        val fresh = PredictionSequence { time }
        assertTrue(fresh.maySend(PredictionSequence.Step.FocusDown, eligible = true))
        assertFalse(old.maySend(tabDown, eligible = true))
        assertFalse(fresh.maySend(tabDown, eligible = true))
        assertEquals(tabDown, fresh.completed(focusUp, success = true, eligible = true))
        time += 501L
        assertFalse(fresh.maySend(tabDown, eligible = true)) // queued too long
        // A new press delayed in the transport queue beyond its age limit is stale.
        val delayed = PredictionSequence { time }
        time += 1_001L
        assertFalse(delayed.maySend(PredictionSequence.Step.FocusDown, eligible = true))
        // Slow focus completion cannot extend the original 1s request deadline.
        val late = PredictionSequence { time }
        time += 850L
        assertEquals(tabDown, late.completed(focusUp, success = true, eligible = true))
        time += PredictionSequence.focusSettleMs
        assertFalse(late.maySend(tabDown, eligible = true))
    }

    @Test
    fun cancellationBeforeFirstPressAndAfterFocusReleaseNeverSendsTab() {
        val sequence = PredictionSequence { 0L }
        assertFalse(sequence.maySend(PredictionSequence.Step.FocusDown, eligible = false))
        sequence.cancel()
        assertFalse(sequence.maySend(PredictionSequence.Step.FocusDown, eligible = true))
        assertFalse(sequence.maySend(PredictionSequence.Step.TabDown, eligible = true))
        assertNull(sequence.completed(PredictionSequence.Step.FocusUp, success = true, eligible = true))
        // A reconnect must use a new sequence, not restart an old cancelled one.
        assertTrue(PredictionSequence { 0L }.maySend(PredictionSequence.Step.FocusDown, eligible = true))
    }

    @Test
    fun readinessLossOrCancelAfterEitherDownOnlyReleases() {
        for (step in listOf(PredictionSequence.Step.FocusDown, PredictionSequence.Step.TabDown)) {
            val sequence = PredictionSequence { 0L }
            val next = sequence.completed(step, success = true, eligible = false)
            assertEquals(PredictionSequence.Step.RecoveryRelease, next)
            assertArrayEquals(ByteArray(8), next!!.report())
            assertTrue(sequence.maySend(next, eligible = false))
            assertNull(sequence.completed(next, success = true, eligible = true))
            val cancelled = PredictionSequence { 0L }.apply { cancel() }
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
            val sequence = PredictionSequence { 0L }
            assertNull(sequence.completed(step, success = false, eligible = true, enqueueRejected = true))
            assertFalse(sequence.maySend(PredictionSequence.Step.TabDown, eligible = true))
        }
    }

    @Test
    fun failedNotificationNeverAdvancesToAnotherPressAndRecoveryIsNotRetriedBlindly() {
        for (step in PredictionSequence.Step.entries.filter { it != PredictionSequence.Step.RecoveryRelease }) {
            val sequence = PredictionSequence { 0L }
            val next = sequence.completed(step, success = false, eligible = true)
            assertEquals(PredictionSequence.Step.RecoveryRelease, next)
            assertFalse(sequence.maySend(PredictionSequence.Step.TabDown, eligible = true))
            assertNull(sequence.completed(next!!, success = false, eligible = true))
        }
    }

    @Test fun clearOnlySelectAllNeutralBackspaceNeutralNeverEnter() {
        val sequence = PredictionSequence(PredictionSequence.Kind.Clear) { 0L }
        val steps = mutableListOf<PredictionSequence.Step>()
        var step: PredictionSequence.Step? = sequence.firstStep
        assertFalse(sequence.maySend(PredictionSequence.Step.BackspaceDown, true))
        while (step != null) {
            assertTrue(sequence.maySend(step, true))
            steps += step
            step = sequence.completed(step, true, true)
        }
        assertEquals(listOf(
            byteArrayOf(1,0,0x04,0,0,0,0,0).toList(), ByteArray(8).toList(),
            byteArrayOf(0,0,0x2a,0,0,0,0,0).toList(), ByteArray(8).toList()
        ), steps.map { it.report().toList() })
        assertFalse(sequence.maySend(sequence.firstStep, true))
        assertFalse(sequence.maySend(PredictionSequence.Step.BackspaceDown, true))
    }

    @Test fun clearRequiresLiveKeyboardAndNeverContinuesAfterCancellationOrExpiredPress() {
        var now = 0L
        fun fresh() = PredictionSequence(PredictionSequence.Kind.Clear) { now }
        val sequence = fresh()
        assertFalse(sequence.maySend(sequence.firstStep, false))
        val neutral = sequence.completed(sequence.firstStep, true, true)!!
        assertTrue(sequence.maySend(neutral, false))
        assertNull(sequence.completed(neutral, true, false))
        assertFalse(sequence.maySend(PredictionSequence.Step.BackspaceDown, false))
        val canceled = fresh()
        val up = canceled.completed(canceled.firstStep, true, true)!!
        canceled.cancel()
        assertNull(canceled.completed(up, true, true))
        assertFalse(canceled.maySend(PredictionSequence.Step.BackspaceDown, true))
        val late = fresh()
        val lateUp = late.completed(late.firstStep, true, true)!!
        val lateBackspace = late.completed(lateUp, true, true)!!
        now = 1001L
        assertFalse(late.maySend(lateBackspace, true))
    }

    @Test fun clearFailedPressOrReleaseOnlyNeutralizesAndDoesNotDelete() {
        val sequence = PredictionSequence(PredictionSequence.Kind.Clear) { 0L }
        val recovery = sequence.completed(sequence.firstStep, false, true)
        assertEquals(PredictionSequence.Step.RecoveryRelease, recovery)
        assertFalse(sequence.maySend(PredictionSequence.Step.BackspaceDown, true))
        val other = PredictionSequence(PredictionSequence.Kind.Clear) { 0L }
        val release = other.completed(other.firstStep, true, true)!!
        assertEquals(PredictionSequence.Step.RecoveryRelease, other.completed(release, false, true))
        assertFalse(other.maySend(PredictionSequence.Step.BackspaceDown, true))
    }
}
