package com.patchself.codexmacro.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/** A pairing code is transferred out-of-band from the local receiver. No network discovery or cloud. */
data class MicPairing(val host: String, val fingerprint: String, val token: String) {
    companion object {
        fun parse(code: String): MicPairing {
            val parts = code.trim().split('|')
            require(parts.size == 4 && parts[0] == "CM2")
            require(parts[1].length in 1..253 && parts[1].matches(Regex("[A-Za-z0-9.-]+")))
            require(parts[2].matches(Regex("[0-9a-fA-F]{64}")) && parts[3].matches(Regex("[0-9a-fA-F]{64}")))
            return MicPairing(parts[1], parts[2].lowercase(), parts[3].lowercase())
        }
    }
}
class PhoneMic(private val context: Context, private val status: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val preferences = context.getSharedPreferences("phone_mic", Context.MODE_PRIVATE)
    private val pairFile = java.io.File(context.noBackupFilesDir, "phone-mic-pairing")
    var enabled: Boolean
        get() = preferences.getBoolean("enabled", true)
        set(value) { preferences.edit().putBoolean("enabled", value).apply() }
    fun pairing(): MicPairing? = runCatching { MicPairing.parse(pairFile.readText()) }.getOrNull()
    fun configure(code: String) {
        MicPairing.parse(code)
        pairFile.writeText(code.trim())
        enabled = true
    }
    private class Session(val key: (Int) -> Unit, val connected: () -> Boolean) {
        @Volatile var held = true
        @Volatile var cancelled = false
        @Volatile var socket: Socket? = null
        @Volatile var recorder: AudioRecord? = null
        var down = false // main thread only
    }
    private var active: Session? = null // main thread only
    fun press(key: (Int) -> Unit, connected: () -> Boolean) {
        if (active != null) return
        val pair = pairing()
        if (pair == null) { status("pair"); return }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            status("permission"); return
        }
        val session = Session(key, connected)
        active = session
        status("connecting")
        Thread({ run(session, pair) }, "phone-mic").start()
    }
    fun release() {
        val s = active ?: return
        s.held = false
        runCatching { s.recorder?.stop() }
        // Normally the worker drains the last frame; a blocked socket must not keep a session alive.
        main.postDelayed({ if (active == s) cancel() }, 3500)
    }
    fun cancel() {
        val s = active ?: return
        s.held = false
        s.cancelled = true
        runCatching { s.socket?.close() }
        runCatching { s.recorder?.stop() }
        if (s.down) { s.key(0); s.down = false }
    }
    fun pair(receiver: AudioReceiver, nonce: String) {
        Socket().use { raw ->
            raw.connect(InetSocketAddress(receiver.host, 58328), 2500)
            raw.soTimeout = 45_000
            pinnedSocket(raw, receiver.host, receiver.fingerprint).use { ssl ->
                val out = DataOutputStream(ssl.outputStream)
                val input = DataInputStream(ssl.inputStream)
                out.write("CM2 PAIR!\n".toByteArray(Charsets.US_ASCII))
                out.write(nonce.toByteArray(Charsets.US_ASCII))
                out.flush()
                check(input.readUnsignedByte() == 3) { "Pairing denied" }
                val secret = ByteArray(64)
                input.readFully(secret)
                configure("CM2|${receiver.host}|${receiver.fingerprint}|${String(secret, Charsets.US_ASCII)}")
            }
        }
    }

    private fun pinnedSocket(raw: Socket, host: String, fingerprint: String): SSLSocket {
        val trust = object : X509TrustManager {
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
                    throw java.security.cert.CertificateException("Not a client trust store")
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                    if (chain.isEmpty()) throw java.security.cert.CertificateException("No server certificate")
                    val digest = MessageDigest.getInstance("SHA-256").digest(chain[0].encoded)
                        .joinToString("") { "%02x".format(it.toInt() and 255) }
                    if (digest != fingerprint) throw java.security.cert.CertificateException("Pairing fingerprint mismatch")
                    chain[0].checkValidity()
                }
            }
            val sslContext = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
            val ssl = sslContext.socketFactory.createSocket(raw, host, 58328, true) as SSLSocket
            ssl.enabledProtocols = ssl.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
            ssl.startHandshake()
            return ssl
    }

    private fun run(s: Session, pair: MicPairing) {
        var recorder: AudioRecord? = null
        var result = "idle"
        try {
            var target = pair
            var raw = Socket()
            s.socket = raw
            if (s.cancelled || !s.held) return
            try {
                raw.connect(InetSocketAddress(target.host, 58328), 1200)
            } catch (_: java.io.IOException) {
                raw.close()
                if (s.cancelled || !s.held) return
                val match = ReceiverDiscovery.scan().firstOrNull { it.fingerprint == pair.fingerprint }
                    ?: error("Paired receiver not found")
                if (s.cancelled || !s.held) return
                target = pair.copy(host = match.host)
                raw = Socket()
                s.socket = raw
                raw.connect(InetSocketAddress(target.host, 58328), 2000)
            }
            raw.soTimeout = 3000
            raw.tcpNoDelay = true
            val ssl = pinnedSocket(raw, target.host, target.fingerprint)
            if (target.host != pair.host) configure("CM2|${target.host}|${target.fingerprint}|${target.token}")
            s.socket = ssl
            val output = DataOutputStream(ssl.outputStream)
            val input = DataInputStream(ssl.inputStream)
            output.write("CM2 AUDIO\n".toByteArray(Charsets.US_ASCII))
            output.write(pair.token.toByteArray(Charsets.US_ASCII))
            output.flush()
            check(input.readUnsignedByte() == 1) { "Receiver not ready" }
            if (!s.held || s.cancelled) return
            val minimum = AudioRecord.getMinBufferSize(48000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            check(minimum > 0)
            recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 48000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, 3840))
            check(recorder.state == AudioRecord.STATE_INITIALIZED)
            // Start native Codex PTT only once the authenticated receiver can play audio.
            val latch = CountDownLatch(1)
            main.post {
                if (active == s && s.held && !s.cancelled && s.connected()) {
                    s.key(1)
                    s.down = true
                    status("connecting")
                } else s.cancelled = true
                latch.countDown()
            }
            if (!latch.await(1, TimeUnit.SECONDS)) { s.cancelled = true; error("UI not ready") }
            if (s.cancelled || !s.held) return
            recorder.startRecording()
            s.recorder = recorder
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            if (s.cancelled || !s.held) return
            main.post { if (active == s && s.held && !s.cancelled) status("recording") }
            val data = ByteArray(1920) // 20 ms, 48 kHz, mono PCM16 little endian
            val start = android.os.SystemClock.elapsedRealtime()
            while (s.held && !s.cancelled && s.connected() && android.os.SystemClock.elapsedRealtime() - start < 120_000L) {
                val n = recorder.read(data, 0, data.size)
                if (n <= 0) { if (!s.held || s.cancelled) break else error("Audio read failed") }
                if (s.cancelled) break
                output.writeInt(n)
                output.write(data, 0, n)
                output.flush()
            }
            runCatching { recorder?.stop() }
            if (!s.cancelled && s.connected()) {
                output.writeInt(0)
                output.flush()
                check(input.readUnsignedByte() == 2) { "Audio drain failed" }
            }
        } catch (_: Exception) {
            if (!s.cancelled) result = "error"
        } finally {
            s.recorder = null
            runCatching { recorder?.release() }
            runCatching { s.socket?.close() }
            main.post {
                if (active == s) {
                    if (s.down) s.key(0)
                    s.down = false
                    active = null
                    status(if (s.cancelled) "idle" else result)
                }
            }
        }
    }
}
