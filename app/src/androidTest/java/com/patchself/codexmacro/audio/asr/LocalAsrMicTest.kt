package com.patchself.codexmacro.audio.asr

import android.os.Build
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.test.platform.app.InstrumentationRegistry
import com.patchself.codexmacro.audio.MicTransport
import com.patchself.codexmacro.audio.PhoneMic
import com.patchself.codexmacro.bluetooth.ControllerSettings
import com.patchself.codexmacro.bluetooth.HidUnicodeText
import com.patchself.codexmacro.bluetooth.XasrTextLink
import com.patchself.codexmacro.protocol.ControllerPhase
import com.patchself.codexmacro.protocol.ControllerReadiness
import com.patchself.codexmacro.protocol.ControllerState
import com.patchself.codexmacro.ui.MicroBoard
import com.patchself.codexmacro.ui.MicGesture
import com.patchself.codexmacro.ui.MicTouch
import com.patchself.codexmacro.ui.MicPresentation
import com.patchself.codexmacro.ui.MicPhase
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

    @Test fun directHidCapturesWithoutReceiverAndFinishesLongResultAfterOldTenSecondDeadline() {
        assumeTrue(Build.HARDWARE.startsWith("ranchu") &&
            InstrumentationRegistry.getArguments().getString("virtualMic") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val nativeEvents = AtomicInteger()
        val link = object : MicTransport {
            override val state = MutableStateFlow(ControllerState(phase = ControllerPhase.CONNECTED,
                readiness = ControllerReadiness(bluetoothLinked = true, keyboardReady = true)))
            override val micPayloadLimit = 0
            override val micEpoch = 0
            override var micAckListener: ((ByteArray) -> Unit)? = null
            override var micFailureListener: (() -> Unit)? = null
            override fun enqueueMic(value: ByteArray): Boolean { nativeEvents.incrementAndGet(); return false }
            override fun clearMicQueue() { nativeEvents.incrementAndGet() }
        }
        val expected = "你好 Codex Macro。".repeat(50).take(HidUnicodeText.maxChars)
        val reports = CopyOnWriteArrayList<ByteArray>()
        val aborts = AtomicInteger()
        val text = object : XasrTransport {
            override val requiresReceiverLink = false
            override val finalizationTimeoutMs = HidUnicodeText.finalizationTimeoutMs
            override val available = MutableStateFlow(true)
            override val state = MutableStateFlow(XasrTextLink.State.Idle)
            override fun begin(): Boolean { state.value = XasrTextLink.State.Recording; return true }
            override fun offer(text: String, final: Boolean): Boolean {
                if (!final) return true
                reports.addAll(requireNotNull(HidUnicodeText.packets(text)))
                state.value = XasrTextLink.State.Finishing
                return true
            }
            override fun cancel() { aborts.incrementAndGet(); state.value = XasrTextLink.State.Cancelled }
            override fun abort() { aborts.incrementAndGet(); state.value = XasrTextLink.State.Unconfirmed }
        }
        val frames = AtomicInteger()
        val lease = object : LocalRecognitionLease {
            override fun newSession(onText: (String, Boolean) -> Unit): LocalRecognitionStream =
                object : LocalRecognitionStream {
                    override fun acceptPcm16(samples: ShortArray, count: Int, sampleRate: Int) {
                        if (frames.getAndIncrement() == 0) onText("partial only", false)
                    }
                    override fun finish() { onText(expected, true) }
                    override fun close() = Unit
                }
            override fun close() = Unit
        }
        val states = CopyOnWriteArrayList<String>()
        val active = mutableStateOf(false)
        val gesture = MicGesture()
        val mic = PhoneMic(context, { states.add(it) }, { bytes, offset, count ->
            Thread.sleep(20)
            bytes.fill(0, offset, offset + count)
            count
        })
        fun stop() { active.value = false; mic.release() }
        ui.setContent {
            CodexMacroTheme {
                MicroBoard(link.state.value, ControllerSettings(),
                    mic = MicPresentation(localMode = true, localReady = true, keyHeld = active.value,
                        phase = if (active.value) MicPhase.RecordingPhone else MicPhase.Idle),
                    onKey = { _, _, _ -> nativeEvents.incrementAndGet() },
                    onMicToggle = {},
                    onMicTouch = { event ->
                        when (event) {
                            MicTouch.Down -> gesture.down(active.value, {
                                active.value = mic.pressLocal(link, text, lease)
                                active.value
                            }, ::stop)
                            MicTouch.ShortUp -> gesture.up(false, ::stop)
                            MicTouch.LongUp -> gesture.up(true, ::stop)
                            MicTouch.Cancel -> gesture.cancel { active.value = false; mic.cancel() }
                        }
                    },
                    onShortcut = { _, _ -> }, onJoystick = { _, _ -> }, onCycleLayer = {})
            }
        }
        val key = ui.onNodeWithContentDescription("Mic")
        try {
            key.performTouchInput { click() }
            ui.waitUntil(5000) { frames.get() > 0 && "recording" in states }
            assertTrue(reports.isEmpty()) // Nothing typed while recognizing.
            key.performTouchInput { click() }
            ui.waitUntil(5000) { text.state.value == XasrTextLink.State.Finishing }
            assertEquals(1024, reports.size)
            // An old 10-second terminal wait or 11-second drain watchdog would abort here.
            Thread.sleep(11_500)
            ui.runOnIdle {
                assertTrue(mic.isBusy)
                assertEquals(0, aborts.get())
                assertTrue("draining" in states)
                text.state.value = XasrTextLink.State.Finished
            }
            ui.waitUntil(5000) { !mic.isBusy }
            assertEquals(listOf("connecting", "recording", "draining", "idle"), states.toList())
            assertEquals(0, nativeEvents.get())
            val recovered = reports.filterIndexed { index, _ -> index % 2 == 0 }.map {
                ((it[0].toInt() and 255) or ((it[1].toInt() and 255) shl 8)).toChar()
            }.joinToString("")
            assertEquals(expected, recovered)
            assertTrue(reports.filterIndexed { index, _ -> index % 2 == 1 }.all { it.contentEquals(ByteArray(2)) })
        } finally { ui.runOnIdle { mic.cancel() } }
    }
}
