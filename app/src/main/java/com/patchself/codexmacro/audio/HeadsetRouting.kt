package com.patchself.codexmacro.audio

internal enum class HeadsetProfile { SCO, LE }

internal data class HeadsetEndpoint(val id: Int, val profile: HeadsetProfile, val address: String)

internal class HeadsetRouteException(message: String) : IllegalStateException(message)
internal class HeadsetRouteStopped : IllegalStateException("Microphone press ended")

/** Small routing boundary: decisions and cleanup can be tested without a Bluetooth adapter. */
internal interface HeadsetRoutingBackend {
    fun outputs(): List<HeadsetEndpoint>
    fun inputs(): List<HeadsetEndpoint>
    fun currentOutputId(): Int?
    fun request(output: HeadsetEndpoint): Boolean
    fun ready(output: HeadsetEndpoint): Boolean
    fun release()
}

internal class HeadsetRouteLease(
    val input: HeadsetEndpoint,
    private val backend: HeadsetRoutingBackend,
) : AutoCloseable {
    private var released = false
    override fun close() {
        if (!released) {
            released = true
            backend.release()
        }
    }
}

internal fun matchingHeadsetInput(output: HeadsetEndpoint, inputs: List<HeadsetEndpoint>): HeadsetEndpoint? {
    val candidates = inputs.filter { it.profile == output.profile }
    // Prefer an address match; do not guess among several inputs or choose a different known address.
    if (output.address.isNotEmpty()) {
        val matches = candidates.filter { it.address == output.address }
        if (matches.size == 1) return matches.single()
        if (matches.isNotEmpty()) return null
    }
    return candidates.singleOrNull()?.takeIf { output.address.isEmpty() || it.address.isEmpty() }
}

internal fun openHeadsetRoute(
    backend: HeadsetRoutingBackend,
    active: () -> Boolean,
    clock: () -> Long = { System.nanoTime() / 1_000_000 },
    pause: (Long) -> Unit = Thread::sleep,
    timeoutMs: Long = 3000,
): HeadsetRouteLease? {
    if (!active()) throw HeadsetRouteStopped()
    val outputs = backend.outputs()
    if (outputs.isEmpty()) {
        if (backend.inputs().isNotEmpty()) throw HeadsetRouteException("Headset communication route unavailable")
        // No communication-capable headset: preserve the original handset path.
        return null
    }
    val selected = outputs.singleOrNull()
        ?: outputs.singleOrNull { it.id == backend.currentOutputId() }
        ?: throw HeadsetRouteException("Several headset routes are available; select one in Android")
    var handedOff = false
    try {
        if (!backend.request(selected)) throw HeadsetRouteException("Headset communication route rejected")
        val deadline = clock() + timeoutMs
        do {
            if (!active()) throw HeadsetRouteStopped()
            if (backend.ready(selected)) {
                val input = matchingHeadsetInput(selected, backend.inputs())
                if (input != null) {
                    handedOff = true
                    return HeadsetRouteLease(input, backend)
                }
            }
            if (clock() >= deadline) break
            pause(50)
        } while (true)
        throw HeadsetRouteException("Headset communication input did not become ready")
    } finally {
        if (!handedOff) backend.release()
    }
}

internal fun isExpectedHeadsetInput(expected: HeadsetEndpoint, observed: HeadsetEndpoint?): Boolean =
    observed?.let { it.id == expected.id && it.profile == expected.profile &&
        (expected.address.isEmpty() || it.address.isEmpty() || it.address == expected.address) } == true

internal fun awaitHeadsetInput(
    expected: HeadsetEndpoint,
    observed: () -> HeadsetEndpoint?,
    active: () -> Boolean,
    clock: () -> Long = { System.nanoTime() / 1_000_000 },
    pause: (Long) -> Unit = Thread::sleep,
    timeoutMs: Long = 1500,
) {
    val deadline = clock() + timeoutMs
    do {
        if (!active()) throw HeadsetRouteStopped()
        if (isExpectedHeadsetInput(expected, observed())) return
        if (clock() >= deadline) break
        pause(50)
    } while (true)
    throw HeadsetRouteException("Recorder did not route to the selected headset input")
}
