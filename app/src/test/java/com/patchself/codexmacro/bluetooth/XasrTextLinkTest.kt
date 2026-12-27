package com.patchself.codexmacro.bluetooth

import org.junit.Assert.*
import org.junit.Test

class XasrTextLinkTest {
    private var clock = 1_000L
    private val link = XasrTextLink { clock }
    private val epoch = 31
    private val limit = 120

    private fun start(): XasrTextLink.Frame {
        assertTrue(link.negotiate(epoch, epoch, limit))
        assertTrue(link.start(epoch, limit))
        return issue()
    }
    private fun issue(): XasrTextLink.Frame {
        val frame = requireNotNull(link.nextFrame())
        assertTrue(link.take(frame, epoch, limit))
        assertFalse(link.take(frame, epoch, limit)) // No repeat submission.
        return frame
    }
    private fun ack(frame: XasrTextLink.Frame, op: XasrTextLink.Op): Boolean =
        link.receive(XasrTextLink.Frame(epoch, frame.session, frame.revision, op), epoch, limit)

    @Test fun exactWireAndMinimumPayload() {
        assertEquals(epoch, XasrTextLink.capability(byteArrayOf(8,31,0,0,0,1)))
        assertNull(XasrTextLink.capability(byteArrayOf(8,31,0,0,0,2)))
        assertFalse(link.negotiate(epoch, epoch + 1, limit))
        assertFalse(link.negotiate(epoch, epoch, 20))
        val begin = start()
        assertArrayEquals(byteArrayOf(9,1,1,31,0,0,0,1,0,0,0,0,0,0,0,0,0,1,0), begin.bytes())
        val ready = XasrTextLink.Frame(epoch, begin.session, 0, XasrTextLink.Op.Ready)
        assertEquals(XasrTextLink.Op.Ready, XasrTextLink.parse(ready.bytes())?.op)
        assertNull(XasrTextLink.parse(begin.bytes()))
    }

    @Test fun coalescesAndFragmentsFullUtf8ThenFinishesOnlyAfterAck() {
        val begin = start()
        assertTrue(link.offer("old", false))
        assertTrue(link.offer("你好".repeat(100), false))
        assertNull(link.nextFrame())
        assertTrue(ack(begin, XasrTextLink.Op.Ready)) // Can precede Android notify completion.
        link.completed(begin, true)
        val fragments = ArrayList<ByteArray>()
        var first = issue()
        assertEquals(1, first.revision)
        assertEquals(6, first.count)
        assertFalse(ack(first, XasrTextLink.Op.Applied)) // Before final chunk dispatched.
        var last = first
        while (true) {
            assertTrue(last.bytes().size <= limit)
            fragments.add(last.payload)
            link.completed(last, true)
            last = link.nextFrame()?.let { issue() } ?: break
        }
        assertEquals("你好".repeat(100), fragments.flatMap { it.asIterable() }.toByteArray().toString(Charsets.UTF_8))
        assertTrue(link.offer("new partial", false))
        assertTrue(link.offer("final中英", true))
        assertNull(link.nextFrame()) // First UPDATE outstanding; latest-only coalescing.
        assertTrue(ack(first, XasrTextLink.Op.Applied))
        val final = issue()
        assertEquals(2, final.revision)
        assertEquals("final中英", final.payload.toString(Charsets.UTF_8))
        assertTrue(ack(final, XasrTextLink.Op.Applied))
        link.completed(final, true)
        val finish = issue()
        assertEquals(XasrTextLink.Op.Finish, finish.op)
        assertEquals(2, finish.revision)
        assertTrue(ack(finish, XasrTextLink.Op.Finished))
        assertEquals(XasrTextLink.State.Finished, link.state)
        assertFalse(link.active)
    }

    @Test fun explicitCancelWaitsForAuthoritativeUpdateReceipt() {
        val begin = start()
        assertTrue(ack(begin, XasrTextLink.Op.Ready))
        link.completed(begin, true)
        assertTrue(link.offer("owned", false))
        val update = issue()
        link.cancel()
        assertNull(link.nextFrame())
        assertTrue(ack(update, XasrTextLink.Op.Applied))
        link.completed(update, true)
        val cancel = issue()
        assertEquals(XasrTextLink.Op.Cancel, cancel.op)
        assertEquals(1, cancel.revision)
        assertTrue(ack(cancel, XasrTextLink.Op.Cancelled))
        assertEquals(XasrTextLink.State.Cancelled, link.state)
    }

    @Test fun staleAckAndTimeoutNeverRetryOrTouchNewSession() {
        val begin = start()
        clock += XasrTextLink.BATCH_MS
        assertTrue(link.expire())
        assertEquals(XasrTextLink.State.Unconfirmed, link.state)
        assertNull(link.nextFrame())
        assertFalse(ack(begin, XasrTextLink.Op.Ready))
        link.reset()
        assertTrue(link.negotiate(epoch, epoch, limit))
        assertTrue(link.start(epoch, limit))
        val new = issue()
        assertNotEquals(begin.session, new.session)
        assertFalse(ack(begin, XasrTextLink.Op.Ready))
        link.completed(begin, false) // Old completion cannot abort a new session.
        assertTrue(link.active)
        assertTrue(ack(new, XasrTextLink.Op.Ready))
        link.abort()
        assertNull(link.nextFrame())
    }

    @Test fun invalidTextAndTransportFailureFailClosed() {
        val begin = start()
        assertTrue(ack(begin, XasrTextLink.Op.Ready))
        assertFalse(link.offer("中".repeat(1500), false)) // 4500 bytes
        assertEquals(XasrTextLink.State.Unconfirmed, link.state)
        assertNull(XasrTextLink.encode("\uD800")) // Invalid UTF-16 is not silently replaced.
        assertTrue(link.start(epoch, limit))
        val next = issue()
        link.completed(next, false)
        assertFalse(link.active)
        assertNull(link.nextFrame())
    }

    @Test fun cancelBeforeFirstPacketDoesNotTouchReceiver() {
        assertTrue(link.negotiate(epoch, epoch, limit))
        assertTrue(link.start(epoch, limit))
        val queued = requireNotNull(link.nextFrame())
        link.cancel()
        assertFalse(link.take(queued, epoch, limit))
        assertEquals(XasrTextLink.State.Cancelled, link.state)
        assertNull(link.nextFrame())
    }
}
