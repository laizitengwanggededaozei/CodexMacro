package com.patchself.codexmacro.audio.asr

/**
 * ONLY the pinned v2.0.3 X-ASR greedy transducer, endpoint disabled, no ITN/HR:
 * decoder appends tokens (online-transducer-greedy-search-decoder.cc), and text-utils
 * transforms trailing spaces between CJK/punctuation and byte-BPE UTF8 tails.
 * Hold those tails until future context arrives. Never rewrite a committed prefix.
 * A violated invariant is a transport failure, not a license to backspace.
 */
internal class StableGreedyPrefix {
    private var committed = ""
    fun accept(text: String, final: Boolean): String {
        check(text.startsWith(committed)) { "Recognition prefix changed" }
        val limit = text.indexOfFirst { it == '\uFFFD' || it.isSurrogate() || it.isISOControl() }
        if (final) {
            check(limit < 0) { "Unsupported final recognition" }
            // Let the direct transport report a genuinely empty result as Blocked
            // after publishing the real final preview; no reports will be sent.
        }
        val safe = if (final) text else text.substring(0, if (limit < 0) text.length else limit).trimEnd { it.isWhitespace() }
        check(safe.startsWith(committed)) { "Recognition prefix changed" }
        committed = safe
        return committed
    }
}
