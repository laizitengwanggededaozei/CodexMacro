package com.patchself.codexmacro.bluetooth
import com.patchself.codexmacro.protocol.CodexProtocol
/** Experimental UCS-2 only. Never injects text through the Windows receiver. */
internal object HidUnicodeExperiment {
    const val id = 2
    const val sample = "你好，Codex Macro, Git 123。"
    const val asciiSample = "Codex Macro, Git 123."
    const val maxChars = 128
    private val extra = "05010906a1018502051019002affff150026ffff751095018140c0".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    fun map(original: ByteArray) = original + extra
    fun packets(text: String, unicode: Boolean): List<ByteArray>? {
        if(text.length > maxChars || text.any { it.isSurrogate() || it.isISOControl() }) return null
        return buildList {
            for(c in text) {
                if(unicode) { add(byteArrayOf(c.code.toByte(), (c.code ushr 8).toByte())); add(ByteArray(2)) }
                else {
                    val (mod,key)= when(c) {
                        in 'A'..'Z' -> 2 to (c-'A'+4)
                        in 'a'..'z' -> 0 to (c-'a'+4)
                        in '1'..'9' -> 0 to (c-'1'+0x1e)
                        ' ' -> 0 to 0x2c
                        ',' -> 0 to 0x36
                        '.' -> 0 to 0x37
                        else -> return null
                    }
                    add(CodexProtocol.keyboardReport(mod,key)); add(ByteArray(CodexProtocol.keyboardReportSize))
                }
            }
        }
    }
}
