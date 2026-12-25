package com.patchself.codexmacro

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.patchself.codexmacro.ui.components.DialControl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class DialControlTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun centerPressSendsPressAndRelease() {
        val events = mutableListOf<String>()
        composeRule.setContent {
            DialControl(
                enabled = true,
                modifier = Modifier.size(200.dp),
                onKey = { key, action, _ -> events += "$key:$action" },
            )
        }

        composeRule.onNodeWithContentDescription("Dial").performTouchInput {
            down(center)
            advanceEventTime(120)
            up()
        }

        composeRule.runOnIdle {
            assertEquals(listOf("ENC:1", "ENC:0"), events)
        }
    }

    @Test
    fun centerSwipeHasDetentsInBothDirectionsWithoutAccidentalCenterPress() {
        val events = mutableListOf<String>()
        composeRule.setContent {
            DialControl(
                enabled = true,
                modifier = Modifier.size(200.dp),
                onKey = { key, action, _ -> events += "$key:$action" },
            )
        }
        val dial = composeRule.onNodeWithContentDescription("Dial")
        dial.performTouchInput {
            down(center)
            moveTo(Offset(width * 0.9f, height / 2f), 80)
            up()
        }
        var rightSteps = 0
        composeRule.runOnIdle {
            rightSteps = events.size
            assertTrue(rightSteps > 0)
            assertTrue(events.all { it == "ENC_CC:2" })
            events.clear()
        }
        dial.performTouchInput {
            down(center)
            moveTo(Offset(width * 0.1f, height / 2f), 80)
            up()
        }
        composeRule.runOnIdle {
            assertEquals(rightSteps, events.size)
            assertTrue(events.all { it == "ENC_CW:2" })
        }
    }

    @Test
    fun clockwiseOuterDragKeepsOriginalDetentsAndOneHapticPerStep() {
        val events = mutableListOf<String>()
        val ticks = mutableListOf<HapticFeedbackType>()
        composeRule.setContent {
            CompositionLocalProvider(LocalHapticFeedback provides object : HapticFeedback {
                override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                    ticks += hapticFeedbackType
                }
            }) {
                DialControl(
                    enabled = true,
                    modifier = Modifier.size(200.dp),
                    onKey = { key, action, _ -> events += "$key:$action" },
                )
            }
        }

        composeRule.onNodeWithContentDescription("Dial").performTouchInput {
            down(Offset(width * 0.9f, height / 2f))
            moveTo(Offset(width / 2f, height * 0.9f), 200)
            up()
        }

        composeRule.runOnIdle {
            assertTrue(events.size >= 5)
            assertTrue(events.all { it == "ENC_CC:2" })
            assertEquals(events.size, ticks.size)
        }
    }

    @Test
    fun rimCrossingCenterDoesNotManufactureHalfTurnDetents() {
        val events = mutableListOf<String>()
        composeRule.setContent {
            DialControl(enabled = true, modifier = Modifier.size(200.dp), onKey = { key, action, _ ->
                events += "$key:$action"
            })
        }
        val dial = composeRule.onNodeWithContentDescription("Dial")
        dial.performTouchInput {
            down(Offset(width * .9f, height / 2f))
            moveTo(center, 80)
            moveTo(Offset(width * .1f, height / 2f), 80)
            up()
        }
        composeRule.runOnIdle { assertTrue(events.isEmpty()) }
        // A sparse event crossing the disk also cannot look like a half turn.
        dial.performTouchInput {
            down(Offset(width * .9f, height / 2f))
            moveTo(Offset(width * .1f, height / 2f), 80)
            moveTo(Offset(width / 2f, height * .1f), 80)
            up()
        }
        composeRule.runOnIdle {
            assertTrue(events.size in 5..6)
            assertTrue(events.all { it == "ENC_CC:2" })
        }
    }

    @Test
    fun deliberateHoldCancelsWithOneReleaseAndDisabledControlIsSilent() {
        val events = CopyOnWriteArrayList<String>()
        val ticks = mutableListOf<HapticFeedbackType>()
        val enabled = mutableStateOf(true)
        composeRule.setContent {
            CompositionLocalProvider(LocalHapticFeedback provides object : HapticFeedback {
                override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                    ticks += hapticFeedbackType
                }
            }) {
                DialControl(
                    enabled = enabled.value,
                    modifier = Modifier.size(200.dp),
                    onKey = { key, action, _ -> events += "$key:$action" },
                )
            }
        }
        val dial = composeRule.onNodeWithContentDescription("Dial")
        // Canceling an undecided center touch cannot activate a command.
        dial.performTouchInput { down(center); cancel() }
        composeRule.runOnIdle { assertTrue(events.isEmpty()); assertTrue(ticks.isEmpty()) }
        dial.performTouchInput { down(center) }
        composeRule.waitUntil(timeoutMillis = 3000) { events.contains("ENC:1") }
        dial.performTouchInput { cancel() }
        composeRule.runOnIdle {
            assertEquals(listOf("ENC:1", "ENC:0"), events)
            assertEquals(1, ticks.size)
            enabled.value = false
        }
        dial.performTouchInput { down(center); up() }
        composeRule.runOnIdle {
            assertEquals(listOf("ENC:1", "ENC:0"), events)
            assertEquals(1, ticks.size)
        }
    }
}
