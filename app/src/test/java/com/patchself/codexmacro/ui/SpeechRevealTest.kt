package com.patchself.codexmacro.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class SpeechRevealTest {
    private fun plan(visible: String, previous: String, actual: String, enabled: Boolean = true,
        ends: List<Int> = (1..actual.length).toList()) =
        speechRevealFrames(visible, previous, actual, enabled, ends)

    @Test fun exactReceivedSuffixIsShownInOrderAndBoundedByNinetyMs() {
        assertEquals(listOf(SpeechRevealFrame(0, "你"), SpeechRevealFrame(70, "你好")),
            plan("", "", "你好"))
        assertEquals(listOf(SpeechRevealFrame(0, "你好"), SpeechRevealFrame(45, "你好世"),
            SpeechRevealFrame(90, "你好世界")), plan("你", "你", "你好世界"))
        assertEquals(listOf(SpeechRevealFrame(0, "甲"), SpeechRevealFrame(30, "甲乙"),
            SpeechRevealFrame(60, "甲乙丙"), SpeechRevealFrame(90, "甲乙丙丁")),
            plan("", "", "甲乙丙丁"))
        assertEquals(listOf(SpeechRevealFrame(0, "啊")), plan("", "", "啊"))
    }

    @Test fun correctionEvenOfUnrevealedTextResetStopAndLargeBurstSnap() {
        assertEquals(listOf(SpeechRevealFrame(0, "你好市")),
            plan("你好", "你好世", "你好市"))
        assertEquals(listOf(SpeechRevealFrame(0, "")), plan("你", "你好", ""))
        assertEquals(listOf(SpeechRevealFrame(0, "你好")), plan("你", "你", "你好", false))
        assertEquals(listOf(SpeechRevealFrame(0, "甲乙丙丁戊")), plan("", "", "甲乙丙丁戊"))
    }

    @Test fun supersedingAppendReusesActualShownPrefixAndNeverSplitsGrapheme() {
        assertEquals(listOf(SpeechRevealFrame(0, "甲乙"), SpeechRevealFrame(45, "甲乙丙"),
            SpeechRevealFrame(90, "甲乙丙丁")), plan("甲", "甲乙", "甲乙丙丁"))
        val actual = "Á👩‍💻🇨🇳"
        assertEquals(listOf(SpeechRevealFrame(0, "Á"),
            SpeechRevealFrame(45, "Á👩‍💻"), SpeechRevealFrame(90, actual)),
            plan("", "", actual, ends = listOf(2, 7, 11)))
        // Prior visible prefix ends inside a newly combined grapheme: snap.
        assertEquals(listOf(SpeechRevealFrame(0, "Á甲")),
            plan("A", "A", "Á甲", ends = listOf(2, 3)))
    }
}
