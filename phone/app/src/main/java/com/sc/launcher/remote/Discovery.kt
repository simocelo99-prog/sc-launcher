package com.sc.launcher.remote

import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.SocketTimeoutException

/**
 * Listens for the TV's UDP discovery broadcast on port 4568:
 *   {"type":"sc-launcher","name":"SC Launcher","port":4567}
 *
 * The TV broadcasts periodically; the phone only listens (it sends nothing).
 * Runs on its own thread — call [stop] from the activity's onDestroy.
 * If the TV's IP changes, the next broadcast arrives from the new address
 * and is reported as a new device, so reconnect simply re-scans.
 */
object Discovery {

    const val DISCOVERY_PORT = 4568
    private const val BUFFER_SIZE = 2048
    private const val SOCKET_TIMEOUT_MS = 1500

    @Volatile
    private var running = false
    private var thread: Thread? = null

    fun interface Listener {
        fun onTvFound(device: TvDevice)
    }

    fun isRunning(): Boolean = running

    fun start(listener: Listener) {
        if (running) return
        running = true
        thread = Thread({
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket(DISCOVERY_PORT)
                socket.soTimeout = SOCKET_TIMEOUT_MS
                val buffer = ByteArray(BUFFER_SIZE)
                while (running) {
                    try {
                        val packet = DatagramPacket(buffer, buffer.size)
                        socket.receive(packet)
                        val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        parseBroadcast(text, packet.address.hostAddress)?.let { device ->
                            listener.onTvFound(device)
                        }
                    } catch (e: SocketTimeoutException) {
                        // Normal: no broadcast in this window, keep listening.
                    } catch (e: Exception) {
                        if (running) {
                            // Brief pause so a broken socket does not spin the CPU.
                            Thread.sleep(500)
                        }
                    }
                }
            } catch (e: Exception) {
                // Port already in use or no network — discovery is best-effort;
                // manual IP entry remains available.
            } finally {
                running = false
                try {
                    socket?.close()
                } catch (ignored: Exception) {
                }
            }
        }, "sc-discovery").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        thread?.interrupt()
        thread = null
    }

    /** Parses one broadcast packet; returns null for anything that is not ours. */
    fun parseBroadcast(text: String, senderHost: String?): TvDevice? {
        if (senderHost.isNullOrBlank()) return null
        return try {
            val obj = JSONObject(text.trim())
            if (obj.optString("type") != "sc-launcher") return null
            val name = obj.optString("name", "SC Launcher")
            val port = obj.optInt("port", 4567)
            TvDevice(host = senderHost, name = name, port = port)
        } catch (e: Exception) {
            null
        }
    }
}
