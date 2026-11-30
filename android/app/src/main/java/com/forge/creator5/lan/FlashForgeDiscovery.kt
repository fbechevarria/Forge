package com.forge.creator5.lan

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException

/**
 * Discovers FlashForge Creator 5 printers on the local LAN via UDP port 48899 / 19000.
 * Verified live against Creator 5 firmware 2.0.0: responds on UDP :48899 with model name
 * and serial number (SN...).
 */
object FlashForgeDiscovery {

    private val SERIAL_REGEX = Regex("""SN[A-Za-z0-9_-]{6,}""")

    suspend fun discover(timeoutMs: Long = 2500L): List<DiscoveredPrinter> =
        withContext(Dispatchers.IO) {
            val found = linkedMapOf<String, DiscoveredPrinter>()
            val socket = DatagramSocket().apply {
                broadcast = true
                reuseAddress = true
                soTimeout = 400
            }

            try {
                val probes = listOf(
                    Triple("255.255.255.255", 48899, "www.usr.cn".toByteArray(Charsets.US_ASCII)),
                    Triple("255.255.255.255", 19000, "c0a800014650".toByteArray(Charsets.US_ASCII)),
                    Triple("225.0.0.9", 19000, "c0a800014650".toByteArray(Charsets.US_ASCII))
                )

                for ((host, port, payload) in probes) {
                    runCatching {
                        val packet = DatagramPacket(payload, payload.size, InetAddress.getByName(host), port)
                        socket.send(packet)
                    }
                }

                val deadline = System.currentTimeMillis() + timeoutMs
                val buffer = ByteArray(4096)
                while (System.currentTimeMillis() < deadline) {
                    try {
                        val recv = DatagramPacket(buffer, buffer.size)
                        socket.receive(recv)
                        val ip = recv.address.hostAddress ?: continue
                        val parsed = parseDiscoveryPayload(ip, recv.data, recv.length)
                        found[ip] = parsed
                    } catch (_: SocketTimeoutException) {
                        // Keep listening until deadline
                    }
                }
            } finally {
                socket.close()
            }

            found.values.toList()
        }

    internal fun parseDiscoveryPayload(ip: String, data: ByteArray, length: Int): DiscoveredPrinter {
        val raw = String(data, 0, length, Charsets.UTF_8)
        // Creator 5 pads the model name with NUL bytes at offset 0 (e.g., "Creator 5\u0000\u0000...")
        val name = raw.substringBefore('\u0000').trim().ifEmpty { "FlashForge Printer" }
        val serial = SERIAL_REGEX.find(raw)?.value
        return DiscoveredPrinter(
            ip = ip,
            name = name,
            serialNumber = serial
        )
    }
}

