package com.patchself.codexmacro.audio.asr

import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.patchself.codexmacro.MainActivity
import com.patchself.codexmacro.audio.MicTransport
import com.patchself.codexmacro.audio.PhoneMic
import com.patchself.codexmacro.bluetooth.ControllerSettings
import com.patchself.codexmacro.bluetooth.HidStreamingInterlock
import com.patchself.codexmacro.bluetooth.XasrTextLink
import com.patchself.codexmacro.protocol.ControllerPhase
import com.patchself.codexmacro.protocol.ControllerReadiness
import com.patchself.codexmacro.protocol.ControllerState
import com.patchself.codexmacro.ui.CodexMicroApp
import com.patchself.codexmacro.ui.MicGesture
import com.patchself.codexmacro.ui.MicPhase
import com.patchself.codexmacro.ui.MicPresentation
import com.patchself.codexmacro.ui.MicTouch
import com.patchself.codexmacro.ui.theme.CodexMacroTheme
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real Compose mic gesture and capture owner; controlled transport applies the production
 * interlock. No physical BLE/host or actual user audio. */
@RunWith(AndroidJUnit4::class)
class StreamingAdmissionRuntimeTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    @Test fun heldOtherKeyRejectsMicWithoutCaptureThenReleaseAllowsOneSession() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val interlock = HidStreamingInterlock()
        val link = object : MicTransport {
            override val state = MutableStateFlow(ControllerState(phase = ControllerPhase.CONNECTED,
                readiness = ControllerReadiness(bluetoothLinked = true, keyboardReady = true, nativeControlReady = true)))
            override val micPayloadLimit = 0
            override val micEpoch = 0
            override var micAckListener: ((ByteArray) -> Unit)? = null
            override var micFailureListener: (() -> Unit)? = null
            override fun enqueueMic(value: ByteArray) = false
            override fun clearMicQueue() = Unit
        }
        val text = object : XasrTransport {
            override val requiresReceiverLink = false
            override val supportsStablePrefix = true
            override val beginFailureStatus = "asr_control_busy"
            override val available = MutableStateFlow(true)
            override val state = MutableStateFlow(XasrTextLink.State.Idle)
            override fun begin(): Boolean {
                if (!interlock.canBegin(true,false)) return false
                state.value = XasrTextLink.State.Recording
                return true
            }
            override fun offer(text: String, final: Boolean): Boolean {
                if (final) state.value = XasrTextLink.State.Finished
                return true
            }
            override fun cancel() { state.value = XasrTextLink.State.Cancelled }
            override fun abort() { state.value = XasrTextLink.State.Unconfirmed }
        }
        val opens = AtomicInteger()
        val closes = AtomicInteger()
        val reads = AtomicInteger()
        val states = CopyOnWriteArrayList<String>()
        val gesture = MicGesture()
        val active = mutableStateOf(false)
        val phase = mutableStateOf(MicPhase.Idle)
        val mic = PhoneMic(context, { status ->
            states += status
            phase.value = when(status) {
                "connecting" -> MicPhase.Connecting
                "recording" -> MicPhase.RecordingPhone
                "draining" -> MicPhase.Draining
                else -> MicPhase.Idle
            }
            if (status !in listOf("connecting","recording","draining")) active.value = false
        }, { bytes, offset, count ->
            reads.incrementAndGet()
            Thread.sleep(20)
            bytes.fill(0,offset,offset+count)
            count
        })
        fun lease() = object : LocalRecognitionLease {
            override val supportsStableGreedyPrefix = true
            override fun newSession(onText: (String,Boolean) -> Unit): LocalRecognitionStream {
                opens.incrementAndGet()
                return object : LocalRecognitionStream {
                    override fun acceptPcm16(samples: ShortArray,count: Int,sampleRate: Int) { onText("你好",false) }
                    override fun finish() { onText("你好",true) }
                    override fun close() = Unit
                }
            }
            override fun close() { closes.incrementAndGet() }
        }
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                CodexMacroTheme {
                    CodexMicroApp(state=link.state.value,settings=ControllerSettings(),
                        onSettingsChange={}, onStart={}, onStop={}, onOpenBluetoothSettings={},
                        onKey={ key,action,agent -> interlock.nativeAction(key,agent,action) },
                        onShortcut={ _,_ -> }, onJoystick={ _,_ -> }, onCycleLayer={},
                        micPresentation=MicPresentation(phase=phase.value,phoneInput=true,keyHeld=active.value,localMode=true,localReady=true),
                        onMicTouch={ event ->
                            when(event) {
                                MicTouch.Down -> gesture.down(active.value) { mic.pressLocal(link,text,lease()).also { active.value=it } }
                                MicTouch.Up -> gesture.up { active.value=false; mic.release() }
                                MicTouch.Cancel -> gesture.cancel { active.value=false;mic.cancel() }
                            }
                        }, onMicCancel={ active.value=false;mic.cancel() }, hapticsEnabled=false)
                }
            }
        }
        val key=ui.onNodeWithContentDescription("Mic")
        try {
            ui.runOnIdle { interlock.nativeAction("ENC",null,1) }
            key.performTouchInput { down(center); advanceEventTime(80); up() }
            ui.runOnIdle {
                assertEquals(listOf("asr_control_busy"),states.toList())
                assertFalse(mic.isBusy)
                assertEquals(0,opens.get());assertEquals(0,reads.get());assertEquals(1,closes.get())
                interlock.nativeAction("ENC",null,0)
            }
            key.performTouchInput { down(center) }
            ui.waitUntil(6000) { reads.get()>0 && "recording" in states }
            key.performTouchInput { advanceEventTime(500); up() }
            ui.waitUntil(6000) { "idle" in states && !mic.isBusy }
            assertEquals(listOf("asr_control_busy","connecting","recording","draining","idle"),states.toList())
            assertEquals(1,opens.get());assertEquals(2,closes.get())
        } finally { ui.runOnIdle { mic.cancel() } }
    }
}
