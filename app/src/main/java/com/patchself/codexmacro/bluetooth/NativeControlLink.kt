package com.patchself.codexmacro.bluetooth

import java.util.ArrayDeque

/** Native HID subscription and RPC state. All transitions are owned by the service's main handler. */
internal class NativeControlLink {
    enum class Report(val bit: Int) { Keyboard(1), Vendor(2), Battery(4), Unicode(8) }

    private var host: String? = null
    private var subscriptions = 0
    private val deferredReplies = ArrayDeque<String>()
    var rpcSeen = false
        private set

    val hasHost: Boolean get() = host != null
    fun isCurrent(address: String) = host == address
    fun enabled(report: Report) = subscriptions and report.bit != 0
    val subscriptionBits: Int get() = subscriptions
    val nativeReady: Boolean get() = enabled(Report.Vendor) && rpcSeen

    fun connect(address: String, restoredBits: Int): Boolean {
        if (host != null) return false
        host = address
        subscriptions = restoredBits and 15
        rpcSeen = false
        deferredReplies.clear()
        return true
    }

    fun disconnect(address: String): Boolean {
        if (!isCurrent(address)) return false
        reset()
        return true
    }

    fun reset() {
        host = null
        subscriptions = 0
        rpcSeen = false
        deferredReplies.clear()
    }

    /** null is a stale/foreign write; an empty list is a valid write with nothing to send. */
    fun subscribe(address: String, report: Report, enabled: Boolean): List<String>? {
        if (!isCurrent(address)) return null
        subscriptions = if (enabled) subscriptions or report.bit else subscriptions and report.bit.inv()
        if (report != Report.Vendor) return emptyList()
        if (!enabled) {
            rpcSeen = false
            deferredReplies.clear()
            return emptyList()
        }
        return buildList {
            while (deferredReplies.isNotEmpty()) add(deferredReplies.removeFirst())
        }
    }

    /**
     * A real request may arrive before the host writes the vendor CCCD.
     * Preserve the actual response (never manufacture one) until that report is subscribed.
     * A full queue is rejected, not treated as successful readiness.
     */
    fun receive(address: String, supportedMethod: Boolean, reply: String): List<String>? {
        if (!isCurrent(address)) return null
        if (!enabled(Report.Vendor)) {
            if (deferredReplies.size >= 16) return null
            deferredReplies.addLast(reply)
            if (supportedMethod) rpcSeen = true
            return emptyList()
        }
        if (supportedMethod) rpcSeen = true
        return listOf(reply)
    }
}
