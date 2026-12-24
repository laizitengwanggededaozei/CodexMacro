package com.patchself.codexmacro.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class MicPairingTest {
    private val fp = "a".repeat(64)
    private val token = "b".repeat(64)

    @Test fun matchingVerificationNumber() {
        assertEquals("FA0DAFBF", ReceiverDiscovery.matchCode(fp, token))
    }

    @Test fun validPairing() {
        val p = MicPairing.parse("CM2|192.168.1.10|$fp|$token")
        assertEquals("192.168.1.10", p.host)
        assertEquals(fp, p.fingerprint)
        assertEquals(token, p.token)
    }

    @Test fun rejectsBadVersionAndLength() {
        assertThrows(IllegalArgumentException::class.java) { MicPairing.parse("CM1|pc|$fp|$token") }
        assertThrows(IllegalArgumentException::class.java) { MicPairing.parse("CM2|pc|$fp|bad") }
    }

    @Test fun rejectsInjectedHost() {
        assertThrows(IllegalArgumentException::class.java) { MicPairing.parse("CM2|pc:1234|$fp|$token") }
        assertThrows(IllegalArgumentException::class.java) { MicPairing.parse("CM2|https://pc|$fp|$token") }
    }
}
