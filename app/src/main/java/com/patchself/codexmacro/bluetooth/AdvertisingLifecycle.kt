package com.patchself.codexmacro.bluetooth

/** One main-handler-owned advertiser attempt. A stopped callback cannot change current state. */
internal class AdvertisingLifecycle {
    data class Attempt(val generation: Long, val retry: Boolean)
    enum class Failure { Ignore, Retry, Fail }
    private var generation = 0L
    private var attempt: Attempt? = null
    private var started = false

    fun begin(retry: Boolean = false): Attempt? {
        if (attempt != null) return null
        return Attempt(++generation, retry).also { attempt = it; started = false }
    }

    fun success(value: Attempt): Boolean {
        if (attempt != value) return false
        started = true
        return true
    }

    fun failure(value: Attempt, alreadyStarted: Boolean, nameTooLarge: Boolean = false): Failure {
        if (attempt != value) return Failure.Ignore
        if (alreadyStarted && started) return Failure.Ignore
        attempt = null
        started = false
        return if ((alreadyStarted || nameTooLarge) && !value.retry) Failure.Retry else Failure.Fail
    }

    fun canRetry(value: Attempt): Boolean = attempt == null && generation == value.generation

    /** Also invalidates any delayed retry while idle. */
    fun stop() {
        generation++
        attempt = null
        started = false
    }
}
