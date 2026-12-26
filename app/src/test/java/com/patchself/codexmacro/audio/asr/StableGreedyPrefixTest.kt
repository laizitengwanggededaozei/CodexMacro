package com.patchself.codexmacro.audio.asr

import com.patchself.codexmacro.bluetooth.HidUnicodeText
import org.junit.Assert.*
import org.junit.Test

class StableGreedyPrefixTest {
    @Test fun cjkSpaceAndPunctuationCanRemoveTrailingSpace() {
        val p = StableGreedyPrefix()
        assertEquals("你", p.accept("你 ",false))
        assertEquals("你好", p.accept("你好 ",false))
        assertEquals("你好，", p.accept("你好，",false))
        assertEquals("你好， Codex", p.accept("你好， Codex ",false))
        assertEquals("你好， Codex 123。",p.accept("你好， Codex 123。",true))
    }
    @Test fun incompleteUtf8AndSurrogatesNeverCommit() {
        val p = StableGreedyPrefix()
        assertEquals("中", p.accept("中 \uFFFD",false))
        assertEquals("中", p.accept("中 \uD83D",false))
        assertEquals("中国", p.accept("中国",true))
    }
    @Test fun trailingWhitespaceIsCommittedOnlyWithContextOrFinal() {
        val p = StableGreedyPrefix()
        assertEquals("Git",p.accept("Git ",false))
        assertEquals("Git 123",p.accept("Git 123",false))
        assertEquals("Git 123 ",p.accept("Git 123 ",true))
    }
    @Test fun violationsFailClosed() {
        val p = StableGreedyPrefix()
        p.accept("你好",false)
        assertFails { p.accept("你坏",false) }
        assertFails { p.accept("你好\uFFFD",true) }
        assertEquals(" ", StableGreedyPrefix().accept(" ",true))
        assertNull(HidUnicodeText.packets(" "))
    }
    @Test fun incrementalEncodingEqualsSingleFinalExactlyAndQueueIsBounded() {
        val chunks = listOf("你好", " ", "Codex", " 123。")
        val full = requireNotNull(HidUnicodeText.packets(chunks.joinToString("")))
        val split = chunks.flatMapIndexed { index,text -> requireNotNull(HidUnicodeText.suffixPackets(text,index==0)) }
        assertEquals(full.map{it.toList()},split.map{it.toList()})
        assertNull(HidUnicodeText.suffixPackets("中".repeat(513),false))
        // More than 512 characters across separately acknowledged bounded chunks is legal.
        val reports = (0..2).sumOf { requireNotNull(HidUnicodeText.suffixPackets("中".repeat(200),it==0)).size }
        assertEquals(1+600*12,reports)
    }
    private fun assertFails(block: () -> Unit) {
        try { block(); fail("Invariant violation must fail closed") } catch (_: IllegalStateException) {}
    }
}
