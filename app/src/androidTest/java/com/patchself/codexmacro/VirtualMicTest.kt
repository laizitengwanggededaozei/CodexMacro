package com.patchself.codexmacro

import android.graphics.Bitmap
import android.os.Build
import androidx.compose.ui.test.click
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin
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
    private class Capture(private val deferStart: Boolean = false) : MicTransport {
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
        @Volatile var pendingStart: ByteArray? = null
        @Volatile private var startAcked = false
        fun acknowledgeStart() {
            val ack = checkNotNull(pendingStart)
            pendingStart = null
            startAcked = true
            trace += "RX " + Base64.encodeToString(ack, Base64.NO_WRAP)
            micAckListener?.invoke(ack)
        }

        override fun enqueueMic(value: ByteArray): Boolean {
            if (micPayloadLimit == 0) return false
            if (!state.value.readiness.nativeControlReady && value.first().toInt() != MicPackets.CANCEL) return false
            check(value.size <= micPayloadLimit)
            trace += "TX " + Base64.encodeToString(value, Base64.NO_WRAP)
            when (value.first().toInt()) {
                MicPackets.START -> {
                    startAcked = false
                    pendingStart = value.copyOf(5)
                    if (!deferStart) acknowledgeStart()
                }
                MicPackets.END -> {
                    val ack = value.copyOf(5)
                    trace += "RX " + Base64.encodeToString(ack, Base64.NO_WRAP)
                    micAckListener?.invoke(ack)
                }
                MicPackets.DATA -> { check(startAcked); dataCount++ }
            }
            return true
        }
    }

    @Test fun pressEncodeRelease() {
        // Never collect microphone data during ordinary device test runs.
        assumeTrue(Build.HARDWARE.startsWith("ranchu") &&
            InstrumentationRegistry.getArguments().getString("virtualMic") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val link = Capture(deferStart = true).apply { establish(1) }
        val states = CopyOnWriteArrayList<String>()
        val actions = CopyOnWriteArrayList<Int>()
        val capturedFrames = AtomicInteger()
        var active = false
        val mic = PhoneMic(context, { status ->
            states.add(status)
            if (status !in listOf("connecting", "recording", "draining", "headset_recording")) active = false
        }, { bytes, offset, count ->
            // Non-musical deterministic leading PCM marker, then silence.
            // The actual PhoneMic FIFO, MediaCodec Opus and receiver decoder run.
            Thread.sleep(20)
            val frame = capturedFrames.getAndIncrement()
            for (i in 0 until count / 2) {
                val sample = if (frame < 8) (sin(2 * PI * 1000 * i / 48000) * 12000).toInt() else 0
                bytes[offset + i * 2] = sample.toByte()
                bytes[offset + i * 2 + 1] = (sample shr 8).toByte()
            }
            count
        })
        ui.setContent {
            CodexMacroTheme {
                MicroBoard(link.state.value, ControllerSettings(),
                    onKey = { _, _, _ -> error("Mic tap must use the explicit toggle") },
                    onMicToggle = {
                        if (active) { active = false; mic.release() }
                        else active = mic.press(link) { actions.add(it) }
                    },
                    onShortcut = { _, _ -> }, onJoystick = { _, _ -> }, onCycleLayer = {})
            }
        }
        val button = ui.onNodeWithContentDescription("Mic")
        button.performTouchInput { click() }
        try {
            // Hold receiver START acknowledgement until ~500ms of deterministic
            // samples already exist. DATA/native down must not precede the ACK.
            ui.waitUntil(6_000) { (link.pendingStart != null && capturedFrames.get() >= 25) || "error" in states }
            ui.runOnIdle {
                check(link.pendingStart != null && capturedFrames.get() >= 25)
                check(link.dataCount == 0 && actions.isEmpty())
                link.acknowledgeStart()
            }
            ui.waitUntil(12_000) { link.dataCount >= 3 || "error" in states }
            check(link.dataCount >= 3) { "No audio packets: $states" }
            val image = ui.onRoot().captureToImage().asAndroidBitmap()
            context.openFileOutput("mic.png", 0).use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            button.performTouchInput { click() }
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
        var active = false
        val mic = PhoneMic(context) {
            states.add(it)
            if (it !in listOf("connecting", "recording", "draining", "headset_recording")) active = false
        }
        ui.setContent {
            CodexMacroTheme {
                MicroBoard(link.state.value, ControllerSettings(),
                    onKey = { _, _, _ -> error("Mic tap must use explicit toggle") },
                    onMicToggle = { if (active) { active = false; mic.release() } else active = mic.press(link) { actions.add(it) } },
                    onShortcut = { _, _ -> }, onJoystick = { _, _ -> }, onCycleLayer = {})
            }
        }
        val button = ui.onNodeWithContentDescription("Mic")
        button.performTouchInput { click() }
        assertEquals(listOf("pair"), states.toList())
        assertEquals(emptyList<Int>(), actions.toList())
        ui.runOnIdle { states.clear(); link.establish(11) }
        button.performTouchInput { click() }
        try {
            ui.waitUntil(12_000) { link.dataCount >= 3 || "error" in states }
            check(link.dataCount >= 3)
            ui.runOnIdle { link.loseAudio() }
            ui.waitUntil(5_000) { "error" in states }
            assertEquals(listOf(1, 0), actions.toList())
        } finally { ui.runOnIdle { if (active) { active = false; mic.release() } } }
        ui.runOnIdle { states.clear(); link.dataCount = 0; link.trace.clear(); link.establish(12) }
        button.performTouchInput { click() }
        try {
            ui.waitUntil(12_000) { link.dataCount >= 3 || "error" in states }
            check(link.dataCount >= 3)
        } finally { button.performTouchInput { click() } }
        ui.waitUntil(6_000) { "idle" in states || "error" in states }
        assertEquals(listOf("connecting", "recording", "draining", "idle"), states.toList())
        assertEquals(listOf(1, 0, 1, 0), actions.toList())

        // Native control can be lost while the independent audio lease is still valid.
        // The production recording worker must send CANCEL, never another audio frame.
        ui.runOnIdle { states.clear(); link.dataCount = 0; link.trace.clear(); link.establish(13) }
        button.performTouchInput { click() }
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
        } finally { ui.runOnIdle { if (active) { active = false; mic.release() } } }
    }

    @Test fun tapAgainBeforeStartAckNeverOpensHostAndReconnectsCleanly() {
        assumeTrue(Build.HARDWARE.startsWith("ranchu") &&
            InstrumentationRegistry.getArguments().getString("virtualMic") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val link = Capture(deferStart = true).apply { establish(21) }
        val states = CopyOnWriteArrayList<String>()
        val actions = CopyOnWriteArrayList<Int>()
        var active = false
        val mic = PhoneMic(context) {
            states.add(it)
            if (it !in listOf("connecting", "recording", "draining", "headset_recording")) active = false
        }
        ui.setContent {
            CodexMacroTheme {
                MicroBoard(link.state.value, ControllerSettings(), onKey = { _, _, _ -> error("unexpected native key") },
                    onMicToggle = { if (active) { active = false; mic.release() } else active = mic.press(link) { actions.add(it) } },
                    onShortcut = { _, _ -> }, onJoystick = { _, _ -> }, onCycleLayer = {})
            }
        }
        val button = ui.onNodeWithContentDescription("Mic")
        button.performTouchInput { click() }
        ui.waitUntil(6_000) { link.pendingStart != null || "error" in states }
        check(link.pendingStart != null)
        button.performTouchInput { click() }
        ui.waitUntil(6_000) { "idle" in states || "error" in states }
        ui.runOnIdle {
            check(actions.isEmpty() && link.dataCount == 0 && "idle" in states)
            val last = link.trace.last { it.startsWith("TX ") }.removePrefix("TX ")
            assertEquals(MicPackets.CANCEL, Base64.decode(last, Base64.NO_WRAP)[0].toInt())
            // A late acknowledgement for the canceled session cannot cause native down.
            link.acknowledgeStart()
            states.clear()
            link.trace.clear()
            link.establish(22)
        }
        button.performTouchInput { click() }
        ui.waitUntil(6_000) { link.pendingStart != null || "error" in states }
        ui.runOnIdle { check(link.pendingStart != null); link.acknowledgeStart() }
        try {
            ui.waitUntil(12_000) { link.dataCount >= 3 || "error" in states }
            check(link.dataCount >= 3)
        } finally { button.performTouchInput { click() } }
        ui.waitUntil(6_000) { "idle" in states || "error" in states }
        assertEquals(listOf(1, 0), actions.toList())
        check("idle" in states)
    }
    @Test fun stuckReaderCannotOverlapAnotherMicSession() {
        assumeTrue(Build.HARDWARE.startsWith("ranchu") &&
            InstrumentationRegistry.getArguments().getString("virtualMic") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val link = Capture(deferStart = true).apply { establish(31) }
        val states = CopyOnWriteArrayList<String>()
        val actions = CopyOnWriteArrayList<Int>()
        val entered = CountDownLatch(1)
        val allowExit = CountDownLatch(1)
        var active = false
        // A recreated Activity obtains a different PhoneMic instance.
        val otherStates = CopyOnWriteArrayList<String>()
        val recreated = PhoneMic(context) { otherStates.add(it) }
        val mic = PhoneMic(context, { status ->
            states.add(status)
            if (status !in listOf("connecting", "recording", "draining", "headset_recording")) active = false
        }, { bytes, offset, count ->
            entered.countDown()
            allowExit.await(8, TimeUnit.SECONDS)
            bytes.fill(0, offset, offset + count)
            count
        })
        ui.setContent {
            CodexMacroTheme {
                MicroBoard(link.state.value, ControllerSettings(), onKey = { _, _, _ -> error("unexpected native key") },
                    onMicToggle = { if (active) { active = false; mic.release() } else active = mic.press(link) { actions.add(it) } },
                    onShortcut = { _, _ -> }, onJoystick = { _, _ -> }, onCycleLayer = {})
            }
        }
        val button = ui.onNodeWithContentDescription("Mic")
        try {
            button.performTouchInput { click() }
            ui.waitUntil(6_000) { entered.count == 0L && link.pendingStart != null }
            button.performTouchInput { click() }
            ui.waitUntil(6_000) { "error" in states }
            ui.runOnIdle {
                check(mic.isBusy) // The orphan is tracked across Activity instances.
                check(!mic.press(link) { actions.add(it) })
                check(recreated.isBusy)
                check(!recreated.press(link) { actions.add(it) })
                assertEquals(listOf("error"), otherStates.toList())
                check(actions.isEmpty() && link.dataCount == 0)
            }
        } finally {
            allowExit.countDown()
        }
        ui.waitUntil(4_000) { !mic.isBusy && !recreated.isBusy }
        check(actions.isEmpty() && link.dataCount == 0)
    }

}
