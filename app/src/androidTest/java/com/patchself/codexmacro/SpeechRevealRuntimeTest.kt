package com.patchself.codexmacro

import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.patchself.codexmacro.ui.components.SpeechPreview
import com.patchself.codexmacro.ui.graphemeEndOffsets
import com.patchself.codexmacro.ui.rememberSpeechReveal
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Actual Compose frame-clock behavior plus Android ICU, no physical speech or transport. */
class SpeechRevealRuntimeTest {
    private val motion = object : MotionDurationScale {
        override var scaleFactor = 1f
    }
    @get:Rule val ui = createComposeRule(effectContext = motion)

    @Test fun revealUsesActualGraphemesAndCanonicalAccessibilityWithoutBacklog() {
        assertEquals(listOf(2, 7, 11), graphemeEndOffsets("Á👩‍💻🇨🇳"))
        val raw = mutableStateOf("")
        val recording = mutableStateOf(true)
        lateinit var display: State<String>
        ui.setContent {
            val shown = rememberSpeechReveal(raw.value, recording.value)
            SideEffect { display = shown }
            SpeechPreview(raw.value, displayed = shown)
        }
        ui.mainClock.autoAdvance = false
        try {
            fun frames(n: Int = 2) {
                repeat(n) { ui.mainClock.advanceTimeByFrame() }
                ui.waitForIdle()
            }
            fun change(text: String, active: Boolean = true) {
                ui.runOnIdle { raw.value = text; recording.value = active }
                frames()
            }
            fun visible(expected: String) = ui.runOnIdle { assertEquals(expected, display.value) }
            change("你好")
            visible("你")
            // The complete, true interim transcript is already accessible.
            ui.onNodeWithText("你好", useUnmergedTree = true).assertIsDisplayed()
            ui.mainClock.advanceTimeBy(112)
            ui.waitForIdle()
            visible("你好")

            change("你好世界")
            visible("你好世")
            // Correction to a not-yet-revealed glyph snaps rather than animating old text.
            change("你好世间")
            visible("你好世间")
            change("你好世间再见")
            visible("你好世间再")
            change("")
            visible("")
            ui.mainClock.advanceTimeBy(200)
            ui.waitForIdle()
            visible("")

            change("最后")
            visible("最")
            change("最后确认", active = false)
            visible("最后确认")
            ui.onNodeWithText("最后确认", useUnmergedTree = true).assertIsDisplayed()
            // Motion disabled: no staged visual suffix.
            ui.runOnIdle { motion.scaleFactor = 0f }
            change("最后确认完成")
            visible("最后确认完成")
        } finally { ui.mainClock.autoAdvance = true }
    }
}
