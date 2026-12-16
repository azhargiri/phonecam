package dev.webcam

import android.util.Log
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/** Serves the latest JPEG frame as an MJPEG stream. Slow clients skip frames. */
class MjpegServer(override val host: String, override val port: Int) : StreamServer {
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val lock = Object()
    private var frame: ByteArray? = null
    private var sequence = 0L
    @Volatile private var running = false
    private var socket: ServerSocket? = null
    private var acceptor: Thread? = null

    /** Binds right away and throws if the port is unavailable. */
    override fun start() {
        val server = ServerSocket()
        server.reuseAddress = true
        // No authentication: any address other than loopback exposes the camera to that network.
        server.bind(InetSocketAddress(InetAddress.getByName(host), port), 4)
        socket = server
        running = true
        acceptor = thread(name = "mjpeg-accept") {
            try {
                while (running) {
                    val client = server.accept()
                    clients.add(client)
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

    private fun serve(client: Socket) {
        try {
            client.use {
                // Keep little queued in the socket, so a slow viewer skips frames instead of lagging.
                it.tcpNoDelay = true
                it.sendBufferSize = 64 * 1024
                val reader = it.getInputStream().bufferedReader()
                while (!reader.readLine().isNullOrEmpty()) { /* skip request headers */ }
                val out = it.getOutputStream()
                out.write(("HTTP/1.0 200 OK\r\nCache-Control: no-store\r\n" +
                    "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n\r\n--frame\r\n").toByteArray())
                var sent = 0L
                while (running) {
                    val jpeg = synchronized(lock) {
                        while (running && sequence == sent) lock.wait()
                        sent = sequence
                        frame
                    } ?: continue
                    out.write(("Content-Type: image/jpeg\r\n" +
                        "Content-Length: ${jpeg.size}\r\n\r\n").toByteArray())
                    out.write(jpeg)
                    out.write("\r\n--frame\r\n".toByteArray())
                    out.flush()
                }
            }
        } catch (e: Exception) {
            Log.d("MjpegServer", "client disconnected: ${e.message}")
        } finally {
            clients.remove(client)
        }
    }

    override fun stop() {
        running = false
        socket?.close()
        acceptor?.join(500)
        clients.forEach { it.close() }
        synchronized(lock) { lock.notifyAll() }
    }
}
