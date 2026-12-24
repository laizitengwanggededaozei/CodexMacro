package com.patchself.codexmacro

import android.Manifest
import android.app.AlertDialog
import android.widget.Toast
import com.patchself.codexmacro.audio.PhoneMic
import com.patchself.codexmacro.audio.ReceiverDiscovery
import com.patchself.codexmacro.audio.AudioReceiver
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import com.patchself.codexmacro.bluetooth.CodexMicroService
import com.patchself.codexmacro.bluetooth.ControllerSettings
import com.patchself.codexmacro.protocol.ControllerState
import com.patchself.codexmacro.ui.CodexMicroApp
import com.patchself.codexmacro.ui.theme.CodexMacroTheme

class MainActivity : ComponentActivity() {
    private val boundService = mutableStateOf<CodexMicroService?>(null)
    private var isBound = false
    private var pendingStart = false
    private lateinit var phoneMic: PhoneMic
    private val micStatus = mutableStateOf("idle")
    private var micPress = false
    private var pendingDiscovery = false
    private var discovering = false
    private val micPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (pendingDiscovery && granted.isNotEmpty() && granted.values.all { it }) discoverMicReceiver()
        pendingDiscovery = false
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
                CodexMicroApp(
                    state = if (micStatus.value != "idle") state.copy(message = micMessage(micStatus.value)) else state,
                    settings = settings,
                    onSettingsChange = { service?.updateSettings(it) },
                    onStart = {
                        pendingStart = true
                        ensureReadyAndStart()
                    },
                    onStop = { phoneMic.cancel(); service?.stopController() },
                    onOpenBluetoothSettings = {
                        startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                    },
                    onKey = { key, action, agent ->
                        if (key == "ACT10" && (phoneMic.enabled || micPress)) {
                            if (action == 1) {
                                micPress = true
                                pendingDiscovery = phoneMic.pairing() == null
                                if (requestMicPermissions()) {
                                    pendingDiscovery = false
                                    if (phoneMic.pairing() == null) discoverMicReceiver()
                                    else phoneMic.press({ act -> service?.sendKey(key, act, agent) }, { service?.state?.value?.isConnected == true })
                                }
                            } else if (action == 0) { micPress = false; phoneMic.release() }
                        } else service?.sendKey(key, action, agent)
                    },
                    onOpenMicSettings = { openMicSettings() },
                    onShortcut = { binding, pressed -> service?.sendShortcut(binding, pressed) },
                    onJoystick = { angle, distance -> service?.sendJoystick(angle, distance) },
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
        phoneMic.cancel()
        super.onPause()
    }

    override fun onStop() {
        phoneMic.cancel()
        micPress = false
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
            boundService.value = null
        }
        super.onStop()
    }

    private fun micMessage(status: String): String = getString(when (status) {
        "connecting" -> R.string.phone_mic_connecting
        "recording" -> R.string.phone_mic_recording
        "pair" -> R.string.phone_mic_pair
        "permission" -> R.string.phone_mic_permission
        else -> R.string.phone_mic_error
    })

    private fun requestMicPermissions(): Boolean {
        val permissions = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 37) permissions.add("android.permission.ACCESS_LOCAL_NETWORK")
        val missing = permissions.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) return true
        micPermissions.launch(missing.toTypedArray())
        return false
    }

    private fun openMicSettings() {
        phoneMic.cancel()
        val choices = arrayOf(getString(R.string.phone_mic_host), getString(R.string.phone_mic_phone))
        AlertDialog.Builder(this).setTitle(R.string.phone_mic_settings)
            .setSingleChoiceItems(choices, if (phoneMic.enabled) 1 else 0) { dialog, which ->
                dialog.dismiss()
                if (which == 0) { phoneMic.enabled = false; micStatus.value = "idle" }
                else if (phoneMic.pairing() == null) discoverWithPermission()
                else { phoneMic.enabled = true; requestMicPermissions() }
            }
            .setNeutralButton(R.string.phone_mic_pair_action) { _, _ -> discoverWithPermission() }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun discoverWithPermission() {
        pendingDiscovery = true
        if (requestMicPermissions()) {
            pendingDiscovery = false
            discoverMicReceiver()
        }
    }

    private fun discoverMicReceiver() {
        if (discovering || isFinishing || isDestroyed) return
        discovering = true
        micStatus.value = "connecting"
        val host = boundService.value?.state?.value?.hostName
        Thread {
            val receivers = runCatching { ReceiverDiscovery.scan() }.getOrDefault(emptyList())
                .sortedByDescending { it.name.equals(host, ignoreCase = true) }
            runOnUiThread {
                discovering = false
                micStatus.value = "idle"
                if (isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return@runOnUiThread
                if (receivers.isEmpty()) {
                    AlertDialog.Builder(this).setMessage(R.string.phone_mic_not_found)
                        .setPositiveButton(R.string.phone_mic_retry) { _, _ -> discoverMicReceiver() }
                        .setNegativeButton(android.R.string.cancel, null).show()
                } else {
                    AlertDialog.Builder(this).setTitle(R.string.phone_mic_select)
                        .setItems(receivers.map { it.name }.toTypedArray()) { _, which -> confirmReceiver(receivers[which]) }
                        .setNegativeButton(android.R.string.cancel, null).show()
                }
            }
        }.start()
    }

    private fun confirmReceiver(receiver: AudioReceiver) {
        if (discovering) return
        discovering = true
        val nonce = ReceiverDiscovery.randomHex()
        val code = ReceiverDiscovery.matchCode(receiver.fingerprint, nonce)
        val dialog = AlertDialog.Builder(this).setTitle(R.string.phone_mic_pair_action)
            .setMessage(getString(R.string.phone_mic_confirm, receiver.name, code))
            .setCancelable(false).create()
        dialog.show()
        Thread {
            val success = runCatching { phoneMic.pair(receiver, nonce) }.isSuccess
            runOnUiThread {
                discovering = false
                if (!isFinishing && !isDestroyed) {
                    dialog.dismiss()
                    Toast.makeText(this, if (success) R.string.phone_mic_ready else R.string.phone_mic_error, Toast.LENGTH_LONG).show()
                }
            }
        }.start()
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
