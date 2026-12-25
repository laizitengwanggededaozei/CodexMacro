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
import kotlinx.coroutines.flow.StateFlow
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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

/** Foreground-only microphone. The existing bonded GATT connection is the only transport. */
class PhoneMic internal constructor(private val context: Context, private val status: (String) -> Unit,
    private val testRead: ((ByteArray, Int, Int) -> Int)?,
) {
    constructor(context: Context, status: (String) -> Unit) : this(context, status, null)
    private val main = Handler(Looper.getMainLooper())
    private val preferences = context.getSharedPreferences("phone_mic", Context.MODE_PRIVATE)
    var enabled: Boolean
        get() = preferences.getBoolean("enabled", true)
        set(value) { preferences.edit().putBoolean("enabled", value).apply() }

    private class Session(val service: MicTransport, val key: (Int) -> Unit, val limit: Int, val epoch: Int) {
        val id = SecureRandom().nextInt()
        val pressTime = SystemClock.elapsedRealtime()
        fun stamp(stage: String) { Log.i("PhoneMic", "ptt=$id stage=$stage elapsedMs=${SystemClock.elapsedRealtime() - pressTime}") }
        val acknowledgements = LinkedBlockingQueue<Int>()
        @Volatile var held = true
        @Volatile var cancelled = false
        @Volatile var failed = false
        @Volatile var recorder: AudioRecord? = null
        private val recorderStopped = AtomicBoolean(false)
        // AudioRecord is stopped only by the background capture/record worker.
        // The UI tap changes the latch and never waits on an audio driver call.
        fun stopRecorder() {
            val capture = recorder ?: return
            if (recorderStopped.compareAndSet(false, true)) runCatching { capture.stop() }
        }
        var down = false // Main thread only
    }
    private var active: Session? = null
    @Volatile private var blockedReader: Thread? = null
    val isBusy: Boolean get() = active != null || blockedReader?.isAlive == true
    fun press(service: MicTransport, key: (Int) -> Unit): Boolean {
        if (active != null) return false
        if (blockedReader?.isAlive == true) { status("error"); return false }
        blockedReader = null
        if (!service.state.value.readiness.nativeControlReady || service.micPayloadLimit < MicPackets.MIN_LINK_PAYLOAD || service.micEpoch <= 0) { status("pair"); return false }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            status("permission"); return false
        }
        val s = Session(service, key, service.micPayloadLimit, service.micEpoch)
        active = s
        s.stamp("press")
        service.micAckListener = { value ->
            if (value.size == 5 && MicPackets.session(value) == s.id) s.acknowledgements.offer(value[0].toInt())
        }
        service.micFailureListener = {
            s.failed = true
            s.cancelled = true
            s.held = false
            if (s.down) { s.key(0); s.down = false }
        }
        status("connecting")
        Thread({ run(s) }, "ble-microphone").start()
        return true
    }

    fun release() {
        val s = active ?: return
        s.stamp("release")
        s.held = false
        status("draining")
        main.postDelayed({ if (active === s) cancel() }, 4000)
    }

    fun cancel() {
        val s = active ?: return
        s.held = false
        s.cancelled = true
        s.service.clearMicQueue()
        if (s.down) { s.key(0); s.down = false }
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
            s.held = false
            val worker = reader
            if (worker == null) {
                s.stopRecorder()
                return true
            }
            runCatching { worker.join(1000) }
            if (!worker.isAlive) return true
            // A malfunctioning provider must not keep accepting PCM or allow
            // another session to open while its old reader is stuck.
            s.failed = true
            s.cancelled = true
            prebuffer.finish()
            s.stopRecorder()
            runCatching { worker.join(200) }
            return !worker.isAlive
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
                if (s.held && !s.cancelled) throw HeadsetRouteException("Headset input changed while recording")
                return false
            }
            fun permissionGranted() = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            fun canCapture() = s.held && !s.cancelled &&
                s.service.state.value.readiness.nativeControlReady && s.service.micEpoch == s.epoch
            // Pull PCM continuously from the first verified sample. AudioRecord's
            // small hardware buffer cannot retain speech during a slow START ACK.
            reader = Thread({
                var first = true
                val limit = SystemClock.elapsedRealtime() + 120_000
                try {
                    while (canCapture() && SystemClock.elapsedRealtime() < limit) {
                        if (!permissionGranted()) { prebuffer.fail(SecurityException("Microphone permission revoked")); break }
                        val frame = ByteArray(1920)
                        var count = 0
                        val frameDeadline = SystemClock.elapsedRealtime() + 1000
                        while (count < frame.size && canCapture() && SystemClock.elapsedRealtime() < limit) {
                            if (!checkInput()) break
                            val n = testRead?.invoke(frame, count, frame.size - count)
                                ?: capture.read(frame, count, frame.size - count, AudioRecord.READ_NON_BLOCKING)
                            if (!checkInput()) break
                            if (n < 0) { if (canCapture()) error("Microphone read failed"); break }
                            if (n == 0) {
                                if (SystemClock.elapsedRealtime() >= frameDeadline) error("Microphone read timed out")
                                Thread.sleep(5); continue
                            }
                            if (first) { first = false; s.stamp("first_pcm") }
                            count += n
                        }
                        if (s.cancelled || !s.service.state.value.readiness.nativeControlReady || s.service.micEpoch != s.epoch) break
                        if (count > 0) {
                            if (count < frame.size) frame.fill(0, count)
                            if (!prebuffer.offer(frame)) break
                        }
                    }
                } catch (e: Exception) {
                    if (canCapture()) prebuffer.fail(e)
                } finally {
                    if (prebuffer.failed) s.held = false
                    prebuffer.finish()
                    s.stopRecorder()
                }
            }, "ble-microphone-reader").apply { start() }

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
            // Windows may still be draining Opus; Android no longer needs the communication route.
            runCatching { headset?.close() }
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
            if (!s.cancelled || s.failed) { result = "error"; Log.w("PhoneMic", "BLE audio failed: ${e.javaClass.simpleName}: ${e.message}") }
        } finally {
            stopReader()
            prebuffer.finish()
            prebuffer.discard()
            s.recorder = null
            runCatching { recorder?.release() }
            reader?.let { worker ->
                if (worker.isAlive) {
                    runCatching { worker.join(200) }
                    if (worker.isAlive) blockedReader = worker
                }
            }
            runCatching { headset?.close() }
            runCatching { codec?.stop() }; runCatching { codec?.release() }
            if (started && !complete) {
                val cleared = CountDownLatch(1)
                main.post { if (active === s) s.service.clearMicQueue(); cleared.countDown() }
                runCatching {
                    cleared.await(300, TimeUnit.MILLISECONDS)
                    enqueue(s, MicPackets.packet(MicPackets.CANCEL, s.id), allowCancelled = true)
                }
            }
            main.post {
                if (active === s) {
                    if (s.down) { s.key(0); s.stamp("native_up_queued") }
                    s.down = false
                    s.service.micAckListener = null
                    s.service.micFailureListener = null
                    active = null
                    s.stamp("finished")
                    status(if (s.failed) "error" else if (s.cancelled) "idle" else result)
                }
            }
        }
    }
}
