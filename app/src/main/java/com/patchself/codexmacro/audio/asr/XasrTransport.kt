package com.patchself.codexmacro.audio.asr

import com.patchself.codexmacro.bluetooth.XasrTextLink
import kotlinx.coroutines.flow.StateFlow

/** Methods execute on the existing Bluetooth service's main handler. */
internal interface XasrTransport {
    /** Native receiver transports retain the real receiver epoch; HID experiment uses GATT state. */
    val requiresReceiverLink: Boolean get() = true
    val available: StateFlow<Boolean>
    val state: StateFlow<XasrTextLink.State>
    fun begin(): Boolean
    fun offer(text: String, final: Boolean): Boolean
    fun cancel()
    /** Disconnected/competing actions never delete a potentially changed owned span. */
    fun abort()
}
