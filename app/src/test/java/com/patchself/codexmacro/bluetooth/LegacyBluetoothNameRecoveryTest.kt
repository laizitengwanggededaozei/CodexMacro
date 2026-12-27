package com.patchself.codexmacro.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Test
import com.patchself.codexmacro.bluetooth.LegacyBluetoothNameRecovery.Decision

class LegacyBluetoothNameRecoveryTest {
    @Test fun freshInstallNeverRenamesIncludingOwnerChosenAlias() {
        for (current in listOf(null, "Demo Phone", "Example Android", "Codex Micro")) {
            assertEquals(Decision.NoRecord, LegacyBluetoothNameRecovery.decide(false, null, current))
        }
    }
    @Test fun restoreOnlyVerifiedLegacyAliasWithCredibleRecord() {
        assertEquals(Decision.Restore("Demo Phone"), LegacyBluetoothNameRecovery.decide(true, "Demo Phone", "Codex Micro"))
        for (original in listOf(null, "", "Codex Micro", "Android")) {
            assertEquals(Decision.KeepRecord, LegacyBluetoothNameRecovery.decide(true, original, "Codex Micro"))
        }
    }
    @Test fun failedOrUnconfirmedNameWriteRetainsRecoveryAuthority() {
        for (current in listOf(null, "", "Codex Micro")) {
            val decision = LegacyBluetoothNameRecovery.decide(true, "Demo Phone", current)
            assertEquals(if (current == "Codex Micro") Decision.Restore("Demo Phone") else Decision.KeepRecord, decision)
        }
    }
    @Test fun successfulRestoreOrIndependentUserRenameClearsWithoutOverwrite() {
        for (current in listOf("Demo Phone", "My phone")) {
            assertEquals(Decision.ClearRecord, LegacyBluetoothNameRecovery.decide(true, "Demo Phone", current))
        }
    }
}
