package com.patchself.codexmacro

import android.graphics.Bitmap
import android.os.Build
import android.util.Base64
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.test.platform.app.InstrumentationRegistry
import com.patchself.codexmacro.audio.MicPackets
import com.patchself.codexmacro.audio.MicLinkHandshake
import android.os.SystemClock
import com.patchself.codexmacro.audio.MicTransport
import com.patchself.codexmacro.audio.PhoneMic
import com.patchself.codexmacro.bluetooth.ControllerSettings
import com.patchself.codexmacro.protocol.ControllerPhase
import com.patchself.codexmacro.protocol.ControllerReadiness
import com.patchself.codexmacro.protocol.ControllerState
import com.patchself.codexmacro.ui.MicroBoard
import com.patchself.codexmacro.ui.theme.CodexMacroTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class VirtualMicTest {
    @get:Rule val ui = createComposeRule()

    // Capture both directions. Windows must reproduce the exact simulated ACKs.
    private class Capture : MicTransport {
        override val state = MutableStateFlow(ControllerState(phase = ControllerPhase.CONNECTED, readiness = ControllerReadiness(bluetoothLinked = true, nativeControlReady = true)))
        private val handshake = MicLinkHandshake(SystemClock::elapsedRealtime, leaseMs = 120_000)
        override val micPayloadLimit get() = handshake.payload
        override val micEpoch get() = handshake.epoch
        fun establish(epoch: Int) {
            handshake.subscription(true)
            checkNotNull(handshake.hello(MicLinkHandshake.Probe(epoch, 1, 244)))
            check(handshake.commit(epoch, 1))
            state.value = ControllerState(phase = ControllerPhase.CONNECTED, readiness = ControllerReadiness(bluetoothLinked = true, nativeControlReady = true, receiverLinked = true))
        }
        fun loseAudio() {
            handshake.subscription(false)
            state.value = state.value.copy(readiness = state.value.readiness.copy(receiverLinked = false))
            micFailureListener?.invoke()
            // Keep the controller connected: this is an audio-only loss.
        }
        fun loseNative() {
            state.value = state.value.copy(readiness = state.value.readiness.copy(nativeControlReady = false))
            micFailureListener?.invoke()
        }
        override var micAckListener: ((ByteArray) -> Unit)? = null
        override var micFailureListener: (() -> Unit)? = null
        override fun clearMicQueue() = Unit
        val trace = mutableListOf<String>()
        @Volatile var dataCount = 0

        override fun enqueueMic(value: ByteArray): Boolean {
            if (micPayloadLimit == 0) return false
            if (!state.value.readiness.nativeControlReady && value.first().toInt() != MicPackets.CANCEL) return false
            check(value.size <= micPayloadLimit)
            trace += "TX " + Base64.encodeToString(value, Base64.NO_WRAP)
            when (value.first().toInt()) {
                MicPackets.START, MicPackets.END -> {
                    val ack = value.copyOf(5)
                    trace += "RX " + Base64.encodeToString(ack, Base64.NO_WRAP)
                    checkNotNull(micAckListener).invoke(ack)
                }
                MicPackets.DATA -> dataCount++
            }
            return true
        }
    }

    @Test fun pressEncodeRelease() {
        // Never collect microphone data during ordinary device test runs.
        assumeTrue(Build.HARDWARE.startsWith("ranchu") &&
            InstrumentationRegistry.getArguments().getString("virtualMic") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val link = Capture().apply { establish(1) }
        val states = CopyOnWriteArrayList<String>()
        val actions = CopyOnWriteArrayList<Int>()
        val mic = PhoneMic(context) { states.add(it) }
        ui.setContent {
            CodexMacroTheme {
                MicroBoard(link.state.value, ControllerSettings(),
                    onKey = { key, action, _ ->
                        check(key == "ACT10")
                        if (action == 1) mic.press(link) { actions.add(it) } else mic.release()
                    },
                    onShortcut = { _, _ -> }, onJoystick = { _, _ -> }, onCycleLayer = {})
            }
        }
        val button = ui.onNodeWithContentDescription("Mic")
        button.performTouchInput { down(center) }
        try {
            ui.waitUntil(12_000) { link.dataCount >= 3 || "error" in states }
            check(link.dataCount >= 3) { "No audio packets: $states" }
            val image = ui.onRoot().captureToImage().asAndroidBitmap()
            context.openFileOutput("mic.png", 0).use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            button.performTouchInput { up() }
        }
        ui.waitUntil(6_000) { "idle" in states || "error" in states }
        assertEquals(listOf("connecting", "recording", "draining", "idle"), states.toList())
        assertEquals(listOf(1, 0), actions.toList())
        context.openFileOutput("mic.trace", 0).bufferedWriter().use { out ->
            link.trace.forEach { out.appendLine(it) }
        }
    }

    @Test fun audioLossRecoversWithoutRePairing() {
        assumeTrue(Build.HARDWARE.startsWith("ranchu") &&
            InstrumentationRegistry.getArguments().getString("virtualMic") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val link = Capture()
        val states = CopyOnWriteArrayList<String>()
        val actions = CopyOnWriteArrayList<Int>()
        val mic = PhoneMic(context) { states.add(it) }
        ui.setContent {
            CodexMacroTheme {
                MicroBoard(link.state.value, ControllerSettings(),
                    onKey = { key, action, _ ->
                        check(key == "ACT10")
                        if (action == 1) mic.press(link) { actions.add(it) } else mic.release()
                    }, onShortcut = { _, _ -> }, onJoystick = { _, _ -> }, onCycleLayer = {})
            }
        }
        val button = ui.onNodeWithContentDescription("Mic")
        button.performTouchInput { down(center); up() }
        assertEquals(listOf("pair"), states.toList())
        assertEquals(emptyList<Int>(), actions.toList())
        ui.runOnIdle { states.clear(); link.establish(11) }
        button.performTouchInput { down(center) }
        try {
            ui.waitUntil(12_000) { link.dataCount >= 3 || "error" in states }
            check(link.dataCount >= 3)
            ui.runOnIdle { link.loseAudio() }
            ui.waitUntil(5_000) { "error" in states }
            assertEquals(listOf(1, 0), actions.toList())
        } finally { button.performTouchInput { up() } }
        ui.runOnIdle { states.clear(); link.dataCount = 0; link.trace.clear(); link.establish(12) }
        button.performTouchInput { down(center) }
        try {
            ui.waitUntil(12_000) { link.dataCount >= 3 || "error" in states }
            check(link.dataCount >= 3)
        } finally { button.performTouchInput { up() } }
        ui.waitUntil(6_000) { "idle" in states || "error" in states }
        assertEquals(listOf("connecting", "recording", "draining", "idle"), states.toList())
        assertEquals(listOf(1, 0, 1, 0), actions.toList())

        // Native control can be lost while the independent audio lease is still valid.
        // The production recording worker must send CANCEL, never another audio frame.
        ui.runOnIdle { states.clear(); link.dataCount = 0; link.trace.clear(); link.establish(13) }
        button.performTouchInput { down(center) }
        try {
            ui.waitUntil(12_000) { link.dataCount >= 3 || "error" in states }
            check(link.dataCount >= 3)
            ui.runOnIdle { link.loseNative() }
            ui.waitUntil(5_000) { "error" in states }
            assertEquals(listOf(1, 0, 1, 0, 1, 0), actions.toList())
            ui.runOnIdle {
                val last = link.trace.last().removePrefix("TX ")
                assertEquals(MicPackets.CANCEL, Base64.decode(last, Base64.NO_WRAP)[0].toInt())
            }
        } finally { button.performTouchInput { up() } }
    }

}
