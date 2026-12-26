package com.patchself.codexmacro.audio.asr

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.patchself.codexmacro.MainActivity
import com.patchself.codexmacro.audio.PhoneMic
import com.patchself.codexmacro.bluetooth.CodexMicroService
import com.patchself.codexmacro.bluetooth.XasrTextLink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Separate test APK, NOT an app feature. Same exact production PhoneMic,
 * X-ASR and BLE service, replacing only PCM reads with a public fixture.
 * Requires an explicitly isolated host editor and an external ARM command.
 * No host focus automation, no auto-Enter, no device pairing/identity changes.
 */
@RunWith(AndroidJUnit4::class)
class PhysicalPcmHidTest {
    private val tag = "PhysicalPcmHid"
    private fun mark(text: String) = Log.i(tag, "$text epochMs=${System.currentTimeMillis()} monoMs=${SystemClock.elapsedRealtime()}")
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    @Test fun exactStableFixtureToRealBondedWindowsKeyboard() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Only an externally guarded physical fixture test may type", args.getString("physicalPcm") == "true")
        val nonce = requireNotNull(args.getString("nonce"))
        require(nonce.matches(Regex("[0-9a-f]{32}"))) { "Use a fresh random 128-bit nonce" }
        val expectedHost = requireNotNull(args.getString("expectedHost")).trim()
        require(expectedHost.isNotEmpty())
        val context = instrumentation.targetContext
        assertEquals("com.patchself.codexmacro",context.packageName)
        val info = context.packageManager.getPackageInfo(context.packageName,0)
        @Suppress("DEPRECATION") assertEquals(9,info.versionCode)
        val publicWav = instrumentation.context.assets.open("public-xasr-fixture.wav").use { it.readBytes() }
        val source = readWavAs48k(publicWav)
        val fixture = source + source // 20.106 seconds, uninterrupted public fixture
        mark("setup fixture_sha256=${sha(publicWav)} pcm_sha256=${sha(fixture)} pcm_bytes=${fixture.size}")
        val serviceRef = AtomicReference<CodexMicroService?>()
        val micRef = AtomicReference<PhoneMic?>()
        val readyForArm = AtomicBoolean(false)
        val armed = AtomicBoolean(false)
        val abort = AtomicBoolean(false)
        val connected = AtomicBoolean(false)
        val connection = object: ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                serviceRef.set((binder as CodexMicroService.LocalBinder).service())
                connected.set(true)
            }
            override fun onServiceDisconnected(name: ComponentName) {
                connected.set(false)
                abort.set(true)
                micRef.get()?.cancel()
            }
        }
        val armAction = "com.patchself.codexmacro.test.PCM_ARM"
        val abortAction = "com.patchself.codexmacro.test.PCM_ABORT"
        val receiver = object: BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                if (intent?.getStringExtra("nonce") != nonce) return
                when(intent.action) {
                    armAction -> if (readyForArm.get() && !abort.get()) armed.compareAndSet(false,true)
                    abortAction -> {
                        abort.set(true)
                        micRef.get()?.cancel()
                        mark("external_abort")
                    }
                }
            }
        }
        val filter = IntentFilter().apply { addAction(armAction);addAction(abortAction) }
        ContextCompat.registerReceiver(context,receiver,filter,ContextCompat.RECEIVER_EXPORTED)
        var bound = false
        var scenario: ActivityScenario<MainActivity>? = null
        try {
            scenario = ActivityScenario.launch(MainActivity::class.java)
            val activeScenario = requireNotNull(scenario)
            activeScenario.onActivity { activity ->
                val intent=Intent(activity,CodexMicroService::class.java).setAction(CodexMicroService.actionStart)
                ContextCompat.startForegroundService(activity,intent)
                bound = context.bindService(Intent(activity,CodexMicroService::class.java),connection,Context.BIND_AUTO_CREATE)
            }
            check(bound) { "Could not bind the real production service" }
            fun checkSafe() {
                check(!abort.get()) { "Aborted by host guard/disconnected" }
                check(activeScenario.state == Lifecycle.State.RESUMED) { "Phone activity lost foreground; abort" }
            }
            fun await(ms: Long, label: String, condition: () -> Boolean) {
                val deadline=SystemClock.elapsedRealtime()+ms
                while (!condition() && SystemClock.elapsedRealtime()<deadline) {
                    checkSafe()
                    Thread.sleep(20)
                }
                checkSafe()
                check(condition()) { label }
            }
            await(15_000,"Production service not bound"){ connected.get() && serviceRef.get()!=null }
            val service = requireNotNull(serviceRef.get())
            check(service.stableGreedyHidEnabled) { "Wrong candidate: streaming opt-in missing" }
            val transport=service.hidTextTransport
            check(transport.supportsStablePrefix && !transport.requiresReceiverLink)
            XasrWarmModel.select(context)
            await(45_000,"Installed pinned recognition model is not ready"){ XasrWarmModel.state.value.phase == XasrWarmModel.Phase.Ready }
            await(60_000,"Previously bonded Windows keyboard did not resume"){ transport.available.value &&
                service.state.value.readiness.keyboardReady &&
                service.state.value.hostName?.equals(expectedHost,ignoreCase=true)==true }
            checkSafe()
            val captured = AtomicInteger()
            val startNs = AtomicLong()
            val finalText = AtomicReference<String?>()
            val acceptedPrefix = AtomicReference("")
            val progressiveOffers = AtomicInteger()
            val acceptedFinal = AtomicBoolean(false)
            // Forward every real method untouched to the production transport.
            // Observe *only* accepted full prefixes after their actual offer().
            // This is the phone publication/admission timeline S(t), NOT a
            // host acknowledgement or re-created preview timeline.
            val observedTransport = object : XasrTransport by transport {
                override fun offer(text: String, final: Boolean): Boolean {
                    val accepted = transport.offer(text,final)
                    if (accepted) {
                        val previous = acceptedPrefix.getAndSet(text)
                        if (!final && text.length>previous.length) progressiveOffers.incrementAndGet()
                        if (final) acceptedFinal.set(true)
                        if (final || text.length>previous.length)
                            mark("accepted_prefix final=$final chars=${text.length} sha256=${sha(text.toByteArray(Charsets.UTF_8))}")
                    }
                    return accepted
                }
            }
            val lastStatus=AtomicReference("")
            val mic=PhoneMic(context,{ status -> lastStatus.set(status);mark("status=$status") }, { bytes,offset,count ->
                val first=captured.getAndAdd(count)
                val origin=SystemClock.elapsedRealtimeNanos()
                startNs.compareAndSet(0L,origin)
                val due=startNs.get()+(first.toLong()+count)*1_000_000_000L/96_000L
                // No burst feed: real-time 48 kHz PCM cadence, absolute clock.
                var remaining=due-SystemClock.elapsedRealtimeNanos()
                check(remaining > -500_000_000L) { "Fixture reader stalled; no catch-up burst" }
                while (remaining>0L) {
                    Thread.sleep((remaining/1_000_000L).coerceAtLeast(1))
                    remaining=due-SystemClock.elapsedRealtimeNanos()
                }
                bytes.fill(0,offset,offset+count)
                if (first<fixture.size)
                    fixture.copyInto(bytes,offset,first,minOf(first+count,fixture.size))
                count
            })
            micRef.set(mic)
            mic.onLocalPreview = { text,final ->
                if(final) {
                    finalText.set(text)
                    mark("recognized chars=${text.length} sha256=${sha(text.toByteArray(Charsets.UTF_8))}")
                }
            }
            readyForArm.set(true)
            mark("READY host_matches=true local_model_ready=true; waiting_for_external_arm")
            await(90_000,"External focus guard did not arm"){ armed.get() }
            readyForArm.set(false)
            check(transport.available.value && service.state.value.hostName?.equals(expectedHost,ignoreCase=true)==true)
            instrumentation.runOnMainSync { check(mic.pressLocal(service,observedTransport)) { "Production capture admission rejected" } }
            mark("press_admitted")
            await(30_000,"Fixture capture did not complete"){ captured.get()>=fixture.size+3840 ||
                lastStatus.get() in setOf("asr_unconfirmed","asr_blocked","error","headset_error") }
            check(captured.get()>=fixture.size) { "Capture interrupted before full public fixture" }
            val elapsedInputMs=(SystemClock.elapsedRealtimeNanos()-startNs.get())/1_000_000
            val expectedInputMs=fixture.size*1000L/96_000L
            check(elapsedInputMs>=expectedInputMs-100L) { "Physical fixture was fed too fast" }
            check(progressiveOffers.get()>=2 && acceptedPrefix.get().isNotEmpty()) { "No progressive stable prefix during capture" }
            check(transport.available.value)
            instrumentation.runOnMainSync {
                mark("RELEASE pcm_bytes=${captured.get()} real_pcm_ms=$elapsedInputMs before_release_chars=${acceptedPrefix.get().length} partial_offers=${progressiveOffers.get()}")
                mic.release()
            }
            await(30_000,"Production HID final drain not terminal"){ transport.state.value in setOf(
                XasrTextLink.State.Finished,XasrTextLink.State.Blocked,XasrTextLink.State.Unconfirmed,XasrTextLink.State.Cancelled) && !mic.isBusy }
            assertEquals(XasrTextLink.State.Finished,transport.state.value)
            val actual=requireNotNull(finalText.get())
            assertTrue(Regex("昨天").findAll(actual).count()>=2 && actual.contains("星期三") &&
                Regex("Monday",RegexOption.IGNORE_CASE).findAll(actual).count()>=2 && actual.contains("today",ignoreCase=true))
            assertTrue(acceptedFinal.get())
            assertEquals(actual,acceptedPrefix.get())
            mark("COMPLETE chars=${actual.length} sha256=${sha(actual.toByteArray(Charsets.UTF_8))} host_text_unverified=true")
        } finally {
            readyForArm.set(false)
            instrumentation.runOnMainSync { micRef.get()?.cancel() }
            context.unregisterReceiver(receiver)
            if(bound) context.unbindService(connection)
            scenario?.close()
        }
    }

    private fun readWavAs48k(bytes: ByteArray): ByteArray {
        require(bytes.size in 44..4_000_000)
        val b=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        fun four()=ByteArray(4).also { b.get(it) }.toString(Charsets.US_ASCII)
        require(four()=="RIFF");b.int;require(four()=="WAVE")
        var rate=0
        var valid=false
        while(b.remaining()>=8) {
            val label=four();val size=b.int
            require(size>=0 && size<=b.remaining())
            val start=b.position()
            when(label) {
                "fmt " -> {
                    require(size>=16)
                    val type=b.short.toInt();val channels=b.short.toInt();rate=b.int
                    b.int;b.short;val bits=b.short.toInt()
                    valid=type==1 && channels==1 && bits==16 && rate in 8000..48000
                }
                "data" -> {
                    require(valid && size%2==0)
                    val source=ShortArray(size/2){b.short}
                    val output=ByteBuffer.allocate((source.size.toLong()*48000/rate).toInt()*2).order(ByteOrder.LITTLE_ENDIAN)
                    for(index in 0 until output.capacity()/2) {
                        val position=index.toLong()*rate
                        val lo=(position/48000).toInt().coerceAtMost(source.lastIndex)
                        val hi=(lo+1).coerceAtMost(source.lastIndex)
                        val fraction=position%48000
                        output.putShort(((source[lo].toLong()*(48000-fraction)+source[hi].toLong()*fraction)/48000).toShort())
                    }
                    return output.array()
                }
            }
            b.position(start+size+(size and 1))
        }
        error("Missing public PCM")
    }
}
