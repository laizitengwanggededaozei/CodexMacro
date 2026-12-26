package com.patchself.codexmacro.audio

import java.util.concurrent.atomic.AtomicBoolean

/** Single-use admission of a posted audio operation. An expired/cancelled dispatch cannot enqueue later. */
internal class MicAdmission(private val deadline: Long, private val now: () -> Long) {
    private val pending = AtomicBoolean(true)
    fun cancel() { pending.set(false) }
    fun run(enqueue: () -> Boolean): Boolean =
        pending.compareAndSet(true, false) && now() < deadline && enqueue()
}

/** Startup ACT10 admission with a second deadline/cancel check after route verification. */
internal class MicKeyAdmission(private val deadline: Long, private val now: () -> Long) {
    private val start = MicAdmission(deadline, now)
    private val commit = Any()
    private var cancelled = false

    // Route verification may take time. Never begin it for an expired or cancelled post.
    fun run(verify: () -> Boolean, down: () -> Boolean): Boolean {
        if (!start.run { true } || !verify()) return false
        // Cancellation/timeout linearizes against the actual down, not the potentially
        // slow route query. A down already committed before its deadline can be released.
        return synchronized(commit) { !cancelled && now() < deadline && down() }
    }

    fun cancel() = synchronized(commit) {
        cancelled = true
        start.cancel()
    }
}
