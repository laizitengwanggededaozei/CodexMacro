package com.patchself.codexmacro.bluetooth

import org.junit.Assert.*
import org.junit.Test

class ComposerClearLinkTest {
    @Test fun exactlyOneFreshCommitAfterReadyAndNoArbitraryInput() {
        var now = 0L
        val link = ComposerClearLink { now }
        assertNull(link.request(9))
        assertFalse(link.negotiate(8, 9))
        assertTrue(link.negotiate(9, 9))
        val request = link.request(9)!!
        assertArrayEquals(byteArrayOf(7,9,0,0,0,1,0,0,0,1), request.bytes())
        assertEquals(request, ComposerClearLink.parse(request.bytes()))
        assertNull(link.request(9))
        assertNull(link.finish(request.copy(stage = ComposerClearLink.Stage.Cleared), 9))
        val ready = request.copy(stage = ComposerClearLink.Stage.Ready)
        assertNull(link.ready(ready, 9))
        assertTrue(link.takeNotification(request, 9))
        assertFalse(link.takeNotification(request, 9))
        assertNull(link.ready(ready.copy(epoch=8), 9))
        val commit = link.ready(ready, 9)!!
        assertArrayEquals(byteArrayOf(7,9,0,0,0,1,0,0,0,3), commit.bytes())
        assertFalse(link.mayNotify(request, 9))
        assertNull(link.ready(ready, 9))
        assertTrue(link.mayNotify(commit, 9))
        assertNull(link.finish(commit.copy(stage = ComposerClearLink.Stage.Cleared), 9))
        assertTrue(link.takeNotification(commit, 9))
        assertFalse(link.takeNotification(commit, 9))
        assertEquals(ComposerClearLink.Stage.Cleared, link.finish(commit.copy(stage=ComposerClearLink.Stage.Cleared), 9))
        assertFalse(link.mayNotify(commit, 9))
        assertNull(link.finish(commit.copy(stage=ComposerClearLink.Stage.Cleared), 9))
    }

    @Test fun malformedAndCanceledCommitAreNeverRetried() {
        var now = 100L
        val link = ComposerClearLink { now }
        assertNull(ComposerClearLink.parse(ByteArray(9)))
        assertNull(ComposerClearLink.parse(byteArrayOf(7, 1,0,0,0, 1,0,0,0, 9)))
        assertEquals(1, ComposerClearLink.capability(byteArrayOf(6,1,0,0,0)))
        assertNull(ComposerClearLink.capability(byteArrayOf(5,1,0,0,0)))
        link.negotiate(1,1)
        val request = link.request(1)!!
        assertTrue(link.takeNotification(request, 1))
        link.negotiate(1,1) // same lease renewal preserves monotonic serial, not replay
        val commit = link.ready(request.copy(stage = ComposerClearLink.Stage.Ready), 1)!!
        assertTrue(link.takeNotification(commit, 1))
        assertTrue(link.dispatchedCommit)
        link.cancel()
        assertFalse(link.takeNotification(commit, 1))
        assertNull(link.finish(commit.copy(stage = ComposerClearLink.Stage.Cleared), 1))
        val next = link.request(1)!!
        assertTrue(next.serial > request.serial)
        assertFalse(link.matches(commit))
        assertFalse(link.takeNotification(commit, 1))
        assertTrue(link.takeNotification(next, 1))
        now += 1500
        assertNull(link.ready(next.copy(stage = ComposerClearLink.Stage.Ready), 1))
        assertTrue(link.expire(next))
    }

    @Test fun cancelTimeoutAndReconnectDropPendingWork() {
        var now = 0L
        val link = ComposerClearLink { now }
        link.negotiate(1,1)
        val old = link.request(1)!!
        link.cancel()
        assertNull(link.ready(old.copy(stage=ComposerClearLink.Stage.Ready), 1))
        val fresh = link.request(1)!!
        assertTrue(fresh.serial > old.serial)
        now += 1_501
        assertNull(link.ready(fresh.copy(stage=ComposerClearLink.Stage.Ready), 1))
        assertTrue(link.expire(fresh))
        link.reset()
        assertNull(link.request(1))
        link.negotiate(2,2)
        assertNull(link.ready(fresh.copy(stage=ComposerClearLink.Stage.Ready), 2))
        assertFalse(link.available(1))
    }
}
