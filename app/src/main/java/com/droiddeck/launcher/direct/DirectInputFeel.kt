package com.droiddeck.launcher.direct

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * The input buffer of Lanner Direct (experiment input-buffer, off by default; docs/direct/input-3.md). The rules live in
 * our managed assembly [ASSEMBLY] (tools/direct/mono-init/inputfeel; GPLv3, no game code), which the kit carries and the
 * .NET runtime runs as a startup hook only when this switch is on: off, the assembly is not even loaded. It holds a press
 * the game would have dropped because it came in the frame of the one before, and hands it over in order; it reads the
 * game's state and never writes it. The host's part is the switch, the hook's name and the buzz when a press is dropped.
 */
object DirectInputFeel {
    const val ASSEMBLY = "Lanner.Direct.InputFeel"
    const val ENV = "DROIDDECK_DIRECT_INPUT_BUFFER"
    const val ENV_PORT = "DROIDDECK_DIRECT_INPUT_BUFFER_PORT"
    const val BUZZ_GAP_MS = 250L

    /** The experiment decides unless `direct_env` says `DROIDDECK_DIRECT_INPUT_BUFFER=1` or `=0`; anything else is refused. */
    fun on(experiment: Boolean, env: Map<String, String>): Boolean = when (val raw = env[ENV]?.trim()?.lowercase()) {
        null, "" -> experiment
        "1", "on" -> true
        "0", "off" -> false
        else -> throw IllegalArgumentException("$ENV=$raw is not supported: use 1 or 0, or leave it unset to follow the input-buffer experiment")
    }

    /** Startup hooks to add after the pre-init; [DirectCompose.compose] names each only when the kit carries it. */
    fun hooks(on: Boolean): List<String> = if (on) listOf(ASSEMBLY) else emptyList()

    /** The assembly does nothing unless it reads 1 here, so a stale launch folder cannot switch it on. */
    fun environment(on: Boolean): Map<String, String> = mapOf(ENV to if (on) "1" else "0")

    class Drop(val presses: Int, val reason: String)

    /** "drop N reason", the one message the assembly sends. */
    fun parseDrop(text: String): Drop? {
        val parts = text.trim().split(' ', limit = 3)
        if (parts.size < 2 || parts[0] != "drop") return null
        val n = parts[1].toIntOrNull()?.takeIf { it > 0 } ?: return null
        return Drop(n, parts.getOrElse(2) { "" })
    }

    /** At most one buzz per [BUZZ_GAP_MS]: a burst that is given up drops several presses in a row. */
    class BuzzGate(private val gapMs: Long = BUZZ_GAP_MS) {
        private var last = Long.MIN_VALUE
        @Synchronized fun allow(nowMs: Long): Boolean {
            if (last != Long.MIN_VALUE && nowMs - last < gapMs) return false
            last = nowMs
            return true
        }
    }

    /** A loopback datagram socket of this process; the assembly is told its [port] and sends one datagram per drop. */
    class Listener(private val onDrop: (Drop) -> Unit) {
        private val socket = DatagramSocket(0, InetAddress.getLoopbackAddress())
        val port: Int get() = socket.localPort
        private val thread = Thread({
            val buffer = ByteArray(256)
            while (!socket.isClosed) {
                val packet = DatagramPacket(buffer, buffer.size)
                try { socket.receive(packet) } catch (_: Exception) { break }
                if (!packet.address.isLoopbackAddress) continue
                parseDrop(String(packet.data, 0, packet.length, Charsets.US_ASCII))?.let(onDrop)
            }
        }, "direct-input-feel").apply { isDaemon = true }

        fun start() = thread.start()
        fun close() = socket.close()
    }
}
