package com.patchself.codexmacro.bluetooth

import com.patchself.codexmacro.protocol.CodexProtocol
import org.junit.Assert.*
import org.junit.Test

class HidUnicodeTextTest {
    private val sample = "你好，Codex Macro, Git 123。"
    private fun decode(reports: List<ByteArray>): String {
        val zero = ByteArray(8)
        val alt = byteArrayOf(4,0,0,0,0,0,0,0)
        assertArrayEquals(zero, reports.first())
        return reports.drop(1).chunked(12).map { group ->
            assertEquals(12, group.size)
            assertArrayEquals(alt, group[0])
            assertArrayEquals(byteArrayOf(4,0,0x57,0,0,0,0,0), group[1])
            assertArrayEquals(alt, group[2])
            var code = 0
            for (i in 3..9 step 2) {
                val r = group[i]
                assertEquals(4, r[0].toInt())
                assertTrue(r.drop(3).all { it == 0.toByte() })
                val usage = r[2].toInt() and 255
                val digit = when (usage) {
                    0x62 -> 0
                    in 0x59..0x61 -> usage - 0x59 + 1
                    in 0x04..0x09 -> usage - 0x04 + 10
                    else -> error("Not a HexNumpad digit")
                }
                code = code * 16 + digit
                assertArrayEquals(alt, group[i + 1])
            }
            assertArrayEquals(zero, group[11])
            code.toChar()
        }.joinToString("")
    }

    @Test fun productionCollectionsAndOriginalKeyboardReportsArePreserved() {
        val map = HidUnicodeText.map(CodexProtocol.reportMap)
        assertArrayEquals(CodexProtocol.reportMap, map.copyOf(CodexProtocol.reportMap.size))
        assertEquals(2, HidUnicodeText.id)
        assertArrayEquals(byteArrayOf(0,0,0x04,0,0,0,0,0), CodexProtocol.keyboardReport(0,0x04))
    }

    @Test fun exactMixedTextAndNeutralPerCharacterNoAutomaticEnter() {
        val reports = HidUnicodeText.packets(sample)!!
        assertEquals(1 + sample.length * 12, reports.size)
        assertTrue(reports.all { it.size == 8 })
        assertEquals(sample, decode(reports))
        assertEquals("(),，。ＡZ09", decode(HidUnicodeText.packets("(),，。ＡZ09")!!))
        assertTrue(reports.none { it[2] == 0x28.toByte() }) // Never main Enter.
        for (blank in listOf("", " ", "\u3000")) assertNull(HidUnicodeText.packets(blank))
    }

    @Test fun pacingSeparatesEveryReportAndAltRelease() {
        val reports = HidUnicodeText.packets("你好")!!
        assertEquals(25, reports.size)
        assertEquals(3, reports.count { it.all { b -> b == 0.toByte() } })
        assertEquals(HidUnicodeText.characterGapMs, HidUnicodeText.delayAfter(reports.first()))
        assertEquals(HidUnicodeText.reportGapMs, HidUnicodeText.delayAfter(reports[1]))
        assertEquals(HidUnicodeText.characterGapMs, HidUnicodeText.delayAfter(reports[12]))
        assertEquals(HidUnicodeText.characterGapMs, HidUnicodeText.delayAfter(reports.last()))
    }

    @Test fun productLimitIsAtomicAndBounded() {
        val text = sample.repeat(30).take(512)
        val reports = HidUnicodeText.packets(text)!!
        assertEquals(512, HidUnicodeText.maxChars)
        assertEquals(6145, reports.size)
        assertEquals(text, decode(reports))
        assertTrue(HidUnicodeText.finalizationTimeoutMs > reports.sumOf(HidUnicodeText::delayAfter))
        assertNull(HidUnicodeText.packets(text + "字"))
        for (bad in listOf("a\n", "a\r", "a\t", "a\u0000", "a\u007f", "😀", "\uD800")) {
            assertNull(HidUnicodeText.packets(sample + bad))
        }
    }

    @Test fun legacyUnicodeAdmissionRequiresEncryptedProof() {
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
