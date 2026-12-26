package com.patchself.codexmacro.bluetooth

/** One-time migration for versions which changed the device-wide Bluetooth name. */
internal object LegacyBluetoothNameRecovery {
    private const val legacyAlias = "Codex Micro"
    sealed interface Decision {
        data object NoRecord : Decision
        data object KeepRecord : Decision
        data object ClearRecord : Decision
        data class Restore(val name: String) : Decision
    }

    fun decide(active: Boolean, original: String?, current: String?): Decision {
        if (!active) return Decision.NoRecord
        // Old code used a synthetic "Android" fallback for an unreadable name.
        // A missing/unreadable source or name is not authority for a rename.
        if (original.isNullOrBlank() || original == legacyAlias || original == "Android" || current.isNullOrBlank()) {
            return Decision.KeepRecord
        }
        // The original has been restored, or the owner chose a different name.
        // In both cases never overwrite the observed non-alias name.
        if (current != legacyAlias) return Decision.ClearRecord
        return Decision.Restore(original)
    }
}
