package dev.webcam

import android.graphics.Bitmap
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaFormat
import android.os.Bundle
import android.util.Log
import android.view.Surface
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/** Raw H.264 (Annex B) over TCP, encoded by the phone's MediaCodec encoder. */
class H264Server(override val host: String, override val port: Int) : StreamServer {
    private class Client(val socket: Socket) {
        val queue = ArrayBlockingQueue<ByteArray>(8)
        @Volatile var needsKeyFrame = true
    }

    private val clients = ConcurrentHashMap.newKeySet<Client>()
    @Volatile private var running = false
    private var socket: ServerSocket? = null
    private var acceptor: Thread? = null
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var width = 0
    private var height = 0

    override fun start() {
        val server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress(InetAddress.getByName(host), port), 4)
        socket = server
        running = true
        acceptor = thread(name = "h264-accept") {
            try {
                while (running) {
                    val client = Client(server.accept())
                    clients.add(client)
                    thread(name = "h264-client") { serve(client) }
                    requestKeyFrame()
                }
            } catch (e: Exception) {
                if (running) Log.e("H264Server", "server failed", e)
            }
        }
    }

    private fun serve(client: Client) {
        try {
            client.socket.use {
                it.tcpNoDelay = true
                it.sendBufferSize = 64 * 1024
                val out = it.getOutputStream()
                while (running) out.write(client.queue.take())
            }
        } catch (e: Exception) {
            Log.d("H264Server", "client disconnected: ${e.message}")
        } finally {
            clients.remove(client)
        }
    }

    /** Draws one frame into the encoder, recreating it when the frame size changes. */
    @Synchronized
    fun encode(frame: Bitmap) {
        if (!running) return
        // Cap the long side at 1920 and keep both sides even, as AVC encoders expect.
        val scale = minOf(1f, 1920f / maxOf(frame.width, frame.height))
        val w = (frame.width * scale).toInt() and 1.inv()
        val h = (frame.height * scale).toInt() and 1.inv()
        if (w != width || h != height) createEncoder(w, h)
        val target = surface ?: return
        val canvas = target.lockHardwareCanvas()
        try {
            canvas.drawBitmap(frame, null, Rect(0, 0, w, h), null)
        } finally {
            target.unlockCanvasAndPost(canvas)
        }
    }

    private fun createEncoder(w: Int, h: Int) {
        releaseEncoder()
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, w * h * 4)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setInteger(MediaFormat.KEY_LATENCY, 1)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
        }
        // Old clients need a key frame of the new size before anything else.
        clients.forEach { it.queue.clear(); it.needsKeyFrame = true }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec = encoder
        val callback = object : MediaCodec.Callback() {
            private var config = ByteArray(0)

            override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                try {
                    val buffer = c.getOutputBuffer(index) ?: return
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    val data = ByteArray(info.size).also { buffer.get(it) }
                    c.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) config = data
                    else send(config, data, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0)
                } catch (e: IllegalStateException) {
                    Log.d("H264Server", "encoder already released")
                }
            }

            override fun onInputBufferAvailable(c: MediaCodec, index: Int) = Unit
            override fun onOutputFormatChanged(c: MediaCodec, format: MediaFormat) = Unit
            override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
                Log.e("H264Server", "encoder error", e)
            }
        }
        encoder.setCallback(callback)
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            // Retry without the optional low-latency hints, which some encoders reject.
            Log.w("H264Server", "retrying with a basic format", e)
            encoder.reset()
            listOf(MediaFormat.KEY_MAX_B_FRAMES, MediaFormat.KEY_LATENCY, MediaFormat.KEY_PRIORITY)
                .forEach { format.removeKey(it) }
            encoder.setCallback(callback)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        surface = encoder.createInputSurface()
        encoder.start()
        width = w
        height = h
    }

    /** A client that falls behind is flushed and resumes at the next key frame. */
    private fun send(config: ByteArray, data: ByteArray, keyFrame: Boolean) {
        for (client in clients) {
            if (client.needsKeyFrame) {
                if (!keyFrame) continue
                client.needsKeyFrame = false
                client.queue.offer(config)
            }
            if (!client.queue.offer(data)) {
                client.queue.clear()
                client.needsKeyFrame = true
                requestKeyFrame()
            }
        }
    }

    @Synchronized
    private fun requestKeyFrame() {
        codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
    }

    private fun releaseEncoder() {
        codec?.release()
        surface?.release()
        codec = null
        surface = null
        width = 0
        height = 0
    }

    override fun stop() {
        running = false
        socket?.close()
        acceptor?.join(500)
        clients.forEach {
            it.socket.close()
            it.queue.clear()
            it.queue.offer(ByteArray(0)) // wakes the writer so it can exit
        }
        synchronized(this) { releaseEncoder() }
    }
}
