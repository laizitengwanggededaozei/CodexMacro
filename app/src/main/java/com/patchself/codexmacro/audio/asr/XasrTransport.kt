package com.patchself.codexmacro.audio.asr

import com.patchself.codexmacro.bluetooth.XasrTextLink
import kotlinx.coroutines.flow.StateFlow

/** Methods execute on the existing Bluetooth service's main handler. */
internal interface XasrTransport {
    /** Historical receiver transports retain their real receiver epoch; direct HID uses bonded GATT state. */
    val requiresReceiverLink: Boolean get() = true
    /** Accept a monotonic FULL stable prefix; never arbitrary partial text. */
    val supportsStablePrefix: Boolean get() = false
    val beginFailureStatus: String get() = "asr_pair"
    /** A bounded terminal wait; completed transport returns immediately. */
    val finalizationTimeoutMs: Long get() = 10_000L
    val available: StateFlow<Boolean>
    val state: StateFlow<XasrTextLink.State>
    fun begin(): Boolean
    fun offer(text: String, final: Boolean): Boolean
    fun cancel()
    /** Disconnected/competing actions never delete a potentially changed owned span. */
    fun abort()
}
