package com.patchself.codexmacro.bluetooth

import org.junit.Assert.*
import org.junit.Test

class AdvertisingLifecycleTest {
    @Test fun oversizedLocalNameRetriesOnlyOnceWithoutName() {
        val life = AdvertisingLifecycle()
        val first = life.begin()!!
        assertEquals(AdvertisingLifecycle.Failure.Retry, life.failure(first, alreadyStarted = false, nameTooLarge = true))
        assertTrue(life.canRetry(first))
        val retry = life.begin(retry = true)!!
        assertEquals(AdvertisingLifecycle.Failure.Ignore, life.failure(first, alreadyStarted = false, nameTooLarge = true))
        assertEquals(AdvertisingLifecycle.Failure.Fail, life.failure(retry, alreadyStarted = false, nameTooLarge = true))
    }

    @Test fun pendingAndActiveStartsAreIdempotent() {
        val life = AdvertisingLifecycle()
        val first = life.begin()!!
        assertNull(life.begin())
        assertTrue(life.success(first))
        assertNull(life.begin())
        assertEquals(AdvertisingLifecycle.Failure.Ignore, life.failure(first, alreadyStarted = true))
        assertNull(life.begin())
    }

    @Test fun stopInvalidatesPendingAndLateCallbacksWithoutTouchingNewAttempt() {
        val life = AdvertisingLifecycle()
        val pending = life.begin()!!
        life.stop()
        val current = life.begin()!!
        assertFalse(life.success(pending))
        assertEquals(AdvertisingLifecycle.Failure.Ignore, life.failure(pending, alreadyStarted = false))
        assertTrue(life.success(current))
        assertNull(life.begin())
    }

    @Test fun unconfirmedAlreadyStartedRetriesExactlyOnceAndNeverClaimsActive() {
        val life = AdvertisingLifecycle()
        val first = life.begin()!!
        assertEquals(AdvertisingLifecycle.Failure.Retry, life.failure(first, alreadyStarted = true))
        assertTrue(life.canRetry(first))
        val retry = life.begin(retry = true)!!
        assertFalse(life.success(first))
        assertFalse(life.canRetry(first))
        assertEquals(AdvertisingLifecycle.Failure.Fail, life.failure(retry, alreadyStarted = true))
    }

    @Test fun stopBeforeDelayedRetryAndGenuineErrorsRemainFailures() {
        val life = AdvertisingLifecycle()
        val first = life.begin()!!
        assertEquals(AdvertisingLifecycle.Failure.Retry, life.failure(first, alreadyStarted = true))
        life.stop()
        assertFalse(life.canRetry(first))
        val other = life.begin()!!
        assertEquals(AdvertisingLifecycle.Failure.Fail, life.failure(other, alreadyStarted = false))
        assertFalse(life.success(other))
    }
}
