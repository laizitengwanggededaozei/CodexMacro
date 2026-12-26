package com.patchself.codexmacro.audio.asr

import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicitly provision actual verified upstream test_wavs/0.wav and model first.
 *  adb shell am instrument -w -e xasrSmoke true -e class
 *  com.patchself.codexmacro.audio.asr.XasrSmokeTest com.patchself.codexmacro.test/androidx.test.runner.AndroidJUnitRunner
 *  The existing hosted emulator runner provisions and verifies the public fixture before opting in.
 */
@RunWith(AndroidJUnit4::class)
class XasrSmokeTest {
    @Test fun decodesUpstreamMixedLanguageWav() {
        assumeTrue("Requires official model + WAV fixture", InstrumentationRegistry.getArguments().getString("xasrSmoke") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val storeRoot = File(context.noBackupFilesDir, "xasr-models")
        val verifyStart = SystemClock.elapsedRealtime()
        val model = requireNotNull(XasrModelStore(storeRoot).verifiedDirectory()) { "Provision a real verified model first" }
        val verifyMs = SystemClock.elapsedRealtime() - verifyStart
        val wav = File(context.noBackupFilesDir, "xasr-smoke.wav")
        val (sourceSamples, sourceRate) = readWav(wav)
        // Exercise the production handset/headset PCM input (48 kHz), not only
        // the model's native 16 kHz feature rate. This is a public test fixture.
        val rate = 48_000
        val samples = if (sourceRate == rate) sourceSamples else ShortArray(
            (sourceSamples.size.toLong() * rate / sourceRate).toInt(),
        ) { index ->
            val position = index.toLong() * sourceRate
            val start = (position / rate).toInt().coerceAtMost(sourceSamples.lastIndex)
            val next = (start + 1).coerceAtMost(sourceSamples.lastIndex)
            val fraction = position % rate
            ((sourceSamples[start].toLong() * (rate - fraction) +
                sourceSamples[next].toLong() * fraction) / rate).toShort()
        }
        val partials = mutableListOf<String>()
        var result: String? = null
        val warmStart = SystemClock.elapsedRealtime()
        XasrRecognizer.prepare(model).use { recognizer ->
            val warmMs = SystemClock.elapsedRealtime() - warmStart
            val decodeStart = SystemClock.elapsedRealtime()
            var fedSamples = 0
            var firstPartialMs = -1L
            var firstPartialSamples = 0
            recognizer.newSession { text, final ->
                if (final) result = text else {
                    partials.add(text)
                    if (text.isNotBlank() && firstPartialMs < 0) {
                        firstPartialMs = SystemClock.elapsedRealtime() - decodeStart
                        firstPartialSamples = fedSamples
                    }
                }
            }.use { stream ->
                var offset = 0
                while (offset < samples.size) {
                    val end = minOf(offset + rate / 10, samples.size)
                    fedSamples = end
                    stream.acceptPcm16(samples.copyOfRange(offset, end), end - offset, rate)
                    offset = end
                }
                stream.finish()
            }
            assertTrue("Real recognizer did not emit streaming partial text", partials.any { it.isNotBlank() })
            val final = requireNotNull(result)
            // Upstream fixture says: 昨天是 Monday, today is 礼拜二, the day after tomorrow 是星期三。
            assertTrue("Chinese recognition missing", final.contains("昨天") && final.contains("星期三"))
            assertTrue("English recognition missing", final.contains("Monday", true) && final.contains("today", true))
            recognizer.newSession { _, _ -> fail("Canceled unused stream must not emit text") }.close()
            // Timing of offline fixture decode, not microphone/desktop/Bluetooth latency.
            Log.i("XasrSmoke", "fixture_verified_ms=$verifyMs model_warm_ms=$warmMs " +
                "first_partial_decode_ms=$firstPartialMs first_partial_input_ms=${firstPartialSamples * 1000L / rate} " +
                "decode_wall_ms=${SystemClock.elapsedRealtime() - decodeStart} fixture_ms=${samples.size * 1000L / rate} " +
                "fixture_source_hz=$sourceRate actual_input_hz=$rate")
        }
    }

    private fun readWav(file: File): Pair<ShortArray, Int> {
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
                    return ShortArray(size / 2) { b.short } to rate
                }
            }
            b.position(start + size + (size and 1))
        }
        error("Missing PCM data")
    }
}
