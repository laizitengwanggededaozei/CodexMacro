package com.patchself.codexmacro.bluetooth

import com.patchself.codexmacro.protocol.CodexFrameDecoder
import com.patchself.codexmacro.protocol.DecodeResult
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class RadialPulseTest {
    @Test fun cardinalAndNeutralAreExactNativeSingleFrames() {
        for (angle in listOf(0.0, .25, .5, .75)) {
            val pulse = RadialPulse(angle, 3)
            val decoder = CodexFrameDecoder()
            for ((step, a, d) in listOf(Triple(RadialPulse.Step.Direction, angle, 1.0), Triple(RadialPulse.Step.Neutral, 0.0, 0.0))) {
                val result = decoder.consume(pulse.report(step)) as DecodeResult.Complete
                assertEquals("v.oai.rad", result.json["method"]!!.jsonPrimitive.content)
                val params = result.json["params"]!!.jsonObject
                assertEquals(a, params["a"]!!.jsonPrimitive.content.toDouble(), 0.0)
                assertEquals(d, params["d"]!!.jsonPrimitive.content.toDouble(), 0.0)
            }
        }
    }
    @Test fun neutralTakesPriorityOverAlreadyQueuedNativeReports() {
        val pulse = RadialPulse(.75, 3)
        val next = RadialPulse(.25, 3)
        val backlog = java.util.ArrayDeque<ByteArray>()
        val unrelated = com.patchself.codexmacro.protocol.CodexProtocol.frame("""{"method":"v.oai.hid","params":{"k":"AG00","act":1}}""").single()
        backlog.addLast(unrelated)
        backlog.addLast(next.report(RadialPulse.Step.Direction))
        pulse.prioritizeNeutral(backlog) { it }
        assertArrayEquals(pulse.report(RadialPulse.Step.Neutral), backlog.removeFirst())
        assertArrayEquals(unrelated, backlog.removeFirst())
        assertArrayEquals(next.report(RadialPulse.Step.Direction), backlog.removeFirst())
        assertTrue(backlog.isEmpty())
    }
    @Test fun staleOrIneligibleNeverStarts() {
        val pulse = RadialPulse(.25, 3)
        assertTrue(pulse.mayStart(true, 3))
        assertFalse(pulse.mayStart(false, 3))
        assertFalse(pulse.mayStart(true, 4))
    }
    @Test fun possibleDeliveryAlwaysNeutralizesOrDisconnects() {
        val p = RadialPulse(.5, 3)
        val direction = RadialPulse.Step.Direction
        val neutral = RadialPulse.Step.Neutral
        assertEquals(RadialPulse.Completion.SendNeutral, p.completed(direction, true, false, true))
        assertEquals(RadialPulse.Completion.SendNeutral, p.completed(direction, false, false, true))
        assertEquals(RadialPulse.Completion.Done, p.completed(direction, false, true, true))
        assertEquals(RadialPulse.Completion.Disconnect, p.completed(direction, true, false, false))
        assertEquals(RadialPulse.Completion.Done, p.completed(neutral, true, false, true))
        assertEquals(RadialPulse.Completion.Disconnect, p.completed(neutral, false, true, true))
        assertEquals(RadialPulse.Completion.Disconnect, p.completed(neutral, false, false, true))
    }
}
