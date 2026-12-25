package com.patchself.codexmacro

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.test.platform.app.InstrumentationRegistry
import com.patchself.codexmacro.bluetooth.ControllerSettings
import com.patchself.codexmacro.bluetooth.CustomKeyBinding
import com.patchself.codexmacro.bluetooth.KeyboardKey
import com.patchself.codexmacro.protocol.ControllerPhase
import com.patchself.codexmacro.protocol.ControllerReadiness
import com.patchself.codexmacro.protocol.ControllerState
import com.patchself.codexmacro.ui.ControllerCallbacks
import com.patchself.codexmacro.ui.ThumbDock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** The automation target joins the key usage to one real Compose button, not its hint text. */
class ThumbDockTabTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun exactTabNodeKeepsContextAndCannotDispatchWhenDisabled() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val ready = mutableStateOf(true)
        val keyboardEvents = mutableListOf<Pair<CustomKeyBinding, Boolean>>()
        val nativeEvents = mutableListOf<String>()
        composeRule.setContent {
            ThumbDock(
                state = ControllerState(
                    phase = ControllerPhase.CONNECTED,
                    readiness = ControllerReadiness(bluetoothLinked = true, keyboardReady = ready.value),
                ),
                settings = ControllerSettings(),
                callbacks = ControllerCallbacks(
                    onStart = {}, onStop = {}, onOpenBluetoothSettings = {}, onOpenSettings = {},
                    onKey = { key, _, _ -> nativeEvents.add(key) },
                    onShortcut = { binding, pressed -> keyboardEvents.add(binding to pressed) },
                    onJoystick = { _, _ -> }, onCycleLayer = {},
                ),
                compact = true,
                modifier = Modifier.fillMaxSize(),
            )
        }

        composeRule.onAllNodesWithContentDescription("Tab", substring = false).assertCountEquals(1)
        val tab = composeRule.onNodeWithContentDescription("Tab", substring = false)
        tab.assertIsDisplayed().assertIsEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("Tab")))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,
                context.getString(R.string.thumb_tab_description)))
        composeRule.onNodeWithText(context.getString(R.string.thumb_tab_hint), useUnmergedTree = true)
            .assertIsDisplayed()
        tab.performTouchInput { click() }
        composeRule.runOnIdle {
            assertEquals(listOf(true, false), keyboardEvents.map { it.second })
            assertTrue(keyboardEvents.all { (binding, _) ->
                binding.key == KeyboardKey.Tab && binding.modifiers == 0
            })
            assertTrue(nativeEvents.isEmpty())
            ready.value = false
        }

        tab.assertIsNotEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,
                context.getString(R.string.thumb_tab_unavailable)))
        composeRule.onNodeWithText(context.getString(R.string.thumb_tab_unavailable), useUnmergedTree = true)
            .assertIsDisplayed()
        tab.performTouchInput { click() }
        composeRule.runOnIdle {
            assertEquals(2, keyboardEvents.size)
            assertTrue(nativeEvents.isEmpty())
        }
    }

    @Test
    fun compactDeckScrollsDiscreteKeysWithoutMovingOrActivatingHeldKeys() {
        val nativeEvents = mutableListOf<Triple<String, Int, Int?>>()
        val keyboardEvents = mutableListOf<Boolean>()
        val joystickEvents = mutableListOf<Pair<Double, Double>>()
        composeRule.setContent {
            // Deliberately constrain the actual deck, not merely the emulator's full-screen view.
            Box(Modifier.size(320.dp, 380.dp)) {
                ThumbDock(
                    state = ControllerState(
                        phase = ControllerPhase.CONNECTED,
                        readiness = ControllerReadiness(
                            bluetoothLinked = true, nativeControlReady = true, keyboardReady = true,
                        ),
                    ),
                    settings = ControllerSettings(),
                    callbacks = ControllerCallbacks(
                        onStart = {}, onStop = {}, onOpenBluetoothSettings = {}, onOpenSettings = {},
                        onKey = { key, action, agent -> nativeEvents.add(Triple(key, action, agent)) },
                        onShortcut = { _, pressed -> keyboardEvents.add(pressed) },
                        onJoystick = { angle, distance -> joystickEvents.add(angle to distance) },
                        onCycleLayer = {},
                    ),
                    compact = true,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        val first = composeRule.onNodeWithContentDescription("Agent 1")
        val last = composeRule.onNodeWithContentDescription("Agent 6")
        val area = composeRule.onNodeWithTag("thumb-discrete-scroll")
        val tab = composeRule.onNodeWithContentDescription("Tab")
        val mic = composeRule.onNodeWithContentDescription("Mic ·", substring = true)
        val direction = composeRule.onNodeWithContentDescription("Up")
        val center = composeRule.onNodeWithContentDescription("Press")
        first.assertIsDisplayed()
        tab.assertIsNotDisplayed()
        mic.assertIsDisplayed()
        direction.assertIsDisplayed()
        center.assertIsDisplayed()
        val micBounds = mic.fetchSemanticsNode().boundsInRoot
        val directionBounds = direction.fetchSemanticsNode().boundsInRoot
        val dialBounds = center.fetchSemanticsNode().boundsInRoot
        val viewport = area.fetchSemanticsNode().boundsInRoot

        // A real drag over enabled buttons must never send a control event.
        area.performTouchInput { swipeUp() }
        tab.performScrollTo().assertIsDisplayed()
        composeRule.runOnIdle {
            assertTrue("Scrolling dispatched native control in viewport $viewport", nativeEvents.isEmpty())
            assertTrue(keyboardEvents.isEmpty())
            assertTrue(joystickEvents.isEmpty())
        }
        assertEquals(micBounds, mic.fetchSemanticsNode().boundsInRoot)
        assertEquals(directionBounds, direction.fetchSemanticsNode().boundsInRoot)
        assertEquals(dialBounds, center.fetchSemanticsNode().boundsInRoot)
        last.performScrollTo().assertIsDisplayed().performTouchInput { click() }
        composeRule.runOnIdle {
            assertEquals(listOf(Triple("AG05", 1, 5), Triple("AG05", 0, 5)), nativeEvents)
            assertTrue(keyboardEvents.isEmpty())
            assertTrue(joystickEvents.isEmpty())
        }
        first.performScrollTo().assertIsDisplayed()
    }
}
