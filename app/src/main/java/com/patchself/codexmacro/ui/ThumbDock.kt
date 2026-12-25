package com.patchself.codexmacro.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.patchself.codexmacro.R
import com.patchself.codexmacro.bluetooth.CommandKeycap
import com.patchself.codexmacro.bluetooth.ControllerSettings
import com.patchself.codexmacro.protocol.ControllerState
import com.patchself.codexmacro.protocol.ThreadLight
import com.patchself.codexmacro.ui.components.agentKeyGlow
import com.patchself.codexmacro.ui.components.iconRes
import com.patchself.codexmacro.ui.components.localizedKeycapLabel

internal val ThumbBackground = Color(0xFFF3F4EF)
private val Ink = Color(0xFF242B29)
private val Muted = Color(0xFF526258)
private val Face = Color(0xFFFAFBF8)
private val Edge = Color(0xFFCFD8D0)
private val PressFace = Color(0xFFE0EEE2)
private val PressEdge = Color(0xFF8FBC9E)
private val MicFace = Color(0xFF164335)
private val KeyShape = RoundedCornerShape(13.dp)

/** A bottom-positioned, touch-native alternative to the physical board. */
@Composable
internal fun ThumbDock(
    state: ControllerState,
    settings: ControllerSettings,
    callbacks: ControllerCallbacks,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val native = state.readiness.nativeControlReady
    val keyboard = state.readiness.keyboardReady
    val caps = CommandKeycap.normalizeLayout(settings.codexKeycaps)
    val gap = if (compact) 6.dp else 8.dp
    BoxWithConstraints(modifier) {
        // Reserve room for a genuinely usable scroll viewport even when system bars,
        // text scale or a small portrait window leave less height than the normal deck.
        // Only completed-tap controls move into it; held controls stay outside.
        val shortDeck = maxHeight < 490.dp
        val layerRow: @Composable () -> Unit = {
            // A DockKey fills its allocated bounds. Give it a bounded width so the
            // weighted title cannot collapse into one letter per line and hide agents.
            Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.layer_codex_title), color = Ink, fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                val next = stringResource(R.string.thumb_next_layer)
                DockKey(next, ThumbDeckInput.canCycleLayer(state), Modifier.height(48.dp).width(112.dp), onTap = callbacks.onCycleLayer) {
                    Text(next, color = Ink, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 8.dp),
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        val discreteActions: @Composable () -> Unit = {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                repeat(4) { index ->
                    DockCommand(index, caps[index], native, settings.showKeyLabels, callbacks,
                        Modifier.weight(1f).height(54.dp))
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                val tabHint = stringResource(if (keyboard) R.string.thumb_tab_hint else R.string.thumb_tab_unavailable)
                val tabDescription = stringResource(if (keyboard) R.string.thumb_tab_description else R.string.thumb_tab_unavailable)
                DockKey("Tab", keyboard, Modifier.weight(1f).height(54.dp),
                    contextDescription = tabDescription,
                    onTap = { ThumbDeckInput.tab(callbacks.onShortcut) }) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Tab", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                        Text(tabHint, Modifier.padding(horizontal = 3.dp), fontSize = 10.sp,
                            color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                DockCommand(5, caps[5], native, true, callbacks, Modifier.weight(1f).height(54.dp),
                    hint = stringResource(R.string.thumb_desktop_mapping))
            }
        }
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(gap)) {
            Column(
                Modifier.weight(1f, fill = false).testTag("thumb-discrete-scroll")
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(gap),
            ) {
                if (!shortDeck) layerRow()
                repeat(2) { row ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                        repeat(3) { col ->
                            val index = row * 3 + col
                            val description = stringResource(R.string.agent_description, index + 1)
                            val glow = agentKeyGlow(index, state.threads.getOrElse(index) { ThreadLight() })
                            DockKey(description, native, Modifier.weight(1f).height(54.dp),
                                onTap = { ThumbDeckInput.pulse { pressed -> ThumbDeckInput.agent(index, pressed, callbacks.onKey) } }) {
                                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text((index + 1).toString().padStart(2, '0'), color = Ink,
                                            fontSize = 22.sp, fontWeight = FontWeight.Bold)
                                        if (settings.showKeyLabels) Text(stringResource(R.string.thumb_agent_label),
                                            color = Muted, fontSize = 10.sp, maxLines = 1)
                                    }
                                    Box(Modifier.size(6.dp, 18.dp).background(Edge, KeyShape)) {
                                        // Reflect the host's real thread light, not an inferred agent state.
                                        if (native && glow.alpha > 0f) {
                                            Box(Modifier.fillMaxSize().background(glow, KeyShape))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (shortDeck) {
                    layerRow()
                    discreteActions()
                }
            }
            GroupLabel(stringResource(R.string.dial_description))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                val left = stringResource(R.string.thumb_dial_left)
                val center = stringResource(R.string.thumb_dial_center)
                val right = stringResource(R.string.thumb_dial_right)
                DockKey(left, native, Modifier.weight(1f).height(48.dp),
                    onTap = { ThumbDeckInput.dial(false, callbacks.onKey) }) { CompactLegend("↶", left) }
                DockKey(center, native, Modifier.weight(1f).height(48.dp),
                    onPress = { ThumbDeckInput.dialCenter(true, callbacks.onKey) },
                    onRelease = { ThumbDeckInput.dialCenter(false, callbacks.onKey) }) { CompactLegend("●", center) }
                DockKey(right, native, Modifier.weight(1f).height(48.dp),
                    onTap = { ThumbDeckInput.dial(true, callbacks.onKey) }) { CompactLegend("↷", right) }
            }
            GroupLabel(stringResource(R.string.thumb_direction_pad))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                val labels = listOf(R.string.thumb_direction_left, R.string.thumb_direction_up,
                    R.string.thumb_direction_down, R.string.thumb_direction_right)
                val glyphs = listOf("←", "↑", "↓", "→")
                ThumbDeckInput.Direction.entries.forEachIndexed { i, direction ->
                    DockKey(stringResource(labels[i]), native, Modifier.weight(1f).height(48.dp),
                        onPress = { ThumbDeckInput.direction(direction, true, callbacks.onJoystick) },
                        onRelease = { ThumbDeckInput.direction(direction, false, callbacks.onJoystick) }) {
                        Text(glyphs[i], fontSize = 23.sp, fontWeight = FontWeight.Medium, color = Ink)
                    }
                }
            }
            if (!shortDeck) discreteActions()
            DockCommand(4, caps[4], native, true, callbacks, Modifier.fillMaxWidth().height(66.dp),
                hint = stringResource(if (caps[4] == CommandKeycap.Mic) R.string.thumb_mic_hint else R.string.thumb_hold_hint),
                primary = true)
        }
    }
}

@Composable
private fun GroupLabel(label: String) {
    Text(label, color = Muted, fontSize = 11.sp, fontWeight = FontWeight.Medium,
        modifier = Modifier.padding(start = 2.dp))
}

@Composable
private fun CompactLegend(glyph: String, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp),
        modifier = Modifier.padding(horizontal = 4.dp)) {
        Text(glyph, color = Ink, fontSize = 20.sp, fontWeight = FontWeight.Medium)
        Text(label, color = Ink, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun DockCommand(
    index: Int, cap: CommandKeycap, enabled: Boolean, showLabel: Boolean,
    callbacks: ControllerCallbacks, modifier: Modifier, hint: String? = null, primary: Boolean = false,
) {
    val label = localizedKeycapLabel(cap)
    val face = when {
        primary -> MicFace
        cap == CommandKeycap.Approve -> Color(0xFFEBF5E9)
        cap == CommandKeycap.Decline -> Color(0xFFF3EEE9)
        else -> Face
    }
    val ink = when {
        primary -> Color.White
        cap == CommandKeycap.Approve -> Color(0xFF315F45)
        cap == CommandKeycap.Decline -> Color(0xFF795244)
        else -> Ink
    }
    DockKey(if (hint == null) label else "$label · $hint", enabled, modifier, face = face,
        pressedFace = if (primary) Color(0xFF246348) else PressFace,
        semanticTap = false,
        onTap = if (index == 4) null else ({ ThumbDeckInput.pulse { pressed ->
            ThumbDeckInput.command(index, pressed, callbacks.onKey)
        } }),
        onPress = { ThumbDeckInput.command(index, true, callbacks.onKey) },
        onRelease = { ThumbDeckInput.command(index, false, callbacks.onKey) }) {
        if (hint == null) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CommandArtwork(cap, ink)
                if (showLabel) Text(label, fontSize = 10.sp, color = ink,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 3.dp))
            }
        } else {
            Row(Modifier.padding(horizontal = 9.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CommandArtwork(cap, ink)
                Column {
                    Text(label, fontSize = if (primary) 18.sp else 14.sp, color = ink,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(hint, fontSize = 10.sp, color = ink.copy(alpha = .85f),
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun CommandArtwork(cap: CommandKeycap, ink: Color) {
    val icon = cap.iconRes()
    if (icon != null) {
        Image(painterResource(icon), null, Modifier.size(23.dp), colorFilter = ColorFilter.tint(ink))
    } else {
        Text(cap.glyph, fontSize = if (cap.glyph.length > 3) 11.sp else 18.sp,
            fontWeight = FontWeight.Bold, color = ink, maxLines = 1)
    }
}

/**
 * The face visibly depresses but the hit area stays stationary. Native held
 * controls release even when touch is canceled, the layer changes, or readiness
 * is lost. Only discrete actions use clickable (one pulse on completed tap).
 */
@Composable
private fun DockKey(
    description: String,
    enabled: Boolean,
    modifier: Modifier,
    face: Color = Face,
    pressedFace: Color = PressFace,
    onTap: (() -> Unit)? = null,
    onPress: () -> Unit = {},
    onRelease: () -> Unit = {},
    semanticTap: Boolean = true,
    contextDescription: String? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val latestPress by rememberUpdatedState(onPress)
    val latestRelease by rememberUpdatedState(onRelease)
    val latestTap by rememberUpdatedState(onTap)
    var held by remember { mutableStateOf(false) }
    val interactions = remember { MutableInteractionSource() }
    val clicked by interactions.collectIsPressedAsState()
    val pressed = held || clicked
    val input = if (onTap != null) {
        Modifier.clickable(interactionSource = interactions, indication = null, enabled = enabled,
            role = Role.Button) {
            if (enabled) {
                haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                latestTap?.invoke()
            }
        }
    } else {
        Modifier.pointerInput(enabled, description) {
            if (!enabled) return@pointerInput
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                down.consume()
                val release = latestRelease
                held = true
                try {
                    haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                    latestPress()
                    waitForUpOrCancellation()
                } finally {
                    held = false
                    release()
                }
            }
        }
    }
    Box(
        modifier.alpha(if (enabled) 1f else .58f).semantics(mergeDescendants = true) {
            role = Role.Button
            contentDescription = description
            contextDescription?.let { stateDescription = it }
            if (!enabled) disabled()
            else if (onTap == null && semanticTap) onClick {
                haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                try { latestPress() } finally { latestRelease() }
                true
            }
        }.then(input),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.fillMaxSize().padding(bottom = 2.dp).offset(y = if (pressed) 2.dp else 0.dp)
                .shadow(if (pressed) 1.dp else 3.dp, KeyShape)
                .background(if (pressed) pressedFace else face, KeyShape)
                .border(if (pressed) 2.dp else 1.dp, if (pressed) PressEdge else Edge, KeyShape),
            contentAlignment = Alignment.Center,
            content = content,
        )
    }
}
