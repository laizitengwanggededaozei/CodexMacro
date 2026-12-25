package com.patchself.codexmacro.bluetooth_test

import com.patchself.codexmacro.bluetooth.CommandKeycap
import com.patchself.codexmacro.bluetooth.CustomKeyBinding
import com.patchself.codexmacro.bluetooth.KeyboardKey
import com.patchself.codexmacro.bluetooth.KeyboardModifier
import com.patchself.codexmacro.bluetooth.windowsDotShortcut
import com.patchself.codexmacro.bluetooth.windowsDotShortcutSupported
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertArrayEquals
import org.junit.Test

class CommandKeycapTest {
    @Test
    fun windowsDotShortcutIsCtrlPeriodAndNeutralOnly() {
        assertFalse(windowsDotShortcutSupported) // Binding retained but not deliverable.
        assertArrayEquals(byteArrayOf(1, 0, 0x37, 0, 0, 0, 0, 0), windowsDotShortcut.inputReport(true))
        assertArrayEquals(ByteArray(8), windowsDotShortcut.inputReport(false))
    }

    @Test
    fun keycapCatalogContainsAllCodexIconChoices() {
        assertEquals(32, CommandKeycap.entries.size)
    }

    @Test
    fun encodedLayoutRoundTripsSixCommandPositions() {
        val layout = listOf(
            CommandKeycap.Yolo,
            CommandKeycap.Terminal,
            CommandKeycap.Review,
            CommandKeycap.BranchAdd,
            CommandKeycap.Mic,
            CommandKeycap.Yeet,
        )

        assertEquals(layout, CommandKeycap.decodeLayout(CommandKeycap.encodeLayout(layout)))
    }

    @Test
    fun incompleteStoredLayoutFallsBackToHardwareDefaults() {
        assertEquals(CommandKeycap.defaultLayout, CommandKeycap.decodeLayout("fast,approve"))
    }

    @Test
    fun customLayersRoundTripIconsUploadsAndShortcuts() {
        val layers = CustomKeyBinding.defaultLayers.map { it.toMutableList() }
        layers[0][0] = CustomKeyBinding(
            keycap = CommandKeycap.Bug,
            customIconUri = "content://icons/bug",
            key = KeyboardKey.K,
            modifiers = KeyboardModifier.Command.mask or KeyboardModifier.Shift.mask,
        )
        layers[4][11] = CustomKeyBinding(keycap = CommandKeycap.Yeet, key = KeyboardKey.F12)

        assertEquals(layers, CustomKeyBinding.decodeLayers(CustomKeyBinding.encodeLayers(layers)))
    }

    @Test
    fun unmodifiedTabRoundTripsAndEmitsOnlyTabPressAndRelease() {
        val layers = CustomKeyBinding.defaultLayers.map { it.toMutableList() }
        layers[0][0] = CustomKeyBinding(key = KeyboardKey.Tab)
        val restored = CustomKeyBinding.decodeLayers(CustomKeyBinding.encodeLayers(layers))[0][0]

        assertEquals("Tab", restored.shortcutLabel)
        assertArrayEquals(byteArrayOf(0, 0, 0x2B, 0, 0, 0, 0, 0), restored.inputReport(pressed = true))
        assertArrayEquals(ByteArray(8), restored.inputReport(pressed = false))
    }

    @Test
    fun malformedCustomLayersFallBackToDefaults() {
        assertEquals(CustomKeyBinding.defaultLayers, CustomKeyBinding.decodeLayers("[]"))
    }
}
