package dev.webcam

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaFormat
import android.os.Bundle
import android.util.Log
import android.util.Size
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
        val queue = ArrayBlockingQueue<ByteArray>(3)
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

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    /**
     * Draws one camera frame into the encoder, rotated upright and cropped to the stream shape
     * in a single pass, and recreates the encoder when the output size changes.
     */
    @Synchronized
    fun encode(frame: Bitmap, rotation: Int, landscape: Boolean): Size {
        if (!running) return Size(width, height)
        val sideways = rotation % 180 != 0
        val rw = if (sideways) frame.height else frame.width
        val rh = if (sideways) frame.width else frame.height
        var cw = rw
        var ch = rh
        if (landscape != (rw > rh)) { if (landscape) ch = rw * rw / rh else cw = rh * rh / rw }
        // Cap the long side at 1920 and keep both sides even, as AVC encoders expect.
        val scale = minOf(1f, 1920f / maxOf(cw, ch))
        val w = (cw * scale).toInt() and 1.inv()
        val h = (ch * scale).toInt() and 1.inv()
        if (w != width || h != height) createEncoder(w, h)
        val target = surface ?: return Size(w, h)
        val matrix = Matrix().apply {
            postTranslate(-frame.width / 2f, -frame.height / 2f)
            postRotate(rotation.toFloat())
            postTranslate(rw / 2f - (rw - cw) / 2f, rh / 2f - (rh - ch) / 2f)
            postScale(w / cw.toFloat(), h / ch.toFloat())
        }
        val canvas = target.lockHardwareCanvas()
        try {
            canvas.drawBitmap(frame, matrix, paint)
        } finally {
            target.unlockCanvasAndPost(canvas)
        }
        return Size(w, h)
    }

    private fun createEncoder(w: Int, h: Int) {
        releaseEncoder()
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, w * h * 4)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_BITRATE_MODE, CodecCapabilities.BITRATE_MODE_CBR)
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
            listOf(MediaFormat.KEY_BITRATE_MODE, MediaFormat.KEY_MAX_B_FRAMES, MediaFormat.KEY_LATENCY, MediaFormat.KEY_PRIORITY)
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
                // Parameter sets and the first key frame go out as one write.
                client.queue.offer(config + data)
                continue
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
