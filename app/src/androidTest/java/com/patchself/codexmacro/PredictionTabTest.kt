package com.patchself.codexmacro

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.patchself.codexmacro.bluetooth.ControllerSettings
import com.patchself.codexmacro.bluetooth.CustomKeyBinding
import com.patchself.codexmacro.bluetooth.KeyboardKey
import com.patchself.codexmacro.protocol.ControllerPhase
import com.patchself.codexmacro.protocol.ControllerReadiness
import com.patchself.codexmacro.protocol.ControllerState
import com.patchself.codexmacro.ui.CodexMicroApp
import com.patchself.codexmacro.ui.theme.CodexMacroTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class PredictionTabTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun keyboardOnlyTabIsOneExactTapAndDisabledWithoutSubscription() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val state = mutableStateOf(ControllerState(
            phase = ControllerPhase.ADVERTISING,
            readiness = ControllerReadiness(bluetoothLinked = true, keyboardReady = true),
        ))
        val keyboardEvents = mutableListOf<Pair<CustomKeyBinding, Boolean>>()
        val nativeEvents = mutableListOf<String>()
        composeRule.setContent {
            CodexMacroTheme {
                CodexMicroApp(
                    state = state.value, settings = ControllerSettings(),
                    onSettingsChange = {}, onStart = {}, onStop = {}, onOpenBluetoothSettings = {},
                    onKey = { key, _, _ -> nativeEvents.add(key) },
                    onShortcut = { binding, pressed -> keyboardEvents.add(binding to pressed) },
                    onJoystick = { _, _ -> }, onCycleLayer = {},
                )
            }
        }
        // Keyboard delivery is independent of the native Codex handshake.
        composeRule.onNodeWithContentDescription("Agent 1").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Mic").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onAllNodesWithContentDescription("Tab", substring = false).assertCountEquals(1)
        val tab = composeRule.onNodeWithContentDescription("Tab", substring = false)
        tab.assertIsDisplayed().assertIsEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("Tab")))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,
                context.getString(R.string.keyboard_tab_context)))
        tab.performTouchInput { click() }
        composeRule.runOnIdle {
            assertEquals(listOf(true, false), keyboardEvents.map { it.second })
            assertTrue(keyboardEvents.all { (binding, _) ->
                binding.key == KeyboardKey.Tab && binding.modifiers == 0
            })
            assertTrue(nativeEvents.isEmpty())
            state.value = state.value.copy(readiness = state.value.readiness.copy(keyboardReady = false))
        }
        tab.assertIsNotEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,
                context.getString(R.string.keyboard_tab_unavailable)))
        tab.performTouchInput { click() }
        composeRule.runOnIdle {
            assertEquals(2, keyboardEvents.size)
            assertTrue(nativeEvents.isEmpty())
        }
    }

    @Test
    fun originalLandscapeBoardAndCustomLayersKeepTheirNativeControls() {
        val settings = mutableStateOf(ControllerSettings())
        val keyboardEvents = mutableListOf<Boolean>()
        val nativeEvents = mutableListOf<Triple<String, Int, Int?>>()
        composeRule.setContent {
            // A deliberately wide viewport exercises the production adaptive entry point.
            Box(Modifier.size(390.dp, 260.dp)) {
                CodexMacroTheme {
                    CodexMicroApp(
                        state = ControllerState(
                            phase = ControllerPhase.CONNECTED,
                            readiness = ControllerReadiness(bluetoothLinked = true, nativeControlReady = true),
                        ),
                        settings = settings.value,
                        onSettingsChange = { settings.value = it }, onStart = {}, onStop = {},
                        onOpenBluetoothSettings = {},
                        onKey = { key, action, agent -> nativeEvents.add(Triple(key, action, agent)) },
                        onShortcut = { _, pressed -> keyboardEvents.add(pressed) },
                        onJoystick = { _, _ -> }, onCycleLayer = {},
                    )
                }
            }
        }
        val agent = composeRule.onNodeWithContentDescription("Agent 1")
        agent.assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithContentDescription("Dial").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Analog stick").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Mic").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Tab").assertIsNotEnabled()
        agent.performTouchInput { click() }
        composeRule.runOnIdle {
            assertEquals(listOf(Triple("AG00", 1, 0), Triple("AG00", 0, 0)), nativeEvents)
            assertTrue(keyboardEvents.isEmpty())
            settings.value = settings.value.copy(activeLayer = 1)
        }
        // The native-layer shortcut does not duplicate or modify existing custom bindings.
        composeRule.onAllNodesWithContentDescription("Tab", substring = false).assertCountEquals(0)
        composeRule.onNodeWithContentDescription("Layer 2").assertIsDisplayed()
    }
}
