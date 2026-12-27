package com.patchself.codexmacro

import android.graphics.Bitmap
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import androidx.activity.ComponentActivity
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
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import com.patchself.codexmacro.bluetooth.ControllerSettings
import com.patchself.codexmacro.bluetooth.CustomKeyBinding
import com.patchself.codexmacro.bluetooth.KeyboardKey
import com.patchself.codexmacro.bluetooth.PredictionSequence
import com.patchself.codexmacro.protocol.ControllerPhase
import com.patchself.codexmacro.protocol.ControllerReadiness
import com.patchself.codexmacro.protocol.ControllerState
import com.patchself.codexmacro.ui.CodexMicroApp
import com.patchself.codexmacro.ui.MicPhase
import com.patchself.codexmacro.ui.MicPresentation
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
        var dotActions = 0
        var skyActions = 0
        val mic = mutableStateOf(MicPresentation())
        var clearActions = 0
        composeRule.setContent {
            CodexMacroTheme {
                CodexMicroApp(
                    state = state.value, settings = ControllerSettings(focusComposerBeforeTab = false),
                    onSettingsChange = {}, onStart = {}, onStop = {}, onOpenBluetoothSettings = {},
                    onKey = { key, _, _ -> nativeEvents.add(key) },
                    onShortcut = { binding, pressed -> keyboardEvents.add(binding to pressed) },
                    onOpenDot = { dotActions++ },
                    onOpenSkydive = { skyActions++ },
                    micPresentation = mic.value,
                    onClearComposer = { clearActions++ },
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
        // Removed UI entry points must not take space or dispatch actions.
        val dotLabel = context.getString(R.string.keyboard_dot_label)
        val skyLabel = context.getString(R.string.keyboard_skydive_label)
        fun assertAbsent() {
            composeRule.onAllNodesWithContentDescription(dotLabel, substring = false).assertCountEquals(0)
            composeRule.onAllNodesWithContentDescription(skyLabel, substring = false).assertCountEquals(0)
        }
        assertAbsent()
        val clear = composeRule.onNodeWithContentDescription(context.getString(R.string.composer_clear_label))
        clear.assertIsNotEnabled().performTouchInput { click() }
        composeRule.runOnIdle { assertEquals(0, clearActions) }
        for (phase in listOf(MicPhase.Connecting, MicPhase.RecordingPhone, MicPhase.RecordingHeadset, MicPhase.Draining)) {
            composeRule.runOnIdle { mic.value = MicPresentation(phase = phase) }
            assertAbsent()
        }
        composeRule.runOnIdle { mic.value = MicPresentation() }
        composeRule.runOnIdle {
            state.value = state.value.copy(readiness = state.value.readiness.copy(keyboardReady = false))
        }
        tab.assertIsNotEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,
                context.getString(R.string.keyboard_tab_unavailable)))
        tab.performTouchInput { click() }
        assertAbsent()
        composeRule.runOnIdle {
            assertEquals(0, skyActions)
            assertEquals(2, keyboardEvents.size)
            assertEquals(0, dotActions)
            assertTrue(nativeEvents.isEmpty())
        }
    }

    @Test
    fun openingCrossCancelsPendingAcceptBeforeSelectingAnyDirection() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        var now = 0L
        var pending: PredictionSequence? = null
        var cancellations = 0
        val native = mutableListOf<String>()
        val keyboard = mutableListOf<CustomKeyBinding>()
        val pulses = mutableListOf<Double>()
        composeRule.setContent {
            CodexMacroTheme {
                CodexMicroApp(
                    state = ControllerState(phase = ControllerPhase.CONNECTED,
                        readiness = ControllerReadiness(bluetoothLinked = true, nativeControlReady = true, keyboardReady = true)),
                    settings = ControllerSettings(), onSettingsChange = {}, onStart = {}, onStop = {},
                    onOpenBluetoothSettings = {}, onKey = { key, _, _ -> native.add(key) },
                    onShortcut = { binding, _ -> keyboard.add(binding) },
                    onAcceptPrediction = {
                        // Actual production sequence at its neutral focus-settling boundary.
                        pending = PredictionSequence { now }.apply {
                            completed(PredictionSequence.Step.FocusDown, true, true)
                            completed(PredictionSequence.Step.FocusUp, true, true)
                        }
                    },
                    onCancelPrediction = { cancellations++; pending?.cancel() },
                    onJoystick = { _, _ -> }, onJoystickPulse = { pulses += it }, onCycleLayer = {},
                )
            }
        }
        composeRule.onNodeWithContentDescription(context.getString(R.string.keyboard_accept_label)).performTouchInput { click() }
        composeRule.runOnIdle {
            assertTrue(pending != null)
            assertEquals(0, cancellations)
        }
        val stick = composeRule.onNodeWithContentDescription("Analog stick")
        stick.performTouchInput { down(center) }
        composeRule.onNodeWithContentDescription("Down").assertIsDisplayed()
        composeRule.runOnIdle {
            now += PredictionSequence.focusSettleMs
            assertEquals(1, cancellations)
            assertTrue(pending!!.cancelled)
            assertTrue(!pending!!.maySend(PredictionSequence.Step.TabDown, eligible = true))
            assertTrue(native.isEmpty() && keyboard.isEmpty() && pulses.isEmpty())
        }
        stick.performTouchInput { up() }
        composeRule.onAllNodesWithContentDescription("Down").assertCountEquals(0)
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
    @Test fun hidClearRequiresKeyboardAndIsBlockedDuringCaptureWithNoReceiver() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val state = mutableStateOf(ControllerState(phase = ControllerPhase.CONNECTED,
            readiness = ControllerReadiness(bluetoothLinked = true, keyboardReady = true)))
        val mic = mutableStateOf(MicPresentation(localMode = true))
        val preview = MicPreviewState().apply { update("Previous dictation", true) }
        var clears = 0
        var accepted = true
        var captureBusy = false
        val events = mutableListOf<String>()
        composeRule.setContent {
            CodexMacroTheme {
                CodexMicroApp(state = state.value, settings = ControllerSettings(),
                    onSettingsChange = {}, onStart = {}, onStop = {}, onOpenBluetoothSettings = {},
                    onKey = { id, action, _ -> events += "$id:$action" },
                    onShortcut = { _, _ -> events += "shortcut" }, onJoystick = { _, _ -> }, onCycleLayer = {},
                    micPresentation = mic.value.copy(previewText = preview.text), hidClear = true,
                    onClearComposer = { preview.clearIfAccepted(captureBusy) { clears++; accepted } })
            }
        }
        val key = composeRule.onNodeWithContentDescription(context.getString(R.string.composer_clear_label))
        composeRule.onAllNodesWithTag("speech-preview").assertCountEquals(1)
        key.assertIsEnabled().performTouchInput { click() }
        composeRule.onAllNodesWithTag("speech-preview").assertCountEquals(0)
        composeRule.runOnIdle {
            assertEquals(1, clears); assertTrue(events.isEmpty())
            assertEquals("", preview.text); assertTrue(!preview.final)
            preview.update("Next dictation", true)
            captureBusy = true // real activity guard also covers teardown after idle UI
        }
        key.assertIsEnabled().performTouchInput { click() }
        composeRule.runOnIdle {
            assertEquals(1, clears); assertEquals("Next dictation", preview.text)
            captureBusy = false
            accepted = false
        }
        key.performTouchInput { click() }
        composeRule.runOnIdle {
            assertEquals(2, clears); assertEquals("Next dictation", preview.text)
            accepted = true
        }
        for (phase in listOf(MicPhase.Connecting, MicPhase.RecordingPhone, MicPhase.RecordingHeadset, MicPhase.Draining)) {
            composeRule.runOnIdle { mic.value = MicPresentation(phase = phase, localMode = true) }
            key.assertIsNotEnabled().performTouchInput { click() }
        }
        composeRule.runOnIdle {
            mic.value = MicPresentation(localMode = true)
            state.value = state.value.copy(readiness = state.value.readiness.copy(keyboardReady = false))
        }
        key.assertIsNotEnabled().performTouchInput { click() }
        composeRule.runOnIdle {
            assertEquals(2, clears); assertTrue(events.isEmpty())
            assertEquals("Next dictation", preview.text)
            state.value = state.value.copy(readiness = state.value.readiness.copy(keyboardReady = true))
        }
        key.assertIsEnabled().performTouchInput { click() }
        composeRule.onAllNodesWithTag("speech-preview").assertCountEquals(0)
        composeRule.runOnIdle { assertEquals(3, clears); assertEquals("", preview.text); assertTrue(!preview.final) }
    }
}

/** Executed on the rotated disposable emulator, not an artificially cramped preview. */
class PredictionTabLandscapeTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun originalLandscapeBoardAndCustomLayersKeepTheirNativeControls() {
        composeRule.activityRule.scenario.onActivity {
            it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        }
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
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            val actual = composeRule.onRoot().fetchSemanticsNode().boundsInRoot
            actual.width > actual.height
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
