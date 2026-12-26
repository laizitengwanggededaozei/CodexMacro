package com.patchself.codexmacro

import android.Manifest
import android.app.AlertDialog
import com.patchself.codexmacro.audio.PhoneMic
import com.patchself.codexmacro.audio.asr.XasrWarmModel
import com.patchself.codexmacro.bluetooth.XasrTextLink
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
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
import com.patchself.codexmacro.bluetooth.HexExperiment
import com.patchself.codexmacro.bluetooth.HexExperimentMode
import com.patchself.codexmacro.bluetooth.HexExperimentPace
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
    private lateinit var phoneMic: PhoneMic
    private val micStatus = mutableStateOf("idle")
    private val micPreview = mutableStateOf("")
    private val micPreviewFinal = mutableStateOf(false)
    private val micGesture = MicGesture()
    private var micPress = false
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
                micHeld.value = false
            }
        }
        phoneMic.onLocalPreview = { text, final ->
            micPreview.value = text
            micPreviewFinal.value = final
        }
        phoneMic.selectProductVoice()
        // Warm an already-installed model; no download occurs without an explicit user action.
        XasrWarmModel.select(this)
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
                val warm by XasrWarmModel.state.collectAsState()
                val localPeer = if (service != null) {
                    val available by service.hidTextTransport.available.collectAsState()
                    available
                } else false
                val textState = if (service != null) {
                    val stage by service.hidTextTransport.state.collectAsState()
                    stage
                } else XasrTextLink.State.Idle
                LaunchedEffect(localPeer, settings.activeLayer) {
                    if (!localPeer || settings.activeLayer != 0) cancelMic()
                }
                val textProgress = if (service != null) {
                    val progress by service.hidTextProgress.collectAsState()
                    progress
                } else null
                val localDetail = localMicDetail(warm, localPeer, textState, textProgress)
                val presentation = MicPresentation(
                    phase = when (micStatus.value) {
                        "connecting" -> MicPhase.Connecting
                        "recording" -> MicPhase.RecordingPhone
                        "headset_recording" -> MicPhase.RecordingHeadset
                        "draining" -> MicPhase.Draining
                        "pair", "asr_pair" -> MicPhase.Pair
                        "permission" -> MicPhase.Permission
                        "error", "asr_unconfirmed", "asr_blocked" -> MicPhase.Error
                        "headset_error" -> MicPhase.HeadsetError
                        else -> MicPhase.Idle
                    },
                    phoneInput = true,
                    keyHeld = micHeld.value,
                    localMode = true,
                    localReady = localPeer,
                    localDetail = localDetail,
                    previewText = micPreview.value,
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
                    onMicTouch = { touch ->
                        when (touch) {
                            MicTouch.Down -> micGesture.down(micHeld.value) { startMic(service); micHeld.value }
                            MicTouch.Up -> micGesture.up(::stopMic)
                            MicTouch.Cancel -> micGesture.cancel { cancelMic() }
                        }
                    },
                    onMicCancel = { cancelMic() },
                    onOpenMicSettings = { openMicSettings() },
                    onShortcut = { binding, pressed -> service?.sendShortcut(binding, pressed) },
                    onAcceptPrediction = { service?.acceptPrediction() },
                    hidClear = true,
                    onClearComposer = {
                        if (!phoneMic.isBusy && !micHeld.value && micStatus.value !in
                            listOf("connecting", "recording", "headset_recording", "draining")) {
                            service?.clearFocusedByHid()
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

    private fun startMic(service: CodexMicroService?) {
        if (micHeld.value) return
        service?.cancelPrediction()
        if (service == null || service.settings.value.activeLayer != 0 || micStatus.value == "draining") return
        if (phoneMic.isBusy) { micStatus.value = "error"; return }
        if (XasrWarmModel.state.value.phase != XasrWarmModel.Phase.Ready) {
            when (XasrWarmModel.state.value.phase) {
                XasrWarmModel.Phase.DownloadRequired, XasrWarmModel.Phase.Error, XasrWarmModel.Phase.Idle -> offerLocalDownload()
                else -> Unit
            }
            return
        }
        val selected = service.hidTextTransport
        if (!selected.available.value) { micStatus.value = "asr_pair"; return }
        if (!requestMicPermissions()) { micStatus.value = "permission"; return }
        micPreview.value = ""
        micPreviewFinal.value = false
        if (phoneMic.pressLocal(service, selected)) {
            micPress = true
            micHeld.value = true
        }
    }

    private fun stopMic() {
        micHeld.value = false
        if (micPress) { micPress = false; phoneMic.release() }
    }

    private fun cancelMic(removeOwnedText: Boolean = false) {
        micGesture.reset()
        micPreview.value = ""
        micPreviewFinal.value = false
        micPress = false
        micHeld.value = false
        if (::phoneMic.isInitialized) phoneMic.cancel(removeOwnedText)
    }

    private fun requestMicPermissions(): Boolean {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) return true
        micPermissions.launch(Manifest.permission.RECORD_AUDIO)
        return false
    }

    private fun openMicSettings() {
        if (phoneMic.isBusy) return
        val service = boundService.value ?: return
        AlertDialog.Builder(this).setTitle("内部 Hex 实验（不发布）")
            .setItems(arrayOf("固定样本 A/B 发送", "选择语音实际编码", "模型设置")) { _, which ->
                when (which) {
                    0 -> openHexExperimentSamples(service)
                    1 -> selectHexExperimentVoice(service)
                    else -> openOriginalMicSettings()
                }
            }.show()
    }

    private fun openHexExperimentSamples(service: CodexMicroService) {
        AlertDialog.Builder(this).setTitle("固定公开样本：选择编码")
            .setItems(HexExperimentMode.entries.map { it.name }.toTypedArray()) { _, modeIndex ->
                val mode = HexExperimentMode.entries[modeIndex]
                AlertDialog.Builder(this).setTitle("选择逐报告节奏 · $mode")
                    .setItems(HexExperimentPace.entries.map { it.name }.toTypedArray()) { _, paceIndex ->
                        val pace = HexExperimentPace.entries[paceIndex]
                        AlertDialog.Builder(this).setTitle("选择固定样本字数 · $mode · $pace")
                            .setItems(HexExperiment.lengths.map { "$it 字" }.toTypedArray()) { _, index ->
                                val n = HexExperiment.lengths[index]
                                AlertDialog.Builder(this).setTitle("确认发送 $n 字 · $mode · $pace")
                                    .setMessage("请确保电脑专用测试输入框已聚焦且不要操作键盘。不会自动聚焦或发送消息。")
                                    .setPositiveButton("开始") { _, _ ->
                                        if (!phoneMic.isBusy && service.sendHexExperimentSample(n, mode, pace)) {
                                            micPreview.value = HexExperiment.sample(n)
                                            micPreviewFinal.value = true
                                        } else android.widget.Toast.makeText(this, "未发送：检查键盘连接或等待当前发送结束", android.widget.Toast.LENGTH_LONG).show()
                                    }.setNegativeButton(android.R.string.cancel, null).show()
                            }.show()
                    }.show()
            }.show()
    }

    private fun selectHexExperimentVoice(service: CodexMicroService) {
        AlertDialog.Builder(this).setTitle("选择语音实际编码（仅本次进程）")
            .setSingleChoiceItems(HexExperimentMode.entries.map { it.name }.toTypedArray(), service.hexExperimentMode.ordinal) { dialog, index ->
                service.hexExperimentMode = HexExperimentMode.entries[index]
                dialog.dismiss()
                AlertDialog.Builder(this).setTitle("选择语音实际节奏（仅本次进程）")
                    .setSingleChoiceItems(HexExperimentPace.entries.map { it.name }.toTypedArray(), service.hexExperimentPace.ordinal) { inner, pace ->
                        service.hexExperimentPace = HexExperimentPace.entries[pace]
                        inner.dismiss()
                    }.show()
            }.show()
    }

    private fun openOriginalMicSettings() {
        cancelMic()
        val warm = XasrWarmModel.state.value
        when (warm.phase) {
            XasrWarmModel.Phase.Idle, XasrWarmModel.Phase.DownloadRequired, XasrWarmModel.Phase.Error -> offerLocalDownload()
            else -> AlertDialog.Builder(this).setTitle(R.string.asr_local_mode)
                .setMessage(if (warm.phase == XasrWarmModel.Phase.Ready) getString(R.string.asr_model_ready_explanation)
                    else localMicDetail(warm, false, XasrTextLink.State.Idle))
                .setPositiveButton(android.R.string.ok, null).show()
        }
    }

    private fun offerLocalDownload() {
        AlertDialog.Builder(this).setTitle(R.string.asr_local_mode)
            .setMessage(R.string.asr_download_explanation)
            .setPositiveButton(R.string.asr_download_action) { _, _ ->
                XasrWarmModel.select(this, download = true)
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun localMicDetail(warm: XasrWarmModel.Snapshot, peer: Boolean,
        text: XasrTextLink.State, progress: Int? = null): String = when {
        micStatus.value == "permission" -> getString(R.string.status_mic_permission)
        micStatus.value == "headset_error" -> getString(R.string.phone_mic_headset_error)
        micStatus.value == "asr_blocked" && micPreviewFinal.value && micPreview.value.isBlank() -> getString(R.string.asr_empty_result)
        micStatus.value == "asr_blocked" -> getString(R.string.asr_hid_blocked)
        micStatus.value == "asr_unconfirmed" -> getString(R.string.asr_hid_unconfirmed)
        micStatus.value == "error" -> getString(R.string.phone_mic_error)
        (micStatus.value == "draining" || text == XasrTextLink.State.Finishing) -> if (text == XasrTextLink.State.Finishing && progress != null)
            getString(R.string.asr_hid_sending_progress, progress)
        else getString(if (text == XasrTextLink.State.Finishing) R.string.asr_hid_sending else R.string.asr_finishing)
        micStatus.value in listOf("recording", "headset_recording") -> getString(R.string.asr_recording)
        micStatus.value == "connecting" -> getString(R.string.asr_connecting)
        warm.phase == XasrWarmModel.Phase.Downloading -> warm.percent?.let { getString(R.string.asr_progress, it) }
            ?: getString(R.string.asr_downloading)
        warm.phase in setOf(XasrWarmModel.Phase.Checking, XasrWarmModel.Phase.Warming) -> getString(R.string.asr_warming)
        warm.phase == XasrWarmModel.Phase.Error -> getString(R.string.asr_setup_error)
        warm.phase != XasrWarmModel.Phase.Ready -> getString(R.string.asr_download_required)
        text == XasrTextLink.State.Blocked -> getString(R.string.asr_hid_blocked)
        text == XasrTextLink.State.Unconfirmed -> getString(R.string.asr_hid_unconfirmed)
        !peer -> getString(R.string.asr_hid_waiting)
        text == XasrTextLink.State.Finished -> getString(R.string.asr_hid_finished)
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
