package com.patchself.codexmacro

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import com.patchself.codexmacro.bluetooth.ControllerSettings
import com.patchself.codexmacro.bluetooth.CustomKeyBinding
import com.patchself.codexmacro.bluetooth.KeyboardKey
import com.patchself.codexmacro.bluetooth.KeyboardModifier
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
                    state = state.value, settings = ControllerSettings(focusComposerBeforeTab = false),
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
        }
        // Dot is independent of Tab, the vendor handshake, and the audio receiver.
        val dot = composeRule.onNodeWithContentDescription(context.getString(R.string.keyboard_dot_label), substring = false)
        dot.assertIsDisplayed().assertIsEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,
                context.getString(R.string.keyboard_dot_context)))
        dot.performTouchInput { click() }
        composeRule.runOnIdle {
            assertEquals(4, keyboardEvents.size)
            assertEquals(listOf(true, false), keyboardEvents.drop(2).map { it.second })
            assertTrue(keyboardEvents.drop(2).all { (binding, _) ->
                binding.key == KeyboardKey.Period && binding.modifiers == KeyboardModifier.Control.mask
            })
            assertTrue(nativeEvents.isEmpty())
            state.value = state.value.copy(readiness = state.value.readiness.copy(keyboardReady = false))
        }
        tab.assertIsNotEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,
                context.getString(R.string.keyboard_tab_unavailable)))
        tab.performTouchInput { click() }
        dot.assertIsNotEnabled().performTouchInput { click() }
        composeRule.runOnIdle {
            assertEquals(4, keyboardEvents.size)
            assertTrue(nativeEvents.isEmpty())
        }
    }

    @Test
    fun defaultAcceptRequiresBothLinksAndCanOptOutWithoutTouchingCustomTab() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val layers = CustomKeyBinding.defaultLayers.map { it.toMutableList() }
        layers[0][0] = CustomKeyBinding(key = KeyboardKey.Tab)
        val settings = mutableStateOf(ControllerSettings(customLayers = layers))
        val state = mutableStateOf(ControllerState(
            phase = ControllerPhase.ADVERTISING,
            readiness = ControllerReadiness(bluetoothLinked = true, keyboardReady = true),
        ))
        val keyboardEvents = mutableListOf<Pair<CustomKeyBinding, Boolean>>()
        val nativeEvents = mutableListOf<String>()
        var accepts = 0
        composeRule.setContent {
            CodexMacroTheme {
                CodexMicroApp(
                    state = state.value, settings = settings.value,
                    onSettingsChange = { settings.value = it }, onStart = {}, onStop = {},
                    onOpenBluetoothSettings = {},
                    onKey = { key, _, _ -> nativeEvents.add(key) },
                    onShortcut = { binding, pressed -> keyboardEvents.add(binding to pressed) },
                    onAcceptPrediction = { accepts++ },
                    onJoystick = { _, _ -> }, onCycleLayer = {},
                )
            }
        }
        val acceptLabel = context.getString(R.string.keyboard_accept_label)
        composeRule.onNodeWithContentDescription(acceptLabel).assertIsNotEnabled()
        composeRule.onNodeWithText(context.getString(R.string.action_settings)).performClick()
        val focusToggle = composeRule.onNodeWithText(context.getString(R.string.settings_focus_composer))
        focusToggle.performScrollTo().performTouchInput { click() }
        composeRule.runOnIdle { assertEquals(false, settings.value.focusComposerBeforeTab) }
        composeRule.onNodeWithText(context.getString(R.string.action_done)).performScrollTo().performClick()
        composeRule.onNodeWithContentDescription("Tab").assertIsEnabled()

        composeRule.onNodeWithText(context.getString(R.string.action_settings)).performClick()
        focusToggle.performScrollTo().performTouchInput { click() }
        composeRule.runOnIdle { assertTrue(settings.value.focusComposerBeforeTab) }
        composeRule.onNodeWithText(context.getString(R.string.action_done)).performScrollTo().performClick()
        val accept = composeRule.onNodeWithContentDescription(acceptLabel, substring = false)
        accept.assertIsDisplayed().assertIsNotEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,
                context.getString(R.string.keyboard_accept_unavailable)))
        accept.performTouchInput { click() }
        composeRule.runOnIdle {
            assertEquals(0, accepts)
            assertTrue(nativeEvents.isEmpty() && keyboardEvents.isEmpty())
            state.value = state.value.copy(phase = ControllerPhase.CONNECTED,
                readiness = state.value.readiness.copy(nativeControlReady = true))
        }
        accept.assertIsEnabled().assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,
            context.getString(R.string.keyboard_accept_context)))
        accept.performTouchInput { click() }
        composeRule.runOnIdle {
            assertEquals(1, accepts)
            assertTrue(nativeEvents.isEmpty() && keyboardEvents.isEmpty())
            settings.value = settings.value.copy(activeLayer = 1)
        }
        composeRule.onAllNodesWithContentDescription(acceptLabel, substring = false).assertCountEquals(0)
        composeRule.onNodeWithContentDescription("Tab").assertIsDisplayed().assertIsEnabled()
            .performTouchInput { click() }
        composeRule.runOnIdle {
            assertEquals(1, accepts)
            assertEquals(listOf(true, false), keyboardEvents.map { it.second })
            assertTrue(keyboardEvents.all { it.first.key == KeyboardKey.Tab && it.first.modifiers == 0 })
            assertTrue(nativeEvents.isEmpty())
        }
    }
}

/** Executed on the rotated disposable emulator, not an artificially cramped preview. */
class PredictionTabLandscapeTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun originalLandscapeBoardAndCustomLayersKeepTheirNativeControls() {
        val settings = mutableStateOf(ControllerSettings())
        val keyboardEvents = mutableListOf<Boolean>()
        val nativeEvents = mutableListOf<Triple<String, Int, Int?>>()
        composeRule.setContent {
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
        val root = composeRule.onRoot()
        val bounds = root.fetchSemanticsNode().boundsInRoot
        assertTrue("Expected actual rotated emulator viewport, got $bounds", bounds.width > bounds.height)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.openFileOutput("controller-landscape-virtual.png", 0).use {
            check(root.captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        val agent = composeRule.onNodeWithContentDescription("Agent 1")
        agent.assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithContentDescription("Dial").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Analog stick").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Mic").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Accept").assertIsNotEnabled()
        agent.performTouchInput { click() }
        composeRule.runOnIdle {
            assertEquals(listOf(Triple("AG00", 1, 0), Triple("AG00", 0, 0)), nativeEvents)
            assertTrue(keyboardEvents.isEmpty())
            settings.value = settings.value.copy(activeLayer = 1)
        }
        // The native-layer shortcut does not duplicate or modify existing custom bindings.
        composeRule.onAllNodesWithContentDescription("Accept", substring = false).assertCountEquals(0)
        composeRule.onNodeWithContentDescription("Layer 2").assertIsDisplayed()
    }
}
