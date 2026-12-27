package com.patchself.codexmacro.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.res.stringResource
import com.patchself.codexmacro.R
import com.patchself.codexmacro.protocol.ControllerState

enum class MicPhase { Idle, Connecting, RecordingPhone, RecordingHeadset, Draining, Pair, Permission, Error, HeadsetError }

/** Display truth from the recording lifecycle, never inferred from localized status text. */
data class MicPresentation(
    val phase: MicPhase = MicPhase.Idle,
    val phoneInput: Boolean = true,
    val keyHeld: Boolean = false,
    val localMode: Boolean = false,
    val localReady: Boolean = false,
    val localDetail: String? = null,
    val previewText: String = "",
    val previewDisplay: State<String>? = null,
) {
    val recording: Boolean get() = phase == MicPhase.RecordingPhone || phase == MicPhase.RecordingHeadset
    val suppressHaptics: Boolean get() = keyHeld || phase in setOf(
        MicPhase.Connecting, MicPhase.RecordingPhone, MicPhase.RecordingHeadset, MicPhase.Draining,
    )
    val error: Boolean get() = phase in setOf(MicPhase.Error, MicPhase.HeadsetError, MicPhase.Permission)

    @Composable
    fun detail(state: ControllerState): String = if (localMode && localDetail != null) localDetail
    else stringResource(when (phase) {
        MicPhase.Connecting -> R.string.phone_mic_connecting
        MicPhase.RecordingPhone -> R.string.phone_mic_recording
        MicPhase.RecordingHeadset -> R.string.phone_mic_headset_recording
        MicPhase.Draining -> R.string.phone_mic_draining
        MicPhase.Pair -> R.string.phone_mic_pair
        MicPhase.Permission -> R.string.status_mic_permission
        MicPhase.Error -> R.string.phone_mic_error
        MicPhase.HeadsetError -> R.string.phone_mic_headset_error
        MicPhase.Idle -> when {
            keyHeld && !phoneInput -> R.string.phone_mic_host_held
            !phoneInput -> R.string.phone_mic_host
            state.readiness.receiverLinked -> R.string.phone_mic_receiver_linked
            else -> R.string.phone_mic_pair
        }
    })
}
