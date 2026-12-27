package com.patchself.codexmacro.ui

import android.icu.text.BreakIterator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.MotionDurationScale
import java.util.Locale
import kotlin.coroutines.coroutineContext

/** A visual-only prefix of an already received transcript, never a recognition result. */
internal data class SpeechRevealFrame(val atMs: Long, val text: String)

internal fun speechRevealFrames(
    visible: String,
    previous: String,
    actual: String,
    enabled: Boolean,
    graphemeEnds: List<Int>,
): List<SpeechRevealFrame> {
    fun snap() = listOf(SpeechRevealFrame(0, actual))
    if (!enabled || !actual.startsWith(previous) || !actual.startsWith(visible) ||
        (visible.isNotEmpty() && visible.length !in graphemeEnds)) return snap()
    val suffix = graphemeEnds.filter { it > visible.length }
    // One glyph needs no motion; backlog is never replayed as a typing queue.
    if (suffix.size !in 2..4) return snap()
    val step = minOf(70L, 90L / (suffix.size - 1))
    return suffix.mapIndexed { i, end -> SpeechRevealFrame(i * step, actual.substring(0, end)) }
}

internal fun graphemeEndOffsets(text: String): List<Int> {
    val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
    iterator.setText(text)
    return buildList {
        iterator.first()
        var next = iterator.next()
        while (next != BreakIterator.DONE) {
            add(next)
            next = iterator.next()
        }
    }
}

/**
 * One presentation owner per controller, independent of the compact/wide preview slot.
 * The raw transcript is never mutated and no Bluetooth or capture callback waits for this.
 */
@Composable
internal fun rememberSpeechReveal(actual: String, recording: Boolean): State<String> {
    val shown = remember { mutableStateOf(actual) }
    val previous = remember { mutableStateOf(actual) }
    val latest = rememberUpdatedState(actual)
    val active = rememberUpdatedState(recording)

    LaunchedEffect(actual, recording) {
        val scale = coroutineContext[MotionDurationScale]
        val frames = speechRevealFrames(shown.value, previous.value, actual,
            recording && scale?.scaleFactor != 0f, graphemeEndOffsets(actual))
        previous.value = actual
        shown.value = frames.first().text
        if (frames.size == 1) return@LaunchedEffect

        // Frame-clock deadlines, not a queue of sleeps. On a slow frame jump
        // straight to the presently due real prefix instead of extending latency.
        val start = withFrameMillis { it }
        var index = 1
        while (index < frames.size) {
            withFrameMillis { now ->
                if (scale?.scaleFactor == 0f) {
                    shown.value = actual
                    index = frames.size
                } else {
                    val elapsed = now - start
                    while (index < frames.size && frames[index].atMs <= elapsed) {
                        shown.value = frames[index++].text
                    }
                }
            }
        }
    }

    // Corrections, clear, stop and send must be visually truthful immediately,
    // even before the keyed effect has restarted. Only the preview reads this state.
    return remember {
        derivedStateOf {
            val target = latest.value
            if (!active.value || !target.startsWith(previous.value) || !target.startsWith(shown.value))
                target else shown.value
        }
    }
}
