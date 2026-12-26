package com.patchself.codexmacro

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import com.patchself.codexmacro.bluetooth.ControllerSettings
import com.patchself.codexmacro.protocol.ControllerPhase
import com.patchself.codexmacro.protocol.ControllerConnectionStage
import com.patchself.codexmacro.protocol.ControllerReadiness
import com.patchself.codexmacro.protocol.ControllerState
import com.patchself.codexmacro.ui.CodexMicroApp
import com.patchself.codexmacro.ui.MicPresentation
import com.patchself.codexmacro.ui.MicPhase
import com.patchself.codexmacro.ui.MicGesture
import com.patchself.codexmacro.ui.MicTouch
import com.patchself.codexmacro.ui.theme.CodexMacroTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Real Compose controller state and gestures; no claim about hardware haptic strength. */
class ControllerPresentationTest {
    @get:Rule val composeRule = createComposeRule()

    @Test fun independentLinksAndDirectRecoveryMessageKeepTheBoardStable() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val state = mutableStateOf(ControllerState(
            phase = ControllerPhase.ADVERTISING,
            readiness = ControllerReadiness(bluetoothLinked = true, keyboardReady = true, receiverLinked = true),
            message = context.getString(R.string.service_waiting_handshake),
        ))
        val mic = mutableStateOf(MicPresentation())
        val settings = mutableStateOf(ControllerSettings())
        var starts = 0
        val events = mutableListOf<String>()
        composeRule.setContent {
            CodexMacroTheme {
                CodexMicroApp(state = state.value, settings = settings.value,
                    onSettingsChange = { settings.value = it }, onStart = { starts++ }, onStop = {},
                    onOpenBluetoothSettings = {}, onKey = { key, action, _ -> events += "$key:$action" },
                    onShortcut = { _, _ -> }, onJoystick = { _, _ -> }, onCycleLayer = {},
                    micPresentation = mic.value)
            }
        }
        fun link(label: String) = composeRule.onNodeWithContentDescription(label).assertIsDisplayed()
            .fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        val original = composeRule.onNodeWithContentDescription("Agent 1").fetchSemanticsNode().boundsInRoot
        val pc = link("PC connection")
        val codexWaiting = link("Codex connection")
        val audioReady = link("Audio receiver")
        assertEquals(context.getString(R.string.phase_bluetooth_linked), pc)
        assertEquals(context.getString(R.string.status_codex_waiting), codexWaiting)
        assertTrue(audioReady.contains(context.getString(R.string.phone_mic_receiver_linked)))
        composeRule.onNodeWithText(context.getString(R.string.status_codex_waiting), useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Accept").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Mic").assertIsNotEnabled()
        composeRule.runOnIdle {
            state.value = state.value.copy(phase = ControllerPhase.CONNECTED,
                readiness = ControllerReadiness(bluetoothLinked = true, nativeControlReady = true, keyboardReady = true),
                message = context.getString(R.string.service_connected))
        }
        assertEquals(pc, link("PC connection"))
        assertEquals(context.getString(R.string.phase_connected), link("Codex connection"))
        assertTrue(link("Audio receiver").contains(context.getString(R.string.status_audio_offline)))
        composeRule.onNodeWithContentDescription("Accept").assertIsEnabled()
        composeRule.onNodeWithContentDescription("Mic").assertIsEnabled()
        composeRule.onNodeWithText(context.getString(R.string.status_audio_waiting), useUnmergedTree = true).assertIsDisplayed()
        composeRule.runOnIdle { mic.value = MicPresentation(phase = MicPhase.Pair) }
        composeRule.onNodeWithText(context.getString(R.string.status_audio_not_ready), useUnmergedTree = true).assertIsDisplayed()
        composeRule.runOnIdle { mic.value = MicPresentation(phase = MicPhase.Permission) }
        composeRule.onNodeWithText(context.getString(R.string.status_mic_permission), useUnmergedTree = true).assertIsDisplayed()
        composeRule.runOnIdle { mic.value = MicPresentation(phase = MicPhase.Connecting) }
        composeRule.onNodeWithText(context.getString(R.string.phone_mic_connecting), useUnmergedTree = true).assertIsDisplayed()
        composeRule.runOnIdle {
            mic.value = MicPresentation()
            state.value = state.value.copy(readiness = state.value.readiness.copy(keyboardReady = false, receiverLinked = true))
            settings.value = settings.value.copy(activeLayer = 1)
        }
        composeRule.onNodeWithText(context.getString(R.string.service_waiting_keyboard_subscription), useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithContentDescription("1").assertIsDisplayed().assertIsNotEnabled()
        composeRule.runOnIdle {
            state.value = state.value.copy(readiness = state.value.readiness.copy(keyboardReady = true))
        }
        composeRule.onNodeWithContentDescription("1").assertIsEnabled()
        composeRule.onAllNodesWithText(context.getString(R.string.service_waiting_keyboard_subscription), useUnmergedTree = true).assertCountEquals(0)
        composeRule.runOnIdle {
            settings.value = settings.value.copy(activeLayer = 0)
            state.value = ControllerState(phase = ControllerPhase.ADVERTISING, advertisingRecovering = true,
                message = context.getString(R.string.service_advertising_retry))
        }
        composeRule.onNodeWithText(context.getString(R.string.service_advertising_retry), substring = true, useUnmergedTree = true).assertIsDisplayed()
        val recovering = link("PC connection")
        assertEquals(context.getString(R.string.service_advertising_retry), recovering)
        composeRule.runOnIdle {
            state.value = ControllerState(phase = ControllerPhase.ERROR,
                message = context.getString(R.string.service_advertising_failed, 3))
        }
        assertEquals(context.getString(R.string.status_bluetooth_failed), link("PC connection"))
        composeRule.onNodeWithContentDescription("Accept").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Agent 1").assertIsNotEnabled()
        assertEquals(original, composeRule.onNodeWithContentDescription("Agent 1").fetchSemanticsNode().boundsInRoot)
        // The issue is visible directly, not behind a status click.
        composeRule.onNodeWithText(context.getString(R.string.service_advertising_failed, 3), substring = true, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.status_retry_action)).assertIsDisplayed().performTouchInput { click() }
        composeRule.runOnIdle { assertEquals(1, starts); assertTrue(events.isEmpty()) }
    }

    @Test fun realConnectionStagesExposePhoneNameWithoutClaimingControlsReady() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val state = mutableStateOf(ControllerState(
            phase = ControllerPhase.STARTING, connectionStage = ControllerConnectionStage.RegisteringServices,
            message = context.getString(R.string.service_preparing),
        ))
        composeRule.setContent { CodexMacroTheme {
            CodexMicroApp(state = state.value, settings = ControllerSettings(),
                onSettingsChange = {}, onStart = {}, onStop = {}, onOpenBluetoothSettings = {},
                onKey = { _, _, _ -> }, onShortcut = { _, _ -> }, onJoystick = { _, _ -> }, onCycleLayer = {})
        } }
        fun visible(text: String) = composeRule.onNodeWithText(text, useUnmergedTree = true).assertIsDisplayed()
        fun stage(next: ControllerConnectionStage, message: String, readiness: ControllerReadiness = ControllerReadiness()) {
            composeRule.runOnIdle { state.value = ControllerState(phase = ControllerPhase.ADVERTISING,
                connectionStage = next, message = message, readiness = readiness) }
            visible(message)
            composeRule.onNodeWithContentDescription("Accept").assertIsNotEnabled()
        }
        visible(context.getString(R.string.service_preparing))
        stage(ControllerConnectionStage.Advertising, context.getString(R.string.service_pair_phone_name, "vivo X100s"))
        stage(ControllerConnectionStage.Pairing, context.getString(R.string.service_pair_in_progress))
        stage(ControllerConnectionStage.AwaitingHid, context.getString(R.string.service_waiting_encrypted_hid))
        stage(ControllerConnectionStage.AwaitingHid, context.getString(R.string.service_waiting_input_subscription),
            ControllerReadiness(bluetoothLinked = true))
        stage(ControllerConnectionStage.KeyboardReady, context.getString(R.string.service_keyboard_waiting_vendor),
            ControllerReadiness(bluetoothLinked = true, keyboardReady = true))
        stage(ControllerConnectionStage.AwaitingCodex, context.getString(R.string.service_keyboard_waiting_codex),
            ControllerReadiness(bluetoothLinked = true, keyboardReady = true))
        composeRule.runOnIdle { state.value = ControllerState(phase = ControllerPhase.CONNECTED,
            connectionStage = ControllerConnectionStage.ControlsReady,
            readiness = ControllerReadiness(bluetoothLinked = true, keyboardReady = true, nativeControlReady = true)) }
        composeRule.onNodeWithContentDescription("Accept").assertIsEnabled()
    }

    @Test fun microphoneToggleIgnoresCanceledTouchesAndNeverClaimsDiscardOrBuzzDuringCapture() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val state = ControllerState(phase = ControllerPhase.CONNECTED,
            readiness = ControllerReadiness(bluetoothLinked = true, nativeControlReady = true, keyboardReady = true, receiverLinked = true))
        val mic = mutableStateOf(MicPresentation())
        val haptics = mutableStateOf(true)
        val events = mutableListOf<String>()
        var gateChecks = 0
        composeRule.setContent {
                CodexMacroTheme {
                    CodexMicroApp(state = state, settings = ControllerSettings(),
                        onSettingsChange = {}, onStart = {}, onStop = {}, onOpenBluetoothSettings = {},
                        onKey = { key, action, _ ->
                            events += "$key:$action"
                        },
                        onMicToggle = {
                            val action = if (mic.value.keyHeld) 0 else 1
                            events += "ACT10:$action"
                            mic.value = MicPresentation(phase = if (action == 1) MicPhase.RecordingPhone else MicPhase.Idle,
                                keyHeld = action == 1)
                        },
                        onMicCancel = {
                            if (mic.value.keyHeld) {
                                events += "ACT10:0"
                                mic.value = MicPresentation()
                            }
                        },
                        onShortcut = { _, _ -> }, onJoystick = { _, _ -> }, onCycleLayer = {},
                        micPresentation = mic.value, hapticsEnabled = haptics.value,
                        onHapticsChange = { haptics.value = it },
                        // Observe the actual production permission gate, but prevent
                        // a physical actuator request on the disposable emulator.
                        liveHapticsAllowed = { gateChecks++; false })
                }
        }
        val agent = composeRule.onNodeWithContentDescription("Agent 1")
        agent.performTouchInput { click() }
        composeRule.runOnIdle {
            assertEquals(listOf("AG00:1", "AG00:0"), events)
            assertEquals(1, gateChecks)
            events.clear()
        }
        fun toggleHaptics() {
            composeRule.onNodeWithText(context.getString(R.string.action_settings)).performClick()
            composeRule.onNodeWithText(context.getString(R.string.settings_haptics))
                .performScrollTo().performTouchInput { click() }
            composeRule.onNodeWithText(context.getString(R.string.action_done)).performScrollTo().performClick()
        }
        toggleHaptics()
        composeRule.runOnIdle { assertEquals(false, haptics.value) }
        agent.performTouchInput { click() }
        composeRule.runOnIdle {
            assertEquals(listOf("AG00:1", "AG00:0"), events)
            assertEquals(1, gateChecks)
            events.clear()
        }
        toggleHaptics()
        composeRule.runOnIdle { assertTrue(haptics.value) }
        val micKey = composeRule.onNodeWithContentDescription("Mic")
        micKey.performTouchInput { down(center); cancel() }
        composeRule.runOnIdle { assertTrue(events.isEmpty()) }
        micKey.performTouchInput { down(center); moveTo(Offset(width * 2f, height * 2f), 120); up() }
        composeRule.runOnIdle { assertTrue(events.isEmpty()) }
        micKey.performTouchInput { click() }
        composeRule.onNodeWithText(context.getString(R.string.phone_mic_recording_short), useUnmergedTree = true).assertIsDisplayed()
        assertEquals(context.getString(R.string.phone_mic_recording), micKey.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        composeRule.onAllNodesWithContentDescription("Cancel", substring = false).assertCountEquals(0)
        composeRule.runOnIdle {
            assertEquals(listOf("ACT10:1"), events)
            assertEquals(1, gateChecks)
        }
        micKey.performTouchInput { down(center); cancel() }
        composeRule.runOnIdle { assertEquals(listOf("ACT10:1"), events) }
        micKey.performTouchInput { click() }
        composeRule.runOnIdle {
            assertEquals(listOf("ACT10:1", "ACT10:0"), events)
            assertEquals(1, gateChecks)
        }
        // Opening in-app Settings must release a latched mic before the
        // dialog hides the stop target; an Activity pause is not required.
        composeRule.runOnIdle { events.clear() }
        micKey.performTouchInput { click() }
        composeRule.onNodeWithText(context.getString(R.string.action_settings)).performClick()
        composeRule.runOnIdle {
            assertEquals(listOf("ACT10:1", "ACT10:0"), events)
            assertTrue(!mic.value.keyHeld)
        }
        composeRule.onNodeWithText(context.getString(R.string.action_done)).performScrollTo().performClick()
        composeRule.runOnIdle {
            mic.value = MicPresentation(phase = MicPhase.RecordingHeadset)
            events.clear()
        }
        agent.performTouchInput { click() }
        composeRule.runOnIdle {
            assertEquals(listOf("AG00:1", "AG00:0"), events)
            assertEquals(1, gateChecks)
            mic.value = MicPresentation(phase = MicPhase.HeadsetError)
        }
        composeRule.onNodeWithText(context.getString(R.string.status_headset_error_short),
            substring = true, useUnmergedTree = true).assertIsDisplayed()
        val audioDetail = composeRule.onNodeWithContentDescription("Audio receiver")
            .fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        assertTrue(audioDetail.contains(context.getString(R.string.phone_mic_receiver_linked)))
        assertTrue(audioDetail.contains(context.getString(R.string.phone_mic_headset_error)))
    }

    @Test fun micStartsOnDownAndClassifiesOnlyReleaseThroughProductionKey() {
        val state = ControllerState(phase = ControllerPhase.CONNECTED,
            readiness = ControllerReadiness(bluetoothLinked = true, nativeControlReady = true,
                keyboardReady = true, receiverLinked = true))
        val mic = mutableStateOf(MicPresentation())
        val events = mutableListOf<String>()
        val gesture = MicGesture()
        fun change(action: String, held: Boolean) {
            events += action
            mic.value = MicPresentation(phase = if (held) MicPhase.RecordingPhone else MicPhase.Idle, keyHeld = held)
        }
        composeRule.setContent {
            CodexMacroTheme {
                CodexMicroApp(state = state, settings = ControllerSettings(),
                    onSettingsChange = {}, onStart = {}, onStop = {}, onOpenBluetoothSettings = {},
                    onKey = { id, action, _ -> events += "$id:$action" },
                    onShortcut = { _, _ -> }, onJoystick = { _, _ -> }, onCycleLayer = {},
                    micPresentation = mic.value,
                    onMicToggle = { change(if (mic.value.keyHeld) "stop" else "start", !mic.value.keyHeld) },
                    onMicTouch = { touch ->
                        when (touch) {
                            MicTouch.Down -> gesture.down(mic.value.keyHeld,
                                { change("start", true); true }, { change("stop", false) })
                            MicTouch.ShortUp -> gesture.up(false) { change("stop", false) }
                            MicTouch.LongUp -> gesture.up(true) { change("stop", false) }
                            MicTouch.Cancel -> gesture.cancel { change("abort", false) }
                        }
                    },
                    onMicCancel = { gesture.reset(); if (mic.value.keyHeld) change("abort", false) })
            }
        }
        val key = composeRule.onNodeWithContentDescription("Mic")
        key.performTouchInput { down(center) }
        composeRule.runOnIdle { assertEquals(listOf("start"), events) }
        key.performTouchInput { advanceEventTime(50); up() }
        composeRule.runOnIdle { assertEquals(listOf("start"), events); assertTrue(mic.value.keyHeld) }
        key.performTouchInput { down(center) }
        composeRule.runOnIdle { assertEquals(listOf("start", "stop"), events) }
        key.performTouchInput { advanceEventTime(1000); up() }
        composeRule.runOnIdle { assertEquals(listOf("start", "stop"), events); events.clear() }

        key.performTouchInput { down(center) }
        composeRule.runOnIdle { assertEquals(listOf("start"), events) }
        key.performTouchInput { advanceEventTime(1000); up() }
        composeRule.runOnIdle { assertEquals(listOf("start", "stop"), events); events.clear() }

        key.performTouchInput { down(center); cancel() }
        composeRule.runOnIdle { assertEquals(listOf("start", "abort"), events); events.clear() }
        key.performTouchInput { down(center); moveTo(Offset(width * 2f, height * 2f), 100); up() }
        composeRule.runOnIdle { assertEquals(listOf("start", "abort"), events); events.clear() }
        key.performTouchInput { click() }
        composeRule.onNodeWithText(InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.action_settings)).performClick()
        composeRule.runOnIdle { assertEquals(listOf("start", "abort"), events); assertTrue(!mic.value.keyHeld) }
    }
}
