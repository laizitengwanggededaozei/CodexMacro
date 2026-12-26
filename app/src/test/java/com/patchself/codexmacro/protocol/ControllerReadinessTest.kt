package com.patchself.codexmacro.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ControllerReadinessTest {
    @Test fun observedHidAndRpcStagesAreNotInterchangeable() {
        assertEquals(ControllerConnectionStage.AwaitingHid, ControllerConnectionStage.admitted(false, false, false))
        assertEquals(ControllerConnectionStage.KeyboardReady, ControllerConnectionStage.admitted(true, false, false))
        assertEquals(ControllerConnectionStage.AwaitingCodex, ControllerConnectionStage.admitted(false, true, false))
        assertEquals(ControllerConnectionStage.AwaitingCodex, ControllerConnectionStage.admitted(true, true, false))
        assertEquals(ControllerConnectionStage.ControlsReady, ControllerConnectionStage.admitted(true, true, true))
        assertEquals(ControllerConnectionStage.ControlsReady, ControllerConnectionStage.admitted(false, true, true))
    }

    @Test
    fun bluetoothLinkAloneDoesNotMeanControlOrAudioReady() {
        val result = ControllerReadiness.fromLink(
            controllerStarted = true,
            bluetoothLinked = true,
            vendorSubscribed = false,
            codexHandshake = false,
            keyboardSubscribed = false,
            receiverHandshake = false,
        )
        assertTrue(result.bluetoothLinked)
        assertFalse(result.layerReady(0))
        assertFalse(result.layerReady(1))
        assertFalse(result.receiverLinked)
    }

    @Test
    fun nativeAndCustomKeyboardReadinessAreIndependent() {
        val native = ControllerReadiness.fromLink(true, true, true, true, false, false)
        assertTrue(native.layerReady(0))
        assertFalse(native.layerReady(1))
        val keyboard = ControllerReadiness.fromLink(true, true, true, false, true, false)
        assertFalse(keyboard.layerReady(0))
        assertTrue(keyboard.layerReady(1))
        assertFalse(keyboard.receiverLinked)
    }

    @Test
    fun receiverHandshakeIsNotNativeControlOrKeyboardHandshake() {
        val result = ControllerReadiness.fromLink(true, true, false, false, false, true)
        assertTrue(result.receiverLinked)
        assertFalse(result.layerReady(0))
        assertFalse(result.layerReady(1))
    }

    @Test
    fun linkLossAndPauseCannotLeaveControlsReady() {
        val disconnected = ControllerReadiness.fromLink(true, false, true, true, true, true)
        assertFalse(disconnected.layerReady(0))
        assertFalse(disconnected.layerReady(1))
        assertFalse(disconnected.receiverLinked)

        val paused = ControllerReadiness.fromLink(false, true, true, true, true, true)
        assertTrue(paused.bluetoothLinked)
        assertFalse(paused.layerReady(0))
        assertFalse(paused.layerReady(1))
    }
}
