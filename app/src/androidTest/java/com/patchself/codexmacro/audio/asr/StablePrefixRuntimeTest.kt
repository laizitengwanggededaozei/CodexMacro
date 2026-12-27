package com.patchself.codexmacro.audio.asr

import android.os.SystemClock
import android.util.Log
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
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
class StablePrefixRuntimeTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun heldContinuousSpeechAppendsPinnedStablePrefixBeforeRelease() {
        org.junit.Assume.assumeTrue("Requires the verified X-ASR fixture", InstrumentationRegistry.getArguments().getString("xasrSmoke") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertEquals("com.patchself.codexmacro", context.packageName)
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        @Suppress("DEPRECATION")
        assertEquals(10, info.versionCode)
        assertEquals("0.3.0-beta.6", info.versionName)
        val source = readWavAs48k(File(context.noBackupFilesDir, "xasr-smoke.wav"))
        val fixture = source + source // continuous stream; no endpoint reset or artificial pause
        XasrWarmModel.select(context)
        eventually(30_000, "Actual installed X-ASR model is not ready") {
            XasrWarmModel.state.value.phase == XasrWarmModel.Phase.Ready
        }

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
        val aborts = AtomicInteger()
        val partialOffers = AtomicInteger()
        val acceptedPrefix = AtomicReference("")
        val text = object : XasrTransport {
            override val requiresReceiverLink = false
            override val supportsStablePrefix = true
            override val finalizationTimeoutMs = HidUnicodeText.finalizationTimeoutMs
            override val available = MutableStateFlow(true)
            override val state = MutableStateFlow(XasrTextLink.State.Idle)
            override fun begin(): Boolean { state.value = XasrTextLink.State.Recording; return true }
            override fun offer(text: String, final: Boolean): Boolean {
                val previous = acceptedPrefix.get()
                if (!text.startsWith(previous)) return false
                val suffix = text.substring(previous.length)
                if (suffix.isNotEmpty()) {
                    val encoded = HidUnicodeText.suffixPackets(suffix, reports.isEmpty(), compact = true) ?: return false
                    reports.addAll(encoded)
                    acceptedPrefix.set(text)
                    if (!final) partialOffers.incrementAndGet()
                }
                if (final) {
                    finalText.set(text)
                    state.value = XasrTextLink.State.Finishing
                    state.value = XasrTextLink.State.Finished
                }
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
            Thread.sleep(20)
            val start = capturedBytes.getAndAdd(count)
            bytes.fill(0, offset, offset + count)
            if (start < fixture.size) fixture.copyInto(bytes, offset, start, minOf(start + count, fixture.size))
            count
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
        fun stop() { stops.incrementAndGet(); active.value = false; mic.release() }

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

            // Wait for capture of the entire real public waveform; during this
            // interval Hold remains physically down while the ancestor changes
            // from idle to connecting to recording and the UI recomposes.
            ui.waitUntil(35_000) {
                (capturedBytes.get() >= fixture.size + 3840 && "recording" in states) ||
                    MicTouch.Cancel in touchEvents || phase.value == MicPhase.Error
            }
            assertFalse("Pointer cancelled during recording transition: $touchEvents, $states", MicTouch.Cancel in touchEvents)
            assertTrue("Release capture did not consume fixture: $states", capturedBytes.get() >= fixture.size)
            assertTrue("No verified stable prefix before release", reports.isNotEmpty())
            val (beforeRelease,beforeReports) = ui.runOnIdle { acceptedPrefix.get() to reports.size }
            assertTrue("Continuous speech did not commit meaningful text while held", beforeRelease.length > 30)
            ui.runOnIdle {
                assertEquals("Recording unexpectedly stopped before intended release", 0, stops.get())
                assertTrue(active.value)
            }
            assertTrue("No actual streaming preview while physically held", partialPreviews.get() > 0)
            val shown = ui.runOnIdle { preview.value }
            assertTrue(shown.isNotBlank())
            // The production preview is a bounded viewport; do not require its changing
            // full 100+ character transcript to be a single visible text node.
            // The actual full callback and final decoded HID text remain exact below.
            ui.onNodeWithTag("speech-preview", useUnmergedTree = true).assertIsDisplayed()
            assertTrue(shown.startsWith(beforeRelease) || beforeRelease.startsWith(shown))
            key.performTouchInput { advanceEventTime(1000); up() }

            ui.waitUntil(15_000) { "idle" in states || phase.value == MicPhase.Error || MicTouch.Cancel in touchEvents }
            assertFalse("Pointer cancelled before completion: $touchEvents, $states", MicTouch.Cancel in touchEvents)
            assertEquals("Actual gesture callbacks", listOf(MicTouch.Down, MicTouch.Up), touchEvents.toList())
            assertEquals("Actual capture lifecycle", listOf("connecting", "recording", "draining", "idle"), states.toList())
            val actual = requireNotNull(finalText.get()) { "No final speech text was produced" }
            // Public upstream fixture: yesterday/星期三 and Monday/today.
            assertTrue("Release real capture lost Chinese", actual.contains("昨天") && actual.contains("星期三"))
            assertTrue("Release real capture lost English", actual.contains("Monday", true) && actual.contains("today", true))
            assertEquals(1, starts.get())
            assertEquals(1, stops.get())
            assertTrue(partialOffers.get() > 1)
            assertTrue(actual.startsWith(beforeRelease))
            assertEquals(requireNotNull(HidUnicodeText.suffixPackets(beforeRelease,true,compact=true)).size, beforeReports)
            // There must be no duplicated prefix or repeated initial neutral.
            assertTrue(Regex("昨天").findAll(actual).count() >= 2)
            assertEquals(0, nativeEvents.get())
            assertEquals(0, aborts.get())
            assertEquals(XasrTextLink.State.Finished, text.state.value)
            assertEquals(requireNotNull(HidUnicodeText.suffixPackets(actual,true,compact=true)).map { it.toList() }, reports.map { it.toList() })
            val reconstructed = decodeCompactWindowsHexReports(reports)
            assertEquals(actual, reconstructed)
            assertEquals(actual, finalPreview.get())
            ui.onNodeWithTag("speech-preview", useUnmergedTree = true).assertIsDisplayed()
            Log.i("StablePrefixRuntime", "before_release_chars=${beforeRelease.length} tail_chars=${actual.length - beforeRelease.length} partial_offers=${partialOffers.get()} gesture=hold preview_partials=${partialPreviews.get()} fixture_pcm_bytes=${fixture.size} " +
                "final_chars=${actual.length} hid_reports=${reports.size} receiver_epoch=0 native_events=0")
        } finally {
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


/** Independent decoder for compact reports: each nonzero distinct usage is a
 * make transition, repeats require an intervening release; each Unicode key
 * sequence must end with the digit released before Alt is released. */
private fun decodeCompactWindowsHexReports(reports: List<ByteArray>): String {
    val zero = ByteArray(8)
    val alt = byteArrayOf(4,0,0,0,0,0,0,0)
    assertArrayEquals(zero,reports.first())
    val chars = StringBuilder()
    val group = mutableListOf<ByteArray>()
    for (report in reports.drop(1)) {
        if (!report.contentEquals(zero)) { group.add(report); continue }
        assertTrue(group.size in 7..10)
        assertArrayEquals(alt,group.first())
        assertArrayEquals(alt,group.last())
        val makes = mutableListOf<Int>()
        var previous = 0
        for (r in group) {
            assertEquals(8,r.size); assertEquals(4,r[0].toInt())
            assertEquals(0,r[1].toInt()); assertTrue(r.drop(3).all { it == 0.toByte() })
            val usage = r[2].toInt() and 255
            if (usage != 0 && usage != previous) makes.add(usage)
            previous = usage
        }
        assertEquals(5,makes.size)
        assertEquals(0x57,makes.first())
        var code = 0
        for (usage in makes.drop(1)) {
            val digit = when (usage) {
                0x62 -> 0
                in 0x59..0x61 -> usage - 0x59 + 1
                in 0x04..0x09 -> usage - 0x04 + 10
                else -> error("Unexpected HexNumpad usage")
            }
            code = code * 16 + digit
        }
        chars.append(code.toChar())
        group.clear()
    }
    assertTrue(group.isEmpty())
    return chars.toString()
}
