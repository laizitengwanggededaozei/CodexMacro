package com.patchself.codexmacro.bluetooth

import com.patchself.codexmacro.protocol.CodexProtocol
import org.junit.Assert.*
import org.junit.Test

/** Diagnostic candidate only: compare HID logical transitions, not Windows interpretation. */

class CompactHexReportDiagnosticTest {
    private data class CharEvents(val presses: List<Int>, val releasedAlt: Boolean)
    // Independently derive logical key MAKE transitions from each report's 6KRO state.
    private fun events(reports: List<ByteArray>): List<CharEvents> {
        val chars = mutableListOf<CharEvents>()
        var last = 0
        var alt = false
        var presses = mutableListOf<Int>()
        for (r in reports) {
            assertEquals(8, r.size)
            assertTrue(r.drop(3).all { it == 0.toByte() })
            assertTrue(r[0] == 0.toByte() || r[0] == 4.toByte())
            val currentAlt = r[0] == 4.toByte()
            val usage = r[2].toInt() and 255
            if (currentAlt && usage != 0 && usage != last) presses += usage
            if (alt && !currentAlt) {
                assertEquals(0, last) // candidate releases final digit before Alt.
                chars += CharEvents(presses.toList(), true)
                presses = mutableListOf()
            }
            if (!currentAlt) assertEquals(0, usage)
            alt = currentAlt
            last = usage
        }
        assertFalse(alt)
        assertEquals(0, last)
        return chars
    }

    @Test fun fixedBenchmarksAreExactAndStayWithinProductBudget() {
        for (n in HexExperiment.lengths) {
            val sample = HexExperiment.sample(n)
            assertEquals(n, sample.length)
            val full = HexExperiment.packets(sample, HexExperimentMode.Baseline)!!
            for (mode in HexExperimentMode.entries) {
                val packets = HexExperiment.packets(sample, mode)!!
                assertEquals(events(full), events(packets))
                println("fixture=$n mode=$mode reports=\${packets.size} pace_ms=\${packets.sumOf(HidUnicodeText::delayAfter)}")
            }
        }
    }

    @Test fun compactTransitionsPreserveEveryMakeIncludingRepeatedDigits() {
        val sample = "你好，CodexMacro 2026：Ａ０！一中噗3\u3333\u5555"
        val full = requireNotNull(HidUnicodeText.packets(sample))
        for (swapPlus in listOf(false, true)) {
            val compact = requireNotNull(CompactHexReports.packets(sample, swapPlus))
            assertEquals(events(full), events(compact))
            assertTrue(compact.size < full.size)
            val fullGap = full.sumOf(HidUnicodeText::delayAfter)
            val compactGap = compact.sumOf(HidUnicodeText::delayAfter)
            println("compact_plus=$swapPlus chars=${sample.length} full_reports=${full.size} compact_reports=${compact.size} full_pacing_ms=$fullGap compact_pacing_ms=$compactGap")
            val max = sample.repeat(30).take(512)
            val fullMax = HidUnicodeText.packets(max)!!
            val compactMax = CompactHexReports.packets(max, swapPlus)!!
            assertEquals(events(fullMax), events(compactMax))
            assertTrue(compactMax.size < fullMax.size)
            println("compact_plus=$swapPlus max_chars=512 full_reports=${fullMax.size} compact_reports=${compactMax.size}")
        }
        assertNull(CompactHexReports.packets("a😀", true))
        assertNull(CompactHexReports.packets("字".repeat(513), false))
    }
}
