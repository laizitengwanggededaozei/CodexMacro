package com.patchself.codexmacro.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.patchself.codexmacro.R
import com.patchself.codexmacro.protocol.ControllerPhase
import com.patchself.codexmacro.protocol.ControllerConnectionStage
import com.patchself.codexmacro.protocol.ComposerClearStatus
import com.patchself.codexmacro.protocol.ControllerState
import com.patchself.codexmacro.ui.MicPhase
import com.patchself.codexmacro.ui.MicPresentation
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

private val readyColor = Color(0xFF328E66)
private val waitingColor = Color(0xFFAF782C)
private val offlineColor = Color(0xFF938F88)
private val errorColor = Color(0xFFAF4242)

@Composable
fun ControllerStatus(
    state: ControllerState,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onOpenBluetoothSettings: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    vertical: Boolean = false,
    activeLayer: Int = 0,
    mic: MicPresentation = MicPresentation(),
    inlinePreview: Boolean = true,
) {
    val problem = state.phase == ControllerPhase.ERROR || state.phase == ControllerPhase.UNSUPPORTED || mic.error
    val message = when {
        state.advertisingRecovering -> stringResource(R.string.service_advertising_retry)
        state.phase == ControllerPhase.ERROR -> (state.message?.takeIf { it.isNotBlank() }
            ?: stringResource(R.string.status_bluetooth_failed))
        state.phase == ControllerPhase.UNSUPPORTED -> state.message ?: stringResource(R.string.phase_unsupported)
        mic.phase == MicPhase.HeadsetError -> stringResource(R.string.status_headset_error_short)
        mic.error -> mic.detail(state)
        state.phase == ControllerPhase.STARTING -> state.message ?: stringResource(R.string.phase_starting)
        state.connectionStage == ControllerConnectionStage.Advertising ->
            state.message ?: stringResource(R.string.service_pair_system_phone)
        state.connectionStage == ControllerConnectionStage.Pairing ->
            stringResource(R.string.service_pair_in_progress)
        state.connectionStage == ControllerConnectionStage.AwaitingHid ->
            if (state.readiness.bluetoothLinked) stringResource(R.string.service_waiting_input_subscription)
            else stringResource(R.string.service_waiting_encrypted_hid)
        state.phase == ControllerPhase.ADVERTISING && !state.readiness.bluetoothLinked ->
            stringResource(R.string.status_pair_waiting)
        mic.recording || (mic.keyHeld && !mic.phoneInput) ||
            mic.phase == MicPhase.Connecting || mic.phase == MicPhase.Draining -> mic.detail(state)
        state.composerClearStatus != ComposerClearStatus.Idle -> stringResource(when (state.composerClearStatus) {
            ComposerClearStatus.Waiting -> R.string.composer_clear_waiting
            ComposerClearStatus.Cleared -> R.string.composer_clear_done
            ComposerClearStatus.Empty -> R.string.composer_clear_empty
            ComposerClearStatus.Blocked -> R.string.composer_clear_blocked
            ComposerClearStatus.Unconfirmed -> R.string.composer_clear_unconfirmed
            ComposerClearStatus.Idle -> error("No status")
        })
        state.readiness.bluetoothLinked && !state.readiness.nativeControlReady && activeLayer == 0 ->
            when (state.connectionStage) {
                ControllerConnectionStage.KeyboardReady -> stringResource(R.string.service_keyboard_waiting_vendor)
                ControllerConnectionStage.AwaitingCodex -> stringResource(if (state.readiness.keyboardReady)
                    R.string.service_keyboard_waiting_codex else R.string.status_codex_waiting)
                else -> stringResource(R.string.status_codex_waiting)
            }
        state.readiness.bluetoothLinked && activeLayer != 0 && !state.readiness.keyboardReady ->
            stringResource(R.string.service_waiting_keyboard_subscription)
        mic.localMode -> mic.detail(state)
        mic.phase == MicPhase.Pair -> stringResource(R.string.status_audio_not_ready)
        mic.phoneInput && state.readiness.nativeControlReady && !state.readiness.receiverLinked ->
            stringResource(R.string.status_audio_waiting)
        else -> null
    }
    Column(modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.controller_name),
                color = Color(0xFF181714),
                fontWeight = FontWeight.Black,
                fontSize = 20.sp,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                if (state.isCharging) "ϟ ${state.battery}%" else "${state.battery}%",
                color = Color(0xFF625E56), fontWeight = FontWeight.Bold, fontSize = 12.sp,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
        if (vertical) {
            StatusIndicators(state, mic, Modifier.padding(top = 4.dp, bottom = 2.dp))
            StatusActions(state, onStart, onStop, onOpenBluetoothSettings, onOpenSettings, vertical = true,
                modifier = Modifier.fillMaxWidth())
        } else {
            // Keep compact indicators and existing real actions on the same header row.
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                StatusIndicators(state, mic)
                StatusActions(state, onStart, onStop, onOpenBluetoothSettings, onOpenSettings,
                    modifier = Modifier.weight(1f))
            }
        }
        // Stable two-line status slot: no jump in the board when a link goes through
        // pairing, recovery, ready or error. Keep the actual retry action above.
        // Font scaling is nonlinear at larger system text sizes; measure each 13sp line,
        // rather than assuming a 26sp font has the same height as two lines.
        val lineHeight = with(LocalDensity.current) { 13.sp.toDp() }
        val slotHeight = lineHeight * 2f + 4.dp
        Box(Modifier.fillMaxWidth().height(slotHeight).padding(vertical = 2.dp), contentAlignment = Alignment.CenterStart) {
            val preview = mic.previewText.takeIf { inlinePreview && mic.localMode && it.isNotBlank() }
            Column(Modifier.fillMaxWidth()) {
                message?.let {
                    val accessibleMessage = if (mic.phase == MicPhase.HeadsetError) mic.detail(state) else it
                    Text(
                        text = it,
                        color = if (problem) errorColor else Color(0xFF656159),
                        fontSize = 11.sp, lineHeight = 13.sp,
                        modifier = Modifier.fillMaxWidth().semantics {
                            liveRegion = LiveRegionMode.Polite
                            contentDescription = accessibleMessage
                        },
                        maxLines = if (preview != null) 1 else 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                preview?.let {
                    // Compact devices retain the same fixed status slot. The
                    // transcript is scrollable rather than elided, so long
                    // speech is still readable without moving the board.
                    SpeechPreview(it, Modifier.fillMaxWidth()
                        .height(lineHeight * if (message == null) 2f else 1f), compact = true,
                        displayed = mic.previewDisplay)
                }
            }
        }
    }
}

/** A quiet text surface, not a new controller key or a fake delivery result. */
@Composable
internal fun SpeechPreview(text: String, modifier: Modifier = Modifier, compact: Boolean = false,
    displayed: State<String>? = null,
) {
    val scroll = rememberScrollState()
    // Follow incoming text only while already at the tail. A reader who scrolls
    // back to inspect earlier words keeps that position until returning to the end.
    LaunchedEffect(scroll) {
        var previousMaximum = 0
        var tailJob: Job? = null
        snapshotFlow { scroll.maxValue }.collect { maximum ->
            if (maximum == Int.MAX_VALUE) return@collect
            val follow = scroll.value >= previousMaximum
            previousMaximum = maximum
            tailJob?.cancel()
            if (follow) tailJob = launch { scroll.scrollTo(maximum) }
        }
    }
    Box(modifier.testTag("speech-preview").verticalScroll(scroll)) {
        Text(
            text = displayed?.value ?: text,
            color = Color(0xFF181714),
            fontSize = if (compact) 11.sp else 16.sp,
            lineHeight = if (compact) 13.sp else 22.sp,
            // Accessibility receives the canonical transcript, not each visual step.
            modifier = Modifier.fillMaxWidth().clearAndSetSemantics {
                this.text = AnnotatedString(text)
            },
        )
    }
}

@Composable
private fun StatusIndicators(state: ControllerState, mic: MicPresentation, modifier: Modifier = Modifier) {
    val pcState = stringResource(when {
        state.advertisingRecovering -> R.string.service_advertising_retry
        state.phase == ControllerPhase.ERROR -> R.string.status_bluetooth_failed
        state.phase == ControllerPhase.UNSUPPORTED -> R.string.phase_unsupported
        state.connectionStage == ControllerConnectionStage.RegisteringServices -> R.string.service_preparing
        state.connectionStage == ControllerConnectionStage.Advertising -> R.string.phase_advertising
        state.connectionStage == ControllerConnectionStage.Pairing -> R.string.service_pair_in_progress
        state.connectionStage == ControllerConnectionStage.AwaitingHid -> R.string.service_waiting_input_subscription
        state.connectionStage == ControllerConnectionStage.KeyboardReady ||
            ((state.connectionStage == ControllerConnectionStage.AwaitingCodex ||
              state.connectionStage == ControllerConnectionStage.ControlsReady) && state.readiness.keyboardReady) ->
            R.string.phase_keyboard_ready
        state.readiness.bluetoothLinked -> R.string.phase_bluetooth_linked
        state.phase == ControllerPhase.STARTING -> R.string.phase_starting
        state.phase == ControllerPhase.ADVERTISING -> R.string.phase_pairing
        else -> R.string.phase_offline
    })
    val pcColor = when {
        state.advertisingRecovering -> waitingColor
        state.phase == ControllerPhase.ERROR || state.phase == ControllerPhase.UNSUPPORTED -> errorColor
        state.readiness.keyboardReady || state.readiness.nativeControlReady -> readyColor
        state.connectionStage == null && state.readiness.bluetoothLinked -> readyColor
        state.isRunning -> waitingColor
        else -> offlineColor
    }
    val codexState = stringResource(if (state.readiness.nativeControlReady) R.string.phase_connected
        else if (state.readiness.bluetoothLinked) R.string.status_codex_waiting else R.string.phase_offline)
    val receiverState = stringResource(if (state.readiness.receiverLinked) R.string.phone_mic_receiver_linked
        else R.string.status_audio_offline)
    val micState = if (mic.localMode) mic.detail(state)
    else if (mic.phase != MicPhase.Idle || !mic.phoneInput || mic.keyHeld)
        "$receiverState · ${mic.detail(state)}" else receiverState
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        StatusIcon(R.drawable.ic_status_pc, stringResource(R.string.status_pc_label),
            state.hostName?.takeIf { it.isNotBlank() }?.let { "$pcState · $it" } ?: pcState, pcColor)
        StatusIcon(R.drawable.ic_key_codex, stringResource(R.string.status_codex_label), codexState,
            if (state.readiness.nativeControlReady) readyColor else if (state.readiness.bluetoothLinked) waitingColor else offlineColor)
        StatusIcon(R.drawable.ic_key_mic, stringResource(if (mic.localMode) R.string.asr_local_status else R.string.status_audio_label), micState,
            if (if (mic.localMode) mic.localReady else state.readiness.receiverLinked) readyColor else offlineColor)
    }
}

@Composable
private fun StatusIcon(icon: Int, label: String, detail: String, color: Color) {
    // Informational only: no invisible button or detail sheet.
    Box(Modifier.size(20.dp).semantics {
        contentDescription = label
        stateDescription = detail
    }, contentAlignment = Alignment.Center) {
        Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(17.dp), tint = color)
        Box(Modifier.align(Alignment.BottomEnd).size(5.dp).background(color, CircleShape))
    }
}

@Composable
private fun StatusActions(
    state: ControllerState,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onOpenBluetoothSettings: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    vertical: Boolean = false,
) {
    val showPair = state.phase == ControllerPhase.ADVERTISING && !state.readiness.bluetoothLinked && !state.advertisingRecovering &&
        (state.connectionStage == null || state.connectionStage == ControllerConnectionStage.Advertising)
    val startLabel = stringResource(when {
        state.phase == ControllerPhase.ERROR -> R.string.status_retry_action
        state.isRunning -> R.string.notification_stop
        else -> R.string.notification_start
    })
    if (vertical) {
        Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (showPair) StatusButton(stringResource(R.string.action_pair), onOpenBluetoothSettings, Modifier.fillMaxWidth())
            StatusButton(stringResource(R.string.action_settings), onOpenSettings, Modifier.fillMaxWidth())
            StatusButton(startLabel, if (state.isRunning) onStop else onStart, Modifier.fillMaxWidth())
        }
    } else {
        // Weight keeps Settings and Stop/Start present even on the compact, large-font screen.
        Row(modifier, horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
            if (showPair) StatusButton(stringResource(R.string.action_pair), onOpenBluetoothSettings, Modifier.weight(1f, fill = false).widthIn(min = 48.dp, max = 88.dp))
            StatusButton(stringResource(R.string.action_settings), onOpenSettings, Modifier.weight(1.2f, fill = false).widthIn(min = 48.dp, max = 100.dp))
            StatusButton(startLabel, if (state.isRunning) onStop else onStart, Modifier.weight(1f, fill = false).widthIn(min = 48.dp, max = 88.dp))
        }
    }
}

@Composable
private fun StatusButton(label: String, onClick: () -> Unit, modifier: Modifier) {
    Button(
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp),
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF24231F), contentColor = Color.White),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp, vertical = 4.dp),
    ) {
        Text(label, fontWeight = FontWeight.Bold, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
