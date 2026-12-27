package com.patchself.codexmacro.bluetooth

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.patchself.codexmacro.audio.MicTransport
import com.patchself.codexmacro.audio.MicLinkHandshake
import com.patchself.codexmacro.MainActivity
import com.patchself.codexmacro.R
import com.patchself.codexmacro.audio.MicPackets
import com.patchself.codexmacro.protocol.CodexProtocol
import com.patchself.codexmacro.protocol.CodexRpcEngine
import com.patchself.codexmacro.protocol.ControllerPhase
import com.patchself.codexmacro.protocol.ControllerConnectionStage
import com.patchself.codexmacro.protocol.ComposerClearStatus
import com.patchself.codexmacro.protocol.ControllerState
import com.patchself.codexmacro.protocol.ControllerReadiness
import com.patchself.codexmacro.protocol.DecodeResult
import com.patchself.codexmacro.protocol.DeviceStatus
import com.patchself.codexmacro.protocol.LightingSide
import com.patchself.codexmacro.protocol.ThreadLight
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import java.util.UUID
import kotlin.math.roundToInt

@Suppress("MissingPermission", "DEPRECATION")
class CodexMicroService : Service(), MicTransport {
    private val binder = LocalBinder()
    private val handler = Handler(Looper.getMainLooper())
    private data class NativeReport(val value: ByteArray, val radial: RadialPulse? = null)
    private val pendingReports = ArrayDeque<NativeReport>()
    private val pendingServices = ArrayDeque<BluetoothGattService>()
    private val _state = MutableStateFlow(ControllerState())
    private val _settings = MutableStateFlow(ControllerSettings())

    override val state: StateFlow<ControllerState> = _state.asStateFlow()
    val settings: StateFlow<ControllerSettings> = _settings.asStateFlow()

    private val bluetoothManager by lazy { getSystemService(BluetoothManager::class.java) }
    private val adapter: BluetoothAdapter?
        get() = bluetoothManager?.adapter
    private val preferences by lazy { getSharedPreferences(preferencesName, MODE_PRIVATE) }

    private var gattServer: BluetoothGattServer? = null
    private var connectedDevice: BluetoothDevice? = null
    private var keyboardInputReport: BluetoothGattCharacteristic? = null
    private var keyboardLedOutputReport: BluetoothGattCharacteristic? = null
    private var unicodeInputReport: BluetoothGattCharacteristic? = null
    private var inputReport: BluetoothGattCharacteristic? = null
    private var outputReport: BluetoothGattCharacteristic? = null
    private var batteryLevel: BluetoothGattCharacteristic? = null
    private var micNotify: BluetoothGattCharacteristic? = null
    private var micCommand: BluetoothGattCharacteristic? = null
    private val micLink = MicLinkHandshake(SystemClock::elapsedRealtime)
    private val composerClear = ComposerClearLink(SystemClock::elapsedRealtime)
    private val xasrText = XasrTextLink(SystemClock::elapsedRealtime)
    private val _xasrTextState = MutableStateFlow(XasrTextLink.State.Idle)
    internal val xasrTextState = _xasrTextState.asStateFlow()
    private val _xasrTextAvailable = MutableStateFlow(false)
    internal val xasrTextAvailable = _xasrTextAvailable.asStateFlow()
    internal val xasrTransport = object : com.patchself.codexmacro.audio.asr.XasrTransport {
        override val available = xasrTextAvailable
        override val state = xasrTextState
        override fun begin() = beginXasrText()
        override fun offer(text: String, final: Boolean) = offerXasrText(text, final)
        override fun cancel() = cancelXasrText()
        override fun abort() = abortXasrText()
    }
    private val hidAvailable = MutableStateFlow(false)
    private val hidState = MutableStateFlow(XasrTextLink.State.Idle)
    private var hidOutstanding = 0
    private var hidSubmitted = 0
    private var hidTextDispatched = false
    private var hidSessionPeer: String? = null
    private var hidNextSendAt = 0L
    private val hidPacer = Runnable { pumpNotifications() }
    private var hidActive = false
    private var hidSessionSerial = 0L
    // Stable greedy prefixes are appended through the ordinary keyboard.
    internal var stableGreedyHidEnabled = true
    private var hidStreaming = false
    private var hidAcceptedPrefix = ""
    private var hidFinalReceived = false
    private val nativePresses = HidStreamingInterlock()
    private var hidAdmissionBlockedByControl = false
    private var hidAdmissionUnknownLock = false
    private val numLockGate = HidNumLockGate()
    private val hidRestoreWarning = HidLockRestoreWarning()
    private val _hidLockStatus = MutableStateFlow(HidNumLockGate.Status.Unknown)
    internal val hidLockStatus = _hidLockStatus.asStateFlow()
    private var hidTerminalAfterRestore: XasrTextLink.State? = null
    private val hidLockTimeout = Runnable {
        if (hidActive && numLockGate.pending) forceAbortHidText(disconnect = numLockGate.dispatched)
    }
    private val streamingHidQueue = HidStreamingQueue<QueuedGattNotification>()
    private val hidSending get() = hidActive
    private val hidProgress = MutableStateFlow<Int?>(null)
    val hidTextProgress = hidProgress.asStateFlow()
    private fun hidEligible() = controllerStarted &&
        connectedDevice?.bondState == BluetoothDevice.BOND_BONDED && predictionReleaseBarrier.canNotify &&
        keyboardNotificationsEnabled

    /** Ordinary final-only transport, with an internal opt-in for strict append-only greedy text. */
    internal val hidTextTransport = object : com.patchself.codexmacro.audio.asr.XasrTransport {
        override val requiresReceiverLink = false
        override val supportsStablePrefix get() = stableGreedyHidEnabled
        override val beginFailureStatus get() = when {
            hidAdmissionBlockedByControl -> "asr_control_busy"
            hidAdmissionUnknownLock -> "asr_numlock_unknown"
            else -> "asr_pair"
        }
        override val finalizationTimeoutMs = HidUnicodeText.finalizationTimeoutMs
        override val available = hidAvailable.asStateFlow()
        override val state = hidState.asStateFlow()

        override fun begin(): Boolean {
            hidAdmissionBlockedByControl = false
            hidAdmissionUnknownLock = false
            if (!hidEligible() || hidActive || activePrediction != null || activeRadial != null || xasrText.active) return false
            if (!nativePresses.canBegin(
                keyboardNeutral = keyboardInputReport?.value?.all { it == 0.toByte() } == true,
                previousReportsPending = sendingReports || pendingReports.isNotEmpty() || pendingJoystickJson != null ||
                    notificationInFlight?.let { it.characteristic === keyboardInputReport || it.characteristic === inputReport } == true ||
                    controlNotifications.any { it.characteristic === keyboardInputReport || it.characteristic === inputReport },
            )) {
                hidAdmissionBlockedByControl = true
                return false // Reject mic press; never swallow an older key's release.
            }
            if (hidRestoreWarning.blocks(connectedDevice?.address) || !numLockGate.begin()) {
                hidAdmissionUnknownLock = true
                syncHidLockStatus()
                return false
            }
            hidActive = true
            hidSessionSerial++
            hidSessionPeer = connectedDevice?.address
            hidTextDispatched = false
            hidTerminalAfterRestore = null
            hidStreaming = stableGreedyHidEnabled
            hidAcceptedPrefix = ""
            hidFinalReceived = false
            hidNextSendAt = 0L
            hidProgress.value = null
            hidState.value = XasrTextLink.State.Recording
            syncHidLockStatus()
            if (numLockGate.phase == HidNumLockGate.Phase.Acquiring && !queueNumLockToggle()) return false
            return true
        }
        override fun offer(text: String, final: Boolean): Boolean {
            if (!hidActive || !hidEligible() || hidState.value != XasrTextLink.State.Recording) return false
            if (hidStreaming) return offerStableHidPrefix(text, final)
            if (!final) return true // No speculative write, backspace or draft replacement.
            val packets = HidUnicodeText.packets(text) ?: run {
                // Validation occurs before any text report; restore any owned lock change.
                abortHidText(XasrTextLink.State.Blocked)
                return false
            }
            if (activePrediction != null || activeRadial != null || xasrText.active) {
                abortHidText(XasrTextLink.State.Blocked)
                return false
            }
            hidState.value = XasrTextLink.State.Finishing
            hidFinalReceived = true
            return sendHidText(packets)
        }
        override fun cancel() {
            if (!hidActive) return // Never relabel an already terminal delivery as cancelled.
            abortHidText()
            // A potentially transmitted prefix cannot be retracted safely.
            // Any proven owned lock change completes restoration before terminal state.
        }
        override fun abort() = abortHidText()
    }

    /** Main-handler ownership, bounded pending reports, no host text acknowledgement. */
    private fun offerStableHidPrefix(text: String, final: Boolean): Boolean {
        if (hidFinalReceived || !text.startsWith(hidAcceptedPrefix) ||
            (final && text.isBlank()) || activePrediction != null || activeRadial != null || xasrText.active) {
            return rejectStableHidPrefix()
        }
        val suffix = text.substring(hidAcceptedPrefix.length)
        if (suffix.isNotEmpty()) {
            val packets = HidUnicodeText.suffixPackets(suffix, hidSubmitted == 0, compact = true)
            if (packets == null || hidOutstanding + packets.size > 1 + HidUnicodeText.maxChars * HidUnicodeText.reportsPerCharacter) {
                // Never silently drop a prefix or retry into potentially changed user text.
                return rejectStableHidPrefix()
            }
            hidAcceptedPrefix = text
            if (!sendHidText(packets)) return false
        }
        if (final) {
            hidFinalReceived = true
            hidState.value = XasrTextLink.State.Finishing
            if (hidOutstanding == 0 && numLockGate.phase == HidNumLockGate.Phase.Ready) finishOrRestoreHidText()
        }
        return true
    }

    private fun rejectStableHidPrefix(): Boolean {
        abortHidText(if (hidTextDispatched) XasrTextLink.State.Unconfirmed else XasrTextLink.State.Blocked)
        return false
    }

    private fun sendHidText(packets: List<ByteArray>): Boolean {
        val peer = connectedDevice ?: run { abortHidText(); return false }
        val ch = keyboardInputReport ?: run { abortHidText(); return false }
        if (!hidEligible()) { abortHidText(); return false }
        if (!hidStreaming) hidProgress.value = 0
        hidOutstanding += packets.size
        hidSubmitted += packets.size
        traceLink("HID text reports queued count=${packets.size}")
        if (packets.isEmpty()) {
            abortHidText(XasrTextLink.State.Blocked)
            return false
        }
        packets.forEach {
            val notification = QueuedGattNotification(peer, ch, it, hidText = true)
            streamingHidQueue.add(notification)
        }
        pumpNotifications()
        return hidActive || hidState.value == XasrTextLink.State.Finished
    }

    private fun completeHidText(n: QueuedGattNotification, success: Boolean): Boolean {
        if (!n.hidText || !hidActive) return true
        if (!success) {
            forceAbortHidText(disconnect = true)
            return false
        }
        hidOutstanding = (hidOutstanding - 1).coerceAtLeast(0)
        if (hidOutstanding == 0 && hidFinalReceived) {
            finishOrRestoreHidText()
        } else {
            if (hidFinalReceived && n.value.all { it == 0.toByte() } && hidSubmitted > 0) {
                hidProgress.value = ((hidSubmitted - hidOutstanding) * 100 / hidSubmitted).coerceIn(0, 99)
            }
            // Preserve pacing even if the streaming queue drains between recognition updates.
            hidNextSendAt = SystemClock.elapsedRealtime() + HidUnicodeText.delayAfter(n.value, compact = hidStreaming)
        }
        return true
    }

    private fun syncHidLockStatus() { _hidLockStatus.value = numLockGate.status(hidRestoreWarning.active) }

    /** The keyboard lock pair is not text progress and always uses the existing single ACK pump. */
    private fun queueNumLockToggle(): Boolean {
        val peer = connectedDevice
        val ch = keyboardInputReport
        if (peer == null || ch == null || !hidEligible()) {
            forceAbortHidText(disconnect = false)
            return false
        }
        controlNotifications.addLast(QueuedGattNotification(peer, ch,
            CodexProtocol.keyboardReport(0, 0x53), lockStep = HidNumLockGate.Step.Down))
        controlNotifications.addLast(QueuedGattNotification(peer, ch,
            ByteArray(CodexProtocol.keyboardReportSize), lockStep = HidNumLockGate.Step.Neutral))
        handler.removeCallbacks(hidLockTimeout)
        handler.postDelayed(hidLockTimeout, 2_500L)
        traceLink("HID NumLock toggle queued phase=${numLockGate.phase}")
        pumpNotifications()
        return hidActive
    }

    private fun applyKeyboardLeds(bits: Int) {
        val on = bits and 1 != 0
        keyboardLedOutputReport?.value = byteArrayOf(bits.toByte())
        // This is a fresh, encrypted, current-peer host write.
        hidRestoreWarning.observe(connectedDevice?.address, on, predictionReleaseBarrier.canNotify)
        val event = numLockGate.observe(on)
        syncHidLockStatus()
        traceLink("HID keyboard LEDs numLock=$on phase=${numLockGate.phase}")
        onNumLockEvent(event)
    }

    private fun completeNumLock(n: QueuedGattNotification, success: Boolean): Boolean {
        val step = n.lockStep ?: return true
        if (!hidActive) return true
        if (!success) {
            forceAbortHidText(disconnect = true)
            return false
        }
        val event = numLockGate.ack(step)
        onNumLockEvent(event)
        return event != HidNumLockGate.Event.Conflict
    }

    private fun onNumLockEvent(event: HidNumLockGate.Event) {
        if (!hidActive) return
        when(event) {
            HidNumLockGate.Event.None -> return
            HidNumLockGate.Event.Conflict -> {
                // Host state changed under our active text/chord. Never guess or toggle again.
                forceAbortHidText(disconnect = keyboardMayHold())
                return
            }
            HidNumLockGate.Event.Ready -> {
                handler.removeCallbacks(hidLockTimeout)
                controlNotifications.removeIf { it.lockStep != null } // also covers a host action before our press
                syncHidLockStatus()
                if (hidTerminalAfterRestore != null || (hidFinalReceived && hidOutstanding == 0)) finishOrRestoreHidText()
                else pumpNotifications()
            }
            HidNumLockGate.Event.Restored -> {
                handler.removeCallbacks(hidLockTimeout)
                controlNotifications.removeIf { it.lockStep != null }
                syncHidLockStatus()
                finishHidText()
                pumpNotifications()
            }
        }
    }

    private fun finishOrRestoreHidText() {
        if (!hidActive || numLockGate.pending) return
        if (numLockGate.beginRestore()) {
            syncHidLockStatus()
            hidState.value = XasrTextLink.State.Finishing
            queueNumLockToggle()
        } else finishHidText()
    }

    private fun finishHidText() {
        val terminal = hidTerminalAfterRestore ?: XasrTextLink.State.Finished
        if (terminal == XasrTextLink.State.Finished) {
            traceLink("HID text transport complete count=$hidSubmitted; host input unverified")
        } else traceLink("HID text cancelled after lock cleanup count=$hidSubmitted")
        closeHidSession(terminal)
        hidProgress.value = if (terminal == XasrTextLink.State.Finished) 100 else null
    }

    private fun closeHidSession(terminal: XasrTextLink.State) {
        hidActive = false
        hidOutstanding = 0
        hidState.value = terminal
        hidSubmitted = 0
        hidTextDispatched = false
        hidSessionPeer = null
        hidNextSendAt = 0L
        hidAcceptedPrefix = ""
        hidFinalReceived = false
        hidTerminalAfterRestore = null
        hidStreaming = false
        controlNotifications.removeIf { it.hidText || it.lockStep != null }
        streamingHidQueue.clear()
        handler.removeCallbacks(hidPacer)
        handler.removeCallbacks(hidLockTimeout)
        numLockGate.endSession()
        syncHidLockStatus()
    }

    private fun keyboardMayHold(): Boolean =
        notificationInFlight?.characteristic === keyboardInputReport ||
            keyboardInputReport?.value?.any { it != 0.toByte() } == true

    private fun abortHidText(terminal: XasrTextLink.State =
        if (hidTextDispatched) XasrTextLink.State.Unconfirmed else XasrTextLink.State.Cancelled) {
        if (!hidActive) return
        if (!hidEligible()) { forceAbortHidText(disconnect = keyboardMayHold()); return }
        if (hidTerminalAfterRestore != null) return
        // An in-flight text key or held Alt is neutralized via the existing disconnect barrier.
        // Do not abandon an owned lock pair in flight if its neutral/LED proof can still arrive.
        if (keyboardMayHold() && !numLockGate.pending) {
            forceAbortHidText(disconnect = true)
            return
        }
        hidTerminalAfterRestore = terminal
        hidProgress.value = null
        streamingHidQueue.clear()
        controlNotifications.removeIf { it.hidText }
        hidOutstanding = 0
        hidState.value = XasrTextLink.State.Finishing
        if (numLockGate.endUnsentAcquisition()) {
            controlNotifications.removeIf { it.lockStep != null }
            finishHidText()
        } else if (!numLockGate.pending) finishOrRestoreHidText()
        // A started lock pair must finish/confirm before safe same-peer restoration.
    }

    private fun forceAbortHidText(disconnect: Boolean) {
        if (!hidActive) return
        val terminal = if (hidTextDispatched || hidTerminalAfterRestore == XasrTextLink.State.Unconfirmed)
            XasrTextLink.State.Unconfirmed else hidTerminalAfterRestore ?: XasrTextLink.State.Cancelled
        if (numLockGate.possibleUnrestoredChange) {
            hidRestoreWarning.mark(hidSessionPeer)
            traceLink("HID NumLock restore unconfirmed; no automatic retry")
        }
        traceLink("HID text transport interrupted queued=$hidSubmitted remaining=$hidOutstanding")
        closeHidSession(terminal)
        hidProgress.value = null
        if (disconnect || hidRestoreWarning.active) {
            numLockGate.resetConnection()
            syncHidLockStatus()
        }
        if (disconnect) {
            keyboardInputReport?.value = ByteArray(CodexProtocol.keyboardReportSize)
            connectedDevice?.let { blockPredictionTransport(it, "HID text aborted; neutralize by disconnect") }
        }
    }

    private fun refreshHidText() {
        hidAvailable.value = hidEligible()
        if (hidActive && !hidAvailable.value) abortHidText()
    }
    private val xasrTextTimeout = object : Runnable {
        override fun run() {
            if (xasrText.expire()) syncXasrText()
            if (xasrText.active) handler.postDelayed(this, 200L)
        }
    }
    private var micSubscribed = false
    private val _micReadiness = MutableStateFlow(0)
    val micReadiness = _micReadiness.asStateFlow()
    override val micPayloadLimit: Int get() = _micReadiness.value
    @Volatile private var readyMicEpoch = 0
    override val micEpoch: Int get() = readyMicEpoch
    private val micLeaseCheck = Runnable {
        if (micLink.payload == 0 && readyMicEpoch != 0) {
            invalidateMicSession()
            traceLink("audio lease expired")
        }
    }
    override var micAckListener: ((ByteArray) -> Unit)? = null
    override var micFailureListener: (() -> Unit)? = null
    private var micGeneration = 0
    private data class QueuedGattNotification(
        val device: BluetoothDevice,
        val characteristic: BluetoothGattCharacteristic,
        val value: ByteArray,
        val audioGeneration: Int? = null,
        val prediction: PredictionDispatch? = null,
        val radial: RadialDispatch? = null,
        val composer: ComposerClearLink.Packet? = null,
        val xasrFrame: XasrTextLink.Frame? = null,
        val hidText:Boolean = false,
        val lockStep:HidNumLockGate.Step? = null,
    )
    private data class RadialDispatch(val pulse: RadialPulse, val step: RadialPulse.Step)
    private var activeRadial: RadialPulse? = null
    private var radialEpoch = 0L
    private data class PredictionDispatch(val sequence: PredictionSequence, val step: PredictionSequence.Step)
    private var activePrediction: PredictionSequence? = null
    private val predictionReleaseBarrier = PredictionReleaseBarrier()
    private val controlNotifications = ArrayDeque<QueuedGattNotification>()
    private val audioNotifications = ArrayDeque<QueuedGattNotification>()
    private var notificationInFlight: QueuedGattNotification? = null
    private val nativeLink = NativeControlLink()
    private val hostAdmission = NativeHostAdmission(nativeLink)
    private val keyboardNotificationsEnabled get() = nativeLink.enabled(NativeControlLink.Report.Keyboard)
    private val inputNotificationsEnabled get() = nativeLink.enabled(NativeControlLink.Report.Vendor)
    private val batteryNotificationsEnabled get() = nativeLink.enabled(NativeControlLink.Report.Battery)
    private val codexSessionActive get() = nativeLink.rpcSeen
    @Volatile private var transportEpoch = 0L
    private var pendingJoystickJson: String? = null
    private var sendingReports = false
    private var nativeReportGeneration = 0L
    private var controllerStarted = false
    private val advertising = AdvertisingLifecycle()
    private var advertiseCallback: AdvertiseCallback? = null
    private var advertisedNameIncluded = false
    private var gattReady = false
    private var controllerGeneration = 0L
    private var nameRestoreRequested = false
    private var foregroundActive = false

    private val rpcEngine by lazy {
        CodexRpcEngine(
            statusProvider = { DeviceStatus(_state.value.battery, _state.value.isCharging) },
            layerProvider = { _settings.value.activeLayer },
            threadLightProvider = { _state.value.threads[it] },
            ambientProvider = { _state.value.ambient },
            keysProvider = { _state.value.keys },
            onThreadLights = ::updateThreadLights,
            onLightingConfig = ::updateLightingConfig,
        )
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_BATTERY_CHANGED) return
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, 100)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            val percentage = (level * 100 / scale).coerceIn(0, 100)
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            _state.value = _state.value.copy(battery = percentage, isCharging = charging)
            notifyBatteryLevel()
        }
    }

    private fun gattCallback(epoch: Long) = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService?) {
            handler.post {
                if (epoch != transportEpoch) return@post
                traceLink("service added uuid=${service?.uuid} status=$status")
                service?.characteristics?.forEach { ch ->
                    traceLink("diag attr service=${service.uuid} serviceInstance=${service.instanceId} ${diagChar(ch)} props=${ch.properties} perms=${ch.permissions}")
                    ch.descriptors.forEach { desc ->
                        val ref = if (desc.uuid == reportReferenceUuid) desc.value?.takeIf { it.size == 2 } else null
                        traceLink("diag descriptor ownerInstance=${ch.instanceId} uuid=${desc.uuid} perms=${desc.permissions} reportId=${ref?.get(0)?.toInt()?.and(255) ?: -1} reportType=${ref?.get(1)?.toInt()?.and(255) ?: -1}")
                    }
                }
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    fail(getString(R.string.service_registration_failed, status))
                    return@post
                }
                addNextService()
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            traceLink("connection status=$status state=$newState bond=${device.bondState}")
            handler.post {
                if (epoch != transportEpoch) return@post
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> if (status == BluetoothGatt.GATT_SUCCESS) onHostConnected(device)
                    BluetoothProfile.STATE_DISCONNECTED -> onHostDisconnected(device)
                }
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            // ATT notifications with a 63-byte report body need at least 66 bytes.
            // The central negotiates the MTU; observing it does not change the link.
            traceLink("MTU=$mtu required=${CodexProtocol.reportBodySize + 3}")
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            handler.post {
                if (epoch != transportEpoch) return@post
                val current = notificationInFlight ?: return@post
                if (current.device.address != device.address) return@post
                notificationInFlight = null
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    traceLink("notification completion failed status=$status")
                    if (current.audioGeneration == micGeneration) micFailureListener?.invoke()
                }
                if (current.composer != null && composerClear.matches(current.composer) && status != BluetoothGatt.GATT_SUCCESS) cancelComposerClear()
                current.xasrFrame?.let {
                    xasrText.completed(it, status == BluetoothGatt.GATT_SUCCESS)
                    syncXasrText()
                    queueNextXasrFrame()
                }
                if (!completeNumLock(current, status == BluetoothGatt.GATT_SUCCESS)) return@post
                if (!completeHidText(current, status == BluetoothGatt.GATT_SUCCESS)) return@post
                if (!completePrediction(current, status == BluetoothGatt.GATT_SUCCESS)) return@post
                if (!completeRadial(current, status == BluetoothGatt.GATT_SUCCESS)) return@post
                pumpNotifications()
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (epoch != transportEpoch) return
            traceLink("diag charRead req=$requestId ${diagChar(characteristic)} offset=$offset bond=${device.bondState}")
            if (characteristic.uuid == reportMapUuid || characteristic.uuid == pnpIdUuid) {
                traceLink("discovery read uuid=${characteristic.uuid} offset=$offset")
            }
            if (characteristic === unicodeInputReport || characteristic === keyboardInputReport || characteristic === keyboardLedOutputReport || characteristic === inputReport || characteristic === outputReport) {
                handler.post {
                    if (epoch != transportEpoch) return@post
                    // Permit pre-admission report discovery without exposing the
                    // active host's live key/vendor report to another client.
                    val bytes = if (nativeLink.isCurrent(device.address)) characteristicValue(characteristic)
                        else ByteArray(if(characteristic===unicodeInputReport) 2 else if (characteristic === keyboardLedOutputReport) 1 else if (characteristic === keyboardInputReport) CodexProtocol.keyboardReportSize else CodexProtocol.reportBodySize)
                    sendReadResponse(device, requestId, offset, bytes)
                }
            } else sendReadResponse(device, requestId, offset, characteristicValue(characteristic))
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray,
        ) {
            if (epoch != transportEpoch) return
            if (characteristic.service?.uuid == hidServiceUuid) {
                val mode = if (characteristic.uuid == protocolModeUuid && value.size == 1) (value[0].toInt() and 255) else -1
                traceLink("diag charWrite req=$requestId ${diagChar(characteristic)} offset=$offset len=${value.size} prepared=$preparedWrite responseNeeded=$responseNeeded bond=${device.bondState} protocolMode=$mode")
            }
            if (characteristic === micCommand) {
                val bytes = value.copyOf()
                val requestServer = gattServer
                handler.post {
                    if (epoch != transportEpoch || requestServer == null || requestServer !== gattServer) return@post
                    val valid = characteristic === micCommand && device.address == connectedDevice?.address &&
                        device.bondState == BluetoothDevice.BOND_BONDED && responseNeeded && !preparedWrite && offset == 0 && micSubscribed
                    val hello = MicLinkHandshake.hello(bytes)
                    val commit = MicLinkHandshake.commit(bytes)
                    var accepted = false
                    var audioAck = false
                    val capability = ComposerClearLink.capability(bytes)
                    val xasrCapability = XasrTextLink.capability(bytes)
                    val xasrReceipt = XasrTextLink.parse(bytes)
                    val composerPacket = ComposerClearLink.parse(bytes)
                    var composerReply: ComposerClearLink.Packet? = null
                    if (valid && hello != null) {
                        val newEpoch = micLink.isNewEpoch(hello)
                        val reply = micLink.hello(hello)
                        if (reply != null && micNotify != null) {
                            if (newEpoch) clearMicSessionWork()
                            readyMicEpoch = micLink.epoch
                            _micReadiness.value = micLink.audioPayload
                            refreshReadiness()
                            // A newer handshake supersedes an unsent ACK, not any native HID notification.
                            controlNotifications.removeIf { it.audioGeneration != null }
                            // ACK travels on the real subscribed audio characteristic, ahead of audio data.
                            controlNotifications.addLast(QueuedGattNotification(device, micNotify!!, reply, micGeneration))
                            accepted = true
                        }
                    } else if (valid && commit != null) {
                        accepted = micLink.commit(commit.first, commit.second)
                        if (!accepted && readyMicEpoch != 0 && micLink.payload == 0) invalidateMicSession()

                    } else if (valid && xasrCapability != null) {
                        accepted = xasrText.negotiate(xasrCapability, micLink.epoch, micLink.payload)
                    } else if (valid && xasrReceipt != null && xasrTransportEligible()) {
                        accepted = xasrText.receive(xasrReceipt, micLink.epoch, micLink.payload)
                    } else if (valid && capability != null) {
                        accepted = composerClear.negotiate(capability, micLink.epoch)
                    } else if (valid && composerPacket != null && composerEligible()) {
                        if (composerPacket.stage == ComposerClearLink.Stage.Ready) {
                            composerReply = composerClear.ready(composerPacket, micLink.epoch)
                            accepted = composerReply != null
                        } else {
                            val result = composerClear.finish(composerPacket, micLink.epoch)
                            if (result != null) {
                                accepted = true
                                showComposerResult(when (result) {
                                    ComposerClearLink.Stage.Cleared -> ComposerClearStatus.Cleared
                                    ComposerClearLink.Stage.Empty -> ComposerClearStatus.Empty
                                    ComposerClearLink.Stage.Unconfirmed -> ComposerClearStatus.Unconfirmed
                                    else -> ComposerClearStatus.Blocked
                                })
                            }
                        }
                    } else if (valid && micLink.audioPayload > 0 && bytes.size == 5 && bytes[0].toInt() in listOf(1, 3, 4)) {
                        audioAck = true
                        accepted = true
                    }
                    val responseSent = responseNeeded && requestServer.sendResponse(device, requestId,
                        if (accepted) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
                    if (accepted && !responseSent) {
                        invalidateMicSession()
                        traceLink("audio command response failed")
                    } else if (accepted) {
                        if (hello != null) pumpNotifications()
                        if (commit != null) {
                            readyMicEpoch = micLink.epoch
                            _micReadiness.value = micLink.audioPayload
                            refreshReadiness()
                            handler.removeCallbacks(micLeaseCheck)
                            handler.postDelayed(micLeaseCheck, micLink.remainingMs)
                        }
                        if (capability != null || xasrCapability != null) refreshReadiness()
                        if (xasrReceipt != null || xasrCapability != null) {
                            syncXasrText()
                            queueNextXasrFrame()
                            pumpNotifications()
                        }
                        composerReply?.let { enqueueComposer(it) }
                        if (audioAck) micAckListener?.invoke(bytes)
                    }
                    if (!accepted) traceLink("audio command rejected size=${bytes.size}")
                }
                return
            }
            if (characteristic === keyboardLedOutputReport) {
                val bytes = value.copyOf()
                handler.post {
                    if (epoch != transportEpoch || characteristic !== keyboardLedOutputReport) return@post
                    val peer = hostAdmission.candidate(device.address)
                    val valid = peer != null && pairingAuthorized(device) &&
                        !preparedWrite && offset == 0 && bytes.size == 1 && (bytes[0].toInt() and 0xE0) == 0
                    val responded = !responseNeeded || diagResponse(device, requestId,
                        if (valid) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null) == true
                    if (valid && responded) {
                        val bits = bytes[0].toInt() and 0x1f
                        requireNotNull(peer).keyboardLeds = bits
                        traceLink("HID keyboard LED write bond=${device.bondState} admitted=${nativeLink.isCurrent(device.address)} numLock=${bits and 1 != 0}")
                        // A pre-admission write is retained only on this observed peer;
                        // it never by itself claims the host.
                        if (nativeLink.isCurrent(device.address)) applyKeyboardLeds(bits)
                    }
                }
                return
            }
            if (characteristic === outputReport) {
                val received = value.copyOf()
                handler.post {
                    if (epoch != transportEpoch) return@post
                    if (!codexSessionActive || preparedWrite) {
                        traceLink("host output bytes=${received.size} prepared=$preparedWrite offset=$offset")
                    }
                    handleOutputWrite(device, requestId, preparedWrite, responseNeeded, offset, received)
                }
                return
            }
            if (characteristic.uuid == protocolModeUuid || characteristic.uuid == hidControlPointUuid) {
                val bytes = value.copyOf()
                handler.post {
                    if (epoch != transportEpoch) return@post
                    val current = nativeLink.isCurrent(device.address)
                    val valid = current || hostAdmission.candidate(device.address) != null
                    // Discovery/control-mode writes by an unclaimed peer do not
                    // change the admitted host's shared characteristics.
                    if (current) characteristic.value = bytes
                    if (responseNeeded) diagResponse(device, requestId,
                        if (valid) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
                }
                return
            }
            if (responseNeeded) {
                diagResponse(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
            }
        }

        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
            handler.post {
                if (epoch != transportEpoch) return@post
                val prepared = preparedFor(device)
                if (prepared == null) {
                    diagResponse(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
                    return@post
                }
                val output = prepared.toByteArray()
                prepared.reset()
                diagResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                if (execute && output.isNotEmpty()) processOutputReport(device, output)
            }
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor,
        ) {
            if (epoch != transportEpoch) return
            traceLink("diag descRead req=$requestId uuid=${descriptor.uuid} ${diagChar(descriptor.characteristic)} offset=$offset bond=${device.bondState}")
            if (descriptor.uuid == clientConfigUuid) {
                handler.post {
                    if (epoch != transportEpoch) return@post
                    val enabled = if (descriptor.characteristic === micNotify) {
                        device.address == connectedDevice?.address && device.bondState == BluetoothDevice.BOND_BONDED && micSubscribed
                    } else {
                        val report = nativeReport(descriptor.characteristic)
                        report != null && if (nativeLink.isCurrent(device.address)) nativeLink.enabled(report)
                        else hostAdmission.candidate(device.address)?.subscribed(report) == true
                    }
                    sendReadResponse(device, requestId, offset, if (enabled)
                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)
                }
            } else sendReadResponse(device, requestId, offset, descriptor.value ?: byteArrayOf())
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray,
        ) {
            if (epoch != transportEpoch) return
            traceLink("diag descWrite req=$requestId uuid=${descriptor.uuid} ${diagChar(descriptor.characteristic)} offset=$offset len=${value.size} prepared=$preparedWrite responseNeeded=$responseNeeded bond=${device.bondState}")
            if (descriptor.uuid == clientConfigUuid && offset == 0 && !preparedWrite) {
                val enabled = value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                if (descriptor.characteristic === micNotify) {
                    val bytes = value.copyOf()
                    val requestServer = gattServer
                    handler.post {
                        if (epoch != transportEpoch || requestServer == null || requestServer !== gattServer) return@post
                        val valid = descriptor.characteristic === micNotify &&
                            device.address == connectedDevice?.address && device.bondState == BluetoothDevice.BOND_BONDED &&
                            (bytes.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ||
                                bytes.contentEquals(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE))
                        if (valid) {
                            descriptor.value = bytes
                            micSubscribed = enabled
                            micLink.subscription(enabled)
                            preferences.edit { putBoolean("audio_cccd_" + device.address, enabled) }
                            if (!enabled) invalidateMicSession()
                        }
                        val responseSent = responseNeeded && requestServer.sendResponse(device, requestId,
                            if (valid) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
                        if (valid && !responseSent) invalidateMicSession()
                    }
                    return
                }
                val received = value.copyOf()
                handler.post {
                    if (epoch != transportEpoch) return@post
                    handleNativeSubscription(device, requestId, descriptor, responseNeeded, received)
                }
            } else if (responseNeeded) {
                diagResponse(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
            }
        }
    }

    private val nativeBondReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED || !hasBluetoothPermissions()) return
            val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
            val bond = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)
            if (device.bondState != bond) return
            when (bond) {
                BluetoothDevice.BOND_BONDING -> if (controllerStarted && connectedDevice == null && hostAdmission.observed(device.address)) showUnclaimedHost(device)
                BluetoothDevice.BOND_NONE -> {
                    preferences.edit { remove(nativeCccdKey(device.address)); remove("audio_cccd_" + device.address) }
                    hostAdmission.revoke(device.address)
                    if (device.address == connectedDevice?.address) resetMicLink()
                    if (nativeLink.isCurrent(device.address)) {
                        NativeControlLink.Report.entries.forEach { nativeLink.subscribe(device.address, it, false) }
                        cancelPrediction()
                        clearPendingNativeReports()
                        if (controllerStarted) updateHostPhase()
                        gattServer?.cancelConnection(device)
                    }
                }
                BluetoothDevice.BOND_BONDED -> {
                    if (nativeLink.isCurrent(device.address)) { persistNativeSubscriptions(device); refreshHidText() }
                    else if (controllerStarted && connectedDevice == null && hostAdmission.observed(device.address)) showUnclaimedHost(device)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        _settings.value = loadSettings()
        ContextCompat.registerReceiver(
            this,
            batteryReceiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        ContextCompat.registerReceiver(
            this, localNameReceiver,
            IntentFilter(BluetoothAdapter.ACTION_LOCAL_NAME_CHANGED),
            ContextCompat.RECEIVER_EXPORTED,
        )
        ContextCompat.registerReceiver(
            this, nativeBondReceiver,
            IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED,
        )
        recoverLegacyBluetoothName()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null && !shouldAutoResume(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            actionStop -> stopController()
            else -> {
                startForeground(notificationId, buildNotification())
                foregroundActive = true
                startController()
            }
        }
        return if (_settings.value.autoResume) START_STICKY else START_NOT_STICKY
    }

    override fun onDestroy() {
        stopTransport()
        recoverLegacyBluetoothName()
        unregisterReceiver(localNameReceiver)
        unregisterReceiver(nativeBondReceiver)
        unregisterReceiver(batteryReceiver)
        super.onDestroy()
    }

    /**
     * Capture explicit send intent against this live HID draft and native peer.
     * The closure is consumed once, after all text/lock reports have completed.
     * GATT acknowledgement cannot prove desktop focus or application consumption.
     */
    internal fun prepareSpeechSend(): (() -> Boolean)? {
        if (Looper.myLooper() != handler.looper || !hidActive || !hidEligible() ||
            !_state.value.readiness.nativeControlReady || _settings.value.activeLayer != 0) return null
        val serial = hidSessionSerial
        val generation = nativeReportGeneration
        val peer = connectedDevice?.address ?: return null
        var consumed = false
        return send@{
            if (consumed) return@send false
            consumed = true
            if (Looper.myLooper() != handler.looper || hidActive || hidSessionSerial != serial ||
                nativeReportGeneration != generation || connectedDevice?.address != peer ||
                hidState.value != XasrTextLink.State.Finished || !hidEligible() ||
                !_state.value.readiness.nativeControlReady || _settings.value.activeLayer != 0) return@send false
            sendKey("ACT12", 1)
            sendKey("ACT12", 0)
            true
        }
    }

    fun sendKey(key: String, action: Int, agent: Int? = null) {
        if (Looper.myLooper() != handler.looper) {
            handler.post { sendKey(key, action, agent) }
            return
        }
        if (!nativePresses.admitNative(key, agent, action, hidSending || !_state.value.readiness.nativeControlReady)) return
        nativePresses.nativeAction(key, agent, action)
        val request = buildJsonObject {
            put("method", "v.oai.hid")
            put("params", buildJsonObject {
                put("k", key)
                put("act", action)
                if (agent != null) put("ag", agent)
            })
        }
        sendJson(request.toString())
    }

    /** sendShortcut emits a standard keyboard press or release report for a custom layer key. */
    fun sendShortcut(binding: CustomKeyBinding, pressed: Boolean) {
        if (Looper.myLooper() != handler.looper) {
            handler.post { sendShortcut(binding, pressed) }
            return
        }
        if (!nativePresses.admitShortcut(binding, pressed, hidSending)) return
        cancelPrediction()
        val device = connectedDevice ?: return
        val characteristic = keyboardInputReport ?: return
        if (!keyboardNotificationsEnabled || (pressed && !_state.value.readiness.keyboardReady)) return
        val report = binding.inputReport(pressed)
        characteristic.value = report
        logBluetoothSend(report)
        notifyCharacteristic(device, characteristic, report)
    }

    /** Explicit opt-in Alt+L then Tab; ordinary custom keys still use sendShortcut. */
    fun acceptPrediction() { startAuxiliaryKeyboard(PredictionSequence.Kind.Prediction) }

    /** One Windows Ctrl+period tap, using the same completion-driven neutral barrier. */
    fun openDot() { if (windowsDotShortcutSupported) startAuxiliaryKeyboard(PredictionSequence.Kind.Dot) }

    /** Only the verified Windows host chord; never starts phone capture or sends a prompt. */
    fun openSkydive() { startAuxiliaryKeyboard(PredictionSequence.Kind.Skydive) }

    /** Explicit user tap: select all and backspace in the already focused Windows control. */
    fun clearFocusedByHid(): Boolean {
        if (!startAuxiliaryKeyboard(PredictionSequence.Kind.Clear)) return false
        // The user's clear intent supersedes the previous dictation's completion
        // indicator. This is not confirmation that the host actually cleared.
        hidState.value = XasrTextLink.State.Idle
        hidProgress.value = null
        return true
    }

    private fun startAuxiliaryKeyboard(kind: PredictionSequence.Kind): Boolean {
        if (Looper.myLooper() != handler.looper || !predictionEligible(kind)) return false
        abortXasrText()
        cancelComposerClear()
        // A new auxiliary intent supersedes a different pending gesture.
        // Never start a new press while the earlier one still needs its neutral.
        if (activePrediction?.kind?.let { it != kind } == true) cancelPrediction()
        if (activePrediction != null) return false
        val device = connectedDevice ?: return false
        val characteristic = keyboardInputReport ?: return false
        val sequence = PredictionSequence(kind, SystemClock::elapsedRealtime)
        activePrediction = sequence
        controlNotifications.addLast(predictionNotification(device, characteristic, sequence, sequence.firstStep))
        pumpNotifications()
        return true
    }

    private fun predictionEligible(kind: PredictionSequence.Kind): Boolean =
        !hidSending && predictionReleaseBarrier.canNotify && controllerStarted && _settings.value.activeLayer == 0 &&
            connectedDevice != null && keyboardNotificationsEnabled && _state.value.readiness.keyboardReady &&
            when (kind) {
                PredictionSequence.Kind.Dot -> windowsDotShortcutSupported
                PredictionSequence.Kind.Skydive -> true
                PredictionSequence.Kind.Clear -> !hidActive && !xasrText.active && activeRadial == null
                PredictionSequence.Kind.Prediction ->
                    _settings.value.focusComposerBeforeTab && nativeLink.nativeReady && _state.value.readiness.nativeControlReady
            }

    private fun predictionNotification(
        device: BluetoothDevice, characteristic: BluetoothGattCharacteristic,
        sequence: PredictionSequence, step: PredictionSequence.Step,
    ) = QueuedGattNotification(device, characteristic, step.report(), prediction = PredictionDispatch(sequence, step))

    internal fun cancelPrediction() {
        abortHidText()
        abortXasrText()
        cancelComposerClear()
        val sequence = activePrediction ?: return
        sequence.cancel()
        // If no report went out, nothing needs to be neutralized. Otherwise the
        // current notification completion will schedule release before other controls.
        if (notificationInFlight?.prediction?.sequence !== sequence) {
            controlNotifications.removeIf { it.prediction?.sequence === sequence }
            activePrediction = null
        }
    }

    /** One deliberate current-composer request; never injects a key or sends a prompt. */
    fun clearComposer() {
        if (Looper.myLooper() != handler.looper || !composerEligible() || composerClear.busy) return
        cancelPrediction()
        if (activePrediction != null || activeRadial != null) return
        val request = composerClear.request(micLink.epoch) ?: return
        showComposerResult(ComposerClearStatus.Waiting)
        enqueueComposer(request)
        handler.postDelayed({
            if (composerClear.expire(request)) showComposerResult(ComposerClearStatus.Unconfirmed)
        }, 1_501L)
    }

    private fun composerEligible() = !xasrText.active && controllerStarted && _settings.value.activeLayer == 0 &&
        connectedDevice != null && keyboardNotificationsEnabled && micSubscribed &&
        composerClear.available(micLink.epoch) && predictionReleaseBarrier.canNotify


    // Selected X-ASR mode calls these only from the existing main-handler capture owner.
    // A true response means transport requested, not that a desktop composer is ready.
    internal fun beginXasrText(): Boolean {
        if (Looper.myLooper() != handler.looper || !xasrTransportEligible() || xasrText.active) return false
        cancelPrediction()
        // A periodic HELLO ACK ([0,...]) is not a native microphone recording.
        val nativeAudioInFlight = notificationInFlight?.let { it.audioGeneration != null &&
            it.value.firstOrNull()?.toInt() != 0 } == true
        if (activePrediction != null || activeRadial != null || audioNotifications.isNotEmpty() ||
            nativeAudioInFlight) return false
        if (!xasrText.start(micLink.epoch, micLink.payload)) return false
        syncXasrText()
        refreshReadiness()
        handler.removeCallbacks(xasrTextTimeout)
        handler.postDelayed(xasrTextTimeout, 200L)
        queueNextXasrFrame()
        pumpNotifications()
        return true
    }

    internal fun offerXasrText(text: String, final: Boolean): Boolean {
        if (Looper.myLooper() != handler.looper || !xasrTransportEligible()) {
            if (Looper.myLooper() == handler.looper) abortXasrText()
            return false
        }
        val accepted = xasrText.offer(text, final)
        syncXasrText()
        queueNextXasrFrame()
        pumpNotifications()
        return accepted
    }

    internal fun cancelXasrText() {
        if (Looper.myLooper() != handler.looper) {
            handler.post(::cancelXasrText)
            return
        }
        if (!xasrTransportEligible()) abortXasrText()
        else {
            xasrText.cancel()
            syncXasrText()
            queueNextXasrFrame()
            pumpNotifications()
        }
    }

    private fun xasrTransportEligible() = controllerStarted && _settings.value.activeLayer == 0 &&
        nativeLink.nativeReady && connectedDevice?.bondState == BluetoothDevice.BOND_BONDED && keyboardNotificationsEnabled &&
        micSubscribed && xasrText.available(micLink.epoch, micLink.payload) && predictionReleaseBarrier.canNotify

    private fun queueNextXasrFrame() {
        if (!xasrTransportEligible()) return
        val frame = xasrText.nextFrame() ?: run {
            if (!xasrText.active) syncXasrText()
            return
        }
        if (notificationInFlight?.xasrFrame === frame ||
            controlNotifications.any { it.xasrFrame === frame }) return
        val device = connectedDevice ?: return abortXasrText()
        val characteristic = micNotify ?: return abortXasrText()
        val bytes = frame.bytes()
        if (bytes.size > micLink.payload) return abortXasrText()
        // Never log a text notification through optional raw BLE diagnostics.
        controlNotifications.addLast(QueuedGattNotification(device, characteristic, bytes, xasrFrame = frame))
    }

    private fun syncXasrText() {
        _xasrTextState.value = xasrText.state
        if (!xasrText.active) {
            controlNotifications.removeIf { it.xasrFrame != null }
            handler.removeCallbacks(xasrTextTimeout)
        }
        refreshReadiness()
    }

    private fun abortXasrText() {
        if (!xasrText.active) return
        xasrText.abort()
        syncXasrText()
    }
    private fun enqueueComposer(packet: ComposerClearLink.Packet) {
        val device = connectedDevice ?: return cancelComposerClear()
        val characteristic = micNotify ?: return cancelComposerClear()
        controlNotifications.addLast(QueuedGattNotification(device, characteristic, packet.bytes(), composer = packet))
        pumpNotifications()
    }

    private fun cancelComposerClear() {
        if (_state.value.composerClearStatus == ComposerClearStatus.Waiting) {
            showComposerResult(if (composerClear.dispatchedCommit) ComposerClearStatus.Unconfirmed else ComposerClearStatus.Blocked)
        }
        composerClear.cancel()
        controlNotifications.removeIf { it.composer != null }
    }

    private fun showComposerResult(result: ComposerClearStatus) {
        _state.value = _state.value.copy(composerClearStatus = result)
        if (result != ComposerClearStatus.Waiting && result != ComposerClearStatus.Idle) {
            val receipt = ++composerStatusGeneration
            handler.postDelayed({
                if (receipt == composerStatusGeneration && _state.value.composerClearStatus == result)
                    _state.value = _state.value.copy(composerClearStatus = ComposerClearStatus.Idle)
            }, 4_000L)
        } else composerStatusGeneration++
    }
    private var composerStatusGeneration = 0L

    // Called on the same main owner as the GATT queue. Prioritize key release;
    // only the neutral focus-settling interval may yield to other traffic.
    private fun completePrediction(notification: QueuedGattNotification, success: Boolean, enqueueRejected: Boolean = false): Boolean {
        if (!predictionReleaseBarrier.canNotify) return false
        val dispatch = notification.prediction ?: return true
        val sequence = dispatch.sequence
        if (activePrediction !== sequence || notification.device.address != connectedDevice?.address) return true
        val next = sequence.completed(dispatch.step, success, predictionEligible(sequence.kind), enqueueRejected)
        if (next == null) {
            activePrediction = null
            if (!success && dispatch.step == PredictionSequence.Step.RecoveryRelease) {
                blockPredictionTransport(notification.device, "auxiliary key release failed; disconnecting to clear possible held key")
                return false
            }
            return true
        }
        if (!keyboardNotificationsEnabled && !next.pressed) {
            // Cannot send a release on a revoked keyboard CCCD. Disconnect only
            // when a possibly pressed key cannot be safely neutralized.
            activePrediction = null
            blockPredictionTransport(notification.device, "auxiliary keyboard unsubscribed before release")
            return false
        }
        if (next == PredictionSequence.Step.TabDown) {
            val epoch = transportEpoch
            handler.postDelayed({
                // No modifier is held here. A new controller action cancels this
                // sequence; reconnect, expired timing, or competing queued native
                // controls also prevent a late Tab from landing in another view.
                if (activePrediction !== sequence) return@postDelayed
                if (epoch != transportEpoch || notification.device.address != connectedDevice?.address ||
                    !sequence.maySend(next, predictionEligible(sequence.kind)) ||
                    sendingReports || pendingReports.isNotEmpty() || pendingJoystickJson != null
                ) {
                    cancelPrediction()
                    return@postDelayed
                }
                controlNotifications.addFirst(predictionNotification(
                    notification.device, notification.characteristic, sequence, next,
                ))
                pumpNotifications()
            }, PredictionSequence.focusSettleMs)
        } else {
            controlNotifications.addFirst(predictionNotification(
                notification.device, notification.characteristic, sequence, next,
            ))
        }
        return true
    }

    private fun blockPredictionTransport(device: BluetoothDevice, reason: String) {
        // cancelConnection is asynchronous. Do not let a battery/native/audio
        // producer pump another report while a modifier may remain held.
        predictionReleaseBarrier.requireDisconnect()
        activePrediction?.cancel()
        activePrediction = null
        traceLink(reason)
        gattServer?.cancelConnection(device)
    }

    /** A deliberate direction selection. Keep it in the native FIFO so it cannot
     * interleave with an earlier fragmented RPC. The GATT completion owns neutral. */
    fun sendJoystickPulse(angle: Double) {
        if (Looper.myLooper() != handler.looper || !radialEligible() || angle !in listOf(0.0, .25, .5, .75)) return
        cancelPrediction()
        val pulse = RadialPulse(angle, radialEpoch)
        pendingReports.addLast(NativeReport(pulse.report(RadialPulse.Step.Direction), pulse))
        if (!sendingReports) sendNextReport()
    }

    private fun radialEligible() =
        !hidSending && predictionReleaseBarrier.canNotify && controllerStarted && _settings.value.activeLayer == 0 &&
            connectedDevice != null && inputNotificationsEnabled && _state.value.readiness.nativeControlReady

    private fun completeRadial(notification: QueuedGattNotification, success: Boolean, enqueueRejected: Boolean = false): Boolean {
        val dispatch = notification.radial ?: return true
        if (activeRadial !== dispatch.pulse || notification.device.address != connectedDevice?.address) return true
        return when (dispatch.pulse.completed(dispatch.step, success, enqueueRejected, inputNotificationsEnabled)) {
            RadialPulse.Completion.Done -> {
                // Immediate rejection never accepted the direction for transmission.
                if (dispatch.step == RadialPulse.Step.Direction)
                    notification.characteristic.value = dispatch.pulse.report(RadialPulse.Step.Neutral)
                activeRadial = null
                true
            }
            RadialPulse.Completion.SendNeutral -> {
                val release = RadialDispatch(dispatch.pulse, RadialPulse.Step.Neutral)
                dispatch.pulse.prioritizeNeutral(controlNotifications) { report ->
                    QueuedGattNotification(notification.device, notification.characteristic, report, radial = release)
                }
                true
            }
            RadialPulse.Completion.Disconnect -> {
                activeRadial = null
                blockPredictionTransport(notification.device, "radial neutral unavailable; disconnecting to clear possible held direction")
                false
            }
        }
    }

    fun sendJoystick(angle: Double, distance: Double) {
        if (hidSending) return
        if (distance != 0.0 && !_state.value.readiness.nativeControlReady) return
        if (!codexSessionActive || !inputNotificationsEnabled || connectedDevice == null) return
        cancelPrediction()
        val compactAngle = (angle * joystickPrecision).roundToInt() / joystickPrecision
        val compactDistance = (distance * joystickPrecision).roundToInt() / joystickPrecision
        val request = buildJsonObject {
            put("method", "v.oai.rad")
            put("params", buildJsonObject {
                put("a", compactAngle)
                put("d", compactDistance)
            })
        }
        pendingJoystickJson = request.toString()
        if (!sendingReports) sendNextReport()
    }

    /** updateSettings persists controller options and applies safe connection-mode changes. */
    fun updateSettings(settings: ControllerSettings) {
        val previous = _settings.value
        val normalizedSettings = settings.copy(
            activeLayer = settings.activeLayer.coerceIn(0, CommandKeycap.layerCount - 1),
            codexKeycaps = CommandKeycap.normalizeLayout(settings.codexKeycaps),
            customLayers = CustomKeyBinding.normalizeLayers(settings.customLayers),
        )
        _settings.value = normalizedSettings
        preferences.edit {
            putBoolean(stableConnectionKey, normalizedSettings.stableConnection)
            putBoolean(autoResumeKey, normalizedSettings.autoResume)
            putBoolean(showKeyLabelsKey, normalizedSettings.showKeyLabels)
            putBoolean(bluetoothDataLoggingKey, normalizedSettings.bluetoothDataLogging)
            putBoolean(focusComposerBeforeTabKey, normalizedSettings.focusComposerBeforeTab)
            putInt(activeLayerKey, normalizedSettings.activeLayer)
            putString(codexKeycapsKey, CommandKeycap.encodeLayout(normalizedSettings.codexKeycaps))
            putString(customLayersKey, CustomKeyBinding.encodeLayers(normalizedSettings.customLayers))
            remove(commandKeycapsKey)
            remove(layerKeycapsKey)
        }
        if (previous.activeLayer != normalizedSettings.activeLayer ||
            previous.focusComposerBeforeTab != normalizedSettings.focusComposerBeforeTab) cancelPrediction()
        if (previous.activeLayer != normalizedSettings.activeLayer) radialEpoch++
        if (previous.activeLayer != normalizedSettings.activeLayer && connectedDevice != null && controllerStarted) {
            updateHostPhase()
        }
        if (previous.stableConnection && !normalizedSettings.stableConnection && !controllerStarted) {
            stopTransport()
            recoverLegacyBluetoothName()
            if (foregroundActive) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                foregroundActive = false
            }
            stopSelf()
        }
    }

    /** cycleLayer advances to the next persisted controller layer. */
    fun cycleLayer() {
        val nextLayer = (_settings.value.activeLayer + 1) % CommandKeycap.layerCount
        updateSettings(_settings.value.copy(activeLayer = nextLayer))
    }

    fun stopController() {
        radialEpoch++
        controllerStarted = false
        controllerGeneration++
        cancelPrediction()
        preferences.edit { putBoolean(controllerRunningKey, false) }
        if (_settings.value.stableConnection) {
            stopAdvertising()
            setPhase(
                ControllerPhase.STOPPED,
                message = getString(R.string.service_paused),
            )
            return
        }
        stopTransport()
        recoverLegacyBluetoothName()
        _state.value = ControllerState(
            battery = _state.value.battery,
            isCharging = _state.value.isCharging,
        )
        stopForeground(STOP_FOREGROUND_REMOVE)
        foregroundActive = false
        stopSelf()
    }

    private fun startController() {
        if (controllerStarted) return
        val bluetoothAdapter = adapter
        if (bluetoothAdapter == null || !packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
            fail(getString(R.string.service_ble_unsupported))
            return
        }
        if (!hasBluetoothPermissions()) {
            fail(getString(R.string.service_permission_required))
            return
        }
        if (!bluetoothAdapter.isEnabled) {
            fail(getString(R.string.service_bluetooth_disabled))
            return
        }
        if (bluetoothAdapter.bluetoothLeAdvertiser == null) {
            fail(getString(R.string.service_advertising_unsupported))
            return
        }

        controllerStarted = true
        val generation = ++controllerGeneration
        pruneNativeSubscriptions()
        recoverLegacyBluetoothName()
        preferences.edit { putBoolean(controllerRunningKey, true) }
        if (gattServer != null) {
            if (connectedDevice != null) {
                updateHostPhase()
            } else if (gattReady) {
                startAdvertising()
            } else {
                setPhase(ControllerPhase.STARTING, message = getString(R.string.service_preparing))
            }
            return
        }
        setPhase(ControllerPhase.STARTING, message = getString(R.string.service_preparing))
        // A phone is already a Bluetooth device. Advertise its current system
        // identity without changing its global Classic/LE adapter name.
        openGattServer(generation)
    }

    private fun openGattServer(generation: Long) {
        if (!controllerStarted || generation != controllerGeneration || gattServer != null) return
        gattReady = false
        val epoch = ++transportEpoch
        val server = bluetoothManager.openGattServer(this, gattCallback(epoch))
        if (server == null) {
            fail(getString(R.string.service_gatt_open_failed))
            return
        }
        gattServer = server
        pendingServices.clear()
        pendingServices.addAll(createGattServices())
        addNextService()
    }

    private fun createGattServices(): List<BluetoothGattService> {
        val deviceInfo = BluetoothGattService(deviceInformationServiceUuid, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        deviceInfo.addCharacteristic(readCharacteristic(manufacturerNameUuid, "Work Louder".toByteArray()))
        deviceInfo.addCharacteristic(
            readCharacteristic(
                pnpIdUuid,
                byteArrayOf(0x02, 0x3A, 0x30, 0x60, 0x83.toByte(), 0x05, 0x01) // 0105: keyboard LED output added,
            ),
        )

        val hid = BluetoothGattService(hidServiceUuid, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        hid.addCharacteristic(readCharacteristic(hidInformationUuid, byteArrayOf(0x11, 0x01, 0x00, 0x01),
            BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED))
        hid.addCharacteristic(readCharacteristic(reportMapUuid, HidUnicodeText.map(CodexProtocol.reportMap),
            BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED))
        hid.addCharacteristic(
            BluetoothGattCharacteristic(
                hidControlPointUuid,
                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED,
            ),
        )
        hid.addCharacteristic(
            BluetoothGattCharacteristic(
                protocolModeUuid,
                BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED or BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED,
            ).apply { value = byteArrayOf(0x01) },
        )

        inputReport = BluetoothGattCharacteristic(
            reportUuid,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED,
        ).apply {
            value = ByteArray(CodexProtocol.reportBodySize)
            addDescriptor(
                BluetoothGattDescriptor(
                    clientConfigUuid,
                    BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED,
                ),
            )
            addDescriptor(reportReferenceDescriptor(CodexProtocol.reportId, 0x01))
        }
        keyboardInputReport = BluetoothGattCharacteristic(
            reportUuid,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED,
        ).apply {
            value = ByteArray(CodexProtocol.keyboardReportSize)
            addDescriptor(
                BluetoothGattDescriptor(
                    clientConfigUuid,
                    BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED,
                ),
            )
            addDescriptor(reportReferenceDescriptor(CodexProtocol.keyboardReportId, 0x01))
        }
        outputReport = BluetoothGattCharacteristic(
            reportUuid,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE or
                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED or BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED,
        ).apply {
            value = ByteArray(CodexProtocol.reportBodySize)
            addDescriptor(reportReferenceDescriptor(CodexProtocol.reportId, 0x02))
        }
        hid.addCharacteristic(keyboardInputReport)
        hid.addCharacteristic(inputReport)
        hid.addCharacteristic(outputReport)
        run {
            unicodeInputReport=BluetoothGattCharacteristic(reportUuid,
                BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED).apply {
                    value=ByteArray(2)
                    addDescriptor(BluetoothGattDescriptor(clientConfigUuid,
                        BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED))
                    addDescriptor(reportReferenceDescriptor(HidUnicodeText.id,0x01))
                }
            hid.addCharacteristic(unicodeInputReport)
        }

        keyboardLedOutputReport = BluetoothGattCharacteristic(
            reportUuid,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED or BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED,
        ).apply {
            value = ByteArray(1) // Placeholder for reads, never evidence of host lock state.
            addDescriptor(reportReferenceDescriptor(CodexProtocol.keyboardReportId, 0x02))
        }
        hid.addCharacteristic(keyboardLedOutputReport)

        val battery = BluetoothGattService(batteryServiceUuid, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        batteryLevel = BluetoothGattCharacteristic(
            batteryLevelUuid,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ,
        ).apply {
            value = byteArrayOf(_state.value.battery.toByte())
            addDescriptor(
                BluetoothGattDescriptor(
                    clientConfigUuid,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
                ),
            )
            addDescriptor(
                BluetoothGattDescriptor(
                    characteristicPresentationFormatUuid,
                    BluetoothGattDescriptor.PERMISSION_READ,
                ).apply { value = byteArrayOf(0x04, 0x00, 0xAD.toByte(), 0x27, 0x01, 0x00, 0x00) },
            )
        }
        battery.addCharacteristic(batteryLevel)
        val audio = BluetoothGattService(UUID.fromString("9e6d01b0-b42b-47f4-b688-214b513a1000"), BluetoothGattService.SERVICE_TYPE_PRIMARY)
        micNotify = BluetoothGattCharacteristic(
            UUID.fromString("9e6d01b0-b42b-47f4-b688-214b513a1001"),
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED,
        ).apply {
            addDescriptor(BluetoothGattDescriptor(clientConfigUuid,
                BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED))
        }
        micCommand = BluetoothGattCharacteristic(
            UUID.fromString("9e6d01b0-b42b-47f4-b688-214b513a1002"),
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED,
        )
        audio.addCharacteristic(micNotify)
        audio.addCharacteristic(micCommand)
        return listOf(deviceInfo, hid, battery, audio)
    }

    private fun addNextService() {
        val service = pendingServices.pollFirst()
        if (service == null) {
            gattReady = true
            if (controllerStarted) {
                if (connectedDevice != null) updateHostPhase() else startAdvertising()
            }
            return
        }
        if (gattServer?.addService(service) != true) {
            fail(getString(R.string.service_add_gatt_failed, service.uuid))
        }
    }

    private fun startAdvertising(retry: Boolean = false, omitName: Boolean = false) {
        if (!controllerStarted || !gattReady || connectedDevice != null) return
        val bluetoothAdapter = adapter ?: return fail(getString(R.string.service_adapter_unavailable))
        val advertiser = bluetoothAdapter.bluetoothLeAdvertiser
            ?: return fail(getString(R.string.service_advertiser_unavailable))
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(true)
            .setTimeout(0)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .build()
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(hidServiceUuid))
            .setIncludeTxPowerLevel(false)
            .build()
        val includeName = !omitName && BluetoothAdvertisingName.canInclude(runCatching { bluetoothAdapter.name }.getOrNull())
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(includeName)
            .build()
        val attempt = advertising.begin(retry) ?: return
        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                handler.post {
                    if (!advertising.success(attempt)) {
                        // A stop/restart can race with a late successful OS callback.
                        // This callback belongs to that old attempt only.
                        runCatching { advertiser.stopAdvertising(this) }
                        return@post
                    }
                    advertisedNameIncluded = includeName
                    traceLink("advertising started localNameIncluded=$includeName")
                    if (connectedDevice != null || !controllerStarted) {
                        stopAdvertising()
                        if (controllerStarted) updateHostPhase()
                    } else if (!hostAdmission.hasObserved) setPairingPrompt()
                }
            }

            override fun onStartFailure(errorCode: Int) {
                handler.post {
                    val nameTooLarge = includeName && errorCode == AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE
                    when (advertising.failure(attempt,
                        alreadyStarted = errorCode == AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED,
                        nameTooLarge = nameTooLarge)) {
                        AdvertisingLifecycle.Failure.Ignore -> return@post
                        AdvertisingLifecycle.Failure.Retry -> {
                            traceLink(if (nameTooLarge) "advertising name exceeded stack limit; retry without local name once"
                                else "advertising already started without confirmed active attempt; restarting once")
                            if (advertiseCallback === this) advertiseCallback = null
                            runCatching { advertiser.stopAdvertising(this) }
                            setPhase(ControllerPhase.ADVERTISING, hostName = null,
                                message = getString(R.string.service_advertising_retry), advertisingRecovering = true)
                            val generation = controllerGeneration
                            handler.postDelayed({
                                if (generation == controllerGeneration && advertising.canRetry(attempt))
                                    startAdvertising(retry = true, omitName = omitName || nameTooLarge)
                            }, 200L)
                        }
                        AdvertisingLifecycle.Failure.Fail -> {
                            if (advertiseCallback === this) advertiseCallback = null
                            runCatching { advertiser.stopAdvertising(this) }
                            traceLink("advertising failed status=$errorCode")
                            fail(getString(R.string.service_advertising_failed, errorCode))
                        }
                    }
                }
            }
        }
        advertiseCallback = callback
        try {
            advertiser.startAdvertising(settings, data, scanResponse, callback)
        } catch (e: IllegalStateException) {
            callback.onStartFailure(AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR)
        } catch (e: SecurityException) {
            stopAdvertising()
            fail(getString(R.string.service_permission_required))
        }
    }

    private fun nativeReport(characteristic: BluetoothGattCharacteristic?): NativeControlLink.Report? = when {
        characteristic == null -> null
        characteristic === unicodeInputReport -> NativeControlLink.Report.Unicode
        characteristic === keyboardInputReport -> NativeControlLink.Report.Keyboard
        characteristic === inputReport -> NativeControlLink.Report.Vendor
        characteristic === batteryLevel -> NativeControlLink.Report.Battery
        else -> null
    }

    // Bluetooth Core GATT §3.3.3.3: a bonded client's CCCD persists across
    // connections. Persist only writes observed from that client, not RPC readiness.
    private fun nativeCccdKey(address: String) = "native_cccd_$address"

    private fun pruneNativeSubscriptions() {
        val bonded = adapter?.bondedDevices?.map { it.address } ?: return
        val keys = bonded.flatMap { listOf(nativeCccdKey(it), "audio_cccd_" + it) }.toSet()
        preferences.edit {
            preferences.all.keys.filter { (it.startsWith("native_cccd_") || it.startsWith("audio_cccd_")) && it !in keys }.forEach { remove(it) }
        }
    }

    private fun restoreNativeSubscriptions(device: BluetoothDevice): Int {
        if (device.bondState != BluetoothDevice.BOND_BONDED) {
            preferences.edit { remove(nativeCccdKey(device.address)) }
            return 0
        }
        return preferences.getInt(nativeCccdKey(device.address), 0)
    }

    private fun persistNativeSubscriptions(device: BluetoothDevice) {
        if (device.bondState == BluetoothDevice.BOND_BONDED) {
            preferences.edit { putInt(nativeCccdKey(device.address), nativeLink.subscriptionBits) }
        }
    }

    private fun handleNativeSubscription(
        device: BluetoothDevice,
        requestId: Int,
        descriptor: BluetoothGattDescriptor,
        responseNeeded: Boolean,
        value: ByteArray,
    ) {
        val report = nativeReport(descriptor.characteristic)
        val enabled = value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        val disabled = value.contentEquals(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)
        traceLink("diag subscription req=$requestId role=${report?.name ?: "unknown"} enabled=$enabled disabled=$disabled candidate=${hostAdmission.candidate(device.address) != null} pairingAuthorized=${pairingAuthorized(device)} current=${nativeLink.isCurrent(device.address)}")
        fun reject() {
            if (responseNeeded) diagResponse(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
        }
        if (report == null || (!enabled && !disabled)) { reject(); return }
        if (!nativeLink.isCurrent(device.address)) {
            val peer = hostAdmission.candidate(device.address)
            if (peer == null) { reject(); return }
            // Battery CCCD is not an encrypted HID proof. A pre-pairing disable
            // is also not proof; record only this candidate's own subscription.
            if (report == NativeControlLink.Report.Battery || disabled) {
                peer.subscription(report, enabled)
                if (responseNeeded) diagResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                return
            }
            if (!hostAdmission.hidSubscription(device.address, report, enabled, pairingAuthorized(device))) {
                reject()
                return
            }
            activateHost(device)
        }
        val replies = nativeLink.subscribe(device.address, report, enabled) ?: run {
            traceLink("diag subscription noReply req=$requestId role=${report.name}")
            return
        }
        descriptor.value = value
        persistNativeSubscriptions(device)
        if(!enabled && report == NativeControlLink.Report.Keyboard) abortHidText()
        if (!enabled && (report == NativeControlLink.Report.Vendor || report == NativeControlLink.Report.Keyboard)) cancelPrediction()
        if (report == NativeControlLink.Report.Vendor && !enabled) {
            clearPendingNativeReports()
            micFailureListener?.invoke()
        }
        traceLink("subscription report=${report.name.lowercase()} enabled=$enabled")
        if (responseNeeded) diagResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
        if (controllerStarted) updateHostPhase()
        replies.forEach(::enqueueControlJson)
    }

    private fun clearPendingNativeReports(preserveInput: Boolean = false) {
        nativePresses.reset()
        radialEpoch++
        activeRadial?.let { pulse ->
            inputReport?.value = pulse.report(RadialPulse.Step.Neutral)
            activeRadial = null
            connectedDevice?.let { blockPredictionTransport(it, "radial vendor link revoked before neutral") }
        }
        nativeReportGeneration++
        if (!preserveInput) connectedDevice?.let { hostAdmission.candidate(it.address) }?.apply {
            decoder.reset()
            prepared.reset()
        }
        pendingReports.clear()
        pendingJoystickJson = null
        sendingReports = false
        controlNotifications.removeIf { it.characteristic === inputReport }
    }

    private fun onHostConnected(device: BluetoothDevice) {
        if (hostAdmission.observed(device.address)) return
        // Connection callbacks may also describe unrelated BLE centrals. Do not
        // assign them as the Codex host, stop advertising, or disconnect them.
        val bonded = device.bondState == BluetoothDevice.BOND_BONDED
        val restoredBits = restoreNativeSubscriptions(device)
        if (hostAdmission.connected(device.address, bonded, restoredBits)) activateHost(device)
        else {
            traceLink("unclaimed GATT connection; awaiting encrypted HID interaction")
            if (controllerStarted && connectedDevice == null) showUnclaimedHost(device)
            // Connectable advertising can stop at the controller on connection.
            // Keep the established GATT link, but re-arm only our own advertiser
            // once for a newly observed, unclaimed peer.
            if (controllerStarted && gattReady && connectedDevice == null) {
                stopAdvertising()
                startAdvertising()
            }
        }
    }

    // HID CCCD/output characteristics enforce encryption in the GATT server.
    // BOND_BONDING covers the first valid encrypted write while pairing completes.
    private fun pairingAuthorized(device: BluetoothDevice): Boolean =
        device.bondState == BluetoothDevice.BOND_BONDED || device.bondState == BluetoothDevice.BOND_BONDING

    private fun activateHost(device: BluetoothDevice) {
        check(nativeLink.isCurrent(device.address) && connectedDevice == null)
        traceLink("HID host admitted subscriptions=${nativeLink.subscriptionBits} bonded=${device.bondState == BluetoothDevice.BOND_BONDED}")
        resetNotifications()
        resetMicLink()
        connectedDevice = device
        hostAdmission.candidate(device.address)?.keyboardLeds?.let(::applyKeyboardLeds)
        micSubscribed = device.bondState == BluetoothDevice.BOND_BONDED &&
            preferences.getBoolean("audio_cccd_" + device.address, false)
        micLink.subscription(micSubscribed)
        // The authenticated peer may already have an unfinished RPC or prepared
        // ATT write before subscribing. Keep its exact decoder/buffer on promotion.
        clearPendingNativeReports(preserveInput = true)
        stopAdvertising()
        if (controllerStarted) updateHostPhase() else {
            setPhase(ControllerPhase.STOPPED, device.name ?: getString(R.string.default_host_name),
                getString(R.string.service_paused))
        }
    }

    private fun onHostDisconnected(device: BluetoothDevice) {
        val observed = hostAdmission.observed(device.address)
        if (!hostAdmission.disconnected(device.address)) {
            if (observed && controllerStarted && connectedDevice == null && !hostAdmission.hasObserved) setPairingPrompt()
            return
        }
        if (connectedDevice?.address != device.address) return
        connectedDevice = null
        resetMicLink()
        resetNotifications()
        clearPendingNativeReports()
        if (controllerStarted) {
            setPairingPrompt()
            startAdvertising()
        } else {
            setPhase(ControllerPhase.STOPPED, hostName = null, message = getString(R.string.service_paused))
        }
    }

    private fun setPairingPrompt() {
        val name = runCatching { adapter?.name }.getOrNull()?.takeIf { it.isNotBlank() }
        setPhase(ControllerPhase.ADVERTISING, hostName = null,
            message = when {
                name == null -> getString(R.string.service_pair_system_phone)
                advertisedNameIncluded -> getString(R.string.service_pair_phone_name, name)
                else -> getString(R.string.service_pair_name_omitted, name)
            },
            connectionStage = ControllerConnectionStage.Advertising)
    }

    private fun showUnclaimedHost(device: BluetoothDevice) {
        val pairing = device.bondState == BluetoothDevice.BOND_BONDING
        setPhase(ControllerPhase.ADVERTISING, hostName = null,
            message = getString(if (pairing) R.string.service_pair_in_progress else R.string.service_waiting_encrypted_hid),
            connectionStage = if (pairing) ControllerConnectionStage.Pairing else ControllerConnectionStage.AwaitingHid)
    }

    private fun updateHostPhase() {
        val device = connectedDevice ?: return
        val customLayer = _settings.value.activeLayer > 0
        val readiness = currentReadiness()
        val stage = ControllerConnectionStage.admitted(
            keyboardSubscribed = readiness.keyboardReady,
            vendorSubscribed = inputNotificationsEnabled,
            nativeReady = readiness.nativeControlReady,
        )
        val messageId = when {
            customLayer && readiness.keyboardReady -> R.string.service_custom_layer_connected
            customLayer -> R.string.service_waiting_keyboard_subscription
            stage == ControllerConnectionStage.ControlsReady -> R.string.service_connected
            stage == ControllerConnectionStage.KeyboardReady -> R.string.service_keyboard_waiting_vendor
            stage == ControllerConnectionStage.AwaitingCodex && readiness.keyboardReady -> R.string.service_keyboard_waiting_codex
            stage == ControllerConnectionStage.AwaitingCodex -> R.string.service_waiting_handshake
            else -> R.string.service_waiting_input_subscription
        }
        // Preserve native RPC replies while a custom keyboard layer waits for its own subscription.
        setPhase(
            if (customLayer && readiness.keyboardReady || readiness.nativeControlReady) {
                ControllerPhase.CONNECTED
            } else {
                ControllerPhase.ADVERTISING
            },
            hostName = device.name ?: getString(R.string.default_host_name),
            message = getString(messageId),
            connectionStage = stage,
        )
    }

    private fun preparedFor(device: BluetoothDevice): ByteArrayOutputStream? =
        hostAdmission.outputPeer(device.address, pairingAuthorized(device))?.prepared

    private fun handleOutputWrite(
        device: BluetoothDevice,
        requestId: Int,
        preparedWrite: Boolean,
        responseNeeded: Boolean,
        offset: Int,
        value: ByteArray,
    ) {
        val prepared = preparedFor(device)
        if (prepared == null) {
            if (responseNeeded) diagResponse(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
            return
        }
        var status = BluetoothGatt.GATT_SUCCESS
        if (preparedWrite) {
            if (offset != prepared.size() || prepared.size() + value.size > CodexProtocol.reportBodySize + 1) {
                status = BluetoothGatt.GATT_INVALID_OFFSET
                prepared.reset()
            } else {
                prepared.write(value)
            }
        } else if (offset != 0) {
            status = BluetoothGatt.GATT_INVALID_OFFSET
        } else if (nativeLink.isCurrent(device.address)) {
            outputReport?.value = value
        }
        if (responseNeeded) diagResponse(device, requestId, status, offset, value)
        if (!preparedWrite && status == BluetoothGatt.GATT_SUCCESS) processOutputReport(device, value)
    }

    private fun processOutputReport(device: BluetoothDevice, value: ByteArray) {
        val peerDecoder = hostAdmission.outputPeer(device.address, pairingAuthorized(device))?.decoder ?: return
        logBluetoothReceive(value)
        when (val result = peerDecoder.consume(value)) {
            is DecodeResult.Complete -> {
                logBluetoothReceive(result.json.toString())
                val supported = rpcEngine.isSupportedRequest(result.json)
                if (!nativeLink.isCurrent(device.address)) {
                    if (!hostAdmission.recognizedRpc(device.address, supported, pairingAuthorized(device))) return
                    activateHost(device)
                }
                val wasActive = codexSessionActive
                val reply = rpcEngine.handle(result.json) ?: return
                val replies = nativeLink.receive(device.address, supported, reply)
                if (replies == null) {
                    traceLink("native RPC response queue full or stale")
                    return
                }
                if (!wasActive && codexSessionActive) {
                    traceLink("first supported JSON RPC vendorSubscribed=$inputNotificationsEnabled")
                } else if (!supported && !codexSessionActive) {
                    traceLink("JSON RPC method unsupported; awaiting recognized request")
                }
                if (controllerStarted) updateHostPhase()
                replies.forEach(::enqueueControlJson)
            }
            is DecodeResult.Invalid -> Log.w(logTag, result.reason)
            DecodeResult.Incomplete -> Unit
        }
    }

    private fun sendJson(json: String) {
        if (Looper.myLooper() != handler.looper) {
            handler.post { sendJson(json) }
            return
        }
        cancelPrediction()
        if (!_state.value.readiness.nativeControlReady) return
        enqueueControlJson(json)
    }

    // Real host replies must not depend on the UI readiness flag: subscription can
    // follow a request, and a paused controller still answers the existing HID host.
    private fun enqueueControlJson(json: String) {
        if (!inputNotificationsEnabled || connectedDevice == null) return
        logBluetoothSend(json)
        pendingReports.addAll(CodexProtocol.frame(json).map { NativeReport(it) })
        if (!sendingReports) sendNextReport()
    }

    private fun sendNextReport() {
        if (pendingReports.isEmpty()) {
            pendingJoystickJson?.let { json ->
                pendingReports.addAll(CodexProtocol.frame(json).map { NativeReport(it) })
                pendingJoystickJson = null
            }
        }
        val device = connectedDevice
        val characteristic = inputReport
        val report = pendingReports.pollFirst()
        if (device == null || characteristic == null || report == null || !inputNotificationsEnabled) {
            pendingReports.clear()
            pendingJoystickJson = null
            sendingReports = false
            pumpNotifications()
            return
        }
        sendingReports = true
        if (report.radial == null) {
            characteristic.value = report.value
            logBluetoothSend(report.value)
            notifyCharacteristic(device, characteristic, report.value)
        } else {
            controlNotifications.addLast(QueuedGattNotification(device, characteristic, report.value,
                radial = RadialDispatch(report.radial, RadialPulse.Step.Direction)))
            pumpNotifications()
        }
        val generation = nativeReportGeneration
        handler.postDelayed({
            if (generation == nativeReportGeneration) sendNextReport()
        }, reportDelayMs)
    }

    // Called on the main thread. A full queue is backpressure, not a dropped audio frame.
    override fun enqueueMic(value: ByteArray): Boolean {
        val device = connectedDevice ?: return false
        val characteristic = micNotify ?: return false
        val cancelPacket = value.size == MicPackets.HEADER && value[0].toInt() == MicPackets.CANCEL
        if (xasrText.active || !micSubscribed || micLink.audioPayload < value.size || (!cancelPacket && !state.value.readiness.nativeControlReady) ||
            device.bondState != BluetoothDevice.BOND_BONDED || audioNotifications.size >= 4) return false
        audioNotifications.addLast(QueuedGattNotification(device, characteristic, value.copyOf(), micGeneration))
        pumpNotifications()
        return true
    }

    override fun clearMicQueue() {
        audioNotifications.clear()
    }

    private fun clearMicSessionWork() {
        xasrText.reset()
        syncXasrText()
        cancelComposerClear()
        composerClear.reset()
        micGeneration++
        audioNotifications.clear()
        micFailureListener?.invoke()
    }

    private fun invalidateMicSession() {
        micLink.invalidate()
        readyMicEpoch = 0
        _micReadiness.value = 0
        clearMicSessionWork()
        refreshReadiness()
        handler.removeCallbacks(micLeaseCheck)
    }

    private fun resetMicLink() {
        micSubscribed = false
        micLink.disconnect()
        invalidateMicSession()
    }

    private fun resetNotifications() {
        if (hidActive) {
            if (numLockGate.possibleUnrestoredChange) hidRestoreWarning.mark(hidSessionPeer)
            hidState.value = if (hidTextDispatched) XasrTextLink.State.Unconfirmed else XasrTextLink.State.Cancelled
        }
        numLockGate.resetConnection()
        syncHidLockStatus()
        hidActive=false;hidOutstanding=0;hidSubmitted=0;hidTextDispatched=false;hidSessionPeer=null;hidNextSendAt=0;hidAvailable.value=false;hidProgress.value=null
        hidAcceptedPrefix="";hidFinalReceived=false;hidStreaming=false;hidTerminalAfterRestore=null
        handler.removeCallbacks(hidPacer)
        handler.removeCallbacks(hidLockTimeout)
        abortXasrText()
        activeRadial = null
        activePrediction?.cancel()
        activePrediction = null
        predictionReleaseBarrier.reset()
        controlNotifications.clear()
        streamingHidQueue.clear()
        nativePresses.reset()
        audioNotifications.clear()
        notificationInFlight = null
    }

    // Shared Android GATT server: control messages take precedence over audio.
    private fun pumpNotifications() {
        if (notificationInFlight != null || !predictionReleaseBarrier.canNotify) return
        while (true) {
            // Existing non-keyboard host responses must not sit behind an entire
            // streaming text backlog. One real GATT notification is still in flight.
            val selected = if (hidActive && numLockGate.pending) {
                // Lock reports and non-keyboard control traffic only; no text yet.
                controlNotifications.pollFirst() ?: return
            } else if (hidActive) {
                when (val choice = streamingHidQueue.poll(controlNotifications,
                    SystemClock.elapsedRealtime(), hidNextSendAt)) {
                    is HidStreamingQueue.Choice.Ready -> choice.value
                    is HidStreamingQueue.Choice.Wait -> {
                        handler.removeCallbacks(hidPacer)
                        handler.postDelayed(hidPacer, choice.delayMs)
                        return
                    }
                    HidStreamingQueue.Choice.Empty -> null
                }
            } else controlNotifications.pollFirst()
            val next = selected ?: run {
                if (!micSubscribed || sendingReports || pendingReports.isNotEmpty() || pendingJoystickJson != null) return
                audioNotifications.pollFirst() ?: return
            }
            // A keyboard producer bypassing the active streaming lock must
            // fail closed rather than interleave another chord under Alt.
            if (hidActive && !next.hidText && next.lockStep == null && next.characteristic === keyboardInputReport) {
                forceAbortHidText(disconnect = keyboardMayHold())
                return
            }
            if (next.device.address != connectedDevice?.address) continue
            if (next.hidText && (!hidActive || !hidEligible() ||
                numLockGate.phase != HidNumLockGate.Phase.Ready || numLockGate.observed != true)) {
                forceAbortHidText(disconnect = keyboardMayHold())
                return
            }
            if (next.lockStep != null) {
                if (!hidActive || !hidEligible() || !numLockGate.pending) {
                    forceAbortHidText(disconnect = keyboardMayHold()); return
                }
                if (next.lockStep == HidNumLockGate.Step.Down && !numLockGate.dispatchDown()) {
                    forceAbortHidText(disconnect = keyboardMayHold()); return
                }
            }
            if (next.audioGeneration != null && next.audioGeneration != micGeneration) continue
            next.prediction?.let { dispatch ->
                if (activePrediction !== dispatch.sequence) return@let
                if (!dispatch.sequence.maySend(dispatch.step, predictionEligible(dispatch.sequence.kind))) {
                    activePrediction = null
                }
            }
            if (next.prediction != null && activePrediction !== next.prediction.sequence) continue
            next.radial?.let { radial ->
                if (radial.step == RadialPulse.Step.Direction && radial.pulse.mayStart(radialEligible(), radialEpoch)) activeRadial = radial.pulse
            }
            if (next.radial != null && activeRadial !== next.radial.pulse) continue
            if (next.composer != null && (!composerEligible() || !composerClear.takeNotification(next.composer, micLink.epoch))) continue
            if (next.xasrFrame != null && (!xasrTransportEligible() ||
                !xasrText.take(next.xasrFrame, micLink.epoch, micLink.payload))) {
                syncXasrText()
                continue
            }
            notificationInFlight = next
            if (next.hidText || next.lockStep != null) next.characteristic.value = next.value
            if (next.prediction != null || next.radial != null) {
                next.characteristic.value = next.value
                logBluetoothSend(next.value)
            }
            if (sendNotificationNow(next)) {
                if (next.hidText && next.value.any { it != 0.toByte() }) hidTextDispatched = true
                handler.postDelayed({
                    if (notificationInFlight === next) {
                        traceLink("notification completion timeout")
                        resetMicLink()
                        next.radial?.let { next.characteristic.value = it.pulse.report(RadialPulse.Step.Neutral) }
                        if(next.hidText || next.lockStep != null){forceAbortHidText(disconnect = true)}
                        else if (next.prediction != null || next.radial != null) blockPredictionTransport(next.device, "controlled notification completion timed out")
                        else gattServer?.cancelConnection(next.device)
                    }
                }, 2000L)
                return
            }
            notificationInFlight = null
            if (next.audioGeneration == micGeneration) micFailureListener?.invoke()
            if (next.composer != null) cancelComposerClear()
            if (next.xasrFrame != null) {
                xasrText.completed(next.xasrFrame, false)
                syncXasrText()
            }
            if (!completeNumLock(next,false)) return
            if (!completeHidText(next,false)) return
            if (!completePrediction(next, false, enqueueRejected = true)) return
            if (!completeRadial(next, false, enqueueRejected = true)) return
        }
    }

    private fun sendNotificationNow(notification: QueuedGattNotification): Boolean {
        val server = gattServer ?: return false
        val success = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            server.notifyCharacteristicChanged(notification.device, notification.characteristic, false, notification.value) == BluetoothStatusCodes.SUCCESS
        } else {
            notification.characteristic.value = notification.value
            server.notifyCharacteristicChanged(notification.device, notification.characteristic, false)
        }
        if (!success) traceLink("notification enqueue failed")
        return success
    }

    private fun notifyBatteryLevel() {
        val device = connectedDevice ?: return
        val characteristic = batteryLevel ?: return
        if (!batteryNotificationsEnabled) return
        val value = byteArrayOf(_state.value.battery.toByte())
        characteristic.value = value
        notifyCharacteristic(device, characteristic, value)
    }

    // Metadata only; unlike optional raw BLE logging, never include names,
    // addresses, RPC contents, or user text in diagnostic events.
    private fun traceLink(message: String) {
        Log.i(logTag, "BLE link: $message")
    }

    private fun logBluetoothReceive(value: ByteArray) {
        if (_settings.value.bluetoothDataLogging) Log.d(logTag, "BLE RX: ${value.toHexString()}")
    }

    private fun logBluetoothReceive(json: String) {
        if (_settings.value.bluetoothDataLogging) Log.d(logTag, "BLE RX JSON: $json")
    }

    private fun logBluetoothSend(value: ByteArray) {
        if (_settings.value.bluetoothDataLogging) Log.d(logTag, "BLE TX: ${value.toHexString()}")
    }

    private fun logBluetoothSend(json: String) {
        if (_settings.value.bluetoothDataLogging) Log.d(logTag, "BLE TX JSON: $json")
    }

    private fun ByteArray.toHexString(): String = joinToString(" ") { byte -> "%02X".format(byte.toInt() and 0xFF) }

    private fun notifyCharacteristic(
        device: BluetoothDevice,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
    ) {
        val notification = QueuedGattNotification(device, characteristic, value.copyOf())
        val enqueue = {
            if (device.address == connectedDevice?.address) {
                controlNotifications.addLast(notification)
                pumpNotifications()
            }
        }
        if (Looper.myLooper() == handler.looper) enqueue() else handler.post { enqueue() }
    }

    private fun updateThreadLights(updates: List<Pair<Int, ThreadLight>>) {
        if (updates.isEmpty()) return
        val threads = _state.value.threads.toMutableList()
        updates.forEach { (id, light) -> threads[id] = light }
        _state.value = _state.value.copy(threads = threads)
    }

    private fun updateLightingConfig(ambient: LightingSide?, keys: LightingSide?) {
        _state.value = _state.value.copy(
            ambient = ambient ?: _state.value.ambient,
            keys = keys ?: _state.value.keys,
        )
    }

    private fun characteristicValue(characteristic: BluetoothGattCharacteristic): ByteArray = when (characteristic) {
        unicodeInputReport -> characteristic.value ?: ByteArray(2)
        keyboardInputReport -> characteristic.value ?: ByteArray(CodexProtocol.keyboardReportSize)
        keyboardLedOutputReport -> characteristic.value ?: ByteArray(1)
        inputReport -> characteristic.value ?: ByteArray(CodexProtocol.reportBodySize)
        outputReport -> characteristic.value ?: ByteArray(CodexProtocol.reportBodySize)
        batteryLevel -> byteArrayOf(_state.value.battery.toByte())
        else -> characteristic.value ?: byteArrayOf()
    }

    /** Staging-only GATT metadata: no addresses, identities, report payloads, or user text. */
    private fun diagChar(ch: BluetoothGattCharacteristic?): String {
        val role = when {
            ch == null -> "none"
            ch === keyboardInputReport -> "keyboardInput"
            ch === keyboardLedOutputReport -> "keyboardLedOutput"
            ch === inputReport -> "vendorInput"
            ch === outputReport -> "vendorOutput"
            ch === unicodeInputReport -> "unicodeInput"
            ch === batteryLevel -> "battery"
            else -> "other"
        }
        return "charUuid=${ch?.uuid} charInstance=${ch?.instanceId} role=$role"
    }

    private fun diagResponse(device: BluetoothDevice, requestId: Int, status: Int, offset: Int, value: ByteArray?): Boolean? {
        val t = SystemClock.elapsedRealtime()
        val sent = gattServer?.sendResponse(device, requestId, status, offset, value)
        traceLink("diag response req=$requestId status=$status offset=$offset len=${value?.size ?: 0} sent=$sent elapsedMs=${SystemClock.elapsedRealtime() - t}")
        return sent
    }

    private fun sendReadResponse(device: BluetoothDevice, requestId: Int, offset: Int, value: ByteArray) {
        if (offset > value.size) {
            diagResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
            return
        }
        diagResponse(
            device,
            requestId,
            BluetoothGatt.GATT_SUCCESS,
            offset,
            value.copyOfRange(offset, value.size),
        )
    }

    private fun reportReferenceDescriptor(reportId: Int, type: Int) = BluetoothGattDescriptor(
        reportReferenceUuid,
        BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED,
    ).apply { value = byteArrayOf(reportId.toByte(), type.toByte()) }

    private fun readCharacteristic(uuid: UUID, value: ByteArray,
        permission: Int = BluetoothGattCharacteristic.PERMISSION_READ) = BluetoothGattCharacteristic(
        uuid,
        BluetoothGattCharacteristic.PROPERTY_READ,
        permission,
    ).apply { this.value = value }

    private fun stopTransport() {
        ++transportEpoch
        ++controllerGeneration
        gattReady = false
        hostAdmission.reset()
        clearPendingNativeReports()
        resetMicLink()
        resetNotifications()
        micNotify = null
        micCommand = null
        handler.removeCallbacksAndMessages(null)
        nameRestoreRequested = false
        stopAdvertising()
        connectedDevice?.let { gattServer?.cancelConnection(it) }
        connectedDevice = null
        gattServer?.clearServices()
        gattServer?.close()
        gattServer = null
        keyboardInputReport = null
        keyboardLedOutputReport = null
        unicodeInputReport = null
        inputReport = null
        outputReport = null
        batteryLevel = null
        pendingReports.clear()
        pendingJoystickJson = null
        pendingServices.clear()
        sendingReports = false
    }

    private fun stopAdvertising() {
        val callback = advertiseCallback
        advertiseCallback = null
        advertising.stop()
        if (callback != null) runCatching { adapter?.bluetoothLeAdvertiser?.stopAdvertising(callback) }
    }

    private fun currentReadiness(): ControllerReadiness = ControllerReadiness.fromLink(
        controllerStarted = controllerStarted,
        bluetoothLinked = connectedDevice != null,
        vendorSubscribed = inputNotificationsEnabled,
        codexHandshake = codexSessionActive,
        keyboardSubscribed = keyboardNotificationsEnabled,
        receiverHandshake = micSubscribed && micLink.audioPayload >= MicPackets.MIN_LINK_PAYLOAD,
    ).copy(composerClearAvailable = composerEligible())

    private fun refreshReadiness() {
        _state.value = _state.value.copy(readiness = currentReadiness())
        _xasrTextAvailable.value = xasrTransportEligible()
        refreshHidText()
    }

    private fun setPhase(
        phase: ControllerPhase,
        hostName: String? = _state.value.hostName,
        message: String? = null,
        advertisingRecovering: Boolean = false,
        connectionStage: ControllerConnectionStage = when (phase) {
            ControllerPhase.STOPPED -> ControllerConnectionStage.Offline
            ControllerPhase.STARTING -> ControllerConnectionStage.RegisteringServices
            ControllerPhase.ADVERTISING -> ControllerConnectionStage.Advertising
            ControllerPhase.CONNECTED -> ControllerConnectionStage.ControlsReady
            ControllerPhase.ERROR, ControllerPhase.UNSUPPORTED -> ControllerConnectionStage.Failed
        },
    ) {
        _state.value = _state.value.copy(phase = phase, hostName = hostName, message = message,
            readiness = currentReadiness(), advertisingRecovering = advertisingRecovering, connectionStage = connectionStage)
        _xasrTextAvailable.value = xasrTransportEligible()
        refreshHidText()
        updateNotification()
    }

    private fun fail(message: String) {
        controllerStarted = false
        preferences.edit { putBoolean(controllerRunningKey, false) }
        stopTransport()
        recoverLegacyBluetoothName()
        setPhase(ControllerPhase.ERROR, hostName = null, message = message)
        stopForeground(STOP_FOREGROUND_REMOVE)
        foregroundActive = false
        stopSelf()
    }

    private fun hasBluetoothPermissions(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
    }

    private fun loadSettings(): ControllerSettings {
        val legacyLayers = preferences.getString(layerKeycapsKey, null)
        val legacyFirstLayer = legacyLayers?.substringBefore(';')
        val codexKeycaps = CommandKeycap.decodeLayout(
            preferences.getString(codexKeycapsKey, null)
                ?: legacyFirstLayer
                ?: preferences.getString(commandKeycapsKey, null),
        )
        return ControllerSettings(
            stableConnection = preferences.getBoolean(stableConnectionKey, false),
            autoResume = preferences.getBoolean(autoResumeKey, false),
            showKeyLabels = preferences.getBoolean(showKeyLabelsKey, true),
            bluetoothDataLogging = preferences.getBoolean(bluetoothDataLoggingKey, false),
            focusComposerBeforeTab = preferences.getBoolean(focusComposerBeforeTabKey, true),
            activeLayer = preferences.getInt(activeLayerKey, 0).coerceIn(0, CommandKeycap.layerCount - 1),
            codexKeycaps = codexKeycaps,
            customLayers = CustomKeyBinding.decodeLayers(preferences.getString(customLayersKey, null)),
        )
    }

    // Migrate only a legacy name we have evidence the old app changed. Never
    // claim the current adapter name or overwrite an independently renamed phone.
    private fun recoverLegacyBluetoothName(request: Boolean = true) {
        if (!hasBluetoothPermissions()) return
        val bluetoothAdapter = adapter ?: return
        if (!runCatching { bluetoothAdapter.isEnabled }.getOrDefault(false)) return
        val decision = LegacyBluetoothNameRecovery.decide(
            preferences.getBoolean(renameActiveKey, false),
            preferences.getString(originalNameKey, null),
            runCatching { bluetoothAdapter.name }.getOrNull(),
        )
        when (decision) {
            LegacyBluetoothNameRecovery.Decision.NoRecord -> Unit
            LegacyBluetoothNameRecovery.Decision.KeepRecord -> Unit
            LegacyBluetoothNameRecovery.Decision.ClearRecord -> {
                clearSavedBluetoothName()
                nameRestoreRequested = false
            }
            is LegacyBluetoothNameRecovery.Decision.Restore -> {
                if (!request || nameRestoreRequested) return
                nameRestoreRequested = runCatching { bluetoothAdapter.setName(decision.name) }.getOrDefault(false)
                // setName true means accepted, not necessarily applied. Keep the
                // record until the actual adapter name is independently observed.
                if (nameRestoreRequested) recoverLegacyBluetoothName(request = false)
                else traceLink("legacy Bluetooth name recovery request failed; retained original")
            }
        }
    }

    private val localNameReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_LOCAL_NAME_CHANGED || !hasBluetoothPermissions()) return
            // The broadcast is a signal, not trusted name data. Read the adapter.
            recoverLegacyBluetoothName(request = false)
            if (controllerStarted && gattReady && connectedDevice == null) {
                stopAdvertising()
                startAdvertising()
            }
        }
    }

    private fun clearSavedBluetoothName() {
        preferences.edit {
            remove(originalNameKey)
            remove(renameActiveKey)
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            notificationChannelId,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val controllerAction = if (controllerStarted) actionStop else actionStart
        val controllerActionIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, CodexMicroService::class.java).setAction(controllerAction),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val text = _state.value.message ?: when (_state.value.phase) {
            ControllerPhase.CONNECTED -> getString(
                R.string.notification_connected,
                _state.value.hostName ?: getString(R.string.default_host_name),
            )
            ControllerPhase.ADVERTISING -> getString(R.string.notification_waiting_connection)
            ControllerPhase.STOPPED -> getString(R.string.service_paused)
            else -> getString(R.string.notification_running)
        }
        return NotificationCompat.Builder(this, notificationChannelId)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.controller_name))
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                0,
                getString(if (controllerStarted) R.string.notification_stop else R.string.notification_start),
                controllerActionIntent,
            )
            .build()
    }

    private fun updateNotification() {
        if (!foregroundActive) return
        getSystemService(NotificationManager::class.java).notify(notificationId, buildNotification())
    }

    inner class LocalBinder : Binder() {
        fun service(): CodexMicroService = this@CodexMicroService
    }

    companion object {
        const val actionStart = "com.patchself.codexmacro.action.START"
        const val actionStop = "com.patchself.codexmacro.action.STOP"

        private const val logTag = "CodexMicroService"
        private const val notificationChannelId = "codex_micro_controller"
        private const val notificationId = 6
        private const val preferencesName = "codex_micro_service"
        private const val originalNameKey = "original_bluetooth_name"
        private const val renameActiveKey = "rename_active"
        private const val stableConnectionKey = "stable_connection"
        private const val autoResumeKey = "auto_resume"
        private const val showKeyLabelsKey = "show_key_labels"
        private const val bluetoothDataLoggingKey = "bluetooth_data_logging"
        private const val focusComposerBeforeTabKey = "focus_composer_before_tab"
        private const val commandKeycapsKey = "command_keycaps"
        private const val activeLayerKey = "active_layer"
        private const val layerKeycapsKey = "layer_keycaps"
        private const val codexKeycapsKey = "codex_keycaps"
        private const val customLayersKey = "custom_layers"
        private const val controllerRunningKey = "controller_running"
        private const val reportDelayMs = 4L
        private const val joystickPrecision = 1000.0

        private val deviceInformationServiceUuid = uuid(0x180A)
        private val manufacturerNameUuid = uuid(0x2A29)
        private val pnpIdUuid = uuid(0x2A50)
        private val hidServiceUuid = uuid(0x1812)
        private val hidInformationUuid = uuid(0x2A4A)
        private val reportMapUuid = uuid(0x2A4B)
        private val hidControlPointUuid = uuid(0x2A4C)
        private val reportUuid = uuid(0x2A4D)
        private val protocolModeUuid = uuid(0x2A4E)
        private val batteryServiceUuid = uuid(0x180F)
        private val batteryLevelUuid = uuid(0x2A19)
        private val clientConfigUuid = uuid(0x2902)
        private val characteristicPresentationFormatUuid = uuid(0x2904)
        private val reportReferenceUuid = uuid(0x2908)

        private fun uuid(value: Int): UUID = UUID.fromString(
            "0000${value.toString(16).padStart(4, '0')}-0000-1000-8000-00805f9b34fb",
        )

        internal fun shouldAutoResume(context: Context): Boolean {
            val preferences = context.getSharedPreferences(preferencesName, MODE_PRIVATE)
            return preferences.getBoolean(autoResumeKey, false) &&
                preferences.getBoolean(controllerRunningKey, false)
        }
    }
}
