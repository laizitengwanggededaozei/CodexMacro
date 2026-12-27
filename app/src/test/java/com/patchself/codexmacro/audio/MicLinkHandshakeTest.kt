package com.patchself.codexmacro.audio

import org.junit.Assert.*
import org.junit.Test

class MicLinkHandshakeTest {
    private var time = 0L
    private val link = MicLinkHandshake({ time }, leaseMs = 15)
    private fun probe(epoch: Int = 101, seq: Int = 1, limit: Int = 244) = MicLinkHandshake.Probe(epoch, seq, limit)
    @Test fun requiresSubscriptionAndCommit() {
        assertNull(link.hello(probe()))
        link.subscription(true)
        assertNotNull(link.hello(probe()))
        assertEquals(0, link.payload)
        assertTrue(link.commit(101, 1))
        assertEquals(244, link.payload)
    }
    @Test fun lostAckAndDuplicateHelloAreIdempotent() {
        link.subscription(true)
        val first = link.hello(probe())
        assertArrayEquals(first, link.hello(probe()))
        assertEquals(0, link.payload)
        assertTrue(link.commit(101, 1)); assertTrue(link.commit(101, 1))
        assertEquals(244, link.payload)
    }
    @Test fun renewalKeepsCurrentPayloadAndRejectsStaleProbe() {
        link.subscription(true); link.hello(probe()); assertTrue(link.commit(101, 1))
        time = 10
        assertNotNull(link.hello(probe(seq = 2)))
        assertEquals(244, link.payload)
        assertFalse(link.commit(101, 1)); assertNull(link.hello(probe(seq = 1)))
        assertTrue(link.commit(101, 2)); time = 16
        assertEquals(244, link.payload)
        time = 26; assertEquals(0, link.payload)
    }
    @Test fun duplicateCommitCannotExtendOrReviveLease() {
        link.subscription(true); link.hello(probe()); assertTrue(link.commit(101, 1))
        time = 14; assertTrue(link.commit(101, 1)); assertEquals(1L, link.remainingMs)
        time = 15; assertFalse(link.commit(101, 1)); assertEquals(0, link.payload)
        assertNull(link.hello(probe(seq = 2))); assertNotNull(link.hello(probe(epoch = 202))); assertTrue(link.commit(202, 1))
    }
    @Test fun delayedRenewalCannotReviveExpiredLease() {
        link.subscription(true); link.hello(probe()); assertTrue(link.commit(101, 1))
        time = 14; assertNotNull(link.hello(probe(seq = 2)))
        time = 16; assertFalse(link.commit(101, 2)); assertEquals(0, link.payload)
        assertNull(link.hello(probe(seq = 3)))
        assertNotNull(link.hello(probe(epoch = 202))); assertTrue(link.commit(202, 1))
    }
    @Test fun receiverRestartRejectsOldEpoch() {
        link.subscription(true); link.hello(probe()); assertTrue(link.commit(101, 1))
        assertNotNull(link.hello(probe(epoch = 202)))
        assertEquals(0, link.payload)
        assertFalse(link.commit(101, 1)); assertNull(link.hello(probe()))
        assertTrue(link.commit(202, 1)); assertEquals(244, link.payload)
    }
    @Test fun lostSubscriptionOrPhoneRestartRequiresNewCommit() {
        link.subscription(true); link.hello(probe()); assertTrue(link.commit(101, 1))
        link.subscription(false); assertEquals(0, link.payload); assertFalse(link.commit(101, 1))
        link.subscription(true); assertEquals(0, link.payload)
        assertNull(link.hello(probe(seq = 2)))
        link.hello(probe(epoch = 303)); assertTrue(link.commit(303, 1))
        link.disconnect(); assertEquals(0, link.payload); assertNull(link.hello(probe(epoch = 202)))
        link.subscription(true); assertNotNull(link.hello(probe(epoch = 202))); assertTrue(link.commit(202, 1))
    }
    @Test fun textOnlyFlagPreservesLegacyNativeAndSeparatesReadiness() {
        val oldHello = byteArrayOf(0, 101,0,0,0, 1,0,0,0, 120,0)
        val native = requireNotNull(MicLinkHandshake.hello(oldHello))
        assertTrue(native.nativeAudio)
        assertEquals(120, native.payload)
        val flagged = oldHello.copyOf().apply { this[10] = 0x80.toByte() }
        // Previous parser treated this as unsigned payload 32888 and rejected >512.
        assertTrue((flagged[9].toInt() and 255) + ((flagged[10].toInt() and 255) shl 8) > 512)
        val text = requireNotNull(MicLinkHandshake.hello(flagged))
        assertFalse(text.nativeAudio)
        assertEquals(120, text.payload)
        link.subscription(true)
        assertNotNull(link.hello(text)); assertEquals(0, link.payload); assertEquals(0, link.audioPayload)
        assertTrue(link.commit(101, 1))
        assertEquals(101, link.epoch); assertEquals(120, link.payload); assertEquals(0, link.audioPayload)
        assertNull(link.hello(native.copy(sequence = 2))) // Mode immutable inside epoch.
        assertNotNull(link.hello(text.copy(sequence = 2))); assertTrue(link.commit(101,2))
        time = 15
        assertEquals(0, link.payload); assertEquals(0, link.audioPayload); assertEquals(0, link.epoch)
        assertNotNull(link.hello(native.copy(epoch = 202)))
        assertTrue(link.commit(202, 1)); assertEquals(120, link.audioPayload)
    }
    @Test fun invalidCapacityAndLegacyHelloRejected() {
        link.subscription(true); assertNull(link.hello(probe(limit = 119))); assertNull(link.hello(probe(limit = 513)))
        assertNull(MicLinkHandshake.hello(ByteArray(7)))
        assertNull(link.hello(probe(epoch = 0))); assertNull(link.hello(probe(epoch = -1))); assertFalse(link.commit(0, 0))
    }
}
