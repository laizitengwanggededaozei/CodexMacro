package com.patchself.codexmacro

import android.Manifest
import android.app.AlertDialog
import com.patchself.codexmacro.audio.PhoneMic
import com.patchself.codexmacro.audio.asr.XasrWarmModel
import com.patchself.codexmacro.audio.asr.InternalPhysicalPcmFixture
import com.patchself.codexmacro.bluetooth.XasrTextLink
import com.patchself.codexmacro.bluetooth.HidNumLockGate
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
import androidx.compose.runtime.setValue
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

/** UI-only speech preview; clear is admitted only when capture/transport are idle. */
internal class MicPreviewState {
    private data class Result(val text: String, val final: Boolean)
    private var result by mutableStateOf(Result("", false))
    val text get() = result.text
    val final get() = result.final

    fun update(text: String, final: Boolean) { result = Result(text, final) }
    fun reset() = update("", false)

    fun clearIfAccepted(busy: Boolean, request: () -> Boolean): Boolean {
        if (busy || !request()) return false
        reset()
        return true
    }
}

class MainActivity : ComponentActivity() {
    private val boundService = mutableStateOf<CodexMicroService?>(null)
    private var isBound = false
    private var pendingStart = false
    private lateinit var phoneMic: PhoneMic
    private val micStatus = mutableStateOf("idle")
    private val micPreview = MicPreviewState()
    private val micGesture = MicGesture()
    private var micPress = false
    private var internalPcmFixture: InternalPhysicalPcmFixture? = null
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
            internalPcmFixture?.abort("service_disconnected")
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
        phoneMic.onLocalPreview = micPreview::update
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
                val lockStatus = if (service != null) {
                    val lock by service.hidLockStatus.collectAsState()
                    lock
                } else HidNumLockGate.Status.Unknown
                LaunchedEffect(lockStatus) {
                    if (micStatus.value == "asr_numlock_unknown" && lockStatus in setOf(HidNumLockGate.Status.On, HidNumLockGate.Status.Off)) micStatus.value = "idle"
                }
                val localDetail = localMicDetail(warm, localPeer, textState, textProgress, lockStatus)
                val presentation = MicPresentation(
                    phase = when (micStatus.value) {
                        "connecting" -> MicPhase.Connecting
                        "recording" -> MicPhase.RecordingPhone
                        "headset_recording" -> MicPhase.RecordingHeadset
                        "draining" -> MicPhase.Draining
                        "pair", "asr_pair" -> MicPhase.Pair
                        "permission" -> MicPhase.Permission
                        "error", "asr_unconfirmed", "asr_blocked", "asr_numlock_unknown" -> MicPhase.Error
                        "headset_error" -> MicPhase.HeadsetError
                        else -> MicPhase.Idle
                    },
                    phoneInput = true,
                    keyHeld = micHeld.value,
                    localMode = true,
                    localReady = localPeer,
                    localDetail = localDetail,
                    previewText = micPreview.text,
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
                        // PhoneMic retains its process-wide lease until the decoder's
                        // mailbox and transport are torn down, not merely until release.
                        val busy = phoneMic.isBusy || micHeld.value || micStatus.value in
                            listOf("connecting", "recording", "headset_recording", "draining")
                        if (micPreview.clearIfAccepted(busy) { service?.clearFocusedByHid() == true }) {
                            if (micStatus.value in listOf("asr_blocked", "asr_unconfirmed")) micStatus.value = "idle"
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
        internalPcmFixture?.abort("activity_paused")
        boundService.value?.cancelPrediction()
        cancelMic()
        super.onPause()
    }

    override fun onStop() {
        internalPcmFixture?.abort("activity_stopped")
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
        if (phoneMic.pressLocal(service, selected)) {
            micPreview.reset() // Only an admitted new capture replaces the previous preview.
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
        micPreview.reset()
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
        cancelMic()
        val warm = XasrWarmModel.state.value
        when (warm.phase) {
            XasrWarmModel.Phase.Idle, XasrWarmModel.Phase.DownloadRequired, XasrWarmModel.Phase.Error -> offerLocalDownload()
            else -> AlertDialog.Builder(this).setTitle(R.string.asr_local_mode)
                .setMessage(if (warm.phase == XasrWarmModel.Phase.Ready) getString(if (boundService.value?.stableGreedyHidEnabled == true) R.string.asr_stream_model_ready_explanation else R.string.asr_model_ready_explanation)
                    else localMicDetail(warm, false, XasrTextLink.State.Idle))
                .setNeutralButton("内部 PCM 验证") { _,_ -> showInternalPcmDialog() }
                .setPositiveButton(android.R.string.ok, null).show()
        }
    }

    /** Temporary, unmistakable diagnostic in this INTERNAL candidate only. */
    private fun showInternalPcmDialog() {
        val service=boundService.value
        val host=service?.state?.value?.hostName
        if (service==null || host.isNullOrBlank() || phoneMic.isBusy ||
            !service.hidTextTransport.available.value || !service.state.value.readiness.keyboardReady ||
            XasrWarmModel.state.value.phase!=XasrWarmModel.Phase.Ready ||
            ContextCompat.checkSelfPermission(this,Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED) {
            AlertDialog.Builder(this).setTitle("内部 PCM 验证")
                .setMessage("测试未开始：请确认原连接、已安装模型、已有录音权限及空闲状态。")
                .setPositiveButton(android.R.string.ok,null).show()
            return
        }
        val dialog=AlertDialog.Builder(this).setTitle("内部 PCM 验证（非正式功能）")
            .setMessage("目标电脑：$host\n\n仅在电脑专用测试输入框聚焦后开始。公开音频 PCM 将实时送入实际语音模型与蓝牙，约20秒；不会使用实际环境录音或自动发送。")
            .setPositiveButton("开始公开样本",null)
            .setNegativeButton("终止测试",null)
            .setCancelable(false).create()
        dialog.setOnDismissListener {
            internalPcmFixture?.abort("dialog_dismissed")
            internalPcmFixture=null
        }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled=false
            val fixture=InternalPhysicalPcmFixture(this,service,host,
                foregroundGuard={ dialog.isShowing && dialog.window?.decorView?.hasWindowFocus()==true &&
                    lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) },
                presentation={ message,terminal ->
                    dialog.setMessage(message)
                    if(terminal) dialog.getButton(AlertDialog.BUTTON_NEGATIVE).text="关闭"
                })
            internalPcmFixture=fixture
            fixture.start()
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            internalPcmFixture?.abort("explicit_stop")
            dialog.dismiss()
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
        text: XasrTextLink.State, progress: Int? = null,
        lock: HidNumLockGate.Status = boundService.value?.hidLockStatus?.value ?: HidNumLockGate.Status.Unknown): String = when {
        lock == HidNumLockGate.Status.RestoreUnconfirmed -> getString(R.string.asr_numlock_restore_unknown)
        micStatus.value == "asr_numlock_unknown" -> getString(R.string.asr_numlock_unknown)
        lock == HidNumLockGate.Status.Acquiring -> getString(R.string.asr_numlock_acquiring)
        lock == HidNumLockGate.Status.Restoring -> getString(R.string.asr_numlock_restoring)
        micStatus.value == "permission" -> getString(R.string.status_mic_permission)
        micStatus.value == "headset_error" -> getString(R.string.phone_mic_headset_error)
        micStatus.value == "asr_control_busy" -> getString(R.string.asr_control_busy)
        micStatus.value == "asr_blocked" && micPreview.final && micPreview.text.isBlank() -> getString(R.string.asr_empty_result)
        micStatus.value == "asr_blocked" -> getString(if (boundService.value?.stableGreedyHidEnabled == true) R.string.asr_hid_stream_blocked else R.string.asr_hid_blocked)
        micStatus.value == "asr_unconfirmed" -> getString(R.string.asr_hid_unconfirmed)
        micStatus.value == "error" -> getString(R.string.phone_mic_error)
        micStatus.value == "draining" -> if (text == XasrTextLink.State.Finishing && progress != null)
            getString(R.string.asr_hid_sending_progress, progress)
        else getString(if (text == XasrTextLink.State.Finishing) R.string.asr_hid_sending else R.string.asr_finishing)
        micStatus.value in listOf("recording", "headset_recording") -> getString(R.string.asr_recording)
        micStatus.value == "connecting" -> getString(R.string.asr_connecting)
        warm.phase == XasrWarmModel.Phase.Downloading -> warm.percent?.let { getString(R.string.asr_progress, it) }
            ?: getString(R.string.asr_downloading)
        warm.phase in setOf(XasrWarmModel.Phase.Checking, XasrWarmModel.Phase.Warming) -> getString(R.string.asr_warming)
        warm.phase == XasrWarmModel.Phase.Error -> getString(R.string.asr_setup_error)
        warm.phase != XasrWarmModel.Phase.Ready -> getString(R.string.asr_download_required)
        text == XasrTextLink.State.Blocked -> getString(if (boundService.value?.stableGreedyHidEnabled == true) R.string.asr_hid_stream_blocked else R.string.asr_hid_blocked)
        text == XasrTextLink.State.Unconfirmed -> getString(R.string.asr_hid_unconfirmed)
        !peer -> getString(R.string.asr_hid_waiting)
        lock == HidNumLockGate.Status.Unknown -> getString(R.string.asr_numlock_unknown)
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
