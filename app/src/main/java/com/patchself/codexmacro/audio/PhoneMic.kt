package com.patchself.codexmacro.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.patchself.codexmacro.protocol.ControllerState
import com.patchself.codexmacro.audio.asr.LocalRecognitionLease
import com.patchself.codexmacro.audio.asr.StableGreedyPrefix
import com.patchself.codexmacro.audio.asr.VoiceBackend
import com.patchself.codexmacro.audio.asr.XasrTransport
import com.patchself.codexmacro.audio.asr.XasrWarmModel
import com.patchself.codexmacro.bluetooth.XasrTextLink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.flow.StateFlow
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Only the bonded GATT service implements this boundary in the app. */
interface MicTransport {
    val state: StateFlow<ControllerState>
    val micPayloadLimit: Int
    val micEpoch: Int
    var micAckListener: ((ByteArray) -> Unit)?
    var micFailureListener: (() -> Unit)?
    fun enqueueMic(value: ByteArray): Boolean
    fun clearMicQueue()
}

// Only the audio reader uses this monotonic window. Decoder padding is separate.
// Allow the last phoneme to reach AudioRecord even when release slightly precedes speech end.
internal const val LOCAL_TAIL_MS = 600L
internal const val MAX_CAPTURE_MS = 120_000L
internal fun captureTailDeadline(captureLimit: Long, releaseTime: Long) =
    minOf(captureLimit, releaseTime + LOCAL_TAIL_MS)
internal fun captureMayRead(now: Long, captureLimit: Long, held: Boolean, tailDeadline: Long,
    cancelled: Boolean, failed: Boolean) =
    !cancelled && !failed && now < captureLimit && (held || now < tailDeadline)

/** Foreground-only microphone. The existing bonded GATT connection is the only transport. */
class PhoneMic internal constructor(private val context: Context, private val status: (String) -> Unit,
    private val testRead: ((ByteArray, Int, Int) -> Int)?,
) {
    constructor(context: Context, status: (String) -> Unit) : this(context, status, null)
    /** Ephemeral UI-only recognition text, always delivered on the main thread. */
    internal var onLocalPreview: ((String, Boolean) -> Unit)? = null
    private val main = Handler(Looper.getMainLooper())
    private val preferences = context.getSharedPreferences("phone_mic", Context.MODE_PRIVATE)
    var enabled: Boolean
        get() = preferences.getBoolean("enabled", true)
        set(value) { preferences.edit().putBoolean("enabled", value).apply() }

    internal var voiceBackend: VoiceBackend
        get() = VoiceBackend.restore(preferences.getString("voice_backend", null))
        set(value) { preferences.edit().putString("voice_backend", value.name).apply() }

    /** Product migration: legacy disabled/native choices cannot silently select a receiver path. */
    internal fun selectProductVoice() {
        preferences.edit().putBoolean("enabled", true)
            .putString("voice_backend", VoiceBackend.XasrLocal.name).apply()
    }

    private data class Local(val transport: XasrTransport, val lease: LocalRecognitionLease)

    private companion object {
        // Across Activity recreation, one live capture/cleanup owner. A stuck
        // driver must fail closed instead of overlapping a new AudioRecord or
        // overwriting the old session's GATT listeners.
        val captureOwner = AtomicReference<Session?>()
    }

    private class Session(val service: MicTransport, val key: (Int) -> Unit, val limit: Int, val epoch: Int,
        val local: Local? = null) {
        val id = SecureRandom().nextInt()
        val pressTime = SystemClock.elapsedRealtime()
        fun stamp(stage: String) { Log.i("PhoneMic", "ptt=$id stage=$stage elapsedMs=${SystemClock.elapsedRealtime() - pressTime}") }
        val acknowledgements = LinkedBlockingQueue<Int>()
        @Volatile var held = true
        @Volatile var hasPcm = false
        @Volatile var readerClosing = false
        @Volatile var tailDeadline = 0L
        val captureLimit = pressTime + MAX_CAPTURE_MS
        fun reading(now: Long) = captureMayRead(now, captureLimit, held, tailDeadline, cancelled || readerClosing, failed)
        @Volatile var cancelled = false
        @Volatile var failed = false
        @Volatile var failureStatus = "error"
        @Volatile var explicitLocalCancel = false
        @Volatile var recorder: AudioRecord? = null
        private val recorderStopped = AtomicBoolean(false)
        // AudioRecord is stopped only by the background capture/record worker.
        // The UI tap changes the latch and never waits on an audio driver call.
        fun stopRecorder() {
            val capture = recorder ?: return
            if (recorderStopped.compareAndSet(false, true)) runCatching { capture.stop() }
        }
        var down = false // Main thread only
        var sendAfterDraft: (() -> Boolean)? = null // Explicit, session-owned, main thread only.
        var nonblankFinalOffered = false // Main thread only.
        var captureDeadline: Runnable? = null
        var drainDeadline: Runnable? = null
        var cleanupDeadline: Runnable? = null
        val resourcesDone = AtomicBoolean(false)
        private val mainDone = AtomicBoolean(false)
        fun resourcesFinished() { resourcesDone.set(true); releaseIfDone() }
        fun mainFinished() { mainDone.set(true); releaseIfDone() }
        private fun releaseIfDone() {
            if (resourcesDone.get() && mainDone.get()) captureOwner.compareAndSet(this, null)
        }
    }
    private var active: Session? = null
    val isBusy: Boolean get() = active != null || captureOwner.get() != null
    fun press(service: MicTransport, key: (Int) -> Unit): Boolean = pressInternal(service, key, null)

    /** Same capture owner and route as the native mic; there is no second AudioRecord. */
    internal fun pressLocal(service: MicTransport, transport: XasrTransport,
        lease: LocalRecognitionLease? = XasrWarmModel.acquire()): Boolean {
        if (lease == null) { status("asr_setup"); return false }
        return pressInternal(service, {}, Local(transport, lease))
    }

    private fun pressInternal(service: MicTransport, key: (Int) -> Unit, local: Local?): Boolean {
        fun reject(reason: String): Boolean { local?.lease?.close(); status(reason); return false }
        if (active != null) { local?.lease?.close(); return false }
        if (captureOwner.get() != null) return reject("error")
        if (((local == null || local.transport.requiresReceiverLink) && (!service.state.value.readiness.nativeControlReady || service.micEpoch <= 0)) ||
            (local == null && service.micPayloadLimit < MicPackets.MIN_LINK_PAYLOAD) ||
            (local != null && !local.transport.available.value))
            return reject(if (local == null) "pair" else "asr_pair")
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            return reject("permission")
        val s = Session(service, key, service.micPayloadLimit, service.micEpoch, local)
        if (!captureOwner.compareAndSet(null, s)) return reject("error")
        active = s
        s.stamp("press")
        if (local == null) {
            service.micAckListener = { value ->
                if (value.size == 5 && MicPackets.session(value) == s.id) s.acknowledgements.offer(value[0].toInt())
            }
            service.micFailureListener = {
                s.failed = true
                s.cancelled = true
                s.held = false
                releaseNative(s)
            }
        } else if (!local.transport.begin()) {
            local.lease.close()
            s.resourcesFinished()
            finishMain(s, local.transport.beginFailureStatus)
            return false
        }
        status("connecting")
        s.captureDeadline = Runnable {
            if (active === s) {
                if (s.held) release() else {
                    s.failed = true
                    cancel()
                    status(s.failureStatus)
                }
            }
        }
        main.postDelayed(s.captureDeadline!!, MAX_CAPTURE_MS)
        try { Thread({ run(s) }, "ble-microphone").start() }
        catch (_: Exception) {
            s.failed = true
            local?.transport?.abort()
            local?.lease?.close()
            s.resourcesFinished()
            finishMain(s, "error")
            return false
        }
        return true
    }

    /** Explicit Codex press ends the same capture, but never sends until its final draft is drained. */
    internal fun releaseAndSend(send: () -> Boolean): Boolean {
        val s = active ?: return false
        if (s.local == null || !s.held || s.cancelled || s.failed || s.readerClosing) return false
        s.sendAfterDraft = send
        release()
        return true
    }

    fun release() {
        val s = active ?: return
        if (!s.held) {
            // A failed reader may drop the latch before the encoder returns.
            // An explicit Stop must still release a possible host key.
            if (s.drainDeadline == null) {
                s.failed = true
                cancel()
                status(s.failureStatus)
            }
            return
        }
        s.captureDeadline?.let(main::removeCallbacks)
        s.stamp("release")
        // Normal release only, after actual local PCM begins. Publish the monotonic
        // cutoff before releasing the held latch so the reader cannot see a gap.
        if (s.local != null && s.hasPcm && !s.cancelled && !s.failed && !s.readerClosing)
            s.tailDeadline = captureTailDeadline(s.captureLimit, SystemClock.elapsedRealtime())
        s.held = false
        status("draining")
        s.drainDeadline = Runnable {
            if (active === s) {
                s.failed = true
                if (s.local != null) s.failureStatus = "asr_unconfirmed"
                cancel()
                status(s.failureStatus) // A watchdog timeout is not a completed drain.
            }
        }
        main.postDelayed(s.drainDeadline!!, s.local?.let { it.transport.finalizationTimeoutMs + 1_000L } ?: 4_000L)
    }

    fun cancel(removeOwnedText: Boolean = false) {
        val s = active ?: return
        s.captureDeadline?.let(main::removeCallbacks)
        s.cancelled = true
        s.sendAfterDraft = null
        s.held = false
        if (s.local == null) {
            runCatching { s.service.clearMicQueue() }.onFailure { s.failed = true }
            releaseNative(s)
        } else if (removeOwnedText) {
            s.explicitLocalCancel = true
            s.local.transport.cancel()
            status("draining")
            if (s.drainDeadline == null) {
                s.drainDeadline = Runnable {
                    if (active === s) {
                        if (s.local.transport.state.value != XasrTextLink.State.Cancelled) s.local.transport.abort()
                        s.failed = true
                        s.failureStatus = if (s.local.transport.state.value == XasrTextLink.State.Cancelled)
                            "error" else "asr_unconfirmed"
                        // Keep the process-wide resource lease until the actual reader/JNI cleanup returns.
                        finishMain(s, s.failureStatus)
                    }
                }
                main.postDelayed(s.drainDeadline!!, 6500L)
            }
        } else {
            s.explicitLocalCancel = false
            s.local.transport.abort()
        }
    }

    private fun releaseNative(s: Session) {
        if (s.down) {
            s.down = false
            runCatching { s.key(0); s.stamp("native_up_queued") }.onFailure { s.failed = true }
        }
    }

    // UI/GATT ownership can finish even when a cross-thread driver stop/release
    // is stuck. The separate resource latch retains the process-wide lease.
    private fun finishMain(s: Session, result: String, complete: Boolean = false) {
        if (active !== s) return
        s.captureDeadline?.let(main::removeCallbacks)
        s.drainDeadline?.let(main::removeCallbacks)
        s.cleanupDeadline?.let(main::removeCallbacks)
        releaseNative(s)
        if (s.local == null) {
            s.service.micAckListener = null
            s.service.micFailureListener = null
        }
        active = null
        s.mainFinished()
        s.stamp("finished")
        val send = s.sendAfterDraft
        s.sendAfterDraft = null
        val sendWithheld = send != null && !s.cancelled && !s.failed && complete &&
            (!s.nonblankFinalOffered ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ||
                s.local?.transport?.state?.value != XasrTextLink.State.Finished ||
                !runCatching { send() }.getOrDefault(false))
        status(if (sendWithheld) "asr_send_withheld"
            else if (s.failed) s.failureStatus
            else if (s.local != null && result in setOf("asr_unconfirmed", "asr_blocked")) result
            else if (s.cancelled) "idle" else result)
    }

    private fun enqueue(s: Session, packet: ByteArray, allowCancelled: Boolean = false, whileHeld: Boolean = false): Boolean {
        val deadline = SystemClock.elapsedRealtime() + 700L
        do {
            val cancelPacket = allowCancelled && packet.size == MicPackets.HEADER && packet[0].toInt() == MicPackets.CANCEL
            if ((whileHeld && !s.held) || (!allowCancelled && s.cancelled) || (!cancelPacket && !s.service.state.value.readiness.nativeControlReady) ||
                s.service.micEpoch != s.epoch) return false
            val accepted = AtomicBoolean(false)
            val latch = CountDownLatch(1)
            val admission = MicAdmission(deadline, SystemClock::elapsedRealtime)
            val dispatch = Runnable {
                try {
                    if (active === s && (!whileHeld || s.held) && (allowCancelled || !s.cancelled) && s.service.micEpoch == s.epoch) {
                        accepted.set(admission.run { s.service.enqueueMic(packet) })
                    }
                } finally { latch.countDown() }
            }
            main.post(dispatch)
            // Honour the existing total deadline rather than aborting after an arbitrary first 300ms.
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0 || !latch.await(remaining, TimeUnit.MILLISECONDS)) {
                admission.cancel()
                main.removeCallbacks(dispatch)
                return false
            }
            if (accepted.get()) return true
            Thread.sleep(10)
        } while (SystemClock.elapsedRealtime() < deadline)
        return false
    }

    private fun awaitAck(s: Session, expected: Int, timeout: Long, alive: () -> Boolean = { true }): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (!s.cancelled && alive() && SystemClock.elapsedRealtime() < deadline) {
            val result = s.acknowledgements.poll(50, TimeUnit.MILLISECONDS)
            if (result == expected) return true
            if (result == MicPackets.CANCEL) return false
        }
        return false
    }

    private fun localCurrent(local: Local): Boolean = local.transport.available.value &&
        local.transport.state.value in setOf(XasrTextLink.State.Connecting, XasrTextLink.State.Recording, XasrTextLink.State.Finishing)

    private fun awaitLocalTerminal(s: Session, expected: XasrTextLink.State, timeoutMs: Long): Boolean {
        val local = requireNotNull(s.local)
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            val stage = local.transport.state.value
            if (stage == expected) return true
            if (stage in setOf(XasrTextLink.State.Blocked, XasrTextLink.State.Unconfirmed,
                    XasrTextLink.State.Idle, XasrTextLink.State.Finished, XasrTextLink.State.Cancelled))
                return false
            if (!local.transport.available.value || (s.cancelled && expected != XasrTextLink.State.Cancelled)) return false
            Thread.sleep(20)
        }
        return false
    }

    private fun runLocal(s: Session, prebuffer: PcmPrebuffer, permissionGranted: () -> Boolean): Boolean {
        val local = requireNotNull(s.local)
        // A full suffix supersedes an unsent partial. Keep only one pending result
        // and one main-handler dispatch, never block capture/inference on UI scheduling.
        data class LocalUpdate(val preview: String, val offered: String, val final: Boolean)
        val stable = if (local.transport.supportsStablePrefix && local.lease.supportsStableGreedyPrefix) StableGreedyPrefix() else null
        val pending = AtomicReference<LocalUpdate?>(null)
        val posted = AtomicBoolean(false)
        val live = AtomicBoolean(true)
        val failed = AtomicBoolean(false)
        var finalSubmitted = false // Single decoder worker owns ordering.
        var acceptedSamples = 0L // PCM sample count only; never log content.
        var firstPartial = true
        var firstStable = true
        fun current() = live.get() && !s.cancelled && (!local.transport.requiresReceiverLink || s.service.micEpoch == s.epoch) &&
            localCurrent(local) && permissionGranted()
        val dispatch = object : Runnable {
            override fun run() {
                try {
                    val update = pending.getAndSet(null)
                    if (update != null && live.get() && active === s && !s.cancelled) {
                        if (!current()) {
                            failed.set(true)
                            local.transport.abort()
                        } else {
                            // Preview stays observational, even if no stable text is offered.
                            runCatching { onLocalPreview?.invoke(update.preview, update.final) }
                            if (update.final || local.transport.requiresReceiverLink || stable != null) {
                                if (!runCatching { local.transport.offer(update.offered, update.final) }.getOrDefault(false)) {
                                    failed.set(true)
                                    local.transport.abort()
                                } else if (update.final) s.nonblankFinalOffered = update.offered.isNotBlank()
                            }
                        }
                    }
                } finally {
                    posted.set(false)
                    if (live.get() && !failed.get() && pending.get() != null &&
                        posted.compareAndSet(false, true) && !main.post(this)) failed.set(true)
                }
            }
        }
        fun deliver(text: String, final: Boolean) {
            check(current() && !failed.get() && !finalSubmitted) { "Local recognition target unavailable" }
            // Never derive stable text from an arbitrary recognizer. Validate every update,
            // even if the main handler coalesces updates into a later full prefix.
            if (!final && text.isNotBlank() && firstPartial) {
                firstPartial = false
                Log.i("PhoneMic", "ptt=${s.id} stage=first_partial samples=$acceptedSamples elapsedMs=${SystemClock.elapsedRealtime()-s.pressTime}")
            }
            val offered = stable?.accept(text, final) ?: text
            if (stable != null && !final && offered.isNotEmpty() && firstStable) {
                firstStable = false
                Log.i("PhoneMic", "ptt=${s.id} stage=first_stable_prefix samples=$acceptedSamples chars=${offered.length} elapsedMs=${SystemClock.elapsedRealtime()-s.pressTime}")
            }
            finalSubmitted = final
            if (final) Log.i("PhoneMic", "ptt=${s.id} stage=local_final samples=$acceptedSamples chars=${text.length} blank=${text.isBlank()}")
            if (local.transport.requiresReceiverLink)
                check(text.length <= XasrTextLink.MAX_BYTES) { "Local recognition result exceeded limit" }
            pending.set(LocalUpdate(text, offered, final))
            if (posted.compareAndSet(false, true) && !main.post(dispatch)) {
                failed.set(true)
                error("Local recognition result dispatch unavailable")
            }
        }
        try {
            local.lease.newSession(::deliver).use { decoder ->
                while (current() && !failed.get()) {
                    prebuffer.throwFailure()
                    val pcm = prebuffer.poll()
                    if (pcm != null) {
                        val samples = ShortArray(pcm.size / 2)
                        ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
                        acceptedSamples += samples.size
                        decoder.acceptPcm16(samples, samples.size, 48000)
                    } else if (prebuffer.drained) break
                }
                prebuffer.throwFailure()
                if (!current() || failed.get()) return false
                decoder.finish()
            }
            // Historical receiver completion uses FINISHED receipts; direct HID completion is only transport acknowledgement.
            // A stalled main handler can never cause a late write after teardown.
            return awaitLocalTerminal(s, XasrTextLink.State.Finished, local.transport.finalizationTimeoutMs)
        } finally {
            live.set(false)
            pending.set(null)
            main.removeCallbacks(dispatch)
        }
    }

    private fun run(s: Session) {
        var recorder: AudioRecord? = null
        var headset: HeadsetRouteLease? = null
        var codec: MediaCodec? = null
        var complete = false
        var started = false
        var result = "idle"
        var reader: Thread? = null
        val prebuffer = PcmPrebuffer()
        fun stopReader(): Boolean {
            s.readerClosing = true
            s.tailDeadline = 0L
            s.held = false
            val worker = reader
            if (worker == null) return true
            runCatching { worker.join(1000) }
            if (!worker.isAlive) return true
            // A malfunctioning provider must not keep accepting PCM or allow
            // another session to open while its old reader is stuck.
            s.failed = true
            s.cancelled = true
            prebuffer.finish()
            // Do not wait on AudioRecord.stop here; native key release and
            // cancellation must happen before possibly blocked driver cleanup.
            return false
        }
        try {
            val router = AndroidHeadsetRouting(context)
            headset = try {
                openHeadsetRoute(router, { s.held && !s.cancelled })
            } catch (e: SecurityException) {
                throw HeadsetRouteException("Headset audio routing not permitted")
            }
            val input = headset?.input
            val source = if (input == null) MediaRecorder.AudioSource.VOICE_RECOGNITION else MediaRecorder.AudioSource.VOICE_COMMUNICATION
            val minimum = AudioRecord.getMinBufferSize(48000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            check(minimum > 0) { "Unsupported input buffer size: $minimum" }
            val capture = AudioRecord(source, 48000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, 7680))
            recorder = capture
            check(capture.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord initialization failed" }
            if (input != null) {
                val preferred = router.preferredInput(input)
                    ?: throw HeadsetRouteException("Selected headset input disappeared")
                if (!capture.setPreferredDevice(preferred)) throw HeadsetRouteException("Recorder rejected headset input")
            }
            if (!s.held || s.cancelled) return
            capture.startRecording()
            s.recorder = capture
            s.stamp("capture_start")
            if (capture.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                if (input != null) throw HeadsetRouteException("Headset recorder did not start")
                error("AudioRecord start failed")
            }
            if (!s.held || s.cancelled) return
            if (input != null) {
                // Never mix a handset sample into a selected headset route.
                awaitHeadsetInput(input, { capture.routedDevice?.let(::headsetEndpoint) }, { s.held && !s.cancelled })
                if (!s.held || s.cancelled) return
                // Samples acquired before route verification may come from a wrong source.
                // Drop only this unresolved buffer, before downstream startup waits.
                val discard = ByteArray(maxOf(minimum, 7680))
                var drained = false
                for (attempt in 0 until 8) {
                    if (!s.held || s.cancelled) return
                    if (!isExpectedHeadsetInput(input, capture.routedDevice?.let(::headsetEndpoint)))
                        throw HeadsetRouteException("Headset input changed before capture")
                    val n = capture.read(discard, 0, discard.size, AudioRecord.READ_NON_BLOCKING)
                    if (!s.held || s.cancelled) return
                    if (n < 0) throw HeadsetRouteException("Headset buffer could not be cleared")
                    if (n == 0) { drained = true; break }
                }
                if (!drained) throw HeadsetRouteException("Headset input buffer did not settle")
            }
            fun checkInput(): Boolean {
                if (input == null || isExpectedHeadsetInput(input, capture.routedDevice?.let(::headsetEndpoint))) return true
                if (!s.cancelled && (s.held || s.tailDeadline != 0L)) throw HeadsetRouteException("Headset input changed while recording")
                return false
            }
            fun permissionGranted() = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            fun linkCurrent() = (if(s.local != null && !s.local.transport.requiresReceiverLink) true
                else s.service.state.value.readiness.nativeControlReady && s.service.micEpoch == s.epoch) &&
                (s.local == null || localCurrent(s.local))
            fun canCapture() = s.reading(SystemClock.elapsedRealtime()) && linkCurrent()
            // Pull PCM continuously from the first verified sample. AudioRecord's
            // small hardware buffer cannot retain speech during a slow START ACK.
            reader = Thread({
                var first = true
                try {
                    while (canCapture()) {
                        if (!permissionGranted()) { prebuffer.fail(SecurityException("Microphone permission revoked")); break }
                        val frame = ByteArray(1920)
                        var count = 0
                        val frameDeadline = SystemClock.elapsedRealtime() + 1000
                        while (count < frame.size && canCapture()) {
                            if (!permissionGranted()) throw SecurityException("Microphone permission revoked")
                            if (!checkInput()) break
                            val n = testRead?.invoke(frame, count, frame.size - count)
                                ?: capture.read(frame, count, frame.size - count, AudioRecord.READ_NON_BLOCKING)
                            if (s.cancelled || s.readerClosing || !linkCurrent()) break
                            if (!permissionGranted()) throw SecurityException("Microphone permission revoked")
                            if (!checkInput()) break
                            if (n < 0) { if (canCapture() || (s.local != null && s.tailDeadline != 0L)) error("Microphone read failed"); break }
                            if (n == 0) {
                                if (SystemClock.elapsedRealtime() >= frameDeadline) error("Microphone read timed out")
                                Thread.sleep(5); continue
                            }
                            if (first) { first = false; s.hasPcm = true; s.stamp("first_pcm") }
                            count += n
                        }
                        if (s.cancelled || s.readerClosing || !linkCurrent()) break
                        if (!permissionGranted()) throw SecurityException("Microphone permission revoked")
                        if (count > 0) {
                            if (count < frame.size) frame.fill(0, count)
                            if (!prebuffer.offer(frame)) break
                        }
                    }
                } catch (e: Exception) {
                    if (canCapture() || (s.local != null && s.tailDeadline != 0L && !s.cancelled && !s.readerClosing && linkCurrent())) {
                        if (e is HeadsetRouteException) s.failureStatus = "headset_error"
                        prebuffer.fail(e)
                    }
                } finally {
                    if (prebuffer.failed) {
                        s.failed = true
                        s.cancelled = true
                        s.held = false
                        // An encoder/provider may also be blocked. Release the
                        // native key and invalidate queued audio now, on owner.
                        main.post {
                            if (active === s) {
                                cancel()
                                status(s.failureStatus)
                            }
                        }
                    }
                    prebuffer.finish()
                    s.stopRecorder()
                }
            }, "ble-microphone-reader").apply { start() }

            if (s.local != null) {
                // Start inference on the already warm model immediately. Direct HID ignores partials;
                // historical receiver transport coalesces them. The common PCM reader never
                // waits for PC readiness or opens another recorder.
                main.post { if (active === s && s.held && !s.cancelled)
                    status(if (input == null) "recording" else "headset_recording") }
                complete = runLocal(s, prebuffer, permissionGranted = ::permissionGranted)
                if (!complete && !s.cancelled) result = if (s.local.transport.state.value == XasrTextLink.State.Blocked)
                    "asr_blocked" else "asr_unconfirmed"
                return
            }

            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
            val encoder = codec!!
            encoder.configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48000, 1).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, 16000)
                setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1920)
            }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            prebuffer.throwFailure()
            if (!s.held || s.cancelled) return
            started = true
            val queued = enqueue(s, MicPackets.packet(MicPackets.START, s.id, s.epoch), whileHeld = true)
            prebuffer.throwFailure()
            if (!s.held || s.cancelled) return
            check(queued) { "START queue unavailable" }
            s.stamp("start_queued")
            val ack = awaitAck(s, MicPackets.START, 1800) { s.held && !prebuffer.failed }
            prebuffer.throwFailure()
            if (!s.held || s.cancelled) return
            check(ack) { "Receiver not ready" }
            s.stamp("start_ack")
            val latch = CountDownLatch(1)
            val dispatched = AtomicBoolean(false)
            val pressDeadline = SystemClock.elapsedRealtime() + 800L
            val pressAdmission = MicKeyAdmission(pressDeadline, SystemClock::elapsedRealtime)
            fun canPress() = active === s && s.held && !s.cancelled &&
                s.service.state.value.readiness.nativeControlReady && s.service.micEpoch == s.epoch && !prebuffer.failed && permissionGranted()
            val pressDispatch = Runnable {
                try {
                    dispatched.set(pressAdmission.run(
                        verify = {
                            canPress() && (input == null || (s.recorder === capture &&
                                runCatching { isExpectedHeadsetInput(input, capture.routedDevice?.let(::headsetEndpoint)) }.getOrDefault(false)))
                        },
                        down = {
                            if (!canPress()) false
                            else {
                                // If delivery throws after a possible down, cleanup still releases it.
                                s.down = true
                                s.key(1)
                                s.stamp("native_down_queued")
                                true
                            }
                        },
                    ))
                } catch (e: Exception) {
                    s.failed = true
                    Log.w("PhoneMic", "Key down dispatch failed: " + e.javaClass.simpleName)
                } finally { latch.countDown() }
            }
            main.post(pressDispatch)
            val remaining = pressDeadline - SystemClock.elapsedRealtime()
            val completedDispatch = try {
                remaining > 0 && latch.await(remaining, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) { false }
            if (!completedDispatch) {
                pressAdmission.cancel()
                main.removeCallbacks(pressDispatch)
                if (s.held && !s.cancelled) {
                    s.failed = true
                    s.cancelled = true
                    s.held = false
                    error("Key down dispatch timed out")
                }
                return
            }
            prebuffer.throwFailure()
            if (!dispatched.get() && (!s.held || s.cancelled)) return
            if (!dispatched.get()) {
                if (input != null) throw HeadsetRouteException("Headset input changed before dictation")
                error("Key down dispatch unavailable")
            }
            main.post { if (active === s && s.held && !s.cancelled) status(if (input == null) "recording" else "headset_recording") }
            var sequence = 0
            val pending = mutableListOf<ByteArray>()
            var pendingSize = MicPackets.HEADER
            fun flush() {
                if (pending.isEmpty()) return
                check(enqueue(s, MicPackets.packet(MicPackets.DATA, s.id, sequence, pending))) { "BLE audio backpressure timeout" }
                if (sequence == 0) s.stamp("first_data_queued")
                sequence++
                pending.clear()
                pendingSize = MicPackets.HEADER
            }
            fun append(frame: ByteArray) {
                check(frame.size + MicPackets.HEADER + 2 <= s.limit) { "Opus frame exceeds link capacity" }
                if (pendingSize + frame.size + 2 > s.limit) flush()
                pending.add(frame)
                pendingSize += frame.size + 2
                if (pending.size == 4) flush()
            }
            val info = MediaCodec.BufferInfo()
            var eosSeen = false
            fun drain(waitUs: Long): Boolean {
                while (!s.cancelled) {
                    val index = encoder.dequeueOutputBuffer(info, waitUs)
                    if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return false
                    if (index < 0) continue
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val output = requireNotNull(encoder.getOutputBuffer(index))
                            output.position(info.offset)
                            output.limit(info.offset + info.size)
                            append(ByteArray(info.size).also { output.get(it) })
                        }
                    } finally { encoder.releaseOutputBuffer(index, false) }
                    if (eos) { eosSeen = true; return true }
                }
                return false
            }
            var pts = 0L
            fun submit(pcm: ByteArray?, flags: Int) {
                val count = pcm?.size ?: 0
                val deadline = SystemClock.elapsedRealtime() + 900
                while (!s.cancelled && SystemClock.elapsedRealtime() < deadline) {
                    val index = encoder.dequeueInputBuffer(10000)
                    if (index >= 0) {
                        requireNotNull(encoder.getInputBuffer(index)).apply { clear(); if (count > 0) put(requireNotNull(pcm), 0, count) }
                        encoder.queueInputBuffer(index, 0, count, pts, flags)
                        if (count > 0) pts += 20_000L
                        drain(0)
                        return
                    }
                    drain(0)
                }
                error("Opus encoder input unavailable")
            }
            // Once START and native down have been admitted, send oldest verified
            // frames first and keep the producer reading during any transport stall.
            while (!s.cancelled && s.service.state.value.readiness.nativeControlReady && s.service.micEpoch == s.epoch) {
                prebuffer.throwFailure()
                check(permissionGranted()) { "Microphone permission revoked" }
                val frame = prebuffer.poll()
                if (frame != null) submit(frame, 0)
                else if (prebuffer.drained) break
            }
            prebuffer.throwFailure()
            check(stopReader()) { "Microphone reader did not terminate" }
            if (!s.cancelled && s.service.state.value.readiness.nativeControlReady && s.service.micEpoch == s.epoch) {
                check(permissionGranted()) { "Microphone permission revoked" }
                submit(null, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                val deadline = SystemClock.elapsedRealtime() + 1000
                while (!eosSeen && SystemClock.elapsedRealtime() < deadline && !s.cancelled) drain(10000)
                check(eosSeen) { "Opus encoder did not finish" }
                flush()
                check(enqueue(s, MicPackets.packet(MicPackets.END, s.id, sequence))) { "END queue unavailable" }
                check(awaitAck(s, MicPackets.END, 3000)) { "Receiver did not drain" }
                s.stamp("end_ack")
                complete = true
            }
        } catch (_: HeadsetRouteStopped) {
            // User released/cancelled before the communication input was ready.
        } catch (e: HeadsetRouteException) {
            if (!s.cancelled || s.failed) {
                result = "headset_error"
                Log.w("PhoneMic", "Headset routing failed: ${e.message}")
            }
        } catch (e: Exception) {
            if (!s.cancelled || s.failed) {
                result = when {
                    s.local == null -> "error"
                    s.local.transport.state.value == XasrTextLink.State.Blocked -> "asr_blocked"
                    else -> "asr_unconfirmed"
                }
                Log.w("PhoneMic", "Microphone failed: " + e.javaClass.simpleName)
            }
        } finally {
            val readerStopped = stopReader()
            prebuffer.finish()
            prebuffer.discard()
            // Always release host dictation before a stuck Android provider can
            // block resource cleanup. CANCEL remains the existing protocol.
            if (s.local != null) {
                // Explicit cancel is honored only by a matching receiver receipt.
                // Ordinary lifecycle failures preserve any already-applied text.
                if (!complete && !s.explicitLocalCancel) main.post { if (active === s) s.local.transport.abort() }
                if (s.explicitLocalCancel && !awaitLocalTerminal(s, XasrTextLink.State.Cancelled, 5500))
                    result = "asr_unconfirmed"
                s.local.lease.close()
            }
            val cleared = CountDownLatch(1)
            main.post {
                try {
                    if (active === s) {
                        if (s.local == null) {
                            if (!complete) runCatching { s.service.clearMicQueue() }.onFailure { s.failed = true }
                            releaseNative(s)
                        }
                    }
                } finally { cleared.countDown() }
            }
            if (started && !complete) {
                runCatching {
                    cleared.await(300, TimeUnit.MILLISECONDS)
                    enqueue(s, MicPackets.packet(MicPackets.CANCEL, s.id), allowCancelled = true)
                }
            }
            main.post {
                if (active === s) {
                    if (!readerStopped) finishMain(s, "error")
                    else {
                        // A provider can also hang in release/route teardown
                        // after read has finished. Give UI a truthful failure;
                        // no next capture until real teardown actually finishes.
                        s.cleanupDeadline = Runnable {
                            if (active === s && !s.resourcesDone.get()) {
                                s.failed = true
                                finishMain(s, "error")
                            }
                        }
                        main.postDelayed(s.cleanupDeadline!!, 1500)
                    }
                }
            }
            // Only this worker owns release. Stopping from here can unblock a
            // faulty read; never release AudioRecord concurrently with the reader.
            // If either driver or reader never returns, the lease stays held.
            s.stopRecorder()
            reader?.join()
            s.recorder = null
            val released = runCatching { recorder?.release() }.isSuccess
            val routeClosed = runCatching { headset?.close() }.isSuccess
            runCatching { codec?.stop() }; runCatching { codec?.release() }
            if (released && routeClosed) s.resourcesFinished() else s.failed = true
            main.post { finishMain(s, result, complete) }
        }
    }
}
