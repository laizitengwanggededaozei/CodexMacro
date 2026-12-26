package com.patchself.codexmacro

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test

class CodexMacroUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun singleBoardExposesAllOfflineControls() {
        composeRule.onNodeWithText("Settings").performClick()
        composeRule.onNodeWithText("Customize layers").performScrollTo().performClick()
        composeRule.onNodeWithContentDescription("Edit layer 1").performScrollTo().performClick()
        composeRule.onNodeWithText("Back").performClick()
        composeRule.onNodeWithText("Done").performScrollTo().performClick()

        // Preserve the actual Activity viewport of the original controller board.
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = composeRule.onRoot()
        val first = composeRule.onNodeWithContentDescription("Agent 1")
        context.openFileOutput("controller-portrait.png", 0).use {
            check(root.captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        context.openFileOutput("controller-portrait.txt", 0).bufferedWriter().use {
            it.appendLine("root=" + root.fetchSemanticsNode().boundsInRoot)
            it.appendLine("agent1=" + first.fetchSemanticsNode().boundsInRoot)
            it.appendLine("accept=" + composeRule.onNodeWithContentDescription("Accept").fetchSemanticsNode().boundsInRoot)
        }
        // Six session keys, rotary dial, joystick and original bottom row remain visible.
        (1..6).forEach { index ->
            composeRule.onNodeWithContentDescription("Agent $index").assertIsDisplayed().assertIsNotEnabled()
        }
        listOf("Fast", "Approve", "Reject", "Split", "Mic", "Codex", "Dial", "Analog stick").forEach { label ->
            composeRule.onNodeWithContentDescription(label).assertIsDisplayed().assertIsNotEnabled()
        }
        composeRule.onNodeWithContentDescription("Layer 1").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Accept").assertIsDisplayed().assertIsNotEnabled()
    }

    @Test
    fun settingsExposeConnectionCompatibilityOptions() {
        composeRule.onNodeWithText("Settings").performClick()
        composeRule.onNodeWithText("Stable connection mode").assertIsDisplayed()
        composeRule.onNodeWithText("Auto resume").assertIsDisplayed()
        composeRule.onNodeWithText("Customize layers").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Customize layers").performScrollTo().performClick()
        composeRule.onNodeWithText("Layer 1 · Codex").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Back").performClick()
        composeRule.onNodeWithText("Done").performScrollTo().performClick()
    }

    @Test
    fun settingsCustomizeCommandKeycapLegend() {
        composeRule.onNodeWithText("Settings").performClick()
        composeRule.onNodeWithText("Customize layers").performScrollTo().performClick()
        composeRule.onNodeWithContentDescription("Edit layer 1").performScrollTo().performClick()
        composeRule.onNodeWithText("Reset").performScrollTo().performClick()
        composeRule.onNodeWithContentDescription("Key 1: Fast").performScrollTo().performClick()
        composeRule.onNodeWithText("Layer 1 · Codex key 1").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Icon Bug").performClick()
        composeRule.onNodeWithContentDescription("Key 1: Bug").assertIsDisplayed()
        composeRule.onNodeWithText("Reset").performClick()
    }

    @Test
    fun customLayerEditsAllKeysAndKeyboardShortcut() {
        composeRule.onNodeWithText("Settings").performClick()
        composeRule.onNodeWithText("Customize layers").performScrollTo().performClick()
        composeRule.onNodeWithContentDescription("Edit layer 2").performScrollTo().performClick()
        composeRule.onNodeWithContentDescription("Key 1: 1").performScrollTo().performClick()
        composeRule.onNodeWithText("Layer 2 · custom key 1").assertIsDisplayed()
        composeRule.onNodeWithText("Upload icon").assertIsDisplayed()
        composeRule.onNodeWithText("Command").performClick()
        composeRule.onNodeWithText("Shortcut · Command + 1").assertIsDisplayed()
    }

    @Test
    fun layerPagerSwipesAndPersistsVisibleLayer() {
        composeRule.onNodeWithText("Settings").performClick()
        composeRule.onNodeWithText("Customize layers").performScrollTo().performClick()
        composeRule.onNodeWithContentDescription("Edit layer 1").performScrollTo().performClick()
        composeRule.onNodeWithContentDescription(
            "Swipe to preview and edit every complete controller layer.",
        ).performTouchInput { swipeLeft() }
        composeRule.onNodeWithText("Layer 2 · Custom").assertIsDisplayed()
        composeRule.onNodeWithText("Back").performClick()
        composeRule.onNodeWithText("Done").performScrollTo().performClick()

        composeRule.onNodeWithContentDescription("Layer 2").assertIsDisplayed()

        composeRule.onNodeWithText("Settings").performClick()
        composeRule.onNodeWithText("Customize layers").performScrollTo().performClick()
        composeRule.onNodeWithText("Layer 2 · Custom").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun actualProductEntryMigratesOldVoiceSourceAndExposesOnlyLocalModel() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("phone_mic", 0)
        // Simulate a previously installed app's native audio preference.
        org.junit.Assert.assertTrue(prefs.edit().putBoolean("enabled", false).putString("voice_backend", "NativeCodex").commit())
        composeRule.activityRule.scenario.recreate()
        composeRule.runOnIdle {
            org.junit.Assert.assertTrue(prefs.getBoolean("enabled", false))
            org.junit.Assert.assertEquals("XasrLocal", prefs.getString("voice_backend", null))
        }
        composeRule.onNodeWithContentDescription(context.getString(R.string.asr_local_status)).assertIsDisplayed()
        composeRule.onNodeWithText("Settings").performClick()
        composeRule.onNodeWithText(context.getString(R.string.phone_mic_settings)).performScrollTo().assertIsDisplayed()
        composeRule.onAllNodesWithText("HID 实验：ASCII / Unicode").assertCountEquals(0)
        composeRule.onAllNodesWithText("Microphone source").assertCountEquals(0)
        composeRule.onNodeWithText("Done").performScrollTo().performClick()
    }
}
