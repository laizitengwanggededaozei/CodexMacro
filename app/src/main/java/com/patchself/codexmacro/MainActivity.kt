package com.patchself.codexmacro

import android.Manifest
import android.app.AlertDialog
import com.patchself.codexmacro.audio.PhoneMic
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
import com.patchself.codexmacro.bluetooth.ControllerSettings
import com.patchself.codexmacro.protocol.ControllerState
import com.patchself.codexmacro.ui.CodexMicroApp
import com.patchself.codexmacro.ui.MicPhase
import com.patchself.codexmacro.ui.MicPresentation
import com.patchself.codexmacro.ui.theme.CodexMacroTheme

class MainActivity : ComponentActivity() {
    private val boundService = mutableStateOf<CodexMicroService?>(null)
    private var isBound = false
    private var pendingStart = false
    private lateinit var phoneMic: PhoneMic
    private val micStatus = mutableStateOf("idle")
    private val usePhoneMic = mutableStateOf(true)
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
        phoneMic = PhoneMic(this) { micStatus.value = it }
        usePhoneMic.value = phoneMic.enabled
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
                val presentation = MicPresentation(
                    phase = when (micStatus.value) {
                        "connecting" -> MicPhase.Connecting
                        "recording" -> MicPhase.RecordingPhone
                        "headset_recording" -> MicPhase.RecordingHeadset
                        "draining" -> MicPhase.Draining
                        "pair" -> MicPhase.Pair
                        "permission" -> MicPhase.Permission
                        "error" -> MicPhase.Error
                        "headset_error" -> MicPhase.HeadsetError
                        else -> MicPhase.Idle
                    },
                    phoneInput = usePhoneMic.value,
                    keyHeld = micHeld.value,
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
                    onSettingsChange = { service?.updateSettings(it) },
                    onStart = {
                        pendingStart = true
                        ensureReadyAndStart()
                    },
                    onStop = { phoneMic.cancel(); micHeld.value = false; micStatus.value = "idle"; service?.stopController() },
                    onOpenBluetoothSettings = {
                        startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                    },
                    onKey = { key, action, agent ->
                        if (key == "ACT10") {
                            // Phone-input capture can defer the native microphone
                            // report; cancel a pending Tab immediately on touch.
                            service?.cancelPrediction()
                            micHeld.value = action == 1
                        }
                        if (key == "ACT10" && (phoneMic.enabled || micPress)) {
                            if (action == 1) {
                                micPress = true
                                if (requestMicPermissions() && service != null) {
                                    phoneMic.press(service) { act -> service.sendKey(key, act, agent) }
                                }
                            } else if (action == 0) { micPress = false; phoneMic.release() }
                        } else service?.sendKey(key, action, agent)
                    },
                    onOpenMicSettings = { openMicSettings() },
                    onShortcut = { binding, pressed -> service?.sendShortcut(binding, pressed) },
                    onAcceptPrediction = { service?.acceptPrediction() },
                    onOpenDot = { service?.openDot() },
                    onClearComposer = { service?.clearComposer() },
                    onCancelPrediction = { service?.cancelPrediction() },
                    onJoystick = { angle, distance -> service?.sendJoystick(angle, distance) },
                    onJoystickPulse = { angle -> service?.sendJoystickPulse(angle) },
                    onCycleLayer = { service?.cycleLayer() },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        bindControllerService()
    }

    override fun onPause() {
        boundService.value?.cancelPrediction()
        phoneMic.cancel()
        micHeld.value = false
        super.onPause()
    }

    override fun onStop() {
        phoneMic.cancel()
        micPress = false
        micHeld.value = false
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
            boundService.value = null
        }
        super.onStop()
    }

    private fun requestMicPermissions(): Boolean {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) return true
        micPermissions.launch(Manifest.permission.RECORD_AUDIO)
        return false
    }

    private fun openMicSettings() {
        phoneMic.cancel()
        val choices = arrayOf(getString(R.string.phone_mic_host), getString(R.string.phone_mic_phone))
        AlertDialog.Builder(this).setTitle(R.string.phone_mic_settings)
            .setSingleChoiceItems(choices, if (phoneMic.enabled) 1 else 0) { dialog, which ->
                dialog.dismiss()
                phoneMic.enabled = which == 1
                usePhoneMic.value = phoneMic.enabled
                micStatus.value = "idle"
                if (phoneMic.enabled) requestMicPermissions()
            }
            .setNegativeButton(android.R.string.cancel, null).show()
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
