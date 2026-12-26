package com.patchself.codexmacro.bluetooth
import com.patchself.codexmacro.protocol.CodexProtocol
import org.junit.Assert.*
import org.junit.Test
class HidUnicodeExperimentTest {
    @Test fun productionCollectionsPreserved() {
        val x=HidUnicodeExperiment.map(CodexProtocol.reportMap)
        assertArrayEquals(CodexProtocol.reportMap,x.copyOf(CodexProtocol.reportMap.size))
    }
    @Test fun mixedExactNoEnterAndNeutral() {
        val x=HidUnicodeExperiment.packets(HidUnicodeExperiment.sample,true)!!
        assertEquals(48,x.size)
        assertTrue(x.filterIndexed { i,_ -> i%2==1 }.all { it.contentEquals(ByteArray(2)) })
        assertEquals(HidUnicodeExperiment.sample,x.filterIndexed { i,_ -> i%2==0 }.map { ((it[0].toInt() and 255) or ((it[1].toInt() and 255) shl 8)).toChar() }.joinToString(""))
        val y=HidUnicodeExperiment.packets(HidUnicodeExperiment.asciiSample,false)!!
        assertTrue(y.filterIndexed { i,_ -> i%2==1 }.all { it.contentEquals(ByteArray(8)) })
        assertFalse(y.any { it[2].toInt()==0x28 })
        assertNull(HidUnicodeExperiment.packets("a\n",true));assertNull(HidUnicodeExperiment.packets("😀",true))
    }
    @Test fun unicodeAdmissionRequiresEncryptedProof() {
        val link=NativeControlLink();val a=NativeHostAdmission(link)
        assertFalse(a.connected("other",false,0));assertFalse(a.connected("pc",false,0))
        assertFalse(a.hidSubscription("pc",NativeControlLink.Report.Unicode,true,false))
        assertTrue(a.hidSubscription("pc",NativeControlLink.Report.Unicode,true,true))
        assertTrue(link.enabled(NativeControlLink.Report.Unicode))
        assertFalse(a.hidSubscription("other",NativeControlLink.Report.Keyboard,true,true))
    }
}
