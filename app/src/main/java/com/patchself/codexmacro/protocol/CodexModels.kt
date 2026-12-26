package com.patchself.codexmacro.protocol

data class ThreadLight(
    val color: Long = 0,
    val brightness: Float = 0f,
    val effect: Int = 0,
    val speed: Float = 0f,
    val syncKeysLighting: Boolean = false,
    val syncAmbientLighting: Boolean = false,
)

data class LightingSide(
    val color: Long = 0,
    val brightness: Float = 0f,
    val effect: Int = 0,
    val speed: Float = 0f,
    val magic: Float = 0f,
)

data class DeviceStatus(
    val battery: Int,
    val isCharging: Boolean,
)

enum class ControllerPhase {
    STOPPED,
    STARTING,
    ADVERTISING,
    CONNECTED,
    ERROR,
    UNSUPPORTED,
}

/** Observed link capabilities, separate from the legacy vendor transport phase. */
data class ControllerReadiness(
    val bluetoothLinked: Boolean = false,
    val nativeControlReady: Boolean = false,
    val keyboardReady: Boolean = false,
    val receiverLinked: Boolean = false,
    val composerClearAvailable: Boolean = false,
) {
    fun layerReady(activeLayer: Int): Boolean = if (activeLayer == 0) nativeControlReady else keyboardReady

    companion object {
        fun fromLink(
            controllerStarted: Boolean,
            bluetoothLinked: Boolean,
            vendorSubscribed: Boolean,
            codexHandshake: Boolean,
            keyboardSubscribed: Boolean,
            receiverHandshake: Boolean,
        ): ControllerReadiness {
            val controlsEnabled = controllerStarted && bluetoothLinked
            return ControllerReadiness(
                bluetoothLinked = bluetoothLinked,
                nativeControlReady = controlsEnabled && vendorSubscribed && codexHandshake,
                keyboardReady = controlsEnabled && keyboardSubscribed,
                receiverLinked = bluetoothLinked && receiverHandshake,
            )
        }
    }
}

/** Observation stages, not a guarantee Windows has delivered actual key input. */
enum class ControllerConnectionStage {
    Offline, RegisteringServices, Advertising, Pairing, AwaitingHid,
    KeyboardReady, AwaitingCodex, ControlsReady, Failed;

    companion object {
        fun admitted(keyboardSubscribed: Boolean, vendorSubscribed: Boolean, nativeReady: Boolean): ControllerConnectionStage =
            when {
                nativeReady -> ControlsReady
                vendorSubscribed -> AwaitingCodex
                keyboardSubscribed -> KeyboardReady
                else -> AwaitingHid
            }
    }
}

enum class ComposerClearStatus { Idle, Waiting, Cleared, Empty, Blocked, Unconfirmed }

data class ControllerState(
    val phase: ControllerPhase = ControllerPhase.STOPPED,
    val hostName: String? = null,
    val battery: Int = 100,
    val isCharging: Boolean = false,
    val threads: List<ThreadLight> = List(6) { ThreadLight() },
    val ambient: LightingSide = LightingSide(),
    val keys: LightingSide = LightingSide(),
    val message: String? = null,
    val readiness: ControllerReadiness = ControllerReadiness(),
    /** True only during the bounded recovery of an unconfirmed advertising error 3. */
    val advertisingRecovering: Boolean = false,
    val composerClearStatus: ComposerClearStatus = ComposerClearStatus.Idle,
    /** Explicit for real service observations; null supports synthetic/older UI fixtures. */
    val connectionStage: ControllerConnectionStage? = null,
) {
    val isConnected: Boolean
        get() = phase == ControllerPhase.CONNECTED

    val isRunning: Boolean
        get() = phase != ControllerPhase.STOPPED &&
            phase != ControllerPhase.ERROR &&
            phase != ControllerPhase.UNSUPPORTED
}
