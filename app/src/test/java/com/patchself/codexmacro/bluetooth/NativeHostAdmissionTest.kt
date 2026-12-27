package com.patchself.codexmacro.bluetooth

import com.patchself.codexmacro.bluetooth.NativeControlLink.Report
import com.patchself.codexmacro.protocol.CodexProtocol
import com.patchself.codexmacro.protocol.DecodeResult
import org.junit.Assert.*
import org.junit.Test

class NativeHostAdmissionTest {
    @Test fun foreignFirstDoesNotClaimEvenBondedBatteryAndFirstHidPairingCanProceed() {
        val link = NativeControlLink()
        val peers = NativeHostAdmission(link)
        assertFalse(peers.connected("earbud", bonded = true, storedBits = Report.Battery.bit))
        assertFalse(link.hasHost)
        peers.candidate("earbud")!!.subscription(Report.Battery, true)
        assertFalse(peers.hidSubscription("earbud", Report.Battery, true, authorized = true))
        assertFalse(peers.connected("pc", bonded = false, storedBits = 0))
        assertFalse(peers.hidSubscription("pc", Report.Keyboard, true, authorized = false))
        assertFalse(peers.hidSubscription("pc", Report.Keyboard, false, authorized = true))
        // Android has now permitted the encrypted HID CCCD during pairing.
        assertTrue(peers.hidSubscription("pc", Report.Keyboard, true, authorized = true))
        assertTrue(link.isCurrent("pc"))
        assertTrue(link.enabled(Report.Keyboard))
        assertFalse(link.nativeReady)
        link.subscribe("pc", Report.Vendor, true)
        link.receive("pc", true, "rpc")
        assertTrue(link.nativeReady)
        assertFalse(peers.disconnected("earbud"))
        assertTrue(link.isCurrent("pc") && link.nativeReady)
    }

    @Test fun actualHostFirstForeignConnectDisconnectAndContendingHidDoNotResetHost() {
        val link = NativeControlLink()
        val peers = NativeHostAdmission(link)
        assertTrue(peers.connected("pc", bonded = true, storedBits = 3))
        link.receive("pc", true, "reply")
        assertFalse(peers.connected("earbud", bonded = true, storedBits = 0))
        assertFalse(peers.connected("other-pc", bonded = true, storedBits = 3))
        assertFalse(peers.hidSubscription("other-pc", Report.Vendor, true, authorized = true))
        assertFalse(peers.recognizedRpc("other-pc", true, true))
        assertFalse(peers.disconnected("earbud"))
        assertTrue(link.isCurrent("pc") && link.nativeReady)
        assertTrue(peers.disconnected("pc"))
        assertFalse(link.hasHost)
        // No invisible takeover just because another peer was physically attached;
        // it needs a fresh encrypted HID interaction.
        assertTrue(peers.hidSubscription("other-pc", Report.Vendor, true, authorized = true))
        assertTrue(link.isCurrent("other-pc"))
        assertFalse(link.nativeReady)
    }

    @Test fun reconnectRestoresOnlyBondedHidNotRpcAndStaleEventsCannotClaim() {
        val link = NativeControlLink()
        val peers = NativeHostAdmission(link)
        assertTrue(peers.connected("pc", bonded = true, storedBits = 7))
        link.receive("pc", true, "response")
        assertTrue(link.nativeReady)
        assertTrue(peers.disconnected("pc"))
        assertFalse(peers.recognizedRpc("pc", true, true))
        assertFalse(peers.hidSubscription("pc", Report.Keyboard, true, true))
        assertTrue(peers.connected("pc", bonded = true, storedBits = 7))
        assertFalse(link.nativeReady)
        assertTrue(link.enabled(Report.Keyboard))
        assertTrue(link.enabled(Report.Vendor))
        assertFalse(peers.connected("pc", bonded = true, storedBits = 7))
        peers.reset()
        assertFalse(link.hasHost)
        assertFalse(peers.connected("pc", bonded = false, storedBits = 7))
        assertFalse(link.hasHost)
    }

    @Test fun recognizedEncryptedRpcBeforeSubscriptionClaimsButDeferReplyUntilVendorEnabled() {
        val link = NativeControlLink()
        val peers = NativeHostAdmission(link)
        peers.connected("pc", bonded = false, storedBits = 0)
        peers.connected("foreign", bonded = true, storedBits = 0)
        assertFalse(peers.recognizedRpc("foreign", false, true))
        assertFalse(peers.recognizedRpc("pc", true, false))
        val frame = CodexProtocol.frame("""{"method":"sys.version","id":1}""").single()
        assertTrue(peers.candidate("pc")!!.decoder.consume(frame) is DecodeResult.Complete)
        assertTrue(peers.recognizedRpc("pc", true, true))
        assertEquals(emptyList<String>(), link.receive("pc", true, "actual-response"))
        assertFalse(link.nativeReady)
        assertEquals(listOf("actual-response"), link.subscribe("pc", Report.Vendor, true))
        assertTrue(link.nativeReady)
    }

    @Test fun partialRpcAndPreparedAttWriteSurviveHidAdmissionOnSamePeer() {
        val link = NativeControlLink()
        val peers = NativeHostAdmission(link)
        peers.connected("pc", bonded = false, storedBits = 0)
        val before = peers.outputPeer("pc", authorized = true)!!
        val longRpc = "{\"method\":\"sys.version\",\"id\":1,\"padding\":\"" + "x".repeat(100) + "\"}"
        val fragments = CodexProtocol.frame(longRpc)
        assertTrue(fragments.size > 1)
        assertEquals(DecodeResult.Incomplete, before.decoder.consume(fragments.first()))
        val preparedFrame = CodexProtocol.frame("""{"method":"device.status","id":2}""").single()
        val split = preparedFrame.size / 2
        before.prepared.write(preparedFrame.copyOfRange(0, split))
        assertTrue(peers.hidSubscription("pc", Report.Vendor, true, authorized = true))
        val after = peers.outputPeer("pc", authorized = true)!!
        assertSame(before, after)
        var result: DecodeResult = DecodeResult.Incomplete
        for (fragment in fragments.drop(1)) result = after.decoder.consume(fragment)
        assertTrue(result is DecodeResult.Complete)
        after.prepared.write(preparedFrame.copyOfRange(split, preparedFrame.size))
        val execute = after.prepared.toByteArray()
        after.prepared.reset()
        assertArrayEquals(preparedFrame, execute)
        assertTrue(after.decoder.consume(execute) is DecodeResult.Complete)
        assertTrue(peers.disconnected("pc"))
        assertNull(peers.outputPeer("pc", authorized = true))
    }

    @Test fun candidateBuffersAreIsolatedAndRevocationClearsPriorProof() {
        val link = NativeControlLink()
        val peers = NativeHostAdmission(link)
        peers.connected("headset", bonded = true, storedBits = Report.Battery.bit)
        peers.connected("pc", bonded = false, storedBits = 0)
        peers.candidate("headset")!!.prepared.write(byteArrayOf(1,2))
        assertEquals(0, peers.candidate("pc")!!.prepared.size())
        peers.revoke("headset")
        assertEquals(0, peers.candidate("headset")!!.prepared.size())
        assertFalse(peers.candidate("headset")!!.subscribed(Report.Battery))
        assertFalse(peers.disconnected("headset"))
        assertTrue(peers.hidSubscription("pc", Report.Vendor, true, true))
    }

    @Test fun ledStateCacheIsOnlyCurrentObservedPeerAndNeverAdmission() {
        val link=NativeControlLink()
        val peers=NativeHostAdmission(link)
        assertFalse(peers.connected("pc",true,0))
        requireNotNull(peers.candidate("pc")).keyboardLeds=1
        assertFalse(link.hasHost)
        assertTrue(peers.hidSubscription("pc",Report.Keyboard,true,true))
        assertEquals(1,peers.candidate("pc")?.keyboardLeds)
        peers.disconnected("pc")
        assertFalse(peers.connected("pc",true,0))
        assertNull(peers.candidate("pc")?.keyboardLeds)
    }
}
