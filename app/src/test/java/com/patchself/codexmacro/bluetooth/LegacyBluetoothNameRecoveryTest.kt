package com.patchself.codexmacro.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Test
import com.patchself.codexmacro.bluetooth.LegacyBluetoothNameRecovery.Decision

class LegacyBluetoothNameRecoveryTest {
    @Test fun freshInstallNeverRenamesIncludingOwnerChosenAlias() {
        for (current in listOf(null, "vivo X100s", "Redmi K70 Ultra", "Codex Micro")) {
            assertEquals(Decision.NoRecord, LegacyBluetoothNameRecovery.decide(false, null, current))
        }
    }
    @Test fun restoreOnlyVerifiedLegacyAliasWithCredibleRecord() {
        assertEquals(Decision.Restore("vivo X100s"), LegacyBluetoothNameRecovery.decide(true, "vivo X100s", "Codex Micro"))
        for (original in listOf(null, "", "Codex Micro", "Android")) {
            assertEquals(Decision.KeepRecord, LegacyBluetoothNameRecovery.decide(true, original, "Codex Micro"))
        }
    }
    @Test fun failedOrUnconfirmedNameWriteRetainsRecoveryAuthority() {
        for (current in listOf(null, "", "Codex Micro")) {
            val decision = LegacyBluetoothNameRecovery.decide(true, "vivo X100s", current)
            assertEquals(if (current == "Codex Micro") Decision.Restore("vivo X100s") else Decision.KeepRecord, decision)
        }
    }
    @Test fun successfulRestoreOrIndependentUserRenameClearsWithoutOverwrite() {
        for (current in listOf("vivo X100s", "My phone")) {
            assertEquals(Decision.ClearRecord, LegacyBluetoothNameRecovery.decide(true, "vivo X100s", current))
        }
    }
}
