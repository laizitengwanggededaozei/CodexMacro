package com.patchself.codexmacro.audio.asr

import android.os.SystemClock
import android.util.Log
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.patchself.codexmacro.MainActivity
import com.patchself.codexmacro.audio.MicTransport
import com.patchself.codexmacro.audio.PhoneMic
import com.patchself.codexmacro.bluetooth.ControllerSettings
import com.patchself.codexmacro.bluetooth.HidUnicodeText
import com.patchself.codexmacro.bluetooth.XasrTextLink
import com.patchself.codexmacro.protocol.ControllerPhase
import com.patchself.codexmacro.protocol.ControllerReadiness
import com.patchself.codexmacro.protocol.ControllerState
import com.patchself.codexmacro.ui.CodexMicroApp
import com.patchself.codexmacro.ui.MicGesture
import com.patchself.codexmacro.ui.MicPhase
import com.patchself.codexmacro.ui.MicPresentation
import com.patchself.codexmacro.ui.MicTouch
import com.patchself.codexmacro.ui.theme.CodexMacroTheme
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Temporary CI-only test. Never part of the application APK.
 *  Executes the actual release Compose key and PhoneMic / MicGesture / X-ASR classes without a
 *  receiver or physical host. Public WAV replaces only the microphone samples.
 *  The final Unicode reports are collected locally, not sent to a desktop.
 */
@RunWith(AndroidJUnit4::class)
class HoldRuntimeTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun holdSurvivesRecompositionPreviewsRealSpeechAndReleaseTypesFinal() {
        org.junit.Assume.assumeTrue("Requires the verified X-ASR fixture", InstrumentationRegistry.getArguments().getString("xasrSmoke") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertEquals("com.patchself.codexmacro", context.packageName)
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        @Suppress("DEPRECATION")
        assertEquals(10, info.versionCode)
        assertEquals("0.3.0-beta.6", info.versionName)
        val original = readWavAs48k(File(context.noBackupFilesDir, "xasr-smoke.wav"))
        XasrWarmModel.select(context)
        eventually(30_000, "Actual installed X-ASR model is not ready") {
            XasrWarmModel.state.value.phase == XasrWarmModel.Phase.Ready
        }

        // Reference recognizes the complete public WAV with the same real pinned JNI
        // model and 20 ms framing, independently of the capture stop boundary.
        fun recognize(input: ByteArray): String {
            var reference = ""
            requireNotNull(XasrWarmModel.acquire()).use { lease ->
                lease.newSession { value, final -> if (final) reference = value }.use { decoder ->
                    for (start in input.indices step 1920) {
                        val frame = ByteArray(1920)
                        input.copyInto(frame, 0, start, minOf(start + frame.size, input.size))
                        val samples = ShortArray(960)
                        ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
                        decoder.acceptPcm16(samples, samples.size, 48000)
                    }
                    decoder.finish()
                }
            }
            return reference
        }
        val reference = recognize(original)
        assertTrue(reference.isNotBlank())
        // Calibrate the endpoint by the actual recognizer, never by loudness:
        // soft phonemes can be lost by even a seemingly silent amplitude trim.
        // Keep a verified exact-full-text endpoint and converge on the final
        // token boundary. Every trial uses the unchanged pinned decoder.
        var lo = 0
        var hi = original.size
        while (hi - lo > 1920) {
            val mid = ((lo + hi) / 4) * 2
            if (recognize(original.copyOf(mid)) == reference) hi = mid else lo = mid
        }
        val endWithMargin = minOf(original.size, hi + 1920)
        val end = if (recognize(original.copyOf(endWithMargin)) == reference) endWithMargin else hi
        val fixture = original.copyOf(end)
        assertEquals("Calibrated fixture must retain all original words", reference, recognize(fixture))
        // Require a positive control: this cutoff must actually lose text
        // in the same pinned recognizer before testing the release path.
        val candidateCuts = listOf(150, 170, 190, 210).map { ms ->
            (fixture.size - ms * 96).also { check(it > 0 && it % 2 == 0) }
        }
        // Old reader can forward one in-flight 20ms callback. Require
        // loss even after allowing that block, not only the exact cut.
        var oldReference = ""
        val cut = candidateCuts.firstOrNull {
            oldReference = recognize(fixture.copyOf(it + 1920))
            oldReference.length < reference.length && reference.startsWith(oldReference)
        } ?: error("Public waveform has no suffix-changing 150–210ms acoustic-tail cut")
        assertTrue(reference.startsWith(oldReference) && oldReference.length < reference.length)
        val tailPeak = (cut until fixture.size step 2).maxOf { i ->
            kotlin.math.abs(((fixture[i].toInt() and 255) or (fixture[i + 1].toInt() shl 8)).toShort().toInt())
        }
        Log.i("HoldRuntime", "tail_pcm_ms=${(fixture.size - cut) / 96} tail_peak=$tailPeak " +
            "crop_pcm_bytes=${fixture.size} full_chars=${reference.length} truncated_with_inflight_chars=${oldReference.length}")
        // Isolated staging comparison: hold the decoder/model/PCM reference constant.
        // The release timestamp is relative to a verified full-text acoustic endpoint,
        // not the WAV duration (which can include arbitrary trailing silence).
        // Give the old 300ms design one extra in-flight 20ms block, so a loss is
        // not merely an artefact of scheduling the last AudioRecord callback.
        val calibratedEarlyMs = (fixture.size - (cut - 300 * 96)) / 96
        val earlyMsCandidates = (listOf(0, 100, 200, 300, 400, 500) + calibratedEarlyMs).distinct()
        var oldLosses = 0
        for (earlyMs in earlyMsCandidates) {
            val releasedAt = if (earlyMs == calibratedEarlyMs) cut - 300 * 96
                else fixture.size - earlyMs * 96
            require(releasedAt > 0 && releasedAt % 2 == 0)
            val oldEnd = minOf(original.size, releasedAt + (300 + 20) * 96)
            val fixedEnd = minOf(original.size, releasedAt + 600 * 96)
            val old = recognize(original.copyOf(oldEnd))
            val fixed = recognize(original.copyOf(fixedEnd))
            val oldExact = old == reference
            val fixedExact = fixed == reference
            if (!oldExact) oldLosses++
            Log.i("HoldRuntime", "tail_control early_ms=$earlyMs release_byte=$releasedAt " +
                "old300_plus20_end_byte=$oldEnd fixed600_end_byte=$fixedEnd " +
                "reference_chars=${reference.length} old_chars=${old.length} fixed_chars=${fixed.length} " +
                "old_exact=$oldExact fixed_exact=$fixedExact")
            assertTrue("600ms control failed complete reference at early=$earlyMs ms", fixedExact)
            if (earlyMs == calibratedEarlyMs) assertFalse("Calibrated old 300ms plus in-flight block must actually lose reference suffix", oldExact)
        }
        assertTrue("No measurable recognition difference between tail controls", oldLosses > 0)
        Log.i("HoldRuntime", "tail_control scenarios=${earlyMsCandidates.size} old_losses=$oldLosses fixed_losses=0")
        val stopGate = CountDownLatch(1)
        val tailReads = AtomicInteger()
        val released = AtomicBoolean(false)

        val nativeEvents = AtomicInteger()
        val link = object : MicTransport {
            override val state = MutableStateFlow(ControllerState(
                phase = ControllerPhase.CONNECTED,
                readiness = ControllerReadiness(bluetoothLinked = true, keyboardReady = true,
                    nativeControlReady = true, receiverLinked = false)))
            override val micPayloadLimit = 0
            override val micEpoch = 0
            override var micAckListener: ((ByteArray) -> Unit)? = null
            override var micFailureListener: (() -> Unit)? = null
            override fun enqueueMic(value: ByteArray): Boolean { nativeEvents.incrementAndGet(); return false }
            override fun clearMicQueue() { nativeEvents.incrementAndGet() }
        }
        val reports = CopyOnWriteArrayList<ByteArray>()
        val finalText = AtomicReference<String?>()
        val releaseTime = java.util.concurrent.atomic.AtomicLong()
        val finalTime = java.util.concurrent.atomic.AtomicLong()
        val aborts = AtomicInteger()
        val partialOffers = AtomicInteger()
        val text = object : XasrTransport {
            override val requiresReceiverLink = false
            override val finalizationTimeoutMs = HidUnicodeText.finalizationTimeoutMs
            override val available = MutableStateFlow(true)
            override val state = MutableStateFlow(XasrTextLink.State.Idle)
            override fun begin(): Boolean { state.value = XasrTextLink.State.Recording; return true }
            override fun offer(text: String, final: Boolean): Boolean {
                if (!final) { partialOffers.incrementAndGet(); return true }
                val encoded = HidUnicodeText.packets(text) ?: run {
                    state.value = XasrTextLink.State.Blocked
                    return false
                }
                finalText.set(text)
                finalTime.set(SystemClock.elapsedRealtime())
                reports.addAll(encoded)
                state.value = XasrTextLink.State.Finishing
                state.value = XasrTextLink.State.Finished
                return true
            }
            override fun cancel() { aborts.incrementAndGet(); state.value = XasrTextLink.State.Cancelled }
            override fun abort() { aborts.incrementAndGet(); state.value = XasrTextLink.State.Unconfirmed }
        }
        val capturedBytes = AtomicInteger()
        val states = CopyOnWriteArrayList<String>()
        val touchEvents = CopyOnWriteArrayList<MicTouch>()
        val starts = AtomicInteger()
        val stops = AtomicInteger()
        val gesture = MicGesture()
        val active = mutableStateOf(false)
        val preview = mutableStateOf("")
        val finalPreview = AtomicReference<String?>()
        val partialPreviews = AtomicInteger()
        val phase = mutableStateOf(MicPhase.Idle)
        val mic = PhoneMic(context, { status ->
            states.add(status)
            phase.value = when (status) {
                "connecting" -> MicPhase.Connecting
                "recording" -> MicPhase.RecordingPhone
                "headset_recording" -> MicPhase.RecordingHeadset
                "draining" -> MicPhase.Draining
                "idle" -> MicPhase.Idle
                else -> MicPhase.Error
            }
            if (status !in listOf("connecting", "recording", "headset_recording", "draining")) {
                gesture.reset()
                active.value = false
            }
        }, { bytes, offset, count ->
            val start = capturedBytes.get()
            if (start >= cut && !released.get()) {
                check(stopGate.await(3, TimeUnit.SECONDS)) { "No release at capture boundary" }
            }
            Thread.sleep(20)
            val n = if (start < cut) minOf(count, cut - start) else count
            bytes.fill(0, offset, offset + n)
            if (start < fixture.size) fixture.copyInto(bytes, offset, start, minOf(start + n, fixture.size))
            capturedBytes.addAndGet(n)
            if (start >= cut && start < fixture.size) tailReads.incrementAndGet()
            n
        })
        mic.onLocalPreview = { text, final ->
            preview.value = text
            if (final) finalPreview.set(text) else if (text.isNotBlank()) partialPreviews.incrementAndGet()
        }
        fun start(): Boolean {
            starts.incrementAndGet()
            active.value = mic.pressLocal(link, text)
            return active.value
        }
        fun stop() { stops.incrementAndGet(); active.value = false; releaseTime.set(SystemClock.elapsedRealtime()); mic.release(); released.set(true); stopGate.countDown() }

        // The release MainActivity is the Activity host (not the absent debug-only
        // Compose testing Activity). Replace its content with the production
        // CodexMicroApp and controlled link state; retain the real parent cross
        // pointerInput, HardwareKey touch handling and recording recomposition.
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                CodexMacroTheme {
                    CodexMicroApp(
                        state = link.state.value,
                        settings = ControllerSettings(),
                        onSettingsChange = {},
                        onStart = {}, onStop = {},
                        onOpenBluetoothSettings = {},
                        onKey = { _, _, _ -> nativeEvents.incrementAndGet() },
                        onShortcut = { _, _ -> nativeEvents.incrementAndGet() },
                        onJoystick = { _, _ -> nativeEvents.incrementAndGet() },
                        onCycleLayer = {},
                        onCancelPrediction = {},
                        micPresentation = MicPresentation(
                            phase = phase.value, phoneInput = true, keyHeld = active.value,
                            localMode = true, localReady = true, previewText = preview.value),
                        onMicTouch = { event ->
                            touchEvents.add(event)
                            when (event) {
                                MicTouch.Down -> gesture.down(active.value, ::start)
                                MicTouch.Up -> gesture.up(::stop)
                                MicTouch.Cancel -> gesture.cancel { active.value = false; mic.cancel() }
                            }
                        },
                        onMicCancel = { active.value = false; mic.cancel() },
                        hapticsEnabled = false,
                    )
                }
            }
        }
        val key = ui.onNodeWithContentDescription("Mic")
        try {
            key.performTouchInput { down(center) }
            ui.runOnIdle {
                assertEquals("Touch-down must immediately request one capture", 1, starts.get())
                assertTrue("Release capture did not start without receiver/epoch", active.value)
                assertTrue("Connecting status missing before touch-up", "connecting" in states)
            }

            // Wait for capture to reach the boundary just before the waveform ends; during this
            // interval Hold remains physically down while the ancestor changes
            // from idle to connecting to recording and the UI recomposes.
            ui.waitUntil(35_000) {
                (capturedBytes.get() >= cut && "recording" in states) ||
                    MicTouch.Cancel in touchEvents || phase.value == MicPhase.Error
            }
            assertFalse("Pointer cancelled during recording transition: $touchEvents, $states", MicTouch.Cancel in touchEvents)
            assertEquals("Tail must wait until physical release", cut, capturedBytes.get())
            assertTrue("Release must not send speculative text while recording", reports.isEmpty())
            ui.runOnIdle {
                assertEquals("Recording unexpectedly stopped before intended release", 0, stops.get())
                assertTrue(active.value)
            }
            assertTrue("No actual streaming preview while physically held", partialPreviews.get() > 0)
            val shown = ui.runOnIdle { preview.value }
            assertTrue(shown.isNotBlank())
            ui.onNodeWithText(shown, useUnmergedTree = true).assertIsDisplayed()
            key.performTouchInput { advanceEventTime(1000); up() }

            ui.waitUntil(15_000) { "idle" in states || phase.value == MicPhase.Error || MicTouch.Cancel in touchEvents }
            assertFalse("Pointer cancelled before completion: $touchEvents, $states", MicTouch.Cancel in touchEvents)
            assertEquals("Actual gesture callbacks", listOf(MicTouch.Down, MicTouch.Up), touchEvents.toList())
            assertEquals("Actual capture lifecycle", listOf("connecting", "recording", "draining", "idle"), states.toList())
            val actual = requireNotNull(finalText.get()) { "No final speech text was produced" }
            assertTrue("Real tail not fully read", capturedBytes.get() >= fixture.size && tailReads.get() >= 8)
            assertEquals("Release cut must match uninterrupted JNI reference", reference, actual)
            val releaseToFinalMs = finalTime.get() - releaseTime.get()
            assertTrue("Emulated capture→JNI→local HID offer exceeded 1500ms: $releaseToFinalMs", releaseToFinalMs in 0L..1500L)
            // Public upstream fixture: yesterday/星期三 and Monday/today.
            assertTrue("Release real capture lost Chinese", actual.contains("昨天") && actual.contains("星期三"))
            assertTrue("Release real capture lost English", actual.contains("Monday", true) && actual.contains("today", true))
            assertEquals(1, starts.get())
            assertEquals(1, stops.get())
            assertEquals(0, partialOffers.get())
            assertEquals(0, nativeEvents.get())
            assertEquals(0, aborts.get())
            assertEquals(XasrTextLink.State.Finished, text.state.value)
            assertEquals(1 + actual.length * 12, reports.size)
            val reconstructed = decodeWindowsHexReports(reports)
            assertEquals(actual, reconstructed)
            assertEquals(actual, finalPreview.get())
            ui.onNodeWithText(actual, useUnmergedTree = true).assertIsDisplayed()
            Log.i("HoldRuntime", "gesture=hold preview_partials=${partialPreviews.get()} fixture_pcm_bytes=${fixture.size} " +
                "release_to_final_ms=$releaseToFinalMs final_chars=${actual.length} hid_reports=${reports.size} receiver_epoch=0 native_events=0")
        } finally {
            stopGate.countDown()
            ui.runOnIdle { mic.cancel() }
            XasrWarmModel.deselect()
        }
    }

    private fun eventually(timeoutMs: Long, message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition() && SystemClock.elapsedRealtime() < deadline) Thread.sleep(20)
        assertTrue(message, condition())
    }

    private fun readWavAs48k(file: File): ByteArray {
        require(file.isFile && file.length() in 44..4_000_000)
        val b = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        fun four() = ByteArray(4).also { b.get(it) }.toString(Charsets.US_ASCII)
        require(four() == "RIFF")
        b.int
        require(four() == "WAVE")
        var rate = 0
        var valid = false
        while (b.remaining() >= 8) {
            val label = four()
            val size = b.int
            require(size >= 0 && size <= b.remaining())
            val start = b.position()
            when (label) {
                "fmt " -> {
                    require(size >= 16)
                    val type = b.short.toInt()
                    val channels = b.short.toInt()
                    rate = b.int
                    b.int; b.short
                    val bits = b.short.toInt()
                    valid = type == 1 && channels == 1 && bits == 16 && rate in 8000..48000
                }
                "data" -> {
                    require(valid && size % 2 == 0)
                    val source = ShortArray(size / 2) { b.short }
                    val targetRate = 48000
                    val output = ByteBuffer.allocate((source.size.toLong() * targetRate / rate).toInt() * 2)
                        .order(ByteOrder.LITTLE_ENDIAN)
                    for (index in 0 until output.capacity() / 2) {
                        val position = index.toLong() * rate
                        val lo = (position / targetRate).toInt().coerceAtMost(source.lastIndex)
                        val hi = (lo + 1).coerceAtMost(source.lastIndex)
                        val fraction = position % targetRate
                        output.putShort(((source[lo].toLong() * (targetRate - fraction) +
                            source[hi].toLong() * fraction) / targetRate).toShort())
                    }
                    return output.array()
                }
            }
            b.position(start + size + (size and 1))
        }
        error("Missing public PCM data")
    }
}

internal fun decodeWindowsHexReports(reports: List<ByteArray>): String {
        val zero = ByteArray(8)
        val alt = byteArrayOf(4,0,0,0,0,0,0,0)
        assertArrayEquals(zero, reports.first())
        return reports.drop(1).chunked(12).map { group ->
            assertEquals(12, group.size)
            assertArrayEquals(alt, group[0])
            assertArrayEquals(byteArrayOf(4,0,0x57,0,0,0,0,0), group[1])
            assertArrayEquals(alt, group[2])
            var code = 0
            for (i in 3..9 step 2) {
                val r = group[i]
                assertEquals(4, r[0].toInt())
                assertTrue(r.drop(3).all { it == 0.toByte() })
                val usage = r[2].toInt() and 255
                val digit = when (usage) {
                    0x62 -> 0
                    in 0x59..0x61 -> usage - 0x59 + 1
                    in 0x04..0x09 -> usage - 0x04 + 10
                    else -> error("Not a HexNumpad digit")
                }
                code = code * 16 + digit
                assertArrayEquals(alt, group[i + 1])
            }
            assertArrayEquals(zero, group[11])
            code.toChar()
        }.joinToString("")
    }

