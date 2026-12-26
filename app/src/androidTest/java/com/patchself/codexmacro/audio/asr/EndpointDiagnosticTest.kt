package com.patchself.codexmacro.audio.asr

import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Diagnostic only; public fixture, no audio device, no Bluetooth or actual host input. */
@RunWith(AndroidJUnit4::class)
class EndpointDiagnosticTest {
    private val rate = 48_000
    private data class Result(val text: String, val endpoints: List<Pair<Long,String>>)

    @Test fun samePinned480msModelThreadsAndEndpointComparison() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("xasrSmoke") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val model = requireNotNull(XasrModelStore(File(context.noBackupFilesDir, "xasr-models")).verifiedDirectory())
        val (source, sourceRate) = readWav(File(context.noBackupFilesDir, "xasr-smoke.wav"))
        val samples = ShortArray((source.size.toLong() * rate / sourceRate).toInt()) { index ->
            val position = index.toLong() * sourceRate
            val lo = (position / rate).toInt().coerceAtMost(source.lastIndex)
            val hi = (lo + 1).coerceAtMost(source.lastIndex)
            val fraction = position % rate
            ((source[lo].toLong() * (rate - fraction) + source[hi].toLong() * fraction) / rate).toShort()
        }
        val two = run(model, samples, 2, false)
        val four = run(model, samples, 4, false)
        assertEquals("Thread comparison must have the same final text", two.text, four.text)
        assertTrue(two.text.contains("昨天") && two.text.contains("星期三") && two.text.contains("Monday", true))
        val silence = ShortArray(rate * 5 / 2)
        val repeated = samples + silence + samples
        val unsegmented = run(model, repeated, 2, false)
        val segmented = run(model, repeated, 2, true)
        val first = segmented.endpoints.firstOrNull { it.second.isNotBlank() }
        assertNotNull("No speech endpoint before release", first)
        assertTrue("No completed segment before second utterance", requireNotNull(first).first < (samples.size + silence.size) * 1000L / rate)
        val comparison = editDistance(unsegmented.text, segmented.text)
        Log.i("EndpointDiagnostic", "comparison_chars_unsegmented=${unsegmented.text.length} segmented=${segmented.text.length} edit_distance=$comparison exact=${unsegmented.text == segmented.text} endpoints=${segmented.endpoints.size} earliest_ms=${requireNotNull(first).first}")
        for (word in listOf("昨天", "星期三", "Monday", "today")) {
            assertTrue("Endpoint reset lost known bilingual word", Regex(Regex.escape(word), RegexOption.IGNORE_CASE).findAll(segmented.text).count() >= 2)
        }
    }

    private fun run(model: File, pcm: ShortArray, threads: Int, endpoint: Boolean): Result {
        fun file(name: String) = File(model, name).absolutePath
        val warmStart = SystemClock.elapsedRealtime()
        val engine = OnlineRecognizer(config = OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(encoder = file("encoder.int8.onnx"),
                    decoder = file("decoder.onnx"), joiner = file("joiner.int8.onnx")),
                tokens = file("tokens.txt"), provider = "cpu", modelType = "zipformer2",
                numThreads = threads, debug = false),
            enableEndpoint = endpoint, decodingMethod = "greedy_search",
            // Real silence-only boundary, no forced cut within the 120s capture limit.
            endpointConfig = EndpointConfig(rule1 = EndpointRule(false, 2.4f, 0f),
                rule2 = EndpointRule(true, 1.4f, 0f), rule3 = EndpointRule(false, 0f, 121f))
        ))
        val warmMs = SystemClock.elapsedRealtime() - warmStart
        val stream = engine.createStream()
        val endpoints = mutableListOf<Pair<Long,String>>()
        val all = StringBuilder()
        var firstInput = -1L
        var firstWall = -1L
        var firstCpu = -1L
        var offset = 0
        val start = SystemClock.elapsedRealtime()
        val cpuStart = Process.getElapsedCpuTime()
        fun drain() { while (engine.isReady(stream)) engine.decode(stream) }
        fun accept(samples: ShortArray) = stream.acceptWaveform(FloatArray(samples.size) { samples[it] / 32768f }, rate)
        try {
            while (offset < pcm.size) {
                val end = minOf(offset + rate / 50, pcm.size)
                accept(pcm.copyOfRange(offset, end)); offset = end
                drain()
                val text = engine.getResult(stream).text
                if (firstInput < 0 && text.isNotBlank()) {
                    firstInput = offset * 1000L / rate
                    firstWall = SystemClock.elapsedRealtime() - start
                    firstCpu = Process.getElapsedCpuTime() - cpuStart
                }
                if (endpoint && engine.isEndpoint(stream)) {
                    if (text.isNotBlank()) {
                        val at = offset * 1000L / rate
                        endpoints += at to text
                        all.append(text)
                        Log.i("EndpointDiagnostic", "finalized_endpoint_input_ms=$at chars=${text.length} threads=$threads")
                    }
                    engine.reset(stream)
                }
            }
            // Match the production stream's final tail.
            accept(ShortArray((rate * .8).toInt()))
            stream.inputFinished()
            drain()
            val tail = engine.getResult(stream).text
            all.append(tail)
            val wall = SystemClock.elapsedRealtime() - start
            val cpu = Process.getElapsedCpuTime() - cpuStart
            Log.i("EndpointDiagnostic", "threads=$threads enabled_endpoint=$endpoint fixture_ms=${pcm.size * 1000L / rate} warm_ms=$warmMs first_partial_input_ms=$firstInput first_partial_wall_ms=$firstWall first_partial_process_cpu_ms=$firstCpu decode_wall_ms=$wall decode_process_cpu_ms=$cpu chars=${all.length} endpoint_count=${endpoints.size} tail_chars=${tail.length}")
            assertTrue("No streaming partial from actual model", firstInput > 0)
            return Result(all.toString(), endpoints)
        } finally {
            stream.release()
            engine.release()
        }
    }

    private fun editDistance(a: String, b: String): Int {
        var row = IntArray(b.length + 1) { it }
        for (i in a.indices) {
            val next = IntArray(b.length + 1)
            next[0] = i + 1
            for (j in b.indices) next[j + 1] = minOf(row[j + 1] + 1, next[j] + 1, row[j] + if (a[i] == b[j]) 0 else 1)
            row = next
        }
        return row.last()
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
