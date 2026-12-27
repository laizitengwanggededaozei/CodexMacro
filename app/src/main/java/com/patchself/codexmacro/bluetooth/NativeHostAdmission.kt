package com.patchself.codexmacro.bluetooth

import com.patchself.codexmacro.protocol.CodexFrameDecoder
import java.io.ByteArrayOutputStream

/**
 * A GATT callback is only an observed link, never a controller identity.
 * Admission requires cached bonded HID subscriptions or current encrypted HID
 * interaction on our own characteristics. Battery and unrelated links prove nothing.
 */
internal class NativeHostAdmission(private val link: NativeControlLink) {
    class Peer(var bits: Int) {
        val decoder = CodexFrameDecoder()
        val prepared = ByteArrayOutputStream()
        // Encrypted LED output can precede HID subscription; ephemeral per peer only.
        var keyboardLeds: Int? = null
        fun subscribed(report: NativeControlLink.Report) = bits and report.bit != 0
        fun subscription(report: NativeControlLink.Report, enabled: Boolean) {
            bits = if (enabled) bits or report.bit else bits and report.bit.inv()
        }
    }
    private val peers = mutableMapOf<String, Peer>()
    private val hidBits = NativeControlLink.Report.Keyboard.bit or NativeControlLink.Report.Vendor.bit or NativeControlLink.Report.Unicode.bit

    /** Only subscriptions actually persisted from a bonded previous HID peer qualify. */
    fun connected(address: String, bonded: Boolean, storedBits: Int): Boolean {
        if (peers.containsKey(address)) return false
        val bits = if (bonded) storedBits and 15 else 0
        peers[address] = Peer(bits)
        return bonded && bits and hidBits != 0 && claim(address)
    }

    fun observed(address: String): Boolean = peers.containsKey(address)
    val hasObserved: Boolean get() = peers.isNotEmpty()

    fun candidate(address: String): Peer? = if (!link.hasHost || link.isCurrent(address)) peers[address] else null

    /** Same per-peer decoder and prepared buffer before and after admission. */
    fun outputPeer(address: String, authorized: Boolean): Peer? =
        if (link.isCurrent(address) || authorized) candidate(address) else null

    /** The caller has already passed Android's encrypted permissions for this HID CCCD. */
    fun hidSubscription(address: String, report: NativeControlLink.Report, enabled: Boolean, authorized: Boolean): Boolean {
        val peer = candidate(address) ?: return false
        if (report == NativeControlLink.Report.Battery || !enabled || !authorized) return false
        if (link.isCurrent(address)) return true
        peer.subscription(report, true)
        return claim(address)
    }

    /** The caller decoded a supported request on our encrypted HID output report. */
    fun recognizedRpc(address: String, recognized: Boolean, authorized: Boolean): Boolean =
        recognized && authorized && (link.isCurrent(address) || claim(address))

    private fun claim(address: String): Boolean {
        val peer = candidate(address) ?: return false
        return link.connect(address, peer.bits)
    }

    fun disconnected(address: String): Boolean {
        peers.remove(address)
        return link.disconnect(address)
    }

    fun revoke(address: String) {
        peers[address]?.apply { bits = 0; keyboardLeds = null; decoder.reset(); prepared.reset() }
    }

    fun reset() {
        peers.clear()
        link.reset()
    }
}
