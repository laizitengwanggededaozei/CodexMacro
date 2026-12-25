package com.patchself.codexmacro.bluetooth

import com.patchself.codexmacro.protocol.CodexProtocol

/** One deliberate focus-then-Tab gesture. Only notification completion advances it. */
internal class PredictionSequence {
    enum class Step(val binding: CustomKeyBinding?, val pressed: Boolean) {
        FocusDown(CustomKeyBinding(key = KeyboardKey.L, modifiers = KeyboardModifier.Option.mask), true),
        FocusUp(null, false),
        TabDown(CustomKeyBinding(key = KeyboardKey.Tab), true),
        TabUp(null, false),
        RecoveryRelease(null, false);

        fun report(): ByteArray = binding?.inputReport(pressed) ?: CodexProtocol.keyboardReport(0, 0)
    }

    var cancelled = false
        private set

    fun cancel() { cancelled = true }

    /** Presses require an eligible session; releases must neutralize any possible held key. */
    fun maySend(step: Step, eligible: Boolean): Boolean = !step.pressed || (!cancelled && eligible)

    /** A failed press or release may have left a key down; send only a neutral recovery report. */
    fun completed(step: Step, success: Boolean, eligible: Boolean, enqueueRejected: Boolean = false): Step? {
        if (step == Step.RecoveryRelease) return null
        if (!success) {
            cancel()
            // A rejected start never reached the host; no pressed key to release.
            return if (step.pressed && enqueueRejected) null else Step.RecoveryRelease
        }
        if (cancelled || !eligible) return if (step.pressed) Step.RecoveryRelease else null
        return when (step) {
            Step.FocusDown -> Step.FocusUp
            Step.FocusUp -> Step.TabDown
            Step.TabDown -> Step.TabUp
            Step.TabUp, Step.RecoveryRelease -> null
        }
    }
}

/** Once a potentially held key cannot be released, no report may pump until link reset. */
internal class PredictionReleaseBarrier {
    var canNotify = true
        private set

    fun requireDisconnect() { canNotify = false }
    fun reset() { canNotify = true }
}
