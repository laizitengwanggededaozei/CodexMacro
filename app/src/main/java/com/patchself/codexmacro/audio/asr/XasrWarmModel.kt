package com.patchself.codexmacro.audio.asr

import android.content.Context
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Process-wide recognizer cache. Preparing or downloading never opens a microphone. */
internal object XasrWarmModel {
    enum class Phase { Idle, Checking, DownloadRequired, Downloading, Warming, Ready, Error }
    data class Snapshot(val phase: Phase, val downloaded: Long = 0, val total: Long = 0) {
        val percent: Int? get() = if (total > 0) ((downloaded * 100 / total).coerceIn(0, 100)).toInt() else null
    }
    private val mutex = Any()
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "xasr-model") }
    private val _state = MutableStateFlow(Snapshot(Phase.Idle))
    val state = _state.asStateFlow()
    private var generation = 0L
    private var selected = false
    private var loading = false
    private var engine: XasrRecognizer? = null
    private var leased = false
    private var requestedContext: Context? = null
    private var allowDownload = false

    private fun storage(context: Context) = File(context.noBackupFilesDir, "xasr-models")

    fun select(context: Context, download: Boolean = false) = synchronized(mutex) {
        selected = true
        requestedContext = context.applicationContext
        allowDownload = allowDownload || download
        when {
            engine != null && !leased -> _state.value = Snapshot(Phase.Ready)
            engine != null -> _state.value = Snapshot(Phase.Warming)
            loading -> Unit
            else -> load()
        }
    }

    /** Permission to download is per explicit selection; mere warm-up never starts a download. */
    fun deselect() = synchronized(mutex) {
        selected = false
        generation++
        allowDownload = false
        requestedContext = null
        _state.value = Snapshot(Phase.Idle)
        if (!leased) {
            val old = engine
            engine = null
            if (old != null) worker.execute { runCatching { old.close() } }
        }
    }

    private fun load() {
        val context = requestedContext ?: return
        val token = ++generation
        loading = true
        _state.value = Snapshot(Phase.Checking)
        fun current() = synchronized(mutex) { selected && generation == token }
        fun report(snapshot: Snapshot) = synchronized(mutex) {
            if (selected && generation == token) _state.value = snapshot
        }
        worker.execute {
            var prepared: XasrRecognizer? = null
            try {
                val store = XasrModelStore(storage(context))
                var path = store.verifiedDirectory()
                if (!current()) return@execute
                if (path == null) {
                    val permitted = synchronized(mutex) {
                        if (!selected || generation != token) false
                        else allowDownload.also { allowDownload = false }
                    }
                    if (!permitted) {
                        report(Snapshot(Phase.DownloadRequired))
                        return@execute
                    }
                    report(Snapshot(Phase.Downloading))
                    path = store.install({ !current() }) { bytes, total ->
                        report(Snapshot(Phase.Downloading, bytes, total))
                    }
                }
                if (!current()) return@execute
                report(Snapshot(Phase.Warming))
                prepared = XasrRecognizer.prepare(path)
                synchronized(mutex) {
                    if (selected && generation == token) {
                        engine = prepared
                        prepared = null
                        _state.value = Snapshot(Phase.Ready)
                    }
                }
            } catch (_: Exception) {
                report(Snapshot(Phase.Error))
            } catch (_: LinkageError) {
                report(Snapshot(Phase.Error))
            } finally {
                prepared?.let { runCatching { it.close() } }
                synchronized(mutex) {
                    loading = false
                    // New selection or explicit download while this stale work was finishing.
                    if (selected && engine == null && (generation != token ||
                            _state.value.phase == Phase.DownloadRequired && allowDownload)) load()
                }
            }
        }
    }

    /** Transfers exclusive recognizer use to the existing capture/decoder worker. */
    fun acquire(): Lease? = synchronized(mutex) {
        val ready = engine ?: return null
        if (!selected || leased || _state.value.phase != Phase.Ready) return null
        leased = true
        Lease(ready) {
            synchronized(mutex) {
                leased = false
                if (selected) {
                    _state.value = Snapshot(Phase.Ready)
                } else {
                    engine = null
                    worker.execute { runCatching { ready.close() } }
                }
            }
        }
    }

    class Lease(private val recognizer: XasrRecognizer, private val release: () -> Unit) : LocalRecognitionLease {
        override val supportsStableGreedyPrefix = true
        override fun newSession(onText: (String, Boolean) -> Unit): LocalRecognitionStream = recognizer.newSession(onText)
        private val closed = AtomicBoolean(false)
        override fun close() { if (closed.compareAndSet(false, true)) release() }
    }
}
