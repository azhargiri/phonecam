package dev.webcam

import android.util.Log
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/** Serves the latest JPEG frame as an MJPEG stream. Slow clients skip frames. */
class MjpegServer(private val port: Int = 8080) {
    private val lock = Object()
    private var frame: ByteArray? = null
    private var sequence = 0L
    @Volatile private var running = false
    private var socket: ServerSocket? = null

    fun start() {
        running = true
        thread(name = "mjpeg-accept") {
            try {
                // Loopback only: reachable through `adb forward`, not from the network.
                val server = ServerSocket(port, 4, InetAddress.getByName("127.0.0.1"))
                socket = server
                while (running) {
                    val client = server.accept()
                    thread(name = "mjpeg-client") { serve(client) }
                }
            } catch (e: Exception) {
                if (running) Log.e("MjpegServer", "server failed", e)
            }
        }
    }

    fun publish(jpeg: ByteArray) = synchronized(lock) {
        frame = jpeg
        sequence++
        lock.notifyAll()
    }

    private fun serve(client: java.net.Socket) {
        try {
            client.use {
                val reader = it.getInputStream().bufferedReader()
                while (!reader.readLine().isNullOrEmpty()) { /* skip request headers */ }
                val out = it.getOutputStream()
                out.write(("HTTP/1.0 200 OK\r\nCache-Control: no-store\r\n" +
                    "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n\r\n").toByteArray())
                var sent = 0L
                while (running) {
                    val jpeg = synchronized(lock) {
                        while (running && sequence == sent) lock.wait()
                        sent = sequence
                        frame
                    } ?: continue
                    out.write(("--frame\r\nContent-Type: image/jpeg\r\n" +
                        "Content-Length: ${jpeg.size}\r\n\r\n").toByteArray())
                    out.write(jpeg)
                    out.write("\r\n".toByteArray())
                    out.flush()
                }
            }
        } catch (e: Exception) {
            Log.d("MjpegServer", "client disconnected: ${e.message}")
        }
    }

    fun stop() {
        running = false
        socket?.close()
        synchronized(lock) { lock.notifyAll() }
    }
}
