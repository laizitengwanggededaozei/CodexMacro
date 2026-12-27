package com.patchself.codexmacro.audio.asr

import android.os.Build
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.test.platform.app.InstrumentationRegistry
import com.patchself.codexmacro.MicPreviewState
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
import com.patchself.codexmacro.ui.SpeechSendKey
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
        val preview = MicPreviewState()
        mic.onLocalPreview = preview::update
        var clearRequests = 0
        fun stop() { active.value = false; mic.release() }
        ui.setContent {
            CodexMacroTheme {
                MicroBoard(link.state.value, ControllerSettings(),
                    mic = MicPresentation(localMode = true, localReady = true, keyHeld = active.value,
                        phase = if (active.value) MicPhase.RecordingPhone else MicPhase.Idle),
                    onKey = { _, _, _ -> nativeEvents.incrementAndGet() },
                    onMicTouch = { event ->
                        when (event) {
                            MicTouch.Down -> gesture.down(active.value) {
                                active.value = mic.pressLocal(link, text, lease)
                                active.value
                            }
                            MicTouch.Up -> gesture.up(::stop)
                            MicTouch.Cancel -> gesture.cancel { active.value = false; mic.cancel() }
                        }
                    },
                    onShortcut = { _, _ -> }, onJoystick = { _, _ -> }, onCycleLayer = {})
            }
        }
        val key = ui.onNodeWithContentDescription("Mic")
        try {
            key.performTouchInput { down(center) }
            ui.waitUntil(5000) { frames.get() > 0 && "recording" in states }
            assertTrue(reports.isEmpty()) // Nothing typed while recognizing.
            key.performTouchInput { advanceEventTime(1000); up() }
            ui.waitUntil(5000) { text.state.value == XasrTextLink.State.Finishing }
            assertEquals(6145, reports.size)
            // An old 10-second terminal wait or 11-second drain watchdog would abort here.
            Thread.sleep(11_500)
            ui.runOnIdle {
                assertTrue(mic.isBusy)
                assertEquals(expected, preview.text)
                assertTrue(preview.final)
                assertFalse(preview.clearIfAccepted(mic.isBusy) { clearRequests++; true })
                assertEquals(0, clearRequests)
                assertEquals(expected, preview.text)
                assertEquals(0, aborts.get())
                assertTrue("draining" in states)
                text.state.value = XasrTextLink.State.Finished
            }
            ui.waitUntil(5000) { !mic.isBusy }
            assertEquals(listOf("connecting", "recording", "draining", "idle"), states.toList())
            assertEquals(0, nativeEvents.get())
            val recovered = decodeWindowsHexReports(reports)
            assertEquals(expected, recovered)
            ui.runOnIdle {
                assertTrue(preview.clearIfAccepted(mic.isBusy) { clearRequests++; true })
                assertEquals(1, clearRequests)
                assertEquals("", preview.text)
                assertFalse(preview.final)
            }
            // Real PhoneMic capture/decoder owner is reusable, with no stale
            // callback or report from the finished session after clear.
            val next = "New speech"
            val nextFrames = AtomicInteger()
            val nextLease = object : LocalRecognitionLease {
                override fun newSession(onText: (String, Boolean) -> Unit): LocalRecognitionStream =
                    object : LocalRecognitionStream {
                        override fun acceptPcm16(samples: ShortArray, count: Int, sampleRate: Int) {
                            if (nextFrames.getAndIncrement() == 0) onText(next, false)
                        }
                        override fun finish() { onText(next, true) }
                        override fun close() = Unit
                    }
                override fun close() = Unit
            }
            val sentCount = reports.size
            ui.runOnIdle {
                assertEquals("", preview.text)
                assertTrue(mic.pressLocal(link, text, nextLease))
            }
            ui.waitUntil(5000) { preview.text == next && nextFrames.get() > 0 }
            ui.runOnIdle {
                assertEquals(sentCount, reports.size)
                mic.release()
            }
            ui.waitUntil(5000) { text.state.value == XasrTextLink.State.Finishing }
            ui.runOnIdle {
                assertEquals(next, preview.text)
                assertTrue(preview.final)
                assertEquals(next, decodeWindowsHexReports(reports.drop(sentCount)))
                text.state.value = XasrTextLink.State.Finished
            }
            ui.waitUntil(5000) { !mic.isBusy }
            assertEquals(0, aborts.get())
            assertEquals(0, nativeEvents.get())
        } finally { ui.runOnIdle { mic.cancel() } }
    }

    @Test fun codexPressEndsCaptureAndSendsExactlyOnceOnlyAfterFinalReceipt() {
        assumeTrue(Build.HARDWARE.startsWith("ranchu") &&
            InstrumentationRegistry.getArguments().getString("virtualMic") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val link = object : MicTransport {
            override val state = MutableStateFlow(ControllerState(phase = ControllerPhase.CONNECTED,
                readiness = ControllerReadiness(bluetoothLinked = true, nativeControlReady = true, keyboardReady = true)))
            override val micPayloadLimit = 0
            override val micEpoch = 0
            override var micAckListener: ((ByteArray) -> Unit)? = null
            override var micFailureListener: (() -> Unit)? = null
            override fun enqueueMic(value: ByteArray): Boolean = error("Local only")
            override fun clearMicQueue() = Unit
        }
        val events = CopyOnWriteArrayList<String>()
        val frames = AtomicInteger()
        val result = "结尾不能丢"
        var recognized = result
        var samePeer = true
        var canPrepareSend = true
        val text = object : XasrTransport {
            override val requiresReceiverLink = false
            override val available = MutableStateFlow(true)
            override val state = MutableStateFlow(XasrTextLink.State.Idle)
            override fun begin(): Boolean { state.value = XasrTextLink.State.Recording; return true }
            override fun offer(text: String, final: Boolean): Boolean {
                if (final) {
                    events += "final:$text"
                    state.value = XasrTextLink.State.Finishing
                }
                return true
            }
            override fun cancel() { state.value = XasrTextLink.State.Cancelled }
            override fun abort() { state.value = XasrTextLink.State.Unconfirmed }
        }
        val lease = object : LocalRecognitionLease {
            override fun newSession(onText: (String, Boolean) -> Unit): LocalRecognitionStream =
                object : LocalRecognitionStream {
                    override fun acceptPcm16(samples: ShortArray, count: Int, sampleRate: Int) { frames.incrementAndGet() }
                    override fun finish() { onText(recognized, true) }
                    override fun close() = Unit
                }
            override fun close() = Unit
        }
        val phase = mutableStateOf(MicPhase.Idle)
        val active = mutableStateOf(false)
        val gesture = MicGesture()
        val router = SpeechSendKey()
        val mic = PhoneMic(context, { status ->
            phase.value = when (status) {
                "connecting" -> MicPhase.Connecting
                "recording" -> MicPhase.RecordingPhone
                "draining" -> MicPhase.Draining
                "idle" -> MicPhase.Idle
                else -> MicPhase.Error
            }
            if (phase.value in listOf(MicPhase.Idle, MicPhase.Error)) { gesture.reset(); active.value = false }
        }, { bytes, offset, count ->
            Thread.sleep(20)
            bytes.fill(0, offset, offset + count)
            count
        })
        ui.setContent {
            CodexMacroTheme {
                MicroBoard(link.state.value, ControllerSettings(),
                    mic = MicPresentation(localMode = true, localReady = true, keyHeld = active.value, phase = phase.value),
                    onKey = { key, action, _ ->
                        if (!router.consume(key, action, mic.isBusy) {
                            val prepared: (() -> Boolean)? = if (canPrepareSend) ({
                                if (!samePeer) false else {
                                    check(text.state.value == XasrTextLink.State.Finished)
                                    events += "send:down"; events += "send:up"; true
                                }
                            }) else null
                            if (mic.releaseAndSend(prepared ?: { false })) {
                                gesture.reset(); active.value = false
                            }
                        }) events += "native:$key:$action"
                    },
                    onMicTouch = { event -> when(event) {
                        MicTouch.Down -> gesture.down(active.value) {
                            active.value = mic.pressLocal(link, text, lease)
                            active.value
                        }
                        MicTouch.Up -> gesture.up { active.value = false; mic.release() }
                        MicTouch.Cancel -> gesture.cancel { active.value = false; mic.cancel() }
                    } },
                    onShortcut = { _, _ -> }, onJoystick = { _, _ -> }, onCycleLayer = {})
            }
        }
        val micKey = ui.onNodeWithContentDescription("Mic")
        val sendKey = ui.onNodeWithContentDescription("Codex")
        try {
            val micCenter = micKey.fetchSemanticsNode().boundsInRoot.center
            val sendCenter = sendKey.fetchSemanticsNode().boundsInRoot.center
            val root = ui.onRoot()
            fun begin() {
                val baseline = frames.get()
                root.performTouchInput { down(0, micCenter) }
                ui.waitUntil(5000) { frames.get() > baseline && phase.value == MicPhase.RecordingPhone }
            }
            fun directSend() {
                // Keep the actual mic pointer held and press the independent Codex key.
                root.performTouchInput { down(1, sendCenter); up(1) }
                ui.waitUntil(5000) { text.state.value == XasrTextLink.State.Finishing }
                assertEquals(listOf("final:$recognized"), events.toList())
                // A duplicate while draining and the real mic-up must never send again.
                root.performTouchInput { down(1, sendCenter); up(1); up(0) }
                assertEquals(listOf("final:$recognized"), events.toList())
            }
            begin(); directSend()
            ui.runOnIdle { text.state.value = XasrTextLink.State.Finished }
            ui.waitUntil(5000) { !mic.isBusy }
            assertEquals(listOf("final:$result", "send:down", "send:up"), events.toList())
            events.clear()

            // Normal stop: only the draft, no automatic submission.
            begin()
            root.performTouchInput { up(0) }
            ui.waitUntil(5000) { text.state.value == XasrTextLink.State.Finishing }
            ui.runOnIdle { text.state.value = XasrTextLink.State.Finished }
            ui.waitUntil(5000) { !mic.isBusy }
            assertEquals(listOf("final:$result"), events.toList())
            events.clear()

            // Terminal failure and explicit lifecycle cancellation never submit.
            begin(); directSend()
            ui.runOnIdle { text.state.value = XasrTextLink.State.Unconfirmed }
            ui.waitUntil(5000) { !mic.isBusy }
            assertEquals(listOf("final:$result"), events.toList()); events.clear()
            begin(); directSend()
            ui.runOnIdle { mic.cancel(); text.state.value = XasrTextLink.State.Finished }
            ui.waitUntil(5000) { !mic.isBusy }
            assertEquals(listOf("final:$result"), events.toList()); events.clear()

            // Even a false terminal success cannot submit a blank result or stale peer.
            recognized = " "
            begin(); directSend()
            ui.runOnIdle { text.state.value = XasrTextLink.State.Finished }
            ui.waitUntil(5000) { !mic.isBusy }
            assertEquals(listOf("final: "), events.toList()); events.clear()
            recognized = result; samePeer = false
            begin(); directSend()
            ui.runOnIdle { text.state.value = XasrTextLink.State.Finished }
            ui.waitUntil(5000) { !mic.isBusy }
            assertEquals(listOf("final:$result"), events.toList()); events.clear()

            // Native readiness can be lost just before a visible Codex press.
            // Still stop capture and keep its valid draft, never replay on recovery.
            samePeer = true; canPrepareSend = false
            begin(); directSend()
            ui.runOnIdle { canPrepareSend = true; text.state.value = XasrTextLink.State.Finished }
            ui.waitUntil(5000) { !mic.isBusy }
            assertEquals(listOf("final:$result"), events.toList()); events.clear()

            // Normal idle Codex button retains its original down/up path.
            sendKey.performTouchInput { click() }
            assertEquals(listOf("native:ACT12:1", "native:ACT12:0"), events.toList())
        } finally { ui.runOnIdle { mic.cancel() } }
    }

    @Test fun cancellingDuringLocalTailStopsCaptureWithoutFinalOrAnotherSession() {
        assumeTrue(Build.HARDWARE.startsWith("ranchu") &&
            InstrumentationRegistry.getArguments().getString("virtualMic") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val link = object : MicTransport {
            override val state = MutableStateFlow(ControllerState(phase = ControllerPhase.CONNECTED,
                readiness = ControllerReadiness(bluetoothLinked = true, keyboardReady = true)))
            override val micPayloadLimit = 0
            override val micEpoch = 0
            override var micAckListener: ((ByteArray) -> Unit)? = null
            override var micFailureListener: (() -> Unit)? = null
            override fun enqueueMic(value: ByteArray): Boolean = error("Local only")
            override fun clearMicQueue() = Unit
        }
        val finals = AtomicInteger()
        val text = object : XasrTransport {
            override val requiresReceiverLink = false
            override val available = MutableStateFlow(true)
            override val state = MutableStateFlow(XasrTextLink.State.Idle)
            override fun begin(): Boolean { state.value = XasrTextLink.State.Recording; return true }
            override fun offer(text: String, final: Boolean): Boolean {
                if (final) finals.incrementAndGet()
                return true
            }
            override fun cancel() { state.value = XasrTextLink.State.Cancelled }
            override fun abort() { state.value = XasrTextLink.State.Unconfirmed }
        }
        val fed = AtomicInteger()
        val finishes = AtomicInteger()
        val leakedMarker = AtomicBoolean(false)
        val lease = object : LocalRecognitionLease {
            override fun newSession(onText: (String, Boolean) -> Unit): LocalRecognitionStream =
                object : LocalRecognitionStream {
                    override fun acceptPcm16(samples: ShortArray, count: Int, sampleRate: Int) {
                        fed.incrementAndGet()
                        if (samples.any { it == 0x4545.toShort() }) leakedMarker.set(true)
                    }
                    override fun finish() { finishes.incrementAndGet(); onText("not allowed", true) }
                    override fun close() = Unit
                }
            override fun close() = Unit
        }
        val released = AtomicBoolean(false)
        val afterRelease = CountDownLatch(1)
        val allowReadReturn = CountDownLatch(1)
        val postCancelReads = AtomicInteger()
        val cancelled = AtomicBoolean(false)
        val states = CopyOnWriteArrayList<String>()
        val mic = PhoneMic(context, { states.add(it) }, { bytes, offset, count ->
            if (cancelled.get()) postCancelReads.incrementAndGet()
            if (released.get()) {
                afterRelease.countDown()
                // Cancel while a boundary read is in flight. It must not
                // be forwarded or initiate a second tail read.
                check(allowReadReturn.await(3, TimeUnit.SECONDS))
            }
            bytes.fill(if (released.get()) 0x45.toByte() else 0.toByte(), offset, offset + count)
            Thread.sleep(20)
            count
        })
        ui.setContent { }
        try {
            ui.runOnIdle { assertTrue(mic.pressLocal(link, text, lease)) }
            ui.waitUntil(5000) { fed.get() >= 2 && "recording" in states }
            ui.runOnIdle {
                mic.release()
                released.set(true)
                assertTrue("Normal release never preserved tail", afterRelease.await(1, TimeUnit.SECONDS))
                assertTrue(mic.isBusy)
                mic.cancel()
                cancelled.set(true)
                assertTrue(mic.isBusy)
                allowReadReturn.countDown()
            }
            ui.waitUntil(5000) { !mic.isBusy }
            assertEquals("No tail after cancellation", 0, postCancelReads.get())
            assertFalse("Cancelled in-flight PCM must never reach decoder", leakedMarker.get())
            assertEquals("No final decoder after cancellation", 0, finishes.get())
            assertEquals("No final HID offer after cancellation", 0, finals.get())
        } finally {
            allowReadReturn.countDown()
            ui.runOnIdle { mic.cancel() }
        }
    }
}
