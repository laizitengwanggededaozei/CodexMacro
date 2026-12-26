package com.patchself.codexmacro.audio.asr

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.Closeable
import java.io.File

internal interface LocalRecognitionStream : Closeable {
    fun acceptPcm16(samples: ShortArray, count: Int, sampleRate: Int)
    fun finish()
}

internal interface LocalRecognitionLease : Closeable {
    /** Only the pinned greedy X-ASR lease may commit append-only text. */
    val supportsStableGreedyPrefix: Boolean get() = false
    fun newSession(onText: (String, Boolean) -> Unit): LocalRecognitionStream
}

/** JNI recognizer owner; intentionally no AudioRecord, BLE, clipboard or host actions. */
internal class XasrRecognizer private constructor(private val engine: OnlineRecognizer) : Closeable {
    private var active = false
    private var closed = false

    companion object {
        // The host selects this backend only after checking the model store. Native voice remains default.
        fun prepare(modelDirectory: File): XasrRecognizer {
            fun model(name: String) = File(modelDirectory, name).absolutePath
            val config = OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = model("encoder.int8.onnx"), decoder = model("decoder.onnx"),
                        joiner = model("joiner.int8.onnx"),
                    ),
                    tokens = model("tokens.txt"), modelType = "zipformer2", provider = "cpu",
                    numThreads = 2, debug = false,
                ),
                enableEndpoint = false, decodingMethod = "greedy_search",
            )
            return XasrRecognizer(OnlineRecognizer(config = config))
        }
    }

    /** All calls including close run on one capture/decoder worker. No concurrent recognizers. */
    fun newSession(onText: (text: String, final: Boolean) -> Unit): Session {
        check(!closed && !active)
        val stream = engine.createStream()
        active = true
        return Session(stream, onText)
    }

    inner class Session internal constructor(
        private val stream: OnlineStream,
        private val onText: (String, Boolean) -> Unit,
    ) : LocalRecognitionStream {
        private var done = false
        private var last = ""
        private var inputRate = 0
        override fun acceptPcm16(samples: ShortArray, count: Int, sampleRate: Int) {
            check(!done)
            require(count in 0..samples.size && sampleRate in 8000..48000)
            if (count == 0) return
            if (inputRate == 0) inputRate = sampleRate
            require(sampleRate == inputRate) { "Audio input rate changed during recognition" }
            val floats = FloatArray(count) { samples[it] / 32768f }
            // v2.0.3 FeatureExtractor handles fixed-rate input conversion internally.
            stream.acceptWaveform(floats, sampleRate)
            drain()
            val text = engine.getResult(stream).text
            if (text != last) {
                last = text
                onText(text, false)
            }
        }

        override fun finish() {
            check(!done)
            try {
                if (inputRate != 0) {
                    // Pad the streaming model tail before inputFinished; verify with official test WAV.
                    stream.acceptWaveform(FloatArray((inputRate * .8).toInt()), inputRate)
                    stream.inputFinished()
                    drain()
                    last = engine.getResult(stream).text
                }
                onText(last, true)
            } finally {
                close()
            }
        }

        private fun drain() {
            while (engine.isReady(stream)) engine.decode(stream)
        }

        // Cancel emits no final transcript; a separate host-owned span protocol decides undo.
        override fun close() {
            if (done) return
            done = true
            try { stream.release() } finally { active = false }
        }
    }

    override fun close() {
        if (closed) return
        check(!active) { "Close the active recognition stream first" }
        closed = true
        engine.release()
    }
}

internal enum class VoiceBackend {
    NativeCodex, XasrLocal;
    companion object {
        fun restore(name: String?): VoiceBackend = entries.firstOrNull { it.name == name } ?: NativeCodex
    }
}
