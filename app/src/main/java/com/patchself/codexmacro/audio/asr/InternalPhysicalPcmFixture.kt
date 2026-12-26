package com.patchself.codexmacro.audio.asr

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.patchself.codexmacro.audio.PhoneMic
import com.patchself.codexmacro.bluetooth.CodexMicroService
import com.patchself.codexmacro.bluetooth.XasrTextLink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * INTERNAL candidate only. Dialog explicitly starts one public WAV fixture via
 * the real capture/recognizer/BLE pipeline. AudioRecord lifecycle is exercised,
 * but its read is replaced by fixed PCM, so this is not acoustic microphone or
 * touch-gesture validation. No network, background trigger or automatic Send.
 */
internal class InternalPhysicalPcmFixture(
    private val context: Context,
    private val service: CodexMicroService,
    private val expectedHost: String,
    private val foregroundGuard: () -> Boolean,
    private val presentation: (String, Boolean) -> Unit,
) {
    private val main=Handler(Looper.getMainLooper())
    private val transport=service.hidTextTransport
    private var mic: PhoneMic?=null
    private var running=false
    private var started=false
    private var released=false
    private var startMs=0L
    private var lastLock=""
    private val readBytes=AtomicInteger()
    private val firstSampleNs=AtomicLong()
    private val lastStatus=AtomicReference("")
    private var fixture=ByteArray(0)
    private var finalText:String?=null
    private var acceptedPrefix=""
    private var acceptedFinal=false
    private var progressiveOffers=0
    private fun digest(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    private fun mark(text:String)=Log.i("PhysicalPcmHid","$text epochMs=${System.currentTimeMillis()} monoMs=${SystemClock.elapsedRealtime()}")
    private fun hostReady()=transport.available.value && service.state.value.readiness.keyboardReady &&
        service.state.value.hostName?.equals(expectedHost,ignoreCase=true)==true

    fun start() {
        check(Looper.myLooper()==main.looper)
        if(started)return
        started=true
        if(!foregroundGuard() || !hostReady() || !service.stableGreedyHidEnabled ||
            !transport.supportsStablePrefix || transport.requiresReceiverLink ||
            XasrWarmModel.state.value.phase!=XasrWarmModel.Phase.Ready) {
            fail("启动条件不满足；未发送")
            return
        }
        try {
            val wav=context.assets.open("public-xasr-fixture.wav").use { it.readBytes() }
            check(digest(wav)=="7d93384ca14702cc584a7a33fe2fed92e89e708549161cb12ea38c916882103b")
            val source=readWavAs48k(wav)
            fixture=source+source
            mark("setup fixture_sha256=${digest(wav)} pcm_sha256=${digest(fixture)} pcm_bytes=${fixture.size}")
            val observed=object:XasrTransport by transport {
                override fun offer(text:String,final:Boolean):Boolean {
                    val ok=transport.offer(text,final)
                    if(ok) {
                        val previous=acceptedPrefix
                        acceptedPrefix=text
                        if(!final && text.length>previous.length) progressiveOffers++
                        if(final) acceptedFinal=true
                        if(final || text.length>previous.length)
                            mark("accepted_prefix final=$final chars=${text.length} sha256=${digest(text.toByteArray(Charsets.UTF_8))}")
                    }
                    return ok
                }
            }
            val session=PhoneMic(context,{ status ->
                lastStatus.set(status)
                mark("status=$status")
            },{ bytes,offset,count ->
                val first=readBytes.getAndAdd(count)
                firstSampleNs.compareAndSet(0L,SystemClock.elapsedRealtimeNanos())
                val deadline=firstSampleNs.get()+(first.toLong()+count)*1_000_000_000L/96_000L
                var remaining=deadline-SystemClock.elapsedRealtimeNanos()
                check(remaining > -500_000_000L) { "Fixture reader stalled; no catch-up burst" }
                while(remaining>0) {
                    Thread.sleep((remaining/1_000_000L).coerceAtLeast(1))
                    remaining=deadline-SystemClock.elapsedRealtimeNanos()
                }
                bytes.fill(0,offset,offset+count)
                if(first<fixture.size) fixture.copyInto(bytes,offset,first,minOf(first+count,fixture.size))
                count
            })
            mic=session
            session.onLocalPreview={text,final ->
                if(final) {
                    finalText=text
                    mark("recognized chars=${text.length} sha256=${digest(text.toByteArray(Charsets.UTF_8))}")
                }
                if(running) presentation("内部公开PCM验证 · 当前 ${text.length} 字（电脑仍待核对）",false)
            }
            if(!session.pressLocal(service,observed)) {
                fail("实际录音入口拒绝；未发送")
                return
            }
            running=true
            startMs=SystemClock.elapsedRealtime()
            mark("press_admitted initial_numlock=${service.hidLockStatus.value}")
            presentation("公开 PCM 正在输入，勿改变电脑焦点。可随时终止。",false)
            main.post(tick)
        } catch (e:Exception) { fail("测试异常：${e.javaClass.simpleName}") }
    }

    private val tick=object:Runnable {
        override fun run() {
            if(!running)return
            val lock=service.hidLockStatus.value.toString()
            if(lock!=lastLock) { lastLock=lock; mark("NUMLOCK state=$lock") }
            val session=mic ?: run { fail("无采音会话");return }
            if(!foregroundGuard() || !hostReady()) { abort("foreground_or_host_lost");return }
            if(lastStatus.get() in setOf("asr_unconfirmed","asr_blocked","asr_control_busy","error","headset_error","permission","asr_pair")) {
                fail("实际采音/报告失败：${lastStatus.get()}")
                return
            }
            if(!released && readBytes.get()>=fixture.size+3840) {
                val elapsed=(SystemClock.elapsedRealtimeNanos()-firstSampleNs.get())/1_000_000L
                val expected=fixture.size*1000L/96_000L
                if(elapsed<expected-100L || progressiveOffers<2 || acceptedPrefix.isEmpty()) {
                    fail("公开fixture未达到真实时长或无稳定前缀")
                    return
                }
                released=true
                mark("RELEASE pcm_bytes=${readBytes.get()} real_pcm_ms=$elapsed before_release_chars=${acceptedPrefix.length} partial_offers=$progressiveOffers")
                session.release()
                presentation("松手等效事件已发生，等待电脑核对。",false)
            }
            if(released && !session.isBusy) {
                val text=finalText
                val good=transport.state.value==XasrTextLink.State.Finished && acceptedFinal && text!=null &&
                    text==acceptedPrefix && Regex("昨天").findAll(text).count()>=2 &&
                    Regex("Monday",RegexOption.IGNORE_CASE).findAll(text).count()>=2 &&
                    text.contains("星期三") && text.contains("today",ignoreCase=true)
                if(!good) { fail("真实报告未完成或识别证据不足");return }
                val completeText=requireNotNull(text)
                mark("COMPLETE chars=${completeText.length} sha256=${digest(completeText.toByteArray(Charsets.UTF_8))} host_text_unverified=true numlock=${service.hidLockStatus.value}")
                running=false
                presentation("手机报告已完成，电脑全文仍须独立核对。未自动发送。",true)
                return
            }
            if(SystemClock.elapsedRealtime()-startMs>65_000) { abort("fixture_timeout");return }
            main.postDelayed(this,20)
        }
    }

    fun abort(reason:String) {
        if(!running)return
        mark("external_abort reason=$reason")
        fail("测试已终止；电脑可能已有部分文字，不自动撤回。")
    }
    private fun fail(message:String) {
        running=false
        main.removeCallbacks(tick)
        mic?.cancel()
        mark("FAILED")
        presentation(message,true)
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
