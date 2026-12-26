package com.patchself.codexmacro.audio.asr

import android.content.pm.ApplicationInfo
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.patchself.codexmacro.audio.MicTransport
import com.patchself.codexmacro.audio.PhoneMic
import com.patchself.codexmacro.bluetooth.HidUnicodeText
import com.patchself.codexmacro.bluetooth.XasrTextLink
import com.patchself.codexmacro.protocol.ControllerPhase
import com.patchself.codexmacro.protocol.ControllerReadiness
import com.patchself.codexmacro.protocol.ControllerState
import com.patchself.codexmacro.ui.MicGesture
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Temporary CI-only test. Never part of the application APK.
 *  Executes the actual release PhoneMic / MicGesture / X-ASR classes without a
 *  receiver or physical host. Public WAV replaces only the microphone samples.
 *  The final Unicode reports are collected locally, not sent to a desktop.
 */
@RunWith(AndroidJUnit4::class)
class ReleaseRuntimeDiagnosticTest {
    @Test fun actualNonDebuggableReleaseRunsLocalCaptureRecognitionAndFinalHidEncoding() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertEquals("com.patchself.codexmacro", context.packageName)
        assertEquals(0, context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE)
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        @Suppress("DEPRECATION")
        assertEquals(8, info.versionCode)
        assertEquals("0.3.0-beta.5", info.versionName)
        val fixture = readWavAs48k(File(context.noBackupFilesDir, "xasr-smoke.wav"))
        XasrWarmModel.select(context)
        eventually(30_000, "Actual installed X-ASR model is not ready") {
            XasrWarmModel.state.value.phase == XasrWarmModel.Phase.Ready
        }

        val nativeEvents = AtomicInteger()
        val link = object : MicTransport {
            override val state = MutableStateFlow(ControllerState(
                phase = ControllerPhase.CONNECTED,
                readiness = ControllerReadiness(bluetoothLinked = true, keyboardReady = true)))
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
        val starts = AtomicInteger()
        val stops = AtomicInteger()
        val mic = PhoneMic(context, { states.add(it) }, { bytes, offset, count ->
            Thread.sleep(20)
            val start = capturedBytes.getAndAdd(count)
            bytes.fill(0, offset, offset + count)
            if (start < fixture.size) fixture.copyInto(bytes, offset, start, minOf(start + count, fixture.size))
            count
        })
        val gesture = MicGesture()
        var active = false
        fun stop() { stops.incrementAndGet(); active = false; mic.release() }
        try {
            instrumentation.runOnMainSync {
                gesture.down(active, {
                    starts.incrementAndGet()
                    active = mic.pressLocal(link, text)
                    active
                }, ::stop)
                assertTrue("Release capture did not start without receiver/epoch", active)
                gesture.up(false, ::stop)
                assertTrue("Tap release must keep recording latched", active)
            }
            eventually(35_000, "Release capture did not consume the public fixture") {
                capturedBytes.get() >= fixture.size + 3840 && "recording" in states
            }
            assertTrue("Release must not send speculative text while recording", reports.isEmpty())
            instrumentation.runOnMainSync {
                gesture.down(active, { fail("Second touch must stop, not start"); false }, ::stop)
                gesture.up(true, ::stop)
            }
            eventually(15_000, "Release capture did not finish its local ASR session") {
                "idle" in states && !mic.isBusy
            }
            val actual = requireNotNull(finalText.get()) { "No final speech text was produced" }
            // Public upstream fixture: yesterday/星期三 and Monday/today.
            assertTrue("Release real capture lost Chinese", actual.contains("昨天") && actual.contains("星期三"))
            assertTrue("Release real capture lost English", actual.contains("Monday", true) && actual.contains("today", true))
            assertEquals(1, starts.get())
            assertEquals(1, stops.get())
            assertEquals(0, partialOffers.get())
            assertEquals(0, nativeEvents.get())
            assertEquals(0, aborts.get())
            assertEquals(XasrTextLink.State.Finished, text.state.value)
            assertEquals(actual.length * 2, reports.size)
            assertTrue(reports.all { it.size == 2 })
            assertTrue(reports.filterIndexed { index, _ -> index % 2 == 1 }.all { it.contentEquals(ByteArray(2)) })
            val reconstructed = reports.filterIndexed { index, _ -> index % 2 == 0 }.map {
                ((it[0].toInt() and 255) or ((it[1].toInt() and 255) shl 8)).toChar()
            }.joinToString("")
            assertEquals(actual, reconstructed)
            Log.i("ReleaseRuntime", "release_non_debuggable=true fixture_pcm_bytes=${fixture.size} " +
                "final_chars=${actual.length} hid_reports=${reports.size} receiver_epoch=0 native_events=0")
        } finally {
            instrumentation.runOnMainSync { mic.cancel() }
            XasrWarmModel.deselect()
        }
    }

    @Test fun sameReleaseGestureClassHoldAndCancelNeverDuplicateStop() {
        val gesture = MicGesture()
        var active = false
        var starts = 0
        var stops = 0
        var aborts = 0
        fun start(): Boolean { starts++; active = true; return true }
        fun stop() { stops++; active = false }
        gesture.down(active, ::start, ::stop)
        gesture.up(true, ::stop)
        gesture.up(true, ::stop)
        assertEquals(1, starts)
        assertEquals(1, stops)
        gesture.down(false, ::start, ::stop)
        gesture.cancel { aborts++; active = false }
        gesture.up(true, ::stop)
        assertEquals(2, starts)
        assertEquals(1, stops)
        assertEquals(1, aborts)
        assertFalse(active)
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
