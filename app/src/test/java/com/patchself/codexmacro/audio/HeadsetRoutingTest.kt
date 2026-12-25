package com.patchself.codexmacro.audio

import org.junit.Assert.*
import org.junit.Test

class HeadsetRoutingTest {
    private val output = HeadsetEndpoint(11, HeadsetProfile.SCO, "a")
    private val input = HeadsetEndpoint(12, HeadsetProfile.SCO, "a")
    private val different = HeadsetEndpoint(13, HeadsetProfile.SCO, "b")
    private var now = 0L

    private class Fake : HeadsetRoutingBackend {
        var outs = emptyList<HeadsetEndpoint>()
        var ins = emptyList<HeadsetEndpoint>()
        var current: Int? = null
        var accept = true
        var routeReady = true
        var requestCount = 0
        var releaseCount = 0
        override fun outputs() = outs
        override fun inputs() = ins
        override fun currentOutputId() = current
        override fun request(output: HeadsetEndpoint): Boolean { requestCount++; return accept }
        override fun ready(output: HeadsetEndpoint) = routeReady
        override fun release() { releaseCount++ }
    }
    private fun acquire(fake: Fake, active: () -> Boolean = { true }) =
        openHeadsetRoute(fake, active, { now }, { now += it }, 100)

    @Test fun noHeadsetPreservesPhonePath() {
        val backend = Fake()
        assertNull(acquire(backend))
        assertEquals(0, backend.requestCount)
        assertEquals(0, backend.releaseCount)
    }

    @Test fun headsetRouteUsesInputNotOutputAndReleasesExactlyOnce() {
        val backend = Fake().apply { outs = listOf(output); ins = listOf(input, different) }
        val lease = checkNotNull(acquire(backend))
        assertEquals(input, lease.input)
        assertEquals(1, backend.requestCount)
        lease.close(); lease.close()
        assertEquals(1, backend.releaseCount)
    }

    @Test fun routeMustBeReadyAndActualInputMustMatch() {
        val backend = Fake().apply { outs = listOf(output); ins = listOf(input); routeReady = false }
        assertThrows(HeadsetRouteException::class.java) { acquire(backend) }
        assertEquals(1, backend.releaseCount)
        assertThrows(HeadsetRouteException::class.java) {
            awaitHeadsetInput(input, { different }, { true }, { now }, { now += it }, 100)
        }
        awaitHeadsetInput(input, { input }, { true }, { now }, { now += it }, 100)
        assertFalse(isExpectedHeadsetInput(input, different))
        assertFalse(isExpectedHeadsetInput(input, null))
        assertTrue(isExpectedHeadsetInput(input, input))
    }

    @Test fun selectedRouteMustNotBeReplacedByDifferentHeadsetOrUnknownInput() {
        val backend = Fake().apply { outs = listOf(output); ins = listOf(different) }
        assertThrows(HeadsetRouteException::class.java) { acquire(backend) }
        assertEquals(1, backend.releaseCount)
        assertNull(matchingHeadsetInput(output.copy(address = ""), listOf(input, different)))
        assertEquals(input, matchingHeadsetInput(output.copy(address = ""), listOf(input)))
    }

    @Test fun requestFailureAndReleaseDuringSetupAlwaysCleanUp() {
        val rejected = Fake().apply { outs = listOf(output); accept = false }
        assertThrows(HeadsetRouteException::class.java) { acquire(rejected) }
        assertEquals(1, rejected.releaseCount)
        val waiting = Fake().apply { outs = listOf(output); routeReady = false }
        val start = now
        assertThrows(HeadsetRouteStopped::class.java) { acquire(waiting) { now == start } }
        assertEquals(1, waiting.releaseCount)
    }

    @Test fun ambiguousRoutesAreNotGuessed() {
        val second = output.copy(id = 21, address = "b")
        val backend = Fake().apply { outs = listOf(output, second); ins = listOf(input, different) }
        assertThrows(HeadsetRouteException::class.java) { acquire(backend) }
        assertEquals(0, backend.requestCount)
        backend.current = output.id
        checkNotNull(acquire(backend)).close()
        assertEquals(1, backend.requestCount)
        val unavailable = Fake().apply { ins = listOf(input) }
        assertThrows(HeadsetRouteException::class.java) { acquire(unavailable) }
        assertEquals(0, unavailable.requestCount)
    }
}
