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
class PhoneMic(private val context: Context, private val status: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val preferences = context.getSharedPreferences("phone_mic", Context.MODE_PRIVATE)
    var enabled: Boolean
        get() = preferences.getBoolean("enabled", true)
        set(value) { preferences.edit().putBoolean("enabled", value).apply() }

    private class Session(val service: MicTransport, val key: (Int) -> Unit, val limit: Int, val epoch: Int) {
        val id = SecureRandom().nextInt()
        val acknowledgements = LinkedBlockingQueue<Int>()
        @Volatile var held = true
        @Volatile var cancelled = false
        @Volatile var failed = false
        @Volatile var recorder: AudioRecord? = null
        var down = false // Main thread only
    }
    private var active: Session? = null
    fun press(service: MicTransport, key: (Int) -> Unit) {
        if (active != null) return
        if (!service.state.value.readiness.nativeControlReady || service.micPayloadLimit < MicPackets.MIN_LINK_PAYLOAD || service.micEpoch <= 0) { status("pair"); return }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            status("permission"); return
        }
        val s = Session(service, key, service.micPayloadLimit, service.micEpoch)
        active = s
        service.micAckListener = { value ->
            if (value.size == 5 && MicPackets.session(value) == s.id) s.acknowledgements.offer(value[0].toInt())
        }
        service.micFailureListener = {
            s.failed = true
            s.cancelled = true
            s.held = false
            runCatching { s.recorder?.stop() }
            if (s.down) { s.key(0); s.down = false }
        }
        status("connecting")
        Thread({ run(s) }, "ble-microphone").start()
    }

    fun release() {
        val s = active ?: return
        s.held = false
        if (s.down) status("draining")
        runCatching { s.recorder?.stop() }
        main.postDelayed({ if (active === s) cancel() }, 4000)
    }

    fun cancel() {
        val s = active ?: return
        s.held = false
        s.cancelled = true
        runCatching { s.recorder?.stop() }
        s.service.clearMicQueue()
        if (s.down) { s.key(0); s.down = false }
    }

    private fun enqueue(s: Session, packet: ByteArray, allowCancelled: Boolean = false): Boolean {
        val deadline = SystemClock.elapsedRealtime() + 700L
        do {
            val cancelPacket = allowCancelled && packet.size == MicPackets.HEADER && packet[0].toInt() == MicPackets.CANCEL
            if ((!allowCancelled && s.cancelled) || (!cancelPacket && !s.service.state.value.readiness.nativeControlReady) ||
                s.service.micEpoch != s.epoch) return false
            val accepted = AtomicBoolean(false)
            val latch = CountDownLatch(1)
            val admission = MicAdmission(deadline, SystemClock::elapsedRealtime)
            val dispatch = Runnable {
                try {
                    if (active === s && (allowCancelled || !s.cancelled) && s.service.micEpoch == s.epoch) {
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

    private fun awaitAck(s: Session, expected: Int, timeout: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (!s.cancelled && SystemClock.elapsedRealtime() < deadline) {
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
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
            val encoder = codec!!
            encoder.configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48000, 1).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, 16000)
                setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1920)
            }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            if (!s.held || s.cancelled) return
            // Once START is attempted, cancel its id even if admission times out as the callback runs.
            // A receiver that never accepted START ignores this session's CANCEL.
            started = true
            check(enqueue(s, MicPackets.packet(MicPackets.START, s.id, s.epoch))) { "START queue unavailable" }
            check(awaitAck(s, MicPackets.START, 1800)) { "Receiver not ready" }
            if (!s.held || s.cancelled) return
            if (input != null) {
                // A preferred device is not proof of the active route. Verify while recording
                // before opening the host's dictation input or transmitting any audio.
                capture.startRecording()
                s.recorder = capture
                if (capture.recordingState != AudioRecord.RECORDSTATE_RECORDING)
                    throw HeadsetRouteException("Headset recorder did not start")
                awaitHeadsetInput(input, { capture.routedDevice?.let(::headsetEndpoint) }, { s.held && !s.cancelled })
                if (!s.held || s.cancelled) return
                // Discard audio buffered while the route was still being negotiated.
                val discard = ByteArray(maxOf(minimum, 7680))
                var drained = false
                for (attempt in 0 until 8) {
                    if (!s.held || s.cancelled) return
                    val before = capture.routedDevice?.let(::headsetEndpoint)
                    if (!isExpectedHeadsetInput(input, before))
                        throw HeadsetRouteException("Headset input changed before capture")
                    val n = capture.read(discard, 0, discard.size, AudioRecord.READ_NON_BLOCKING)
                    if (!s.held || s.cancelled) return
                    if (n < 0) throw HeadsetRouteException("Headset buffer could not be cleared")
                    if (n == 0) { drained = true; break }
                }
                if (!drained) throw HeadsetRouteException("Headset input buffer did not settle")
            }
            val latch = CountDownLatch(1)
            val dispatched = AtomicBoolean(false)
            val pressDeadline = SystemClock.elapsedRealtime() + 800L
            val pressAdmission = MicKeyAdmission(pressDeadline, SystemClock::elapsedRealtime)
            fun canPress() = active === s && s.held && !s.cancelled &&
                s.service.state.value.readiness.nativeControlReady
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
            if (!s.held || s.cancelled) return
            if (!dispatched.get()) {
                if (input != null) throw HeadsetRouteException("Headset input changed before dictation")
                error("Key down dispatch unavailable")
            }
            if (input == null) {
                capture.startRecording(); s.recorder = capture
                check(capture.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "AudioRecord start failed" }
            }
            main.post { if (active === s && s.held && !s.cancelled) status(if (input == null) "recording" else "headset_recording") }
            var sequence = 0
            val pending = mutableListOf<ByteArray>()
            var pendingSize = MicPackets.HEADER
            fun flush() {
                if (pending.isEmpty()) return
                check(enqueue(s, MicPackets.packet(MicPackets.DATA, s.id, sequence, pending))) { "BLE audio backpressure timeout" }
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
            val pcm = ByteArray(1920)
            var pts = 0L
            fun submit(count: Int, flags: Int) {
                val deadline = SystemClock.elapsedRealtime() + 900
                while (!s.cancelled && SystemClock.elapsedRealtime() < deadline) {
                    val index = encoder.dequeueInputBuffer(10000)
                    if (index >= 0) {
                        requireNotNull(encoder.getInputBuffer(index)).apply { clear(); if (count > 0) put(pcm, 0, count) }
                        encoder.queueInputBuffer(index, 0, count, pts, flags)
                        if (count > 0) pts += 20_000L
                        drain(0)
                        return
                    }
                    drain(0)
                }
                error("Opus encoder input unavailable")
            }
            fun checkInput(): Boolean {
                if (input == null || isExpectedHeadsetInput(input, capture.routedDevice?.let(::headsetEndpoint))) return true
                if (s.held && !s.cancelled) throw HeadsetRouteException("Headset input changed while recording")
                // If Stop raced a read, don't forward the unresolved final headset sample.
                return false
            }
            val limit = SystemClock.elapsedRealtime() + 120_000
            while (s.held && !s.cancelled && s.service.state.value.readiness.nativeControlReady && SystemClock.elapsedRealtime() < limit) {
                var count = 0
                while (count < pcm.size && s.held && !s.cancelled) {
                    if (!checkInput()) break
                    val n = capture.read(pcm, count, pcm.size - count)
                    if (!checkInput()) break
                    if (n <= 0) { if (!s.held || s.cancelled) break else error("Microphone read failed") }
                    count += n
                }
                if (s.cancelled) break
                if (count > 0) {
                    if (count < pcm.size) pcm.fill(0, count)
                    submit(pcm.size, 0)
                }
            }
            runCatching { capture.stop() }
            // Windows may still be draining Opus; Android no longer needs the communication route.
            runCatching { headset?.close() }
            if (!s.cancelled && s.service.state.value.readiness.nativeControlReady) {
                submit(0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                val deadline = SystemClock.elapsedRealtime() + 1000
                while (!eosSeen && SystemClock.elapsedRealtime() < deadline && !s.cancelled) drain(10000)
                check(eosSeen) { "Opus encoder did not finish" }
                flush()
                check(enqueue(s, MicPackets.packet(MicPackets.END, s.id, sequence))) { "END queue unavailable" }
                check(awaitAck(s, MicPackets.END, 3000)) { "Receiver did not drain" }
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
            s.recorder = null
            runCatching { recorder?.release() }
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
                    if (s.down) s.key(0)
                    s.down = false
                    s.service.micAckListener = null
                    s.service.micFailureListener = null
                    active = null
                    status(if (s.failed) "error" else if (s.cancelled) "idle" else result)
                }
            }
        }
    }
}
