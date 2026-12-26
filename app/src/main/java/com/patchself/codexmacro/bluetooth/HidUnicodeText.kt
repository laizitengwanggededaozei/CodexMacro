package com.patchself.codexmacro.bluetooth

/** Direct UCS-2 keyboard report, verified on the paired Windows host. No Enter
 * and no host clipboard/IME or arbitrary replacement. Validate the complete input
 * before making any report so an unsupported or oversized result is never truncated. */
internal object HidUnicodeText {
    const val id = 2
    const val maxChars = 512
    const val finalizationTimeoutMs = 90_000L
    private val extra = "05010906a1018502051019002affff150026ffff751095018140c0".chunked(2)
        .map { it.toInt(16).toByte() }.toByteArray()

    fun map(original: ByteArray) = original + extra

    fun packets(text: String): List<ByteArray>? {
        if (text.isBlank() || text.length > maxChars || text.any { it.isSurrogate() || it.isISOControl() }) return null
        return buildList(text.length * 2) {
            for (c in text) {
                add(byteArrayOf(c.code.toByte(), (c.code ushr 8).toByte()))
                add(ByteArray(2))
            }
        }
    }
}
