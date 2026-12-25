package com.patchself.codexmacro.audio

import java.util.concurrent.atomic.AtomicBoolean

/** Single-use admission of a posted audio operation. An expired/cancelled dispatch cannot enqueue later. */
internal class MicAdmission(private val deadline: Long, private val now: () -> Long) {
    private val pending = AtomicBoolean(true)
    fun cancel() { pending.set(false) }
    fun run(enqueue: () -> Boolean): Boolean =
        pending.compareAndSet(true, false) && now() < deadline && enqueue()
}
