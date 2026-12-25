package com.patchself.codexmacro

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class CodexMacroUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun singleBoardExposesAllOfflineControls() {
        composeRule.onNodeWithText("Settings").performClick()
        composeRule.onNodeWithText("Customize layers").performClick()
        composeRule.onNodeWithContentDescription("Edit layer 1").performScrollTo().performClick()
        composeRule.onNodeWithText("Back").performClick()
        composeRule.onNodeWithText("Done").performClick()

        // Preserve the actual offline Activity viewport, not a synthetic preview.
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = composeRule.onRoot()
        val first = composeRule.onNodeWithContentDescription("Agent 1")
        context.openFileOutput("thumb-portrait.png", 0).use {
            check(root.captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        context.openFileOutput("thumb-portrait.txt", 0).bufferedWriter().use {
            it.appendLine("root=" + root.fetchSemanticsNode().boundsInRoot)
            it.appendLine("agent1=" + first.fetchSemanticsNode().boundsInRoot)
        }
        first.assertIsDisplayed()
        val layerTitle = composeRule.onNodeWithText("Layer 1 · Codex").reveal()
        val nextLayer = composeRule.onNodeWithContentDescription("Next layer").reveal()
        assertTrue("Layer title must fit inside the bounded layer control row",
            layerTitle.fetchSemanticsNode().boundsInRoot.height <= nextLayer.fetchSemanticsNode().boundsInRoot.height)
        // The compact variant may scroll discrete controls; none may be inaccessible.
        (1..6).forEach { index ->
            composeRule.onNodeWithContentDescription("Agent $index").reveal().assertIsNotEnabled()
        }
        composeRule.onNodeWithContentDescription("Fast").reveal().assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Mic ·", substring = true).assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Tab").reveal().assertIsNotEnabled()
        composeRule.onNodeWithText("Dial").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Press").assertIsNotEnabled()
        composeRule.onNodeWithText("Direction pad").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Up").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Down").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Next layer").reveal().assertIsNotEnabled()
    }

    private fun SemanticsNodeInteraction.reveal(): SemanticsNodeInteraction {
        if (!isDisplayed()) performScrollTo()
        return assertIsDisplayed()
    }

    @Test
    fun settingsExposeConnectionCompatibilityOptions() {
        composeRule.onNodeWithText("Settings").performClick()
        composeRule.onNodeWithText("Stable connection mode").assertIsDisplayed()
        composeRule.onNodeWithText("Auto resume").assertIsDisplayed()
        composeRule.onNodeWithText("Customize layers").assertIsDisplayed()
        composeRule.onNodeWithText("Customize layers").performClick()
        composeRule.onNodeWithText("Layer 1 · Codex").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Back").performClick()
        composeRule.onNodeWithText("Done").performClick()
    }

    @Test
    fun settingsCustomizeCommandKeycapLegend() {
        composeRule.onNodeWithText("Settings").performClick()
        composeRule.onNodeWithText("Customize layers").performClick()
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
        composeRule.onNodeWithText("Customize layers").performClick()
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
        composeRule.onNodeWithText("Customize layers").performClick()
        composeRule.onNodeWithContentDescription("Edit layer 1").performScrollTo().performClick()
        composeRule.onNodeWithContentDescription(
            "Swipe to preview and edit every complete controller layer.",
        ).performTouchInput { swipeLeft() }
        composeRule.onNodeWithText("Layer 2 · Custom").assertIsDisplayed()
        composeRule.onNodeWithText("Back").performClick()
        composeRule.onNodeWithText("Done").performClick()

        composeRule.onNodeWithContentDescription("Layer 2").assertIsDisplayed()

        composeRule.onNodeWithText("Settings").performClick()
        composeRule.onNodeWithText("Customize layers").performClick()
        composeRule.onNodeWithText("Layer 2 · Custom").performScrollTo().assertIsDisplayed()
    }
}
