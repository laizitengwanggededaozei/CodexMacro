package com.patchself.codexmacro

import android.Manifest
import android.app.AlertDialog
import com.patchself.codexmacro.audio.PhoneMic
import com.patchself.codexmacro.audio.asr.VoiceBackend
import com.patchself.codexmacro.audio.asr.XasrModelStore
import com.patchself.codexmacro.audio.asr.XasrWarmModel
import com.patchself.codexmacro.bluetooth.XasrTextLink
import java.io.File
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.IBinder
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import com.patchself.codexmacro.bluetooth.CodexMicroService
import com.patchself.codexmacro.bluetooth.ControllerSettings
import com.patchself.codexmacro.protocol.ControllerState
import com.patchself.codexmacro.ui.CodexMicroApp
import com.patchself.codexmacro.ui.MicPhase
import com.patchself.codexmacro.ui.MicPresentation
import com.patchself.codexmacro.ui.MicTouch
import com.patchself.codexmacro.ui.MicGesture
import com.patchself.codexmacro.ui.theme.CodexMacroTheme

class MainActivity : ComponentActivity() {
    private val boundService = mutableStateOf<CodexMicroService?>(null)
    private var isBound = false
    private var pendingStart = false
    private val hidExperimentEnabled get() = resources.getBoolean(R.bool.hid_unicode_experiment)
    private lateinit var phoneMic: PhoneMic
    private val micStatus = mutableStateOf("idle")
    private val usePhoneMic = mutableStateOf(true)
    private val localMode = mutableStateOf(false)
    private val micGesture = MicGesture()
    private var micPress = false
    private var hostMicService: CodexMicroService? = null
    private val micTimer = Handler(Looper.getMainLooper())
    private val hostMicTimeout = Runnable { micGesture.reset(); stopMic() }
    private val micHeld = mutableStateOf(false)
    private val hapticsEnabled = mutableStateOf(true)
    private val micPermissions = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        micStatus.value = if (it) "idle" else "permission"
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            boundService.value = (binder as? CodexMicroService.LocalBinder)?.service()
            isBound = boundService.value != null
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            cancelMic()
            boundService.value = null
            isBound = false
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        if (pendingStart) ensureReadyAndStart()
    }

    private val bluetoothLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (pendingStart && result.resultCode == Activity.RESULT_OK) ensureReadyAndStart()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        phoneMic = PhoneMic(this) {
            micStatus.value = it
            if (it !in listOf("connecting", "recording", "headset_recording", "draining")) {
                micGesture.reset()
                micPress = false
                if (hostMicService == null) micHeld.value = false
            }
        }
        usePhoneMic.value = phoneMic.enabled
        localMode.value = phoneMic.voiceBackend == VoiceBackend.XasrLocal
        if (localMode.value) XasrWarmModel.select(this)
        hapticsEnabled.value = getSharedPreferences("controller_ui", MODE_PRIVATE).getBoolean("haptics_enabled", true)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            CodexMacroTheme {
                val service = boundService.value
                val state = if (service != null) {
                    val currentState by service.state.collectAsState()
                    currentState
                } else {
                    ControllerState()
                }
                val settings = if (service != null) {
                    val currentSettings by service.settings.collectAsState()
                    currentSettings
                } else {
                    ControllerSettings()
                }
                val audioPayload = if (service != null) {
                    val value by service.micReadiness.collectAsState()
                    value
                } else 0
                LaunchedEffect(audioPayload >= 120) {
                    if (audioPayload >= 120 && micStatus.value in listOf("pair", "error")) micStatus.value = "idle"
                }
                val recordingLink = if(hidExperimentEnabled && localMode.value) state.readiness.bluetoothLinked else state.readiness.nativeControlReady
                LaunchedEffect(recordingLink, settings.activeLayer) {
                    if (!recordingLink || settings.activeLayer != 0) cancelMic()
                }
                val warm by XasrWarmModel.state.collectAsState()
                val localPeer = if (service != null) {
                    val selected=if(hidExperimentEnabled) service.hidExperimentTransport else service.xasrTransport
                    val available by selected.available.collectAsState(); available
                } else false
                val textState = if (service != null) {
                    val selected=if(hidExperimentEnabled) service.hidExperimentTransport else service.xasrTransport
                    val stage by selected.state.collectAsState(); stage
                } else XasrTextLink.State.Idle
                val localDetail = if (localMode.value) localMicDetail(warm, localPeer, textState) else null
                val presentation = MicPresentation(
                    phase = when (micStatus.value) {
                        "connecting" -> MicPhase.Connecting
                        "recording" -> MicPhase.RecordingPhone
                        "headset_recording" -> MicPhase.RecordingHeadset
                        "draining" -> MicPhase.Draining
                        "pair" -> MicPhase.Pair
                        "permission" -> MicPhase.Permission
                        "error", "asr_unconfirmed", "asr_blocked" -> MicPhase.Error
                        "headset_error" -> MicPhase.HeadsetError
                        else -> MicPhase.Idle
                    },
                    phoneInput = usePhoneMic.value,
                    keyHeld = micHeld.value,
                    localMode = localMode.value,
                    localReady = localPeer && warm.phase == XasrWarmModel.Phase.Ready,
                    localDetail = localDetail,
                )
                CodexMicroApp(
                    state = state,
                    micPresentation = presentation,
                    hapticsEnabled = hapticsEnabled.value,
                    liveHapticsAllowed = {
                        hapticsEnabled.value && !micHeld.value && micStatus.value !in
                            listOf("connecting", "recording", "headset_recording", "draining")
                    },
                    onHapticsChange = { enabled ->
                        hapticsEnabled.value = enabled
                        getSharedPreferences("controller_ui", MODE_PRIVATE).edit().putBoolean("haptics_enabled", enabled).apply()
                    },
                    settings = settings,
                    onSettingsChange = { if (it.activeLayer != settings.activeLayer) cancelMic(); service?.updateSettings(it) },
                    onStart = {
                        pendingStart = true
                        ensureReadyAndStart()
                    },
                    onStop = { cancelMic(); micStatus.value = "idle"; service?.stopController() },
                    onOpenBluetoothSettings = {
                        startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                    },
                    onKey = { key, action, agent -> service?.sendKey(key, action, agent) },
                    onMicToggle = { micGesture.reset(); toggleMic(service) },
                    onMicTouch = { touch ->
                        when (touch) {
                            MicTouch.Down -> micGesture.down(micHeld.value, { toggleMic(service); micHeld.value }, { toggleMic(service) })
                            MicTouch.ShortUp -> micGesture.up(false, ::stopMic)
                            MicTouch.LongUp -> micGesture.up(true, ::stopMic)
                            MicTouch.Cancel -> micGesture.cancel { cancelMic() }
                        }
                    },
                    onMicCancel = { cancelMic() },
                    onOpenMicSettings = { openMicSettings() },
                    onOpenHidExperiment = if(hidExperimentEnabled) ({ openHidExperiment(service) }) else null,
                    onShortcut = { binding, pressed -> service?.sendShortcut(binding, pressed) },
                    onAcceptPrediction = { service?.acceptPrediction() },
                    onOpenDot = { service?.openDot() },
                    onOpenSkydive = {
                        if (!phoneMic.isBusy && !micHeld.value && micStatus.value !in
                            listOf("connecting", "recording", "headset_recording", "draining"))
                            service?.openSkydive()
                    },
                    hidClear = hidExperimentEnabled && localMode.value,
                    onClearComposer = {
                        if (!phoneMic.isBusy && !micHeld.value && micStatus.value !in
                            listOf("connecting", "recording", "headset_recording", "draining")) {
                            if (hidExperimentEnabled && localMode.value) service?.clearFocusedByHid()
                            else service?.clearComposer()
                        }
                    },
                    onCancelPrediction = { service?.cancelPrediction() },
                    onJoystick = { angle, distance -> service?.sendJoystick(angle, distance) },
                    onJoystickPulse = { angle -> service?.sendJoystickPulse(angle) },
                    onCycleLayer = { cancelMic(); service?.cycleLayer() },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        bindControllerService()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) cancelMic()
    }

    override fun onPause() {
        boundService.value?.cancelPrediction()
        cancelMic()
        super.onPause()
    }

    override fun onStop() {
        cancelMic()
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
            boundService.value = null
        }
        super.onStop()
    }

    private fun toggleMic(service: CodexMicroService?) {
        if (micHeld.value) {
            // Native stop preserves its original arbitration. Local stop must finish
            // the owned text transaction rather than aborting it via cancelPrediction.
            if (!localMode.value) service?.cancelPrediction()
            stopMic()
            return
        }
        service?.cancelPrediction()
        if (service == null || (!(hidExperimentEnabled && localMode.value) && !service.state.value.readiness.nativeControlReady) ||
            service.settings.value.activeLayer != 0 || micStatus.value == "draining") return
        if (phoneMic.isBusy) { micStatus.value = "error"; return }
        if (localMode.value) {
            if (XasrWarmModel.state.value.phase != XasrWarmModel.Phase.Ready) {
                when (XasrWarmModel.state.value.phase) {
                    XasrWarmModel.Phase.DownloadRequired, XasrWarmModel.Phase.Error, XasrWarmModel.Phase.Idle -> offerLocalDownload()
                    else -> Unit
                }
                return
            }
            val selected=if(hidExperimentEnabled) service.hidExperimentTransport else service.xasrTransport
            if (!selected.available.value) { micStatus.value = "asr_pair"; return }
            if (!requestMicPermissions()) { micStatus.value = "permission"; return }
            if (phoneMic.pressLocal(service, selected)) {
                micPress = true
                micHeld.value = true
            }
        } else if (phoneMic.enabled) {
            if (!requestMicPermissions()) { micStatus.value = "permission"; return }
            if (phoneMic.press(service) { act -> service.sendKey("ACT10", act, null) }) {
                micPress = true
                micHeld.value = true
            }
        } else {
            hostMicService = service
            micHeld.value = true
            service.sendKey("ACT10", 1, null)
            micTimer.removeCallbacks(hostMicTimeout)
            micTimer.postDelayed(hostMicTimeout, 120_000)
        }
    }

    private fun stopMic() {
        micTimer.removeCallbacks(hostMicTimeout)
        micHeld.value = false
        if (micPress) { micPress = false; phoneMic.release() }
        hostMicService?.sendKey("ACT10", 0, null)
        hostMicService = null
    }

    private fun cancelMic(removeOwnedText: Boolean = false) {
        micGesture.reset()
        micTimer.removeCallbacks(hostMicTimeout)
        micPress = false
        micHeld.value = false
        if (::phoneMic.isInitialized) phoneMic.cancel(removeOwnedText)
        hostMicService?.sendKey("ACT10", 0, null)
        hostMicService = null
    }

    private fun requestMicPermissions(): Boolean {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) return true
        micPermissions.launch(Manifest.permission.RECORD_AUDIO)
        return false
    }

    private fun openMicSettings() {
        cancelMic()
        val choices = arrayOf(getString(R.string.phone_mic_host), getString(R.string.phone_mic_phone),
            if(hidExperimentEnabled) "X-ASR｜免 EXE HID 实验（停止后传最终文字）" else getString(R.string.asr_local_mode))
        AlertDialog.Builder(this).setTitle(R.string.phone_mic_settings)
            .setSingleChoiceItems(choices, if (localMode.value) 2 else if (phoneMic.enabled) 1 else 0) { dialog, which ->
                dialog.dismiss()
                localMode.value = which == 2
                phoneMic.voiceBackend = if (localMode.value) VoiceBackend.XasrLocal else VoiceBackend.NativeCodex
                phoneMic.enabled = which != 0
                usePhoneMic.value = phoneMic.enabled
                micStatus.value = "idle"
                if (localMode.value) {
                    val marker = File(noBackupFilesDir, "xasr-models/${XasrModelStore.version}/.verified")
                    XasrWarmModel.select(this)
                    if (!marker.isFile || XasrWarmModel.state.value.phase in
                        setOf(XasrWarmModel.Phase.DownloadRequired, XasrWarmModel.Phase.Error)) offerLocalDownload()
                } else {
                    XasrWarmModel.deselect()
                    if (phoneMic.enabled) requestMicPermissions()
                }
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun openHidExperiment(service:CodexMicroService?) {
        cancelMic()
        AlertDialog.Builder(this).setTitle("HID 实验：仅空白测试窗口")
            .setMessage((service?.hidStatus() ?: "无连接")+"\n先在电脑打开空白记事本并停止 EXE；只有 ASCII 成功才比较 Unicode。不会自动发送。")
            .setNeutralButton("ASCII") { _,_-> android.widget.Toast.makeText(this,if(service?.hidFixedSample(false)==true) "开始发送 ASCII；查看电脑" else "Keyboard 未订阅或忙",android.widget.Toast.LENGTH_LONG).show() }
            .setPositiveButton("Unicode") { _,_-> android.widget.Toast.makeText(this,if(service?.hidFixedSample(true)==true) "开始发送 Unicode；查看电脑" else "Unicode 未订阅或忙",android.widget.Toast.LENGTH_LONG).show() }
            .setNegativeButton("关闭",null).show()
    }

    private fun offerLocalDownload() {
        AlertDialog.Builder(this).setTitle(R.string.asr_local_mode)
            .setMessage(R.string.asr_download_explanation)
            .setPositiveButton(R.string.asr_download_action) { _, _ ->
                if (localMode.value) XasrWarmModel.select(this, download = true)
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun localMicDetail(warm: XasrWarmModel.Snapshot, peer: Boolean,
        text: XasrTextLink.State): String = when {
        micStatus.value == "permission" -> getString(R.string.status_mic_permission)
        micStatus.value == "headset_error" -> getString(R.string.phone_mic_headset_error)
        micStatus.value == "asr_blocked" -> getString(R.string.asr_target_blocked)
        micStatus.value == "asr_unconfirmed" -> getString(R.string.asr_unconfirmed)
        micStatus.value == "error" -> getString(R.string.phone_mic_error)
        micStatus.value == "draining" -> getString(R.string.asr_finishing)
        micStatus.value in listOf("recording", "headset_recording") -> getString(R.string.asr_recording)
        micStatus.value == "connecting" -> getString(R.string.asr_connecting)
        warm.phase == XasrWarmModel.Phase.Downloading -> warm.percent?.let { getString(R.string.asr_progress, it) }
            ?: getString(R.string.asr_downloading)
        warm.phase in setOf(XasrWarmModel.Phase.Checking, XasrWarmModel.Phase.Warming) -> getString(R.string.asr_warming)
        warm.phase == XasrWarmModel.Phase.Error -> getString(R.string.asr_setup_error)
        warm.phase != XasrWarmModel.Phase.Ready -> getString(R.string.asr_download_required)
        !peer -> if(hidExperimentEnabled) "等待 Windows Unicode HID 订阅（不是 EXE 握手）" else getString(R.string.asr_receiver_waiting)
        hidExperimentEnabled && text == XasrTextLink.State.Finished -> "HID 报告传输完成；请检查电脑实际文字"
        hidExperimentEnabled -> "免 EXE HID 实验：停止后传最终文字"
        text == XasrTextLink.State.Blocked -> getString(R.string.asr_target_blocked)
        text == XasrTextLink.State.Unconfirmed -> getString(R.string.asr_unconfirmed)
        else -> getString(R.string.asr_ready)
    }

    private fun ensureReadyAndStart() {
        val missingPermissions = requiredBluetoothPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missingPermissions.isNotEmpty()) {
            val requested = missingPermissions.toMutableList()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                requested += Manifest.permission.POST_NOTIFICATIONS
            }
            permissionLauncher.launch(requested.toTypedArray())
            return
        }

        val adapter = getSystemService(android.bluetooth.BluetoothManager::class.java).adapter
        if (!adapter.isEnabled) {
            bluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }

        pendingStart = false
        ContextCompat.startForegroundService(
            this,
            Intent(this, CodexMicroService::class.java).setAction(CodexMicroService.actionStart),
        )
        bindControllerService()
    }

    private fun requiredBluetoothPermissions(): List<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
        } else {
            emptyList()
        }

    private fun bindControllerService() {
        if (isBound) return
        isBound = bindService(
            Intent(this, CodexMicroService::class.java),
            serviceConnection,
            Context.BIND_AUTO_CREATE,
        )
    }
}
