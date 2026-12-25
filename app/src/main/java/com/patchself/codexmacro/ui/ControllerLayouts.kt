package com.patchself.codexmacro.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.patchself.codexmacro.R
import com.patchself.codexmacro.bluetooth.ControllerSettings
import com.patchself.codexmacro.bluetooth.CustomKeyBinding
import com.patchself.codexmacro.bluetooth.KeyboardKey
import com.patchself.codexmacro.protocol.ControllerPhase
import com.patchself.codexmacro.protocol.ControllerState
import com.patchself.codexmacro.ui.components.ControllerStatus

internal data class ControllerCallbacks(
    val onStart: () -> Unit,
    val onStop: () -> Unit,
    val onOpenBluetoothSettings: () -> Unit,
    val onOpenSettings: () -> Unit,
    val onKey: (String, Int, Int?) -> Unit,
    val onShortcut: (CustomKeyBinding, Boolean) -> Unit,
    val onAcceptPrediction: () -> Unit,
    val onJoystick: (Double, Double) -> Unit,
    val onCycleLayer: () -> Unit,
)

@Composable
internal fun PortraitController(
    state: ControllerState,
    settings: ControllerSettings,
    callbacks: ControllerCallbacks,
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        ControllerStatus(
            state = state,
            activeLayer = settings.activeLayer,
            onStart = callbacks.onStart,
            onStop = callbacks.onStop,
            onOpenBluetoothSettings = callbacks.onOpenBluetoothSettings,
            onOpenSettings = callbacks.onOpenSettings,
        )
        ControllerBoard(state, settings, callbacks, Modifier.fillMaxWidth().weight(1f),
            alignment = Alignment.BottomCenter)
        // Keep the same board position through all six layers; only Layer 1 exposes Tab.
        Row(
            Modifier.fillMaxWidth().height(48.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) { ControllerMessage(state, boundedFooter = true) }
            if (settings.activeLayer == 0) PredictionTab(state, settings.focusComposerBeforeTab, callbacks)
            else Spacer(Modifier.width(88.dp))
        }
    }
}

@Composable
internal fun LandscapeController(
    state: ControllerState,
    settings: ControllerSettings,
    callbacks: ControllerCallbacks,
) {
    Row(
        modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.width(190.dp).fillMaxHeight()) {
            ControllerStatus(
                state = state,
                activeLayer = settings.activeLayer,
                onStart = callbacks.onStart,
                onStop = callbacks.onStop,
                onOpenBluetoothSettings = callbacks.onOpenBluetoothSettings,
                onOpenSettings = callbacks.onOpenSettings,
                vertical = true,
            )
            Spacer(Modifier.weight(1f))
            if (settings.activeLayer == 0) {
                PredictionTab(state, settings.focusComposerBeforeTab, callbacks, Modifier.fillMaxWidth())
            }
            ControllerMessage(state)
        }
        ControllerBoard(
            state,
            settings,
            callbacks,
            Modifier.fillMaxHeight().weight(1f).padding(start = 12.dp),
        )
    }
}

@Composable
private fun ControllerBoard(
    state: ControllerState,
    settings: ControllerSettings,
    callbacks: ControllerCallbacks,
    modifier: Modifier,
    alignment: Alignment = Alignment.Center,
) {
    BoxWithConstraints(modifier = modifier, contentAlignment = alignment) {
        val boardWidth = minOf(maxWidth, maxHeight * 0.94f, 560.dp)
        MicroBoard(
            state = state,
            settings = settings,
            onKey = callbacks.onKey,
            onShortcut = callbacks.onShortcut,
            onJoystick = callbacks.onJoystick,
            onCycleLayer = callbacks.onCycleLayer,
            modifier = Modifier.width(boardWidth).heightIn(max = 596.dp).aspectRatio(0.94f),
        )
    }
}

/** Explicit host shortcut, never prediction detection or an automatic submission. */
@Composable
private fun PredictionTab(
    state: ControllerState,
    focusComposer: Boolean,
    callbacks: ControllerCallbacks,
    modifier: Modifier = Modifier,
) {
    val ready = state.readiness.keyboardReady && (!focusComposer || state.readiness.nativeControlReady)
    val label = if (focusComposer) stringResource(R.string.keyboard_accept_label) else "Tab"
    val context = stringResource(when {
        focusComposer && ready -> R.string.keyboard_accept_context
        focusComposer -> R.string.keyboard_accept_unavailable
        ready -> R.string.keyboard_tab_context
        else -> R.string.keyboard_tab_unavailable
    })
    val haptics = LocalHapticFeedback.current
    Button(
        onClick = {
            if (ready) {
                haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                if (focusComposer) callbacks.onAcceptPrediction()
                else {
                    val binding = CustomKeyBinding(key = KeyboardKey.Tab, modifiers = 0)
                    try { callbacks.onShortcut(binding, true) } finally { callbacks.onShortcut(binding, false) }
                }
            }
        },
        enabled = ready,
        modifier = modifier.sizeIn(minWidth = 88.dp, minHeight = 48.dp).semantics {
            contentDescription = label
            stateDescription = context
        },
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF24231F), contentColor = Color.White),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 7.dp),
    ) {
        Text(label, fontSize = 12.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun ControllerMessage(state: ControllerState, boundedFooter: Boolean = false) {
    state.message?.let { message ->
        Text(
            text = message,
            color = if (state.phase == ControllerPhase.ERROR) MaterialTheme.colorScheme.error else Color(0xFF5E5A53),
            style = MaterialTheme.typography.labelSmall,
            modifier = if (boundedFooter) Modifier.semantics { contentDescription = message }
                else Modifier.padding(top = 6.dp),
            maxLines = if (boundedFooter) 2 else 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
