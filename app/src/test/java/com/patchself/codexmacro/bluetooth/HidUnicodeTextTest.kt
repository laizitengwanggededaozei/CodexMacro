package com.patchself.codexmacro.bluetooth

import com.patchself.codexmacro.protocol.CodexProtocol
import org.junit.Assert.*
import org.junit.Test

class HidUnicodeTextTest {
    private val sample = "你好，Codex Macro, Git 123。"
    private fun decode(reports: List<ByteArray>) = reports.filterIndexed { i, _ -> i % 2 == 0 }
        .map { ((it[0].toInt() and 255) or ((it[1].toInt() and 255) shl 8)).toChar() }.joinToString("")

    @Test fun productionCollectionsAndOriginalKeyboardReportsArePreserved() {
        val map = HidUnicodeText.map(CodexProtocol.reportMap)
        assertArrayEquals(CodexProtocol.reportMap, map.copyOf(CodexProtocol.reportMap.size))
        assertEquals(2, HidUnicodeText.id)
        assertArrayEquals(byteArrayOf(0,0,0x04,0,0,0,0,0), CodexProtocol.keyboardReport(0,0x04))
    }

    @Test fun exactMixedTextAndNeutralPerCharacterNoAutomaticEnter() {
        val reports = HidUnicodeText.packets(sample)!!
        assertEquals(48, reports.size)
        assertTrue(reports.all { it.size == 2 })
        assertTrue(reports.filterIndexed { i,_ -> i % 2 == 1 }.all { it.contentEquals(ByteArray(2)) })
        assertEquals(sample, decode(reports))
        assertEquals("(", decode(HidUnicodeText.packets("(")!!)) // Unicode 0x28 is "("; not the keyboard Enter usage.
        for (blank in listOf("", " ", "\u3000")) assertNull(HidUnicodeText.packets(blank))
    }

    @Test fun productLimitIsAtomicAndBounded() {
        val text = sample.repeat(30).take(512)
        val reports = HidUnicodeText.packets(text)!!
        assertEquals(512, HidUnicodeText.maxChars)
        assertEquals(1024, reports.size)
        assertEquals(text, decode(reports))
        assertTrue(reports.filterIndexed { i,_ -> i % 2 == 1 }.all { it.contentEquals(ByteArray(2)) })
        assertEquals(90_000L, HidUnicodeText.finalizationTimeoutMs)
        assertNull(HidUnicodeText.packets(text + "字"))
        for (bad in listOf("a\n", "a\r", "a\t", "a\u0000", "a\u007f", "😀", "\uD800")) {
            assertNull(HidUnicodeText.packets(sample + bad))
        }
    }

    @Test fun unicodeAdmissionRequiresEncryptedProof() {
        val link = NativeControlLink()
        val admission = NativeHostAdmission(link)
        assertFalse(admission.connected("other", false, 0))
        assertFalse(admission.connected("pc", false, 0))
        assertFalse(admission.hidSubscription("pc", NativeControlLink.Report.Unicode, true, false))
        assertTrue(admission.hidSubscription("pc", NativeControlLink.Report.Unicode, true, true))
        assertTrue(link.enabled(NativeControlLink.Report.Unicode))
        assertFalse(admission.hidSubscription("other", NativeControlLink.Report.Keyboard, true, true))
    }
}
