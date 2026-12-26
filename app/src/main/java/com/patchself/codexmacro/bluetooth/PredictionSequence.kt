package com.patchself.codexmacro.bluetooth

import com.patchself.codexmacro.protocol.CodexProtocol

/**
 * One deliberate auxiliary keyboard gesture (focus-then-Tab or Windows shortcuts).
 * After Alt+L is released, allow a
 * short settling interval for the desktop UI to process focus. Transport
 * completion is not a focus or suggestion acknowledgement.
 */
internal class PredictionSequence(val kind: Kind = Kind.Prediction, private val now: () -> Long) {
    enum class Kind { Prediction, Dot, Skydive, Clear }
    val firstStep get() = when (kind) {
        Kind.Prediction -> Step.FocusDown
        Kind.Dot -> Step.DotDown
        Kind.Skydive -> Step.SkydiveDown
        Kind.Clear -> Step.SelectAllDown
    }
    private val started = now()
    private var focusReleasedAt: Long? = null
    private var tabCompleted = false
    private var dotCompleted = false
    private var skydiveCompleted = false
    private var clearStage = 0
    enum class Step(val binding: CustomKeyBinding?, val pressed: Boolean) {
        FocusDown(CustomKeyBinding(key = KeyboardKey.L, modifiers = KeyboardModifier.Option.mask), true),
        FocusUp(null, false),
        TabDown(CustomKeyBinding(key = KeyboardKey.Tab), true),
        TabUp(null, false),
        DotDown(windowsDotShortcut, true),
        DotUp(null, false),
        SkydiveDown(windowsSkydiveShortcut, true),
        SkydiveUp(null, false),
        SelectAllDown(CustomKeyBinding(key = KeyboardKey.A, modifiers = KeyboardModifier.Control.mask), true),
        SelectAllUp(null, false),
        BackspaceDown(CustomKeyBinding(key = KeyboardKey.Backspace), true),
        BackspaceUp(null, false),
        RecoveryRelease(null, false);

        fun report(): ByteArray = binding?.inputReport(pressed) ?: CodexProtocol.keyboardReport(0, 0)
    }

    var cancelled = false
        private set

    fun cancel() { cancelled = true }

    /** Presses require an eligible session; releases must neutralize any possible held key. */
    fun maySend(step: Step, eligible: Boolean): Boolean {
        if (!step.pressed) return true
        if (cancelled || !eligible) return false
        val elapsed = now() - started
        return when (step) {
            Step.FocusDown -> kind == Kind.Prediction && elapsed in 0..maxRequestAgeMs
            Step.DotDown -> kind == Kind.Dot && !dotCompleted && elapsed in 0..maxRequestAgeMs
            Step.SkydiveDown -> kind == Kind.Skydive && !skydiveCompleted && elapsed in 0..maxRequestAgeMs
            Step.SelectAllDown -> kind == Kind.Clear && clearStage == 0 && elapsed in 0..maxRequestAgeMs
            Step.BackspaceDown -> kind == Kind.Clear && clearStage == 2 && elapsed in 0..maxRequestAgeMs
            Step.TabDown -> kind == Kind.Prediction && !tabCompleted && elapsed in 0..maxRequestAgeMs &&
                focusReleasedAt?.let { now() - it in focusSettleMs..maxFocusAgeMs } == true
            else -> false
        }
    }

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
            Step.FocusUp -> {
                if (focusReleasedAt != null) return null
                focusReleasedAt = now()
                Step.TabDown
            }
            Step.TabDown -> {
                tabCompleted = true
                Step.TabUp
            }
            Step.DotDown -> {
                dotCompleted = true
                Step.DotUp
            }
            Step.SkydiveDown -> {
                skydiveCompleted = true
                Step.SkydiveUp
            }
            Step.SelectAllDown -> { if (kind != Kind.Clear || clearStage != 0) return null; clearStage = 1; Step.SelectAllUp }
            Step.SelectAllUp -> { if (kind != Kind.Clear || clearStage != 1) return null; clearStage = 2; Step.BackspaceDown }
            Step.BackspaceDown -> { if (kind != Kind.Clear || clearStage != 2) return null; clearStage = 3; Step.BackspaceUp }
            Step.TabUp, Step.DotUp, Step.SkydiveUp, Step.BackspaceUp, Step.RecoveryRelease -> null
        }
    }

    companion object {
        // A diagnostic candidate based on the observed Alt+L then Tab interaction.
        // Do not send a delayed key if queued commands or sleep make it stale.
        const val focusSettleMs = 200L
        private const val maxFocusAgeMs = 500L
        private const val maxRequestAgeMs = 1_000L
    }
}

/** Once a potentially held key cannot be released, no report may pump until link reset. */
internal class PredictionReleaseBarrier {
    var canNotify = true
        private set

    fun requireDisconnect() { canNotify = false }
    fun reset() { canNotify = true }
}
