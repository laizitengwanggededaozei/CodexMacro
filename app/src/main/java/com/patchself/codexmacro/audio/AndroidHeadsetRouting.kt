package com.patchself.codexmacro.audio

import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log

/** One press owns at most one communication-device request. No background routing or playback. */
@Suppress("DEPRECATION", "MissingPermission")
internal class AndroidHeadsetRouting(private val context: Context) : HeadsetRoutingBackend {
    private val manager = context.getSystemService(AudioManager::class.java)
    private var modeRequested = false
    private var communicationRequested = false
    private var scoRequested = false
    private var scoEnabled = false
    @Volatile private var scoConnected = false
    private var receiver: BroadcastReceiver? = null

    override fun outputs(): List<HeadsetEndpoint> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // setCommunicationDevice accepts a sink; the Android framework selects its paired input.
            return manager.availableCommunicationDevices.mapNotNull(::headsetEndpoint)
        }
        val listed = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).mapNotNull(::headsetEndpoint)
            .filter { it.profile == HeadsetProfile.SCO }
        if (listed.isNotEmpty()) return listed
        // Older Android may expose the SCO device only once the profile's audio link opens.
        val connected = context.getSystemService(BluetoothManager::class.java).adapter
            ?.getProfileConnectionState(BluetoothProfile.HEADSET) == BluetoothProfile.STATE_CONNECTED
        return if (connected) listOf(HeadsetEndpoint(-1, HeadsetProfile.SCO, "")) else emptyList()
    }

    override fun inputs(): List<HeadsetEndpoint> =
        manager.getDevices(AudioManager.GET_DEVICES_INPUTS).mapNotNull(::headsetEndpoint)

    override fun currentOutputId(): Int? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) manager.communicationDevice?.id else null

    override fun request(output: HeadsetEndpoint): Boolean {
        // Never take over an ongoing call or another application's communication route.
        if (manager.mode != AudioManager.MODE_NORMAL || (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && manager.isBluetoothScoOn)) {
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val target = manager.availableCommunicationDevices.singleOrNull { it.id == output.id } ?: return false
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            modeRequested = true
            communicationRequested = true
            return manager.setCommunicationDevice(target)
        }
        if (!manager.isBluetoothScoAvailableOffCall) return false
        val callback = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED || isInitialStickyBroadcast) return
                scoConnected = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE,
                    AudioManager.SCO_AUDIO_STATE_ERROR) == AudioManager.SCO_AUDIO_STATE_CONNECTED
            }
        }
        val previous = context.registerReceiver(callback, IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED))
        receiver = callback
        if (previous?.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, AudioManager.SCO_AUDIO_STATE_ERROR)
            == AudioManager.SCO_AUDIO_STATE_CONNECTED) return false
        manager.mode = AudioManager.MODE_IN_COMMUNICATION
        modeRequested = true
        scoRequested = true
        manager.startBluetoothSco()
        return true
    }

    override fun ready(output: HeadsetEndpoint): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return manager.communicationDevice?.id == output.id
        if (!scoConnected) return false
        if (!scoEnabled) {
            manager.isBluetoothScoOn = true
            scoEnabled = true
        }
        return true
    }

    fun preferredInput(input: HeadsetEndpoint): AudioDeviceInfo? =
        manager.getDevices(AudioManager.GET_DEVICES_INPUTS).singleOrNull {
            isExpectedHeadsetInput(input, headsetEndpoint(it))
        }

    override fun release() {
        // These release only requests made by this press. Do not restore a saved global device choice.
        fun restore(action: () -> Unit) {
            runCatching(action).onFailure { Log.w("PhoneMic", "Headset route cleanup failed: " + it.javaClass.simpleName) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && communicationRequested) {
            restore { manager.clearCommunicationDevice() }
            communicationRequested = false
        }
        if (scoEnabled) {
            restore { manager.isBluetoothScoOn = false }
            scoEnabled = false
        }
        if (scoRequested) {
            restore { manager.stopBluetoothSco() }
            scoRequested = false
        }
        receiver?.let { restore { context.unregisterReceiver(it) } }
        receiver = null
        if (modeRequested) {
            restore { manager.mode = AudioManager.MODE_NORMAL }
            modeRequested = false
        }
    }
}

internal fun headsetEndpoint(device: AudioDeviceInfo): HeadsetEndpoint? {
    val profile = when (device.type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> HeadsetProfile.SCO
        AudioDeviceInfo.TYPE_BLE_HEADSET -> HeadsetProfile.LE
        else -> return null // A2DP/AVRCP playback-only endpoints are not microphones.
    }
    return HeadsetEndpoint(device.id, profile, device.address)
}
