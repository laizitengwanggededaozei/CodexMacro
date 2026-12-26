package com.patchself.codexmacro

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import androidx.activity.ComponentActivity
import android.view.KeyEvent
import android.view.Window
import java.lang.reflect.Proxy
import com.patchself.codexmacro.ui.BorrowedJoystick
import com.patchself.codexmacro.ui.CrossEscapeCallback
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.assertCountEquals
import kotlin.math.ceil
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.platform.app.InstrumentationRegistry
import com.patchself.codexmacro.bluetooth.ControllerSettings
import com.patchself.codexmacro.bluetooth.CustomKeyBinding
import com.patchself.codexmacro.bluetooth.KeyboardKey
import com.patchself.codexmacro.protocol.ControllerPhase
import com.patchself.codexmacro.protocol.ControllerReadiness
import com.patchself.codexmacro.protocol.ControllerState
import com.patchself.codexmacro.ui.CodexMicroApp
import com.patchself.codexmacro.ui.MicPresentation
import com.patchself.codexmacro.ui.MicPhase
import com.patchself.codexmacro.ui.theme.CodexMacroTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Same production entry point and same installed APK at each real emulator viewport. */
class ControllerGestureTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun windowEscapeDelegatesOrdinaryKeysAndConsumesOnlyCrossClose() {
        val received = mutableListOf<Pair<Int, Int>>()
        val original = Proxy.newProxyInstance(javaClass.classLoader,
            arrayOf(Window.Callback::class.java)) { _, method, args ->
            check(method.name == "dispatchKeyEvent")
            val event = args!![0] as KeyEvent
            received += event.keyCode to event.action
            true
        } as Window.Callback
        val cross = BorrowedJoystick()
        val callback = CrossEscapeCallback(original) { cross }
        fun send(code: Int) {
            assertTrue(callback.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)))
            assertTrue(callback.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code)))
        }
        run {
            send(KeyEvent.KEYCODE_ESCAPE)
            assertEquals(listOf(KeyEvent.KEYCODE_ESCAPE to KeyEvent.ACTION_DOWN,
                KeyEvent.KEYCODE_ESCAPE to KeyEvent.ACTION_UP), received)
            received.clear()
            cross.show()
            send(KeyEvent.KEYCODE_A)
            assertTrue(cross.open)
            assertEquals(listOf(KeyEvent.KEYCODE_A to KeyEvent.ACTION_DOWN,
                KeyEvent.KEYCODE_A to KeyEvent.ACTION_UP), received)
            received.clear()
            send(KeyEvent.KEYCODE_ESCAPE)
            assertTrue(!cross.open)
            assertTrue(received.isEmpty())
            send(KeyEvent.KEYCODE_ESCAPE)
            assertEquals(2, received.size)
        }
    }

    @Test
    fun originalGeometryGesturesAndAllLayersAtActualViewport() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val viewport = InstrumentationRegistry.getArguments().getString("viewport") ?: "default"
        if (viewport == "landscape") {
            // A fresh test Activity can launch before the emulator's locked
            // rotation settles (the earlier landscape suite may have exited).
            // Set the test Activity orientation before composing its content.
            composeRule.activityRule.scenario.onActivity {
                it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            }
        }
        val keys = listOf(KeyboardKey.A, KeyboardKey.B, KeyboardKey.D, KeyboardKey.E, KeyboardKey.F)
        val settings = mutableStateOf(ControllerSettings(customLayers = keys.map { key ->
            CustomKeyBinding.defaultLayout.mapIndexed { index, binding ->
                if (index == 0) binding.copy(key = key) else binding
            }
        }))
        val state = mutableStateOf(ControllerState(
            phase = ControllerPhase.CONNECTED,
            readiness = ControllerReadiness(bluetoothLinked = true, nativeControlReady = true, keyboardReady = true, receiverLinked = true, composerClearAvailable = true),
            message = context.getString(R.string.service_connected),
        ))
        val micPresentation = mutableStateOf(MicPresentation())
        val native = mutableListOf<Triple<String, Int, Int?>>()
        val analog = mutableListOf<Pair<Double, Double>>()
        val pulses = mutableListOf<Double>()
        val keyboard = mutableListOf<Pair<CustomKeyBinding, Boolean>>()
        var gateChecks = 0
        var dotActions = 0
        var skyActions = 0
        var clearActions = 0
        composeRule.setContent {
                CodexMacroTheme {
                    CodexMicroApp(
                        state = state.value,
                        settings = settings.value,
                        onSettingsChange = { settings.value = it },
                        onStart = {}, onStop = {}, onOpenBluetoothSettings = {},
                        onKey = { key, action, agent -> native.add(Triple(key, action, agent)) },
                        onShortcut = { binding, pressed -> keyboard.add(binding to pressed) },
                        onOpenDot = { dotActions++ },
                        onOpenSkydive = { skyActions++ },
                        onClearComposer = { clearActions++ },
                        onJoystick = { angle, distance -> analog.add(angle to distance) },
                        onJoystickPulse = { pulses += it },
                        liveHapticsAllowed = { gateChecks++; false },
                        micPresentation = micPresentation.value,
                        onCycleLayer = {
                            val layer = (settings.value.activeLayer + 1) % 6
                            settings.value = settings.value.copy(activeLayer = layer)
                            // Deliberately vary real resource strings to exercise the fixed status area.
                            state.value = state.value.copy(message = context.getString(
                                if (layer == 0) R.string.service_connected
                                else R.string.service_custom_layer_connected
                            ))
                        },
                    )
                }
        }
        fun bounds(label: String): Rect =
            composeRule.onNodeWithContentDescription(label).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        fun snapshot(name: String) {
            context.openFileOutput(name, 0).use {
                check(composeRule.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        if (viewport == "landscape") {
            // Still demand a real wide Android window, never a preview or scaled
            // fallback. This waits only for the actual root layout to settle.
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                val actual = composeRule.onRoot().fetchSemanticsNode().boundsInRoot
                actual.width > actual.height
            }
        }
        val root = composeRule.onRoot().fetchSemanticsNode().boundsInRoot
        val density = context.resources.displayMetrics.density
        when (viewport) {
            "tall" -> assertTrue(root.height > root.width)
            "landscape" -> assertTrue("Expected actual landscape window, got $root", root.width > root.height)
            "compact" -> assertTrue("Expected actual compact display $root / $density",
                root.width / density <= 330 && root.height / density <= 500)
            "compact-font" -> assertTrue("Expected short narrow display with larger text",
                root.width / density <= 330 && root.height / density <= 500 &&
                    context.resources.configuration.fontScale >= 1.4f)
            "large-font" -> assertTrue("Expected actual medium-width display and large text",
                root.width > 0 && root.height > root.width && root.width / density >= 600 &&
                    context.resources.configuration.fontScale >= 1.4f)
        }
        val row1 = listOf("Dial", "Agent 1", "Agent 2", "Analog stick").map(::bounds)
        val row2 = (3..6).map { bounds("Agent $it") }
        val row3 = listOf("Fast", "Approve", "Reject", "Split").map(::bounds)
        val row4 = listOf("Layer 1", "Mic", "Codex").map(::bounds)
        val tab = bounds(context.getString(R.string.keyboard_accept_label))
        val dotLabel = context.getString(R.string.keyboard_dot_label)
        val clearLabel = context.getString(R.string.composer_clear_label)
        val clear = bounds(clearLabel)
        val skyLabel = context.getString(R.string.keyboard_skydive_label)
        val all = row1 + row2 + row3 + row4 + tab + clear
        composeRule.onAllNodesWithContentDescription(dotLabel, substring = false).assertCountEquals(0)
        composeRule.onAllNodesWithContentDescription(skyLabel, substring = false).assertCountEquals(0)
        assertTrue("Clear and Tab occupy adjacent slots; Tab stays lower/right",
            if (root.width > root.height) tab.top - clear.bottom in 0f..(5f * density)
            else tab.left - clear.right in 0f..(5f * density))
        context.openFileOutput("controller-$viewport.txt", 0).bufferedWriter().use {
            it.appendLine("viewport=$viewport root=$root density=$density fontScale=" + context.resources.configuration.fontScale)
            it.appendLine("minimumTargetDp=" + all.minOf { b -> minOf(b.width, b.height) / density })
            it.appendLine("row1=$row1 clear=$clear tab=$tab")
        }
        // Always retain the actual rendered screen, even if the text measurement fails.
        snapshot("controller-$viewport-native.png")
        val clearFace = context.getString(R.string.composer_clear_face)
        val clearText = composeRule.onNodeWithText(clearFace, useUnmergedTree = true).assertIsDisplayed()
        val clearLayouts = mutableListOf<TextLayoutResult>()
        clearText.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { get -> assertTrue(get(clearLayouts)) }
        val clearLayout = clearLayouts.firstOrNull { it.layoutInput.text.text == clearFace } ?: error("No actual Clear caption layout")
        assertTrue("Clear caption fits", clearLayout.lineCount == 1 &&
            clearLayout.getLineEnd(0, visibleEnd = true) == clearFace.length &&
            !clearLayout.isLineEllipsized(0) &&
            clearFace.indices.all {
                val glyph = clearLayout.getBoundingBox(it)
                glyph.left >= -1f && glyph.right <= clearLayout.multiParagraph.width + 1f
            })
        composeRule.onNodeWithContentDescription(clearLabel).assertIsEnabled().performTouchInput { click() }
        composeRule.runOnIdle {
            assertEquals(1, clearActions)
            assertTrue(keyboard.isEmpty() && native.isEmpty())
        }
        composeRule.runOnIdle {
            assertEquals(0, dotActions)
            assertEquals(0, skyActions)
            assertTrue(keyboard.isEmpty() && native.isEmpty() && pulses.isEmpty())
        }
        listOf(row1, row2, row3, row4).forEach { row ->
            assertTrue("Original columns out of order in $viewport", row.zipWithNext().all { (a, b) -> a.center.x < b.center.x })
        }
        assertTrue("Original rows out of order", row1[0].center.y < row2[0].center.y &&
            row2[0].center.y < row3[0].center.y && row3[0].center.y < row4[0].center.y)
        assertTrue("Mic must remain double-width", row4[1].width > row4[2].width * 1.6f)
        val targetPx = ceil(48 * density)
        assertTrue("48dp targets must fit the tested viewport $viewport: $root",
            all.all { it.width >= targetPx && it.height >= targetPx })
        // The exact existing board geometry must survive a full 512-character
        // local transcript, including long-screen, compact/font and landscape.
        val transcript = ("这是一段实时语音测试，检查中英文和标点。CodexMacro preview, keep the input focused. ").repeat(20).take(512)
        val progress = context.getString(R.string.asr_hid_sending_progress, 53)
        fun assertOriginalBounds() {
            val current = listOf("Dial", "Agent 1", "Agent 2", "Analog stick").map(::bounds) +
                (3..6).map { bounds("Agent $it") } +
                listOf("Fast", "Approve", "Reject", "Split", "Layer 1", "Mic", "Codex").map(::bounds) +
                bounds(context.getString(R.string.keyboard_accept_label)) + bounds(clearLabel)
            assertEquals("Transcript must not move or shrink any original key in $viewport", all, current)
        }
        composeRule.runOnIdle {
            micPresentation.value = MicPresentation(phase = MicPhase.RecordingPhone, keyHeld = true,
                localMode = true, localReady = true,
                localDetail = context.getString(R.string.asr_recording), previewText = transcript)
        }
        val preview = composeRule.onNodeWithTag("speech-preview").assertIsDisplayed()
        composeRule.onAllNodesWithText(transcript, useUnmergedTree = true).assertCountEquals(1)
        assertOriginalBounds()
        val previewRect = preview.fetchSemanticsNode().boundsInRoot
        assertTrue("Preview must not obscure any original control: $previewRect",
            all.none { key -> previewRect.left < key.right && previewRect.right > key.left &&
                previewRect.top < key.bottom && previewRect.bottom > key.top })
        if (viewport == "tall") {
            assertTrue("Tall-screen preview must use the spare space above the board",
                previewRect.height >= 100 * density)
        }
        // Confirm actual accessible scroll extent and that new text follows the
        // tail without dropping any content from the semantic text.
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            val range = preview.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
            range.maxValue() != Int.MAX_VALUE.toFloat() &&
                kotlin.math.abs(range.value() - range.maxValue()) <= 1f
        }
        val extent = preview.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].maxValue()
        if (viewport == "compact" || viewport == "compact-font" || viewport == "landscape")
            assertTrue("Full compact/landscape transcript must be scrollable", extent > 0f)
        if (extent > 1f) {
            preview.performSemanticsAction(SemanticsActions.ScrollBy) { action -> assertTrue(action(0f, -extent)) }
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                preview.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value() <= 1f
            }
            val revised = transcript.dropLast(2) + "复核"
            composeRule.runOnIdle { micPresentation.value = micPresentation.value.copy(previewText = revised) }
            composeRule.onAllNodesWithText(revised, useUnmergedTree = true).assertCountEquals(1)
            assertTrue("Reading an earlier paragraph must not jump to the tail",
                preview.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value() <= 1f)
            composeRule.runOnIdle { micPresentation.value = micPresentation.value.copy(previewText = transcript) }
            val restoredExtent = preview.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].maxValue()
            preview.performSemanticsAction(SemanticsActions.ScrollBy) { action -> assertTrue(action(0f, restoredExtent)) }
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                val range = preview.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
                kotlin.math.abs(range.value() - range.maxValue()) <= 1f
            }
        }
        fun assertStatusFits(status: String) {
            val layouts = mutableListOf<TextLayoutResult>()
            composeRule.onNodeWithText(status, useUnmergedTree = true).assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { get -> assertTrue(get(layouts)) }
            val layout = layouts.firstOrNull { it.layoutInput.text.text == status } ?: error("Status has no layout")
            assertTrue("Actual status must fit without ellipsis in $viewport: $status",
                (0 until layout.lineCount).none { layout.isLineEllipsized(it) } &&
                layout.getLineEnd(layout.lineCount - 1, visibleEnd = true) == status.length)
        }
        composeRule.runOnIdle {
            micPresentation.value = micPresentation.value.copy(phase = MicPhase.Draining,
                keyHeld = false, localDetail = progress)
        }
        assertStatusFits(progress)
        composeRule.onAllNodesWithText(transcript, useUnmergedTree = true).assertCountEquals(1)
        assertOriginalBounds()
        snapshot("controller-$viewport-transcript.png")
        composeRule.runOnIdle {
            micPresentation.value = micPresentation.value.copy(phase = MicPhase.Idle,
                localDetail = context.getString(R.string.asr_hid_finished))
        }
        assertStatusFits(context.getString(R.string.asr_hid_finished))
        composeRule.onAllNodesWithText(transcript, useUnmergedTree = true).assertCountEquals(1)
        assertOriginalBounds()
        context.openFileOutput("controller-$viewport.txt", android.content.Context.MODE_APPEND).bufferedWriter().use {
            it.appendLine("transcript=512chars preview=$previewRect scrollExtent=$extent nativeKeysUnchanged=true")
        }
        composeRule.runOnIdle { micPresentation.value = MicPresentation() }
        composeRule.onAllNodesWithTag("speech-preview").assertCountEquals(0)
        assertOriginalBounds()
        (1..6).forEach { index ->
            val full = "Agent $index"
            val shown = if (composeRule.onAllNodesWithText(full, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
                full else index.toString()
            val layouts = mutableListOf<TextLayoutResult>()
            composeRule.onNodeWithText(shown, useUnmergedTree = true).assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { get -> assertTrue(get(layouts)) }
            val layout = layouts.firstOrNull { it.layoutInput.text.text == shown }
                ?: error("No actual text layout for Agent $index: " + layouts.map { it.layoutInput.text.text })
            val digit = shown.lastIndexOf(index.toString())
            assertTrue(digit >= 0)
            val line = layout.getLineForOffset(digit)
            val visibleEnd = layout.getLineEnd(line, visibleEnd = true)
            val glyph = layout.getBoundingBox(digit)
            val baseline = layout.getLineBaseline(line)
            val lineLeft = layout.getLineLeft(line)
            val lineRight = layout.getLineRight(line)
            val paragraphWidth = layout.multiParagraph.width
            val debug = "Agent $index cap=$shown size=${layout.size} line=$line visibleEnd=$visibleEnd " +
                "digit=$digit glyph=$glyph baseline=$baseline lineX=$lineLeft..$lineRight paragraphWidth=$paragraphWidth " +
                "widthOverflow=${layout.didOverflowWidth} heightOverflow=${layout.didOverflowHeight}"
            context.openFileOutput("controller-$viewport.txt", android.content.Context.MODE_APPEND).bufferedWriter().use {
                it.appendLine(debug)
            }
            // TextLayoutResult's glyph x uses paragraph coordinates, not the
            // intrinsic Text width. Centering can offset the entire line in a wider
            // paragraph (observed x122..135 for an 82px caption). Check the real
            // digit and line extents in the same coordinate space.
            assertTrue(debug, visibleEnd > digit && !layout.isLineEllipsized(line) &&
                glyph.left >= -1f && glyph.right <= paragraphWidth + 1f &&
                baseline >= 0f && baseline <= layout.size.height)
            composeRule.onNodeWithContentDescription(full).assertIsDisplayed()
        }
        if (viewport == "compact-font") {
            fun statusFits(text: String) {
                val layouts = mutableListOf<TextLayoutResult>()
                composeRule.onNodeWithText(text, useUnmergedTree = true).assertIsDisplayed()
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { get -> assertTrue(get(layouts)) }
                assertTrue("Status must have a real text layout", layouts.isNotEmpty())
                assertTrue("Compact status must not clip or ellipsize: $text", layouts.all { layout ->
                    !layout.hasVisualOverflow && (0 until layout.lineCount).none { layout.isLineEllipsized(it) }
                })
            }
            val approveText = mutableListOf<TextLayoutResult>()
            composeRule.onNodeWithText("Approve", useUnmergedTree = true).assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { get -> assertTrue(get(approveText)) }
            assertTrue("Single Latin key labels must not break within a word", approveText.isNotEmpty() &&
                approveText.all { it.lineCount == 1 })
            composeRule.onNodeWithContentDescription("Approve").assertIsDisplayed()
            for (action in listOf(R.string.action_settings, R.string.notification_stop)) {
                val target = composeRule.onNodeWithText(context.getString(action)).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertTrue("Header action must retain a usable target", target.width >= targetPx && target.height >= targetPx)
            }
            val connected = state.value
            // Direct recovery/failure status must not consume the already-tight
            // four-column key geometry at actual 320 x 480dp / 1.5x font scale.
            composeRule.runOnIdle {
                state.value = ControllerState(phase = ControllerPhase.ADVERTISING, advertisingRecovering = true,
                    message = context.getString(R.string.service_advertising_retry))
            }
            snapshot("controller-compact-font-recovering.png")
            statusFits(context.getString(R.string.service_advertising_retry))
            assertEquals(row1[1], bounds("Agent 1"))
            composeRule.runOnIdle {
                state.value = ControllerState(phase = ControllerPhase.ERROR,
                    message = context.getString(R.string.service_advertising_failed, 3))
            }
            snapshot("controller-compact-font-error.png")
            statusFits(context.getString(R.string.service_advertising_failed, 3))
            composeRule.onNodeWithText(context.getString(R.string.status_retry_action)).assertIsDisplayed()
            assertEquals(row1[1], bounds("Agent 1"))
            composeRule.runOnIdle {
                state.value = connected
                micPresentation.value = MicPresentation(phase = MicPhase.HeadsetError)
            }
            snapshot("controller-compact-font-headset-error.png")
            statusFits(context.getString(R.string.status_headset_error_short))
            assertEquals(row1[1], bounds("Agent 1"))
            composeRule.runOnIdle {
                micPresentation.value = MicPresentation(phase = MicPhase.RecordingHeadset, keyHeld = true)
            }
            snapshot("controller-compact-font-recording.png")
            statusFits(context.getString(R.string.phone_mic_headset_recording))
            composeRule.onNodeWithText(context.getString(R.string.phone_mic_headset_recording_short),
                useUnmergedTree = true).assertIsDisplayed()
            assertEquals(row1[1], bounds("Agent 1"))
            composeRule.runOnIdle {
                micPresentation.value = MicPresentation()
                state.value = connected.copy(readiness = connected.readiness.copy(nativeControlReady = false))
            }
            statusFits(context.getString(R.string.status_codex_waiting))
            assertEquals(row1[1], bounds("Agent 1"))
            composeRule.runOnIdle {
                state.value = connected.copy(readiness = connected.readiness.copy(receiverLinked = false))
            }
            statusFits(context.getString(R.string.status_audio_waiting))
            composeRule.runOnIdle {
                micPresentation.value = MicPresentation(phase = MicPhase.Permission)
            }
            statusFits(context.getString(R.string.status_mic_permission))
            composeRule.runOnIdle {
                micPresentation.value = MicPresentation()
                state.value = connected
            }
            assertEquals(row1[1], bounds("Agent 1"))
        }

        // Compare two real dial gestures on the very same cell and viewport.
        val dial = composeRule.onNodeWithContentDescription("Dial")
        dial.performTouchInput { down(center); moveTo(Offset(width * .9f, height / 2f), 90); up() }
        var swipeCount = 0
        composeRule.runOnIdle {
            swipeCount = native.size
            assertTrue(swipeCount > 0)
            assertTrue(native.all { it.first == "ENC_CC" && it.second == 2 })
            native.clear()
        }
        dial.performTouchInput { down(Offset(width * .9f, height / 2f)); moveTo(Offset(width / 2f, height * .9f), 150); up() }
        var arcCount = 0
        composeRule.runOnIdle {
            arcCount = native.size
            assertTrue(arcCount >= 5)
            assertTrue(native.all { it.first == "ENC_CC" && it.second == 2 })
            native.clear()
        }
        dial.performTouchInput { click() }
        composeRule.runOnIdle {
            assertEquals(listOf(Triple("ENC", 1, null), Triple("ENC", 0, null)), native)
            native.clear()
        }
        val stick = composeRule.onNodeWithContentDescription("Analog stick")
        val directions = listOf(
            Triple("Up", row1[2], .75), Triple("Left", row2[1], .5),
            Triple("Right", row2[3], 0.0), Triple("Down", row3[2], .25)
        )
        fun assertClosed() {
            composeRule.onNodeWithContentDescription("Agent 2").assertIsDisplayed()
            composeRule.onNodeWithContentDescription("Reject").assertIsDisplayed()
            composeRule.runOnIdle { assertTrue(native.isEmpty() && keyboard.isEmpty()) }
        }
        // Real OS key injection requires this Activity's focused window. Observe
        // actual dispatch without bypassing or calling the production callback directly.
        fun escapeThroughFocusedWindow(label: String) {
            fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText() }
            // On disposable hosted emulators the Google launcher occasionally
            // displays its own ANR dialog above the test Activity. Remove only
            // that specific external obstruction; never suppress a controller ANR.
            val focusBefore = shell("dumpsys window").lineSequence().firstOrNull { it.contains("mCurrentFocus=") }.orEmpty()
            if (focusBefore.contains("Application Not Responding: com.google.android.apps.nexuslauncher")) {
                shell("am force-stop com.google.android.apps.nexuslauncher")
                android.util.Log.i("ControllerGestureTest", "Removed external launcher ANR: $focusBefore")
            }
            var focused = false
            var callbackPresent = false
            var original: Window.Callback? = null
            var observer: Window.Callback? = null
            val receipt = mutableListOf<Pair<Int, Boolean>>()
            try {
                composeRule.waitUntil(timeoutMillis = 5_000L) {
                    composeRule.activityRule.scenario.onActivity { activity ->
                        focused = activity.hasWindowFocus()
                        callbackPresent = activity.window.callback is CrossEscapeCallback
                    }
                    focused && callbackPresent
                }
                composeRule.activityRule.scenario.onActivity { activity ->
                    check(activity.hasWindowFocus()) { "Escape $label: activity lost window focus before injection" }
                    val downstream = activity.window.callback
                    check(downstream is CrossEscapeCallback) { "Escape $label: production callback missing" }
                    original = downstream
                    observer = object : Window.Callback by downstream {
                        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                            val handled = downstream.dispatchKeyEvent(event)
                            if (event.keyCode == KeyEvent.KEYCODE_ESCAPE) receipt += event.action to handled
                            return handled
                        }
                    }
                    activity.window.callback = observer!!
                }
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_ESCAPE)
                composeRule.waitUntil(timeoutMillis = 5_000L) {
                    var delivered = false
                    instrumentation.runOnMainSync { delivered = receipt.size >= 2 }
                    delivered
                }
                composeRule.activityRule.scenario.onActivity {
                    assertEquals(listOf(KeyEvent.ACTION_DOWN to true, KeyEvent.ACTION_UP to true), receipt)
                }
                composeRule.waitUntil(timeoutMillis = 5_000L) {
                    composeRule.onAllNodesWithContentDescription("Agent 2").fetchSemanticsNodes().size == 1 &&
                        composeRule.onAllNodesWithContentDescription("Down").fetchSemanticsNodes().isEmpty()
                }
            } finally {
                var receiptSummary = "not captured"
                var observerStillInstalled = false
                composeRule.activityRule.scenario.onActivity { activity ->
                    observerStillInstalled = observer != null && activity.window.callback === observer
                    receiptSummary = receipt.joinToString(",") { "${it.first}:${it.second}" }
                    if (observerStillInstalled) activity.window.callback = requireNotNull(original)
                }
                val evidence = "escape-$label focused=$focused callback=$callbackPresent observer=$observerStillInstalled receipt=$receiptSummary"
                context.openFileOutput("controller-$viewport.txt", android.content.Context.MODE_APPEND).bufferedWriter().use {
                    it.appendLine(evidence)
                }
                android.util.Log.i("ControllerGestureTest", evidence)
            }
        }
        fun holdCross() = composeRule.onRoot().performTouchInput { down(row1[3].center - root.topLeft) }
        fun releaseCross() = composeRule.onRoot().performTouchInput { up() }
        fun moveWhileHeld(point: Offset) = composeRule.onRoot().performTouchInput { moveTo(point - root.topLeft, 120) }
        fun dragTo(point: Offset, cancelGesture: Boolean = false) = composeRule.onRoot().performTouchInput {
            down(row1[3].center - root.topLeft)
            moveTo(point - root.topLeft, 120)
            if (cancelGesture) cancel() else up()
        }
        fun expectPulse(angle: Double) = composeRule.runOnIdle {
            assertEquals(listOf(angle), pulses)
            assertTrue(analog.isEmpty() && native.isEmpty() && keyboard.isEmpty())
            pulses.clear()
        }
        holdCross()
        directions.forEach { (label, slot, _) ->
            assertEquals(slot, bounds(label))
            composeRule.onNodeWithContentDescription(label).assertIsEnabled()
        }
        // Actual visible captions, not just semantics: the same four directional
        // reports now explain their native function in every viewport.
        val functionLabels = listOf(
            context.getString(R.string.agent_description, 2),
            context.getString(R.string.agent_description, 4),
            context.getString(R.string.agent_description, 6),
            context.getString(R.string.keycap_reject)
        )
        snapshot("controller-$viewport-cross.png") // Retain actual captions even if the following measurement fails.
        val faceLabels = listOf(
            context.getString(R.string.cross_agent_face, 2),
            context.getString(R.string.cross_agent_face, 4),
            context.getString(R.string.cross_agent_face, 6),
            context.getString(R.string.keycap_reject)
        )
        for ((index, label) in functionLabels.withIndex()) {
            val key = composeRule.onNodeWithContentDescription(directions[index].first)
            assertEquals(label, key.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
            val face = faceLabels[index]
            val keyBounds = key.fetchSemanticsNode().boundsInRoot
            val caption = composeRule.onNode(
                hasText(face) and hasAnyAncestor(hasContentDescription(directions[index].first)),
                useUnmergedTree = true).assertIsDisplayed()
            val captionBounds = caption.fetchSemanticsNode().boundsInRoot
            val layouts = mutableListOf<TextLayoutResult>()
            caption.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { get -> assertTrue(get(layouts)) }
            val layout = layouts.first { it.layoutInput.text.text == face }
            val glyphs = face.indices.map { layout.getBoundingBox(it) }
            val evidence = "Function caption clipped: $face bounds=$captionBounds key=$keyBounds size=${layout.size} glyphs=$glyphs"
            assertTrue(evidence, layout.lineCount == 1 &&
                layout.getLineEnd(0, visibleEnd = true) == face.length && !layout.isLineEllipsized(0) &&
                captionBounds.left >= keyBounds.left - 1f && captionBounds.right <= keyBounds.right + 1f &&
                captionBounds.top >= keyBounds.top - 1f && captionBounds.bottom <= keyBounds.bottom + 1f &&
                glyphs.all { it.left >= -1f && it.right <= layout.multiParagraph.width + 1f &&
                    it.top + captionBounds.top >= keyBounds.top - 1f &&
                    it.bottom + captionBounds.top <= keyBounds.bottom + 1f })
        }
        assertEquals(row2[2], bounds("Cancel direction"))
        composeRule.onNodeWithContentDescription("Agent 1").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Approve").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Mic").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Accept").assertIsNotEnabled()
        composeRule.onAllNodesWithContentDescription(dotLabel, substring = false).assertCountEquals(0)
        composeRule.onAllNodesWithContentDescription(skyLabel, substring = false).assertCountEquals(0)
        composeRule.onNodeWithContentDescription(clearLabel).assertIsNotEnabled()
        snapshot("controller-$viewport-cross.png")
        composeRule.runOnIdle { assertTrue(pulses.isEmpty() && analog.isEmpty() && native.isEmpty()) }
        // Release at the origin and a tap without movement both restore the board.
        releaseCross()
        assertClosed()
        stick.performTouchInput { click() }
        assertClosed()
        composeRule.runOnIdle { assertTrue(pulses.isEmpty() && analog.isEmpty() && native.isEmpty()) }
        // A subsequent unrelated key is no longer intercepted by a latched overlay.
        composeRule.onNodeWithContentDescription("Reject").performTouchInput { click() }
        composeRule.runOnIdle {
            assertEquals(listOf(Triple("ACT08", 1, null), Triple("ACT08", 0, null)), native)
            native.clear()
        }
        for ((label, slot, angle) in directions) {
            holdCross()
            moveWhileHeld(slot.center)
            composeRule.onNodeWithContentDescription(label).assertIsDisplayed()
            composeRule.runOnIdle { assertTrue(pulses.isEmpty() && analog.isEmpty() && native.isEmpty()) }
            releaseCross()
            assertClosed()
            expectPulse(angle)
            // The complete down/move/up gesture also works in one injection batch.
            dragTo(slot.center)
            assertClosed()
            expectPulse(angle)
        }
        holdCross()
        moveWhileHeld(row3[2].center)
        composeRule.onNodeWithContentDescription("Down").assertIsDisplayed()
        composeRule.runOnIdle { assertTrue(pulses.isEmpty() && analog.isEmpty() && native.isEmpty()) }
        if (viewport == "tall") snapshot("controller-tall-cross-drag.png")
        composeRule.onRoot().performTouchInput { cancel() }
        assertClosed()
        dragTo(row2[2].center)
        assertClosed()
        dragTo(row3[1].center) // Releasing on ordinary Approve while borrowed must not dispatch.
        assertClosed()
        dragTo(row1[3].center)
        assertClosed()
        holdCross()
        moveWhileHeld(row3[2].center)
        composeRule.onNodeWithContentDescription("Down").assertIsDisplayed()
        escapeThroughFocusedWindow("held")
        assertClosed()
        releaseCross()
        assertClosed()
        composeRule.runOnIdle { assertTrue(pulses.isEmpty() && analog.isEmpty() && native.isEmpty()) }
        // The actual Activity window also handles Escape before any movement.
        holdCross()
        composeRule.onNodeWithContentDescription("Down").assertIsDisplayed()
        escapeThroughFocusedWindow("open")
        assertClosed()
        releaseCross()
        assertClosed()
        composeRule.runOnIdle { assertTrue(pulses.isEmpty() && analog.isEmpty() && native.isEmpty()) }
        holdCross()
        composeRule.runOnIdle { state.value = state.value.copy(readiness = state.value.readiness.copy(nativeControlReady = false)) }
        assertClosed()
        releaseCross()
        composeRule.runOnIdle { state.value = state.value.copy(readiness = state.value.readiness.copy(nativeControlReady = true)) }
        holdCross()
        composeRule.runOnIdle { settings.value = settings.value.copy(activeLayer = 1) }
        composeRule.onNodeWithContentDescription("Analog stick").assertIsNotEnabled()
        releaseCross()
        composeRule.runOnIdle { settings.value = settings.value.copy(activeLayer = 0) }
        assertClosed()
        composeRule.runOnIdle { assertTrue(pulses.isEmpty() && analog.isEmpty() && native.isEmpty()) }
        context.openFileOutput("controller-$viewport.txt", android.content.Context.MODE_APPEND).bufferedWriter().use {
            it.appendLine("centerSwipeDetents=$swipeCount quarterArcDetents=$arcCount crossCardinalReleased=8 cancelOrNoTargetRestores=8 windowEscapeHeldAndOpen=2")
        }

        // Cycle every real layer, keeping the same physical slots and actual stored mappings.
        for (layer in 1..5) {
            composeRule.onNodeWithContentDescription("Layer $layer").performTouchInput { click() }
            composeRule.onNodeWithContentDescription(keys[layer - 1].label).assertIsEnabled()
            composeRule.onAllNodesWithContentDescription(dotLabel, substring = false).assertCountEquals(0)
            composeRule.onAllNodesWithContentDescription(skyLabel, substring = false).assertCountEquals(0)
            composeRule.onAllNodesWithContentDescription(clearLabel, substring = false).assertCountEquals(0)
            assertEquals(row1[1], bounds(keys[layer - 1].label))
            composeRule.onNodeWithContentDescription("Dial").assertIsNotEnabled()
            composeRule.onNodeWithContentDescription("Analog stick").assertIsNotEnabled()
            if (layer == 1) snapshot("controller-$viewport-custom.png")
            val tickCount = composeRule.runOnIdle { gateChecks }
            dial.performTouchInput { down(center); moveTo(Offset(width * .9f, height / 2f), 90); up() }
            stick.performTouchInput { down(center); moveTo(Offset(width * .75f, height / 2f), 90); up() }
            composeRule.runOnIdle {
                assertTrue(native.isEmpty() && analog.isEmpty() && pulses.isEmpty())
                assertEquals(tickCount, gateChecks)
            }
            composeRule.onNodeWithContentDescription(keys[layer - 1].label).performTouchInput { click() }
            composeRule.runOnIdle {
                assertEquals(listOf(true, false), keyboard.map { it.second })
                assertTrue(keyboard.all { it.first.key == keys[layer - 1] })
                keyboard.clear()
            }
        }
        composeRule.onNodeWithContentDescription("Layer 6").performTouchInput { click() }
        assertEquals(row1[1], bounds("Agent 1"))
        composeRule.onAllNodesWithContentDescription(dotLabel, substring = false).assertCountEquals(0)
        composeRule.onAllNodesWithContentDescription(skyLabel, substring = false).assertCountEquals(0)
        assertEquals(clear, bounds(clearLabel))
    }
}
