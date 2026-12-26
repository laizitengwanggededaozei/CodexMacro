package com.patchself.codexmacro.ui

import android.animation.ValueAnimator
import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.patchself.codexmacro.R

internal enum class CrossTarget(val icon: String, val label: Int, val angle: Double?) {
    Stick("", R.string.analog_stick_description, null),
    Up("↑", R.string.cross_up, .75),
    Left("←", R.string.cross_left, .5),
    Center("×", R.string.cross_cancel, null),
    Right("→", R.string.cross_right, 0.0),
    Down("↓", R.string.cross_down, .25);
}

/** Temporary local selection. No host event until a valid target is released. */
internal class BorrowedJoystick(private val onOpen: () -> Unit = {}) {
    var open by mutableStateOf(false)
        private set
    var selected by mutableStateOf<CrossTarget?>(null)
        private set
    var trail by mutableStateOf<Pair<Offset, Offset>?>(null)
        private set
    val slots = mutableMapOf<CrossTarget, Rect>()
    var coordinates: LayoutCoordinates? = null
    var epoch = 0L
        private set
    private var previous: Offset? = null

    fun show() {
        if (!open) {
            // Opening the compass is a new deliberate intent, even before a
            // direction is chosen. Cancel deferred composer input immediately.
            onOpen()
            open = true
        }
    }
    fun close() {
        epoch++
        open = false
        selected = null
        trail = null
        previous = null
    }
    fun hit(point: Offset): CrossTarget? = slots.entries.firstOrNull { it.value.contains(point) }?.key
    fun clearMotion() { selected = null; trail = null; previous = null }
    fun move(point: Offset, onEntry: () -> Unit) {
        val target = hit(point)?.takeIf { it.angle != null }
        if (target != null && target != selected) onEntry()
        selected = target
        trail = previous?.let { it to point }
        previous = point
    }
    fun choose(target: CrossTarget?, dispatch: (Double) -> Unit) {
        if (!open) return
        val angle = target?.angle
        close()
        if (angle != null) dispatch(angle)
    }
}

internal fun Modifier.crossSlot(cross: BorrowedJoystick?, target: CrossTarget): Modifier =
    if (cross == null) this else onGloballyPositioned { cross.slots[target] = it.boundsInRoot() }

/** Intercept only a stick gesture or an already-open cross. All other normal touches
 * pass to their original controls. The parent owns the whole absolute gesture,
 * including pointer cancellation and releases over a different existing key. */
internal fun Modifier.crossGestures(
    cross: BorrowedJoystick,
    eligible: Boolean,
    dispatch: (Double) -> Unit,
    onEntry: () -> Unit,
): Modifier = onGloballyPositioned { cross.coordinates = it }
    .pointerInput(cross, eligible) {
        if (!eligible) return@pointerInput
        try {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val coordinates = cross.coordinates ?: return@awaitEachGesture
                val start = coordinates.localToRoot(down.position)
                val wasOpen = cross.open
                val origin = cross.hit(start)
                if (!wasOpen && origin != CrossTarget.Stick) return@awaitEachGesture
                down.consume()
                cross.show()
                val epoch = cross.epoch
                cross.move(start, onEntry)
                var leaveOpen = false
                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (!cross.open || cross.epoch != epoch) {
                            event.changes.forEach { it.consume() }
                            if (event.changes.none { it.pressed }) break
                            continue
                        }
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (event.changes.any { it.id != down.id && it.pressed }) {
                            event.changes.forEach { it.consume() }
                            break
                        }
                        if (change.isConsumed) break
                        val point = coordinates.localToRoot(change.position)
                        change.consume()
                        if (!change.pressed) {
                            val target = cross.hit(point)
                            if (!wasOpen && target == CrossTarget.Stick &&
                                (point - start).getDistance() <= viewConfiguration.touchSlop) {
                                leaveOpen = true
                            } else {
                                if (target?.angle != null && target != cross.selected) onEntry()
                                cross.choose(target, dispatch)
                            }
                            break
                        }
                        cross.move(point, onEntry)
                    }
                } finally {
                    if (cross.epoch == epoch) {
                        if (!leaveOpen) cross.close()
                        else cross.clearMotion()
                    }
                }
            }
        } finally {
            cross.close()
        }
    }

@Composable
internal fun CrossKey(
    cross: BorrowedJoystick,
    target: CrossTarget,
    modifier: Modifier,
    dispatch: (Double) -> Unit,
    onEntry: () -> Unit,
) {
    val selected = cross.selected == target
    val shape = RoundedCornerShape(12.dp)
    val description = stringResource(target.label)
    // The borrowed slots mirror their layer-one native function. The direction
    // protocol and location remain unchanged; no inferred mapping on other layers.
    val functionLabel = when (target) {
        CrossTarget.Up -> stringResource(R.string.agent_description, 2)
        CrossTarget.Left -> stringResource(R.string.agent_description, 4)
        CrossTarget.Right -> stringResource(R.string.agent_description, 6)
        CrossTarget.Down -> stringResource(R.string.keycap_reject)
        CrossTarget.Center, CrossTarget.Stick -> null
    }
    Box(
        modifier.crossSlot(cross, target)
            .shadow(if (selected) 1.dp else 3.dp, shape)
            .background(if (selected) Color(0xFFD9EDE1) else Color(0xFFF9F8F4), shape)
            .border(if (selected) 2.dp else 1.dp, if (selected) Color(0xFF478C68) else Color(0xFFC5D1C8), shape)
            .semantics {
                contentDescription = description
                if (functionLabel != null) stateDescription = functionLabel
                role = Role.Button
                this.selected = selected
                onClick {
                    if (cross.open) { if (target.angle != null) onEntry(); cross.choose(target, dispatch); true } else false
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (functionLabel == null) {
            Text(target.icon, fontSize = 29.sp, fontWeight = FontWeight.Medium, color = Color(0xFF313B34))
        } else {
            Text(functionLabel, fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Color(0xFF313B34),
                textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun androidx.compose.foundation.layout.BoxScope.CrossTrail(cross: BorrowedJoystick) {
    // No animation, persistence or particles. A short line follows the finger only
    // during movement, and is omitted when system animations are disabled.
    if (Build.VERSION.SDK_INT >= 26 && !ValueAnimator.areAnimatorsEnabled()) return
    Canvas(Modifier.matchParentSize()) {
        val (previous, current) = cross.trail ?: return@Canvas
        val origin = cross.coordinates?.positionInRoot() ?: return@Canvas
        val delta = current - previous
        val length = delta.getDistance()
        if (length <= 1f) return@Canvas
        drawLine(Color(0xFF5C9977).copy(alpha = .54f),
            current - origin - delta * (minOf(length, 52.dp.toPx()) / length),
            current - origin, strokeWidth = 2.5.dp.toPx(), cap = StrokeCap.Round)
    }
}
