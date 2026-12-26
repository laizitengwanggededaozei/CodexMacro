package com.patchself.codexmacro.bluetooth

import com.patchself.codexmacro.protocol.CodexProtocol
import org.junit.Assert.*
import org.junit.Test

class HidNumLockGateTest {
    private val ready=HidNumLockGate.Event.Ready
    private val restored=HidNumLockGate.Event.Restored
    private val none=HidNumLockGate.Event.None
    private val conflict=HidNumLockGate.Event.Conflict

    @Test fun unknownFailsClosedAndKnownOnNeedsNoToggle() {
        val g=HidNumLockGate()
        assertFalse(g.begin())
        assertEquals(HidNumLockGate.Status.Unknown,g.status(false))
        assertEquals(none,g.observe(true))
        assertTrue(g.begin())
        assertEquals(HidNumLockGate.Phase.Ready,g.phase)
        assertFalse(g.ownsChange)
        assertFalse(g.beginRestore())
    }
    @Test fun offAcquisitionLedBeforeAckAndRestoreAckBeforeLed() {
        val g=HidNumLockGate()
        g.observe(false)
        assertTrue(g.begin())
        assertTrue(g.dispatchDown())
        assertEquals(none,g.observe(true))
        assertEquals(HidNumLockGate.Phase.Acquiring,g.phase)
        assertEquals(none,g.ack(HidNumLockGate.Step.Down))
        assertEquals(ready,g.ack(HidNumLockGate.Step.Neutral))
        assertTrue(g.ownsChange)
        assertTrue(g.beginRestore())
        assertTrue(g.dispatchDown())
        assertEquals(none,g.ack(HidNumLockGate.Step.Down))
        assertEquals(none,g.ack(HidNumLockGate.Step.Neutral))
        assertEquals(HidNumLockGate.Phase.Restoring,g.phase)
        assertEquals(restored,g.observe(false))
        assertFalse(g.ownsChange)
        assertEquals(false,g.observed)
    }
    @Test fun externalOnBeforeDispatchSkipsLockWithoutClaimingOwnership() {
        val g=HidNumLockGate()
        g.observe(false);g.begin()
        assertEquals(ready,g.observe(true))
        assertFalse(g.dispatchDown())
        assertFalse(g.ownsChange)
        assertFalse(g.beginRestore())
    }
    @Test fun observedTargetThenOppositeNeverCompletesAcquire() {
        val g=HidNumLockGate()
        g.observe(false);g.begin();g.dispatchDown()
        assertEquals(none,g.observe(true))
        assertEquals(conflict,g.observe(false))
        assertEquals(none,g.ack(HidNumLockGate.Step.Down))
        assertEquals(none,g.ack(HidNumLockGate.Step.Neutral))
        assertEquals(HidNumLockGate.Phase.Acquiring,g.phase)
        assertTrue(g.possibleUnrestoredChange)
    }
    @Test fun externalOffAfterReadyDoesNotToggleBackOn() {
        val g=HidNumLockGate()
        g.observe(true);g.begin()
        assertEquals(conflict,g.observe(false))
        assertFalse(g.beginRestore())
        g.endSession()
        assertEquals(HidNumLockGate.Status.Off,g.status(false))
    }
    @Test fun cancellationBeforeAnyDownCanEndWithoutTouchingLock() {
        val g=HidNumLockGate()
        g.observe(false);g.begin()
        assertTrue(g.endUnsentAcquisition())
        assertEquals(false,g.observed)
        assertFalse(g.possibleUnrestoredChange)
        g.begin();g.dispatchDown()
        assertFalse(g.endUnsentAcquisition())
        assertTrue(g.possibleUnrestoredChange)
        g.resetConnection()
        assertNull(g.observed)
        assertFalse(g.begin())
    }
    @Test fun externallyRestoredBeforePressDoesNotBlindToggle() {
        val g=HidNumLockGate()
        g.observe(false);g.begin();g.dispatchDown()
        g.ack(HidNumLockGate.Step.Down);g.ack(HidNumLockGate.Step.Neutral);g.observe(true)
        assertTrue(g.beginRestore())
        assertEquals(restored,g.observe(false))
        assertFalse(g.dispatchDown())
        assertFalse(g.possibleUnrestoredChange)
    }
    @Test fun descriptorAddsStandardOneByteAbsoluteLedOutputToExistingKeyboardOnly() {
        val hex=CodexProtocol.reportMap.joinToString("") { "%02x".format(it.toInt() and 255) }
        val keyboardOld="05010906a1018501050719e029e71500250175019508810295017508810195067508150025650507190029658100"
        val leds="05081901290515002501750195059102750395019103"
        val vendor="c00600ff0901a1018506150026ff007508953f09018102953f09029102c0"
        assertEquals(keyboardOld+leds+vendor,hex)
    }
    @Test fun restorationWarningRequiresFreshSamePeerOff() {
        val warning = HidLockRestoreWarning()
        warning.mark("old")
        assertTrue(warning.blocks("old"))
        assertFalse(warning.blocks("other"))
        warning.observe("old", true, true)
        warning.observe("old", false, false)
        warning.observe("other", false, true)
        assertTrue(warning.active)
        warning.observe("old", false, true)
        assertFalse(warning.active)
    }
}
