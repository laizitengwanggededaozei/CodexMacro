package com.patchself.codexmacro.bluetooth

import org.junit.Assert.*
import org.junit.Test

class CompactHexStreamingTest {
    @Test fun physical50CharacterMatrixEncodingMatchesValidatedReportCount() {
        val phrase = "请核对中文输入，CodexMacro 2026：一中噗3，Ａ０！"
        val sample = phrase.repeat(50 / phrase.length + 1).take(50)
        val baseline = requireNotNull(HidUnicodeText.packets(sample))
        val compact = requireNotNull(HidUnicodeText.suffixPackets(sample,true,compact=true))
        assertEquals(601,baseline.size)
        assertEquals(436,compact.size)
        assertEquals(makes(baseline),makes(compact))
        assertTrue(compact.all { HidUnicodeText.delayAfter(it,compact=true) == 0L })
        assertTrue(baseline.any { HidUnicodeText.delayAfter(it) > 0L })
        // Streaming across independently delivered stable chunks must not add
        // another clean-start report or introduce an incomplete Alt chord.
        val split = sample.chunked(7).flatMapIndexed { i,part ->
            requireNotNull(HidUnicodeText.suffixPackets(part,i==0,compact=true))
        }
        assertEquals(compact.map{it.toList()},split.map{it.toList()})
    }
    @Test fun completeBmpEqualityIncludingRepeatedHexDigitsAndWhitespace() {
        // Full supported codepoint space in bounded chunks, not a user test.
        val all = (0..0xFFFF).map(Int::toChar)
            .filterNot { it.isISOControl() || it.isSurrogate() || it == '\uFFFD' }
            .chunked(512)
        for (part in all) {
            val text = part.joinToString("")
            val baseline = requireNotNull(HidUnicodeText.suffixPackets(text,true))
            val compact = requireNotNull(HidUnicodeText.suffixPackets(text,true,compact=true))
            assertEquals(makes(baseline),makes(compact))
            assertTrue(compact.size <= baseline.size)
        }
        assertNull(HidUnicodeText.suffixPackets("\uD83D\uDE00",true,compact=true))
    }
    private fun makes(reports: List<ByteArray>): List<List<Int>> {
        val chars = mutableListOf<List<Int>>()
        var current = mutableListOf<Int>()
        var previous = 0
        var sawDigitReleased = false
        assertTrue(reports.first().all{it==0.toByte()})
        for (r in reports.drop(1)) {
            assertEquals(8,r.size)
            if (r.all{it==0.toByte()}) {
                assertTrue(sawDigitReleased)
                assertEquals(5,current.size)
                assertEquals(0x57,current[0])
                chars.add(current.toList())
                current = mutableListOf()
                previous = 0
                sawDigitReleased = false
            } else {
                assertEquals(4,r[0].toInt())
                assertEquals(0,r[1].toInt())
                assertTrue(r.drop(3).all{it==0.toByte()})
                val key = r[2].toInt() and 255
                if (key != 0 && key != previous) current.add(key)
                sawDigitReleased = key == 0
                previous = key
            }
        }
        assertTrue(current.isEmpty())
        return chars
    }
}
