package com.patchself.codexmacro.bluetooth

import com.patchself.codexmacro.protocol.CodexProtocol

/** INTERNAL diagnostic only. This file and the UI selecting it are never a production release. */
internal enum class HexExperimentMode { Baseline, Digits, PlusAndDigits }
internal enum class HexExperimentPace(val reportMs: Long, val characterMs: Long) {
    Baseline10_30(10,30), Fast5_15(5,15), AckOnly0_0(0,0), AckOnly0_10(0,10)
}

internal object HexExperiment {
    val lengths = listOf(50, 100, 200, 512)
    private const val phrase = "请核对中文输入，CodexMacro 2026：一中噗3，Ａ０！"
    fun sample(length: Int): String {
        require(length in lengths)
        return phrase.repeat(length / phrase.length + 1).take(length)
    }
    fun delayAfter(report: ByteArray, pace: HexExperimentPace): Long =
        if (report.all { it == 0.toByte() }) pace.characterMs else pace.reportMs
    fun packets(text: String, mode: HexExperimentMode): List<ByteArray>? = when (mode) {
        HexExperimentMode.Baseline -> HidUnicodeText.packets(text)
        HexExperimentMode.Digits -> CompactHexReports.packets(text, false)
        HexExperimentMode.PlusAndDigits -> CompactHexReports.packets(text, true)
    }
}

internal object CompactHexReports {
    private const val ALT = 4
    private const val PLUS = 0x57
    private fun report(key: Int) = CodexProtocol.keyboardReport(ALT, key)
    private fun digitUsage(d: Int) = when (d) {
        0 -> 0x62
        in 1..9 -> 0x59 + d - 1
        else -> 0x04 + d - 10
    }
    fun packets(text: String, swapPlus: Boolean): List<ByteArray>? {
        if (HidUnicodeText.packets(text) == null) return null // retain baseline whole-text validation
        return buildList {
            add(ByteArray(8))
            for (c in text) {
                add(report(0)); add(report(PLUS))
                if (!swapPlus) add(report(0))
                var last = -1
                for (shift in 12 downTo 0 step 4) {
                    val key = digitUsage((c.code shr shift) and 15)
                    if (last == key) add(report(0)) // same usage needs real release before repeat
                    add(report(key))
                    last = key
                }
                add(report(0)); add(ByteArray(8)) // release last digit before Alt
            }
        }
    }
}

