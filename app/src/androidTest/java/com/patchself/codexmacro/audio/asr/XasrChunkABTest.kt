package com.patchself.codexmacro.audio.asr

import android.util.Log
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Staging-only experiment: identical public waveform, pinned Android JNI, and exact production decoding loop with test-only blank penalty. */
@RunWith(AndroidJUnit4::class)
class XasrChunkABTest {
    data class Partial(val audioMs: Long, val wallMs: Long, val value: String)
    @Test fun compareSamePcm() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("xasrAB") == "true")
        val root = InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir
        val fixtures = listOf(
            "xasr-smoke.wav" to "昨天是 Monday， today is 礼拜二， the day after tomorrow 是星期三",
            "xasr-ab-second.wav" to "这是第一种，第二种叫呃与 always，always 什么意思啊",
            "synthetic-silence" to "",
            "synthetic-low-noise" to ""
        )
        val penalties = listOf(0f, 0.25f, 0.5f)
        for ((index, pair) in fixtures.withIndex()) {
            val pcm = when (pair.first) {
                "synthetic-silence" -> ByteArray(48000 * 2 * 3)
                "synthetic-low-noise" -> {
                    val random = kotlin.random.Random(31)
                    ByteBuffer.allocate(48000 * 2 * 3).order(ByteOrder.LITTLE_ENDIAN).apply {
                        repeat(48000 * 3) { putShort(random.nextInt(-64,65).toShort()) }
                    }.array()
                }
                else -> readWavAs48k(File(root, pair.first))
            }
            assertTrue(pcm.size > 0)
            for (penalty in if (index % 2 == 0) penalties else penalties.reversed()) {
                val modelDir = File(root, "xasr-models/sherpa-onnx-x-asr-480ms-streaming-zipformer-transducer-zh-en-punct-int8-2026-06-05")
                val initialized = SystemClock.elapsedRealtime()
                val recognizer = prepare(modelDir, penalty)
                try {
                    val initMs = SystemClock.elapsedRealtime() - initialized
                    val callbacks = mutableListOf<Partial>()
                    var final = ""
                    var audioMs = 0L
                    var computeNs = 0L
                    val wallStart = SystemClock.elapsedRealtime()
                    val stream = recognizer.createStream()
                    var last = ""
                    fun drain() { while (recognizer.isReady(stream)) recognizer.decode(stream) }
                    try {
                        for (offset in pcm.indices step 1920) {
                            val frame = ByteArray(1920)
                            pcm.copyInto(frame, 0, offset, minOf(offset+1920, pcm.size))
                            val samples = ShortArray(960)
                            ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
                            audioMs = offset / 96L + 20
                            val delay = wallStart + audioMs - SystemClock.elapsedRealtime()
                            if(delay > 0) Thread.sleep(delay)
                            val computeStart = System.nanoTime()
                            stream.acceptWaveform(FloatArray(samples.size) { samples[it] / 32768f }, 48000)
                            drain()
                            val result = recognizer.getResult(stream).text
                            if (result != last) {
                                last = result
                                if (result.isNotBlank()) callbacks.add(Partial(audioMs, SystemClock.elapsedRealtime()-wallStart, result))
                            }
                            computeNs += System.nanoTime()-computeStart
                        }
                        val finishStart = System.nanoTime()
                        stream.acceptWaveform(FloatArray((48000 * .8).toInt()), 48000)
                        stream.inputFinished()
                        drain()
                        final = recognizer.getResult(stream).text
                        computeNs += System.nanoTime()-finishStart
                    } finally { stream.release() }
                    if (pair.second.isNotEmpty() && penalty == 0f) {
                        assertTrue("no baseline partial", callbacks.isNotEmpty())
                        assertTrue("no baseline final", final.isNotBlank())
                    }
                    val gaps = callbacks.zipWithNext().map { (a,b) -> b.wallMs-a.wallMs }.sorted()
                    val leaps = callbacks.zipWithNext().map { (a,b) -> (b.value.length-a.value.length).coerceAtLeast(0) }
                    val revisions = callbacks.zipWithNext().count { (a,b) -> !b.value.startsWith(a.value) }
                    val nonFinalPrefix = callbacks.count{ !final.startsWith(it.value) }
                    // Retrospective replay of exactly those real callbacks through the production
                    // append-only gate; a model whose prefix changes is NOT suitable to commit.
                    val prefix = StableGreedyPrefix()
                    var committed = ""
                    var stableOffers = 0
                    val compactReports = mutableListOf<ByteArray>()
                    val stableExact = if (final.isBlank()) callbacks.isEmpty() else runCatching {
                        for (partial in callbacks.map { it.value to false } + (final to true)) {
                            val offered = prefix.accept(partial.first, partial.second)
                            check(offered.startsWith(committed))
                            val suffix = offered.substring(committed.length)
                            if (suffix.isNotEmpty()) {
                                compactReports += requireNotNull(com.patchself.codexmacro.bluetooth.HidUnicodeText.suffixPackets(suffix, compactReports.isEmpty(), compact = true))
                                stableOffers++
                            }
                            committed = offered
                        }
                        check(committed == final)
                        check(compactReports.map { it.toList() } ==
                            requireNotNull(com.patchself.codexmacro.bluetooth.HidUnicodeText.suffixPackets(final, true, compact = true)).map { it.toList() })
                        check(decodeWindowsHexReports(requireNotNull(com.patchself.codexmacro.bluetooth.HidUnicodeText.packets(final))) == final)
                    }.isSuccess
                    val normRef = normalize(pair.second)
                    val normFinal = normalize(final)
                    val edits = distance(normRef,normFinal)
                    Log.i("XasrAB", "fixture=${pair.first} blank_penalty=$penalty wav_ms=$audioMs init_ms=$initMs " +
                        "first_audio_ms=${callbacks.firstOrNull()?.audioMs ?: -1} first_wall_ms=${callbacks.firstOrNull()?.wallMs ?: -1} " +
                        "partials=${callbacks.size} gap_median_ms=${gaps.getOrNull(gaps.size/2) ?: -1} gap_max_ms=${gaps.lastOrNull() ?: -1} " +
                        "max_char_leap=${leaps.maxOrNull() ?: -1} revision_count=$revisions nonfinal_prefix_count=$nonFinalPrefix " +
                        "stable_exact=$stableExact stable_offers=$stableOffers reference_edits=$edits reference_chars=${normRef.length} compute_ms=${computeNs/1000000} rtf=${computeNs/1000000.0/audioMs} " +
                        "finish_wall_ms=${SystemClock.elapsedRealtime()-wallStart-audioMs} negative_control=${pair.second.isEmpty()} " +
                        "first_is_reference_prefix=${callbacks.firstOrNull()?.value?.let{ normalize(pair.second).startsWith(normalize(it)) } ?: false}")
                    Log.i("XasrAB","fixture=${pair.first} blank_penalty=$penalty public_final=$final")
                    Log.i("XasrAB","fixture=${pair.first} blank_penalty=$penalty callback_audio_ms=${callbacks.map{it.audioMs}.joinToString(",")}")
                } finally { recognizer.release() }
            }
        }
    }
    private fun prepare(directory: File, penalty: Float): OnlineRecognizer {
        fun model(name: String) = File(directory, name).absolutePath
        return OnlineRecognizer(config = OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(encoder = model("encoder.int8.onnx"), decoder = model("decoder.onnx"), joiner = model("joiner.int8.onnx")),
                tokens = model("tokens.txt"), modelType = "zipformer2", provider = "cpu", numThreads = 2, debug = false),
            enableEndpoint = false, decodingMethod = "greedy_search", blankPenalty = penalty))
    }
    private fun normalize(s: String)=s.lowercase().filter{it.isLetterOrDigit()}
    private fun distance(a:String,b:String):Int {
        var prev = IntArray(b.length+1){it}
        for(i in a.indices){
            val row=IntArray(b.length+1)
            row[0]=i+1
            for(j in b.indices) row[j+1] = minOf(prev[j+1]+1,row[j]+1,prev[j]+if(a[i]==b[j]) 0 else 1)
            prev=row
        }
        return prev.last()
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
