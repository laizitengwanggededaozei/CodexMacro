package com.patchself.codexmacro.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.stringResource
import com.patchself.codexmacro.R
import com.patchself.codexmacro.protocol.ControllerPhase
import com.patchself.codexmacro.protocol.ControllerState
import com.patchself.codexmacro.protocol.ControllerReadiness
import com.patchself.codexmacro.ui.theme.CodexMacroTheme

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
) {
    if (vertical) {
        Column(modifier.fillMaxWidth()) {
            StatusIdentity(state, activeLayer)
            BatteryStatus(state, Modifier.padding(top = 12.dp))
            StatusActions(
                state = state,
                onStart = onStart,
                onStop = onStop,
                onOpenBluetoothSettings = onOpenBluetoothSettings,
                onOpenSettings = onOpenSettings,
                vertical = true,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
        return
    }

    BoxWithConstraints(modifier.fillMaxWidth()) {
        if (maxWidth < 520.dp) {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusIdentity(state, activeLayer, Modifier.weight(1f))
                    BatteryStatus(state, Modifier.padding(start = 8.dp))
                }
                StatusActions(
                    state = state,
                    onStart = onStart,
                    onStop = onStop,
                    onOpenBluetoothSettings = onOpenBluetoothSettings,
                    onOpenSettings = onOpenSettings,
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                )
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusIdentity(state, activeLayer)
                Spacer(Modifier.weight(1f))
                BatteryStatus(state, Modifier.padding(horizontal = 10.dp))
                StatusActions(
                    state = state,
                    onStart = onStart,
                    onStop = onStop,
                    onOpenBluetoothSettings = onOpenBluetoothSettings,
                    onOpenSettings = onOpenSettings,
                )
            }
        }
    }
}

@Composable
private fun StatusIdentity(state: ControllerState, activeLayer: Int, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(stringResource(R.string.controller_name), color = Color(0xFF181714), fontWeight = FontWeight.Black, fontSize = 20.sp)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.size(7.dp).background(phaseColor(state, activeLayer), CircleShape))
            Text(phaseLabel(state, activeLayer), color = Color(0xFF656159), fontSize = 11.sp, fontWeight = FontWeight.Bold)
            Text(
                text = "· ${state.hostName ?: stringResource(R.string.default_desktop_name)}",
                color = Color(0xFF77736B),
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun BatteryStatus(state: ControllerState, modifier: Modifier = Modifier) {
    Text(
        text = if (state.isCharging) "ϟ ${state.battery}%" else "${state.battery}%",
        color = Color(0xFF625E56),
        fontWeight = FontWeight.Bold,
        fontSize = 12.sp,
        modifier = modifier,
    )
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
    val content: @Composable () -> Unit = {
        if (state.phase == ControllerPhase.ADVERTISING && !state.readiness.bluetoothLinked) {
            StatusButton(stringResource(R.string.action_pair), onOpenBluetoothSettings, vertical)
        }
        StatusButton(stringResource(R.string.action_settings), onOpenSettings, vertical)
        StatusButton(
            stringResource(if (state.isRunning) R.string.notification_stop else R.string.notification_start),
            if (state.isRunning) onStop else onStart,
            vertical,
        )
    }
    if (vertical) {
        Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) { content() }
    } else {
        Row(
            modifier,
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            content()
        }
    }
}

@Composable
private fun StatusButton(label: String, onClick: () -> Unit, fillWidth: Boolean) {
    Button(
        onClick = onClick,
        modifier = if (fillWidth) Modifier.fillMaxWidth() else Modifier,
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = Color(0xFF24231F),
            contentColor = Color.White,
        ),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp, vertical = 7.dp),
    ) {
        Text(label, fontWeight = FontWeight.Bold, fontSize = 12.sp)
    }
}

private fun phaseColor(state: ControllerState, activeLayer: Int): Color = when {
    state.phase == ControllerPhase.STOPPED -> Color(0xFF99958E)
    state.phase == ControllerPhase.ERROR || state.phase == ControllerPhase.UNSUPPORTED -> Color(0xFFD64B4B)
    state.readiness.layerReady(activeLayer) -> Color(0xFF38B779)
    else -> Color(0xFFE6A23C)
}

@Composable
private fun phaseLabel(state: ControllerState, activeLayer: Int): String = stringResource(when {
    state.phase == ControllerPhase.STOPPED -> R.string.phase_offline
    state.phase == ControllerPhase.ERROR -> R.string.phase_error
    state.phase == ControllerPhase.UNSUPPORTED -> R.string.phase_unsupported
    state.readiness.layerReady(activeLayer) -> if (activeLayer == 0) R.string.phase_connected else R.string.phase_keyboard_ready
    state.readiness.bluetoothLinked -> R.string.phase_bluetooth_linked
    state.phase == ControllerPhase.STARTING -> R.string.phase_starting
    else -> R.string.phase_pairing
})

@Preview(name = "Connected status", widthDp = 520, showBackground = true)
@Preview(name = "Compact status", widthDp = 360, showBackground = true)
@Composable
private fun ControllerStatusPreview() {
    CodexMacroTheme {
        ControllerStatus(
            state = ControllerState(
                phase = ControllerPhase.CONNECTED,
                hostName = "Desktop",
                readiness = ControllerReadiness(bluetoothLinked = true, nativeControlReady = true),
                battery = 78,
                isCharging = true,
            ),
            onStart = {},
            onStop = {},
            onOpenBluetoothSettings = {},
            onOpenSettings = {},
            modifier = Modifier.padding(12.dp),
        )
    }
}
