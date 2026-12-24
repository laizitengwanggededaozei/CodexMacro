package com.patchself.codexmacro.audio

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom

data class AudioReceiver(val name: String, val host: String, val fingerprint: String)

object ReceiverDiscovery {
    private const val port = 58329
    fun randomHex(): String = ByteArray(32).also { SecureRandom().nextBytes(it) }.toHex()
    fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 255) }
    fun matchCode(fingerprint: String, nonce: String): String =
        MessageDigest.getInstance("SHA-256").digest((fingerprint + nonce).toByteArray(Charsets.US_ASCII)).toHex().take(8).uppercase()

    fun scan(): List<AudioReceiver> {
        val nonce = randomHex()
        val request = "CM2 DISCOVER|$nonce".toByteArray(Charsets.US_ASCII)
        val found = linkedMapOf<String, AudioReceiver>()
        DatagramSocket().use { socket ->
            socket.broadcast = true
            socket.soTimeout = 250
            val targets = mutableSetOf(InetAddress.getByName("255.255.255.255"))
            runCatching {
                NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
                    .flatMap { it.interfaceAddresses }.mapNotNull { it.broadcast }.forEach { targets.add(it) }
            }
            val deadline = System.nanoTime() + 1_500_000_000L
            var nextSend = 0L
            while (System.nanoTime() < deadline) {
                if (System.nanoTime() >= nextSend) {
                    targets.forEach { addr -> runCatching { socket.send(DatagramPacket(request, request.size, addr, port)) } }
                    nextSend = System.nanoTime() + 500_000_000L
                }
                val packet = DatagramPacket(ByteArray(512), 512)
                try { socket.receive(packet) } catch (_: SocketTimeoutException) { continue }
                val parts = String(packet.data, 0, packet.length, Charsets.UTF_8).split('|')
                if (parts.size != 4 || parts[0] != "CM2 PC" || parts[1] != nonce ||
                    !parts[3].matches(Regex("[a-fA-F0-9]{64}"))) continue
                val host = packet.address.hostAddress ?: continue
                val fingerprint = parts[3].lowercase()
                found["$host:$fingerprint"] = AudioReceiver(parts[2].take(100), host, fingerprint)
            }
        }
        return found.values.toList()
    }
}
