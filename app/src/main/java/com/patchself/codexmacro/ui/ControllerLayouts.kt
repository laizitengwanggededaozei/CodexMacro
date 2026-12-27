package com.patchself.codexmacro.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.patchself.codexmacro.R
import com.patchself.codexmacro.bluetooth.ControllerSettings
import com.patchself.codexmacro.bluetooth.CustomKeyBinding
import com.patchself.codexmacro.bluetooth.KeyboardKey
import com.patchself.codexmacro.bluetooth.windowsDotShortcutSupported
import com.patchself.codexmacro.protocol.ComposerClearStatus
import com.patchself.codexmacro.protocol.ControllerState
import com.patchself.codexmacro.ui.components.ControllerStatus
import com.patchself.codexmacro.ui.components.SpeechPreview
import com.patchself.codexmacro.ui.components.HapticCue
import com.patchself.codexmacro.ui.components.LocalControllerHaptics

internal data class ControllerCallbacks(
    val onStart: () -> Unit,
    val onStop: () -> Unit,
    val onOpenBluetoothSettings: () -> Unit,
    val onOpenSettings: () -> Unit,
    val onKey: (String, Int, Int?) -> Unit,
    val onMicToggle: (() -> Unit)?,
    val onMicTouch: ((MicTouch) -> Unit)?,
    val onShortcut: (CustomKeyBinding, Boolean) -> Unit,
    val onAcceptPrediction: () -> Unit,
    val onOpenDot: () -> Unit,
    val onOpenSkydive: () -> Unit,
    val onClearComposer: () -> Unit,
    val hidClear: Boolean,
    val onJoystick: (Double, Double) -> Unit,
    val onJoystickPulse: (Double) -> Unit,
    val onCycleLayer: () -> Unit,
)

@Composable
internal fun PortraitController(
    state: ControllerState,
    settings: ControllerSettings,
    callbacks: ControllerCallbacks,
    mic: MicPresentation,
    compactHeight: Boolean,
    cross: BorrowedJoystick?,
) {
    // Safe system insets are already applied. On short displays reclaim only
    // decorative outer space, never the key targets or font scale.
    // The status slot keeps the same height whichever preview placement is chosen.
    // The chassis reports its actual remaining space; a tall screen can use it
    // without sacrificing the original bottom anchor or any native key target.
    var expandedPreview by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = if (compactHeight) 4.dp else 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        ControllerStatus(
            state = state,
            mic = mic,
            inlinePreview = !expandedPreview,
            activeLayer = settings.activeLayer,
            onStart = callbacks.onStart,
            onStop = callbacks.onStop,
            onOpenBluetoothSettings = callbacks.onOpenBluetoothSettings,
            onOpenSettings = callbacks.onOpenSettings,
        )
        ControllerBoard(state, settings, callbacks, mic, Modifier.fillMaxWidth().weight(1f),
            alignment = Alignment.BottomCenter, cross = cross,
            expandedPreview = expandedPreview, onPreviewSpace = { expandedPreview = it })
    }
}

@Composable
internal fun LandscapeController(
    state: ControllerState,
    settings: ControllerSettings,
    callbacks: ControllerCallbacks,
    mic: MicPresentation,
    cross: BorrowedJoystick?,
) {
    Row(
        modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BoxWithConstraints(Modifier.width(190.dp).fillMaxHeight()) {
            val hasPreview = mic.localMode && mic.previewText.isNotBlank()
            // Keep the status and real actions at the top. Only the transcript
            // scrolls in the spare rail; exceptionally short windows can still
            // scroll the existing status itself to reach every action.
            val statusLimit = if (hasPreview) (maxHeight - 48.dp).coerceAtLeast(0.dp) else maxHeight
            Column(Modifier.fillMaxSize()) {
                ControllerStatus(
                    state = state,
                    mic = mic,
                    inlinePreview = false,
                    activeLayer = settings.activeLayer,
                    onStart = callbacks.onStart,
                    onStop = callbacks.onStop,
                    onOpenBluetoothSettings = callbacks.onOpenBluetoothSettings,
                    onOpenSettings = callbacks.onOpenSettings,
                    modifier = Modifier.heightIn(max = statusLimit).verticalScroll(rememberScrollState()),
                    vertical = true,
                )
                if (hasPreview) {
                    SpeechPreview(mic.previewText, Modifier.fillMaxWidth().weight(1f).padding(top = 8.dp),
                        displayed = mic.previewDisplay)
                }
            }
        }
        ControllerBoard(
            state, settings, callbacks, mic,
            Modifier.fillMaxHeight().weight(1f).padding(start = 12.dp),
            predictionOnSide = true,
            cross = cross,
        )
    }
}

@Composable
private fun ControllerBoard(
    state: ControllerState,
    settings: ControllerSettings,
    callbacks: ControllerCallbacks,
    mic: MicPresentation,
    modifier: Modifier,
    alignment: Alignment = Alignment.Center,
    predictionOnSide: Boolean = false,
    cross: BorrowedJoystick?,
    expandedPreview: Boolean = false,
    onPreviewSpace: ((Boolean) -> Unit)? = null,
) {
    BoxWithConstraints(modifier = modifier, contentAlignment = alignment) {
        // Auxiliary shelf is included in chassis sizing, never inserted among the four native rows.
        // Reserve it on all six layers to avoid a layout jump when cycling.
        val shelfHeight = if (predictionOnSide) 0.dp else 56.dp
        val shelfWidth = if (predictionOnSide) 62.dp else 0.dp
        val coreWidth = minOf(
            (maxWidth - shelfWidth).coerceAtLeast(0.dp),
            (maxHeight - shelfHeight).coerceAtLeast(0.dp) * 0.94f,
            560.dp,
        )
        val boardWidth = coreWidth + shelfWidth
        val boardHeight = coreWidth / 0.94f + shelfHeight
        val spareHeight = (maxHeight - boardHeight).coerceAtLeast(0.dp)
        val previewHeight = (spareHeight - 12.dp).coerceAtLeast(0.dp)
        val minimumPreview = with(LocalDensity.current) { 22.sp.toDp() * 2f } + 8.dp
        val hasPreviewSpace = !predictionOnSide && previewHeight >= minimumPreview
        onPreviewSpace?.let { report -> SideEffect { report(hasPreviewSpace) } }
        if (expandedPreview && hasPreviewSpace && mic.localMode && mic.previewText.isNotBlank()) {
            SpeechPreview(mic.previewText, Modifier.align(Alignment.TopCenter)
                .width(boardWidth).height(previewHeight).padding(horizontal = 6.dp, vertical = 4.dp),
                displayed = mic.previewDisplay)
        }
        MicroBoard(
            state = state,
            settings = settings,
            mic = mic,
            onKey = callbacks.onKey,
            onMicToggle = callbacks.onMicToggle,
            onMicTouch = callbacks.onMicTouch,
            onShortcut = callbacks.onShortcut,
            onJoystick = callbacks.onJoystick,
            cross = cross,
            onCycleLayer = callbacks.onCycleLayer,
            predictionOnSide = predictionOnSide,
            prediction = { target ->
                if (settings.activeLayer == 0) {
                    val blocked = cross?.open == true
                    // Only Clear and Tab remain in the existing auxiliary shelf;
                    // Tab stays at its original bottom/right position.
                    if (predictionOnSide) {
                        Column(target, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            ClearComposerKey(state, callbacks, Modifier.fillMaxWidth().height(48.dp), blocked || mic.suppressHaptics)
                            PredictionTab(state, settings.focusComposerBeforeTab, callbacks,
                                Modifier.fillMaxWidth().height(48.dp), blocked)
                        }
                    } else {
                        Row(target, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            ClearComposerKey(state, callbacks, Modifier.weight(1f).fillMaxHeight(), blocked || mic.suppressHaptics)
                            PredictionTab(state, settings.focusComposerBeforeTab, callbacks,
                                Modifier.weight(1f).fillMaxHeight(), blocked)
                        }
                    }
                } else Box(target)
            },
            modifier = Modifier.width(boardWidth).height(boardHeight),
        )
    }
}

/** An independent tactile Tab key, no secondary long-hold command and no automatic submission. */
@Composable
private fun PredictionTab(
    state: ControllerState,
    focusComposer: Boolean,
    callbacks: ControllerCallbacks,
    modifier: Modifier = Modifier,
    blocked: Boolean = false,
) {
    val ready = !blocked && state.readiness.keyboardReady && (!focusComposer || state.readiness.nativeControlReady)
    val description = if (focusComposer) stringResource(R.string.keyboard_accept_label) else "Tab"
    val context = stringResource(when {
        focusComposer && ready -> R.string.keyboard_accept_context
        focusComposer -> R.string.keyboard_accept_unavailable
        ready -> R.string.keyboard_tab_context
        else -> R.string.keyboard_tab_unavailable
    })
    AuxiliaryKey("Tab", description, context, ready, modifier) {
        if (focusComposer) callbacks.onAcceptPrediction()
        else sendShortcutTap(callbacks, CustomKeyBinding(key = KeyboardKey.Tab, modifiers = 0))
    }
}

@Composable
private fun ClearComposerKey(state: ControllerState, callbacks: ControllerCallbacks, modifier: Modifier, blocked: Boolean) {
    val waiting = state.composerClearStatus == ComposerClearStatus.Waiting
    val ready = !blocked && !waiting && if (callbacks.hidClear) state.readiness.keyboardReady else state.readiness.composerClearAvailable
    AuxiliaryKey(
        label = stringResource(R.string.composer_clear_face),
        description = stringResource(R.string.composer_clear_label),
        context = stringResource(when {
            waiting -> R.string.composer_clear_waiting
            callbacks.hidClear && ready -> R.string.composer_clear_hid_context
            callbacks.hidClear -> R.string.keyboard_tab_unavailable
            ready -> R.string.composer_clear_context
            else -> R.string.composer_clear_unavailable
        }),
        ready = ready,
        modifier = modifier,
    ) { callbacks.onClearComposer() }
}

private fun sendShortcutTap(callbacks: ControllerCallbacks, binding: CustomKeyBinding) {
    try { callbacks.onShortcut(binding, true) } finally { callbacks.onShortcut(binding, false) }
}

/** Reuse the existing tactile auxiliary face and keyboard readiness; no additional native mapping. */
@Composable
private fun AuxiliaryKey(
    label: String,
    description: String,
    context: String,
    ready: Boolean,
    modifier: Modifier,
    onTap: () -> Unit,
) {
    val haptics = LocalControllerHaptics.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val shape = RoundedCornerShape(9.dp)
    Box(
        modifier = modifier
            .alpha(if (ready) 1f else 0.63f)
            .semantics {
                contentDescription = description
                stateDescription = context
            }
            .clickable(interactionSource = interaction, indication = null, enabled = ready, role = Role.Button) {
                haptics.play(HapticCue.Key)
                onTap()
            },
        contentAlignment = Alignment.Center,
    ) {
        // Low profile, right-aligned key face with a full 48dp touch target.
        Box(
            Modifier.fillMaxWidth().height(36.dp)
                .shadow(if (ready) if (pressed) 1.dp else 3.dp else 0.dp, shape)
                .background(if (pressed) Color(0xFFE1EDE1) else Color(0xFFF9F8F4), shape)
                .border(1.dp, Color(if (ready) 0xFFABC7B4 else 0xFFB8BFBB), shape),
            contentAlignment = Alignment.Center,
        ) {
            Text(label, fontSize = 12.sp, lineHeight = 15.sp, fontWeight = FontWeight.SemiBold,
                color = Color(0xFF24231F), softWrap = false, maxLines = 1)
        }
    }
}
