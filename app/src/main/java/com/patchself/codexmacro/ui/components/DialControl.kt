package com.patchself.codexmacro.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.isOutOfBounds
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.patchself.codexmacro.ui.theme.CodexMacroTheme
import com.patchself.codexmacro.R
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max

/** DialControl handles encoder rotation and center-button gestures. */
@Composable
fun DialControl(
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onKey: (String, Int, Int?) -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    var rotation by remember { mutableFloatStateOf(0f) }
    var pressed by remember { mutableStateOf(false) }
    val currentOnKey by rememberUpdatedState(onKey)
    val description = stringResource(R.string.dial_description)
    Box(
        modifier = modifier
            .alpha(if (enabled) 1f else 0.68f)
            .semantics { contentDescription = description; role = Role.Button; if (!enabled) disabled() }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    val dispatch = currentOnKey
                    val center = Offset(size.width / 2f, size.height / 2f)
                    val diameter = minOf(size.width, size.height).toFloat()
                    val centerStart = (down.position - center).getDistance() < diameter * 0.30f
                    var mode = if (centerStart) DialGesture.Pending else DialGesture.Arc
                    var keyDown = false
                    var last = down.position
                    var lastAngle = angleFromCenter(last, center)
                    var lastTime = down.uptimeMillis
                    var accumulated = 0f
                    val arcStep = (PI / 12).toFloat()
                    val arcDeadRadius = diameter * 0.18f
                    val swipeStep = max(9.dp.toPx(), diameter * 0.14f)
                    val slop = viewConfiguration.touchSlop
                    val holdTimeout = viewConfiguration.longPressTimeoutMillis
                    pressed = centerStart

                    try {
                        while (true) {
                            // A center touch is visually pressed immediately, but does not
                            // dispatch until a completed tap or a deliberate long hold.
                            val event = if (mode == DialGesture.Pending) {
                                val remaining = (holdTimeout - (lastTime - down.uptimeMillis)).coerceAtLeast(1L)
                                withTimeoutOrNull(remaining) { awaitPointerEvent() }
                            } else awaitPointerEvent()
                            if (event == null) {
                                mode = DialGesture.Holding
                                keyDown = true
                                haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                                dispatch("ENC", 1, null)
                                continue
                            }
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (change.isConsumed || (mode == DialGesture.Pending && change.isOutOfBounds(size, extendedTouchPadding))) break
                            lastTime = change.uptimeMillis
                            val total = change.position - down.position
                            if (!change.pressed) {
                                if (mode == DialGesture.Pending && total.getDistance() <= slop) {
                                    keyDown = true
                                    haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                                    dispatch("ENC", 1, null)
                                }
                                change.consume()
                                break
                            }

                            var skipInitialArc = false
                            if ((mode == DialGesture.Pending || mode == DialGesture.Holding) && total.getDistance() > slop) {
                                if (keyDown) {
                                    keyDown = false
                                    dispatch("ENC", 0, null)
                                }
                                mode = if (abs(total.x) >= abs(total.y)) DialGesture.Swipe else DialGesture.Arc
                                pressed = false
                                // Near the center an angular delta has no stable meaning.
                                skipInitialArc = mode == DialGesture.Arc
                            } else if (mode == DialGesture.Pending && lastTime - down.uptimeMillis >= holdTimeout) {
                                mode = DialGesture.Holding
                                keyDown = true
                                haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                                dispatch("ENC", 1, null)
                            }

                            val angle = angleFromCenter(change.position, center)
                            when (mode) {
                                DialGesture.Swipe -> accumulated += (change.position.x - last.x) / swipeStep
                                DialGesture.Arc -> {
                                    // atan2 is discontinuous when a straight drag crosses
                                    // the center. Discard that segment and incomplete step.
                                    if (skipInitialArc || segmentCrossesCenter(last, change.position, center, arcDeadRadius)) {
                                        accumulated = 0f
                                    } else accumulated += normalizedAngle(angle - lastAngle) / arcStep
                                }
                                else -> Unit
                            }
                            last = change.position
                            lastAngle = angle
                            while (abs(accumulated) >= 1f) {
                                val clockwise = accumulated > 0f
                                dispatch(if (clockwise) "ENC_CC" else "ENC_CW", 2, null)
                                rotation += if (clockwise) 15f else -15f
                                accumulated += if (clockwise) -1f else 1f
                                haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                            }
                            change.consume()
                        }
                    } finally {
                        pressed = false
                        if (keyDown) dispatch("ENC", 0, null)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.fillMaxSize(0.78f).scale(if (pressed) 0.96f else 1f).rotate(rotation)
                .shadow(if (enabled && !pressed) 8.dp else 0.dp, CircleShape)
                .clip(CircleShape).background(Color(0xFFF2F3F0)).border(1.dp, Color(0xFFAAA8A2), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val middle = size.height / 2f
                clipRect(top = middle, bottom = size.height) {
                    drawRect(
                        brush = Brush.verticalGradient(
                            colors = listOf(Color(0xFFAAA9A5), Color.White),
                            startY = middle,
                            endY = size.height,
                        ),
                    )
                }
                drawLine(
                    color = Color(0xFF868580),
                    start = Offset(0f, middle),
                    end = Offset(size.width, middle),
                    strokeWidth = 1.dp.toPx(),
                )
            }
        }
    }
}

private enum class DialGesture { Pending, Holding, Swipe, Arc }

/** Also catches a sparse input event whose chord jumps over the center disk. */
private fun segmentCrossesCenter(from: Offset, to: Offset, center: Offset, radius: Float): Boolean {
    val relative = from - center
    val delta = to - from
    val lengthSquared = delta.x * delta.x + delta.y * delta.y
    val progress = if (lengthSquared == 0f) 0f
        else (-(relative.x * delta.x + relative.y * delta.y) / lengthSquared).coerceIn(0f, 1f)
    return (relative + delta * progress).getDistance() < radius
}

private fun angleFromCenter(position: Offset, center: Offset): Float =
    atan2(position.y - center.y, position.x - center.x)

private fun normalizedAngle(angle: Float): Float = when {
    angle > PI -> (angle - 2 * PI).toFloat()
    angle < -PI -> (angle + 2 * PI).toFloat()
    else -> angle
}

@Preview(name = "Dial control", widthDp = 112, heightDp = 112, showBackground = true)
@Composable
private fun DialControlPreview() {
    CodexMacroTheme {
        DialControl(
            enabled = true,
            modifier = Modifier.fillMaxSize(),
            onKey = { _, _, _ -> },
        )
    }
}
