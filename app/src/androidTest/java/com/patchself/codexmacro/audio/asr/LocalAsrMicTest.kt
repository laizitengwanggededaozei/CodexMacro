package com.patchself.codexmacro.audio.asr

import android.os.Build
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.test.platform.app.InstrumentationRegistry
import com.patchself.codexmacro.audio.MicTransport
import com.patchself.codexmacro.audio.PhoneMic
import com.patchself.codexmacro.bluetooth.ControllerSettings
import com.patchself.codexmacro.bluetooth.XasrTextLink
import com.patchself.codexmacro.protocol.ControllerPhase
import com.patchself.codexmacro.protocol.ControllerReadiness
import com.patchself.codexmacro.protocol.ControllerState
import com.patchself.codexmacro.ui.MicroBoard
import com.patchself.codexmacro.ui.theme.CodexMacroTheme
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Actual single PhoneMic capture/teardown path with synthetic PCM and fake warm decoder+PC receipts. */
class LocalAsrMicTest {
    @get:Rule val ui = createComposeRule()
    @Test fun localTapCapturesPrefixBeforePcReadyAndNeverOpensNativeMic() {
        assumeTrue(Build.HARDWARE.startsWith("ranchu") &&
            InstrumentationRegistry.getArguments().getString("virtualMic") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val nativePackets = AtomicInteger()
        val link = object : MicTransport {
            override val state = MutableStateFlow(ControllerState(phase = ControllerPhase.CONNECTED,
                readiness = ControllerReadiness(bluetoothLinked = true, nativeControlReady = true, receiverLinked = false)))
            override val micPayloadLimit = 0 // text-only negotiated session, no VB-CABLE.
            override val micEpoch = 41
            override var micAckListener: ((ByteArray) -> Unit)? = null
            override var micFailureListener: (() -> Unit)? = null
            override fun enqueueMic(value: ByteArray): Boolean { nativePackets.incrementAndGet(); return false }
            override fun clearMicQueue() { nativePackets.incrementAndGet() }
        }
        val reports = CopyOnWriteArrayList<String>()
        val text = object : XasrTransport {
            override val available = MutableStateFlow(true)
            override val state = MutableStateFlow(XasrTextLink.State.Idle)
            override fun begin(): Boolean { state.value = XasrTextLink.State.Connecting; return true }
            override fun offer(text: String, final: Boolean): Boolean {
                reports.add(if (final) "final" else if (state.value == XasrTextLink.State.Connecting) "before-ready" else "partial")
                if (final) state.value = XasrTextLink.State.Finished
                return true
            }
            override fun cancel() { state.value = XasrTextLink.State.Cancelled }
            override fun abort() { state.value = XasrTextLink.State.Unconfirmed }
        }
        val sourceFrames = AtomicInteger()
        val fedFrames = AtomicInteger()
        val tenFrames = CountDownLatch(1)
        val fedWhileMainBusy = AtomicBoolean(false)
        val firstSample = AtomicInteger(Int.MIN_VALUE)
        val released = AtomicInteger()
        val lease = object : LocalRecognitionLease {
            override fun newSession(onText: (String, Boolean) -> Unit): LocalRecognitionStream =
                object : LocalRecognitionStream {
                    override fun acceptPcm16(samples: ShortArray, count: Int, sampleRate: Int) {
                        check(sampleRate == 48000 && count == 960)
                        val frame = fedFrames.getAndIncrement()
                        if (frame == 0) {
                            firstSample.set(samples[0].toInt())
                            onText("synthetic", false)
                        }
                        if (frame == 9) tenFrames.countDown()
                    }
                    override fun finish() { onText("synthetic final", true) }
                    override fun close() = Unit
                }
            override fun close() { released.incrementAndGet() }
        }
        val states = CopyOnWriteArrayList<String>()
        val mic = PhoneMic(context, { states.add(it) }, { bytes, offset, count ->
            Thread.sleep(20)
            val frame = sourceFrames.getAndIncrement()
            val marker = if (frame == 0) 0x1234 else 0
            repeat(count / 2) { i ->
                bytes[offset + i * 2] = marker.toByte()
                bytes[offset + i * 2 + 1] = (marker shr 8).toByte()
            }
            count
        })
        var active = false
        ui.setContent {
            CodexMacroTheme {
                MicroBoard(link.state.value, ControllerSettings(),
                    onKey = { _, _, _ -> error("Local ASR must never emit native ACT10") },
                    onMicToggle = {
                        if (active) { active = false; mic.release() }
                        else {
                            active = mic.pressLocal(link, text, lease)
                            // Deterministically keep the main callback busy while the decoder
                            // consumes the prefix; no transport callback may block it.
                            if (active) fedWhileMainBusy.set(tenFrames.await(2, TimeUnit.SECONDS))
                        }
                    },
                    onShortcut = { _, _ -> }, onJoystick = { _, _ -> }, onCycleLayer = {})
            }
        }
        val button = ui.onNodeWithContentDescription("Mic")
        button.performTouchInput { click() }
        try {
            ui.waitUntil(6000) { (fedFrames.get() >= 10 && "before-ready" in reports) || "error" in states || "asr_unconfirmed" in states }
            assertTrue("Decoder must consume prefix even while main is busy: $states", fedWhileMainBusy.get())
            assertTrue("First samples must reach recognizer before PC Ready: $states", fedFrames.get() >= 10)
            assertEquals(0x1234, firstSample.get())
            assertTrue("before-ready" in reports)
            assertEquals(0, nativePackets.get())
            ui.runOnIdle { text.state.value = XasrTextLink.State.Recording }
        } finally { button.performTouchInput { click() } }
        ui.waitUntil(7000) { "idle" in states || "asr_unconfirmed" in states || "error" in states }
        assertEquals(listOf("connecting", "recording", "draining", "idle"), states.toList())
        assertEquals("final", reports.last())
        assertEquals(0, nativePackets.get())
        assertNull(link.micAckListener)
        assertNull(link.micFailureListener)
        assertEquals(1, released.get())
    }
}
