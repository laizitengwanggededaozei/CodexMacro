package com.patchself.codexmacro.bluetooth

import com.patchself.codexmacro.protocol.CodexProtocol

/** Windows HexNumpad uses the ordinary keyboard report after the host enables
 * EnableHexNumpad. Retain the old Page 10 descriptor for pairing compatibility,
 * but never deliver speech on that collection. See QMK's Unicode feature. */
internal object HidUnicodeText {
    const val id = 2 // Historical descriptor only, not used for speech.
    const val maxChars = 512
    const val reportsPerCharacter = 12
    const val reportGapMs = 10L
    const val characterGapMs = 30L
    const val finalizationTimeoutMs = 240_000L
    private const val leftAlt = 0x04
    private const val keypadPlus = 0x57
    private val extra = "05010906a1018502051019002affff150026ffff751095018140c0".chunked(2)
        .map { it.toInt(16).toByte() }.toByteArray()

    fun map(original: ByteArray) = original + extra

    fun packets(text: String): List<ByteArray>? {
        if (text.isBlank()) return null
        return suffixPackets(text, true)
    }

    /** Queue limit, not a cumulative utterance length restriction. */
    fun suffixPackets(text: String, initial: Boolean, compact: Boolean = false): List<ByteArray>? {
        if (text.isEmpty() || text.length > maxChars || text.any { it == '\uFFFD' || it.isSurrogate() || it.isISOControl() }) return null
        return buildList((if (initial) 1 else 0) + text.length * reportsPerCharacter) {
            if (initial) add(ByteArray(CodexProtocol.keyboardReportSize)) // clean initial report
            for (c in text) {
                add(CodexProtocol.keyboardReport(leftAlt, 0))
                add(CodexProtocol.keyboardReport(leftAlt, keypadPlus))
                if (!compact) add(CodexProtocol.keyboardReport(leftAlt, 0))
                var previousUsage = keypadPlus
                for (shift in 12 downTo 0 step 4) {
                    val digit = (c.code shr shift) and 15
                    val usage = when (digit) {
                        0 -> 0x62
                        in 1..9 -> 0x59 + digit - 1
                        else -> 0x04 + digit - 10
                    }
                    // Actual Windows A/B validated direct transitions for distinct usages.
                    // The same usage must be released before it can make again.
                    if (compact && usage == previousUsage) add(CodexProtocol.keyboardReport(leftAlt, 0))
                    add(CodexProtocol.keyboardReport(leftAlt, usage))
                    if (!compact) add(CodexProtocol.keyboardReport(leftAlt, 0))
                    previousUsage = usage
                }
                if (compact) add(CodexProtocol.keyboardReport(leftAlt, 0)) // digit up before Alt up
                add(ByteArray(CodexProtocol.keyboardReportSize)) // every character releases Alt
            }
        }
    }

    fun delayAfter(report: ByteArray, compact: Boolean = false): Long =
        // Only the isolated streaming candidate uses the physically verified
        // ACK-only pace. Android still serializes one GATT notification at a time.
        if (compact) 0L else if (report.all { it == 0.toByte() }) characterGapMs else reportGapMs
}
