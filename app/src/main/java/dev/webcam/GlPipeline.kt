package dev.webcam

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.camera.core.SurfaceRequest
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask

/**
 * Camera frames arrive in a GL texture and are drawn straight to the video encoder's input
 * surface and to the on-screen preview. Rotation and cropping happen in the vertex transform,
 * so no frame is copied into app memory.
 */
class GlPipeline(
    private val onFrame: (Size, Float, Float) -> Unit,
    private val onError: (Throwable) -> Unit,
    private val onDebug: (String) -> Unit,
) {
    private class Input(val texture: Int, val st: SurfaceTexture, val width: Int, val height: Int)

    @Volatile var deviceRotation = 0 // android.view.Surface.ROTATION_*
    @Volatile var sensorDegrees = 90
    @Volatile var front = false
    @Volatile var streamLandscape = false
    @Volatile var debug = false
    @Volatile var mirrorFront = false // selfie view for the front camera preview only
    @Volatile var fillScreen = true // preview only: crop to fill, or show the whole frame

    private val thread = HandlerThread("gl").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    // Everything below is touched only on the GL thread.
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var current: Input? = null
    private var server: H264Server? = null
    private var encSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encFor: Surface? = null
    private var previewSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var lastDebug = 0L
    private var contentW = 0 // camera image size after the texture matrix has been applied
    private var contentH = 0
    private var texRotation = 0
    private var previewW = 0
    private var previewH = 0
    private val texMatrix = FloatArray(16)
    private val mvp = FloatArray(16)
    /** Only the vertical flip between image and GL texture coordinates; no rotation or mirror. */
    private val baseTexMatrix = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 1f, 0f, 1f)
    private val quad = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f)).position(0) }

    init { onGl { setup() } }

    private fun <T> onGl(block: () -> T): T {
        val task = FutureTask(block)
        handler.post(task)
        return task.get()
    }

    fun provide(request: SurfaceRequest) {
        handler.post {
            try {
                val size = request.resolution
                val ids = IntArray(1).also { GLES20.glGenTextures(1, it, 0) }
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0])
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                val st = SurfaceTexture(ids[0]).apply { setDefaultBufferSize(size.width, size.height) }
                val input = Input(ids[0], st, size.width, size.height)
                st.setOnFrameAvailableListener({ draw(input) }, handler)
                val surface = Surface(st)
                current = input
                request.provideSurface(surface, executor) {
                    surface.release()
                    st.release()
                    GLES20.glDeleteTextures(1, ids, 0)
                    if (current === input) current = null
                }
            } catch (e: Exception) {
                onError(e)
            }
        }
    }

    /** [target] is the Surface of the on-screen SurfaceView, or null to stop drawing the preview. */
    fun setPreview(target: Surface?, width: Int, height: Int) = onGl {
        if (previewSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, previewSurface)
        previewSurface = if (target == null) EGL14.EGL_NO_SURFACE
            else EGL14.eglCreateWindowSurface(display, config, target, intArrayOf(EGL14.EGL_NONE), 0)
        previewW = width
        previewH = height
    }

    fun setServer(target: H264Server?) = handler.post {
        if (encSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, encSurface)
        encSurface = EGL14.EGL_NO_SURFACE
        encFor = null
        server = target
    }

    fun release() {
        onGl {
            server = null
            current = null
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            listOf(encSurface, previewSurface, pbuffer).forEach { EGL14.eglDestroySurface(display, it) }
            EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        }
        thread.quitSafely()
    }

    /** Clockwise degrees the sensor image must turn to be upright for a given screen rotation. */
    private fun relative(rotation: Int): Int {
        val dest = rotation * 90
        return if (front) (sensorDegrees + dest) % 360 else (sensorDegrees - dest + 360) % 360
    }

    /** Rotation still needed after the texture matrix, clockwise degrees. */
    private fun remaining(rotation: Int) = (relative(rotation) - texRotation + 360) % 360

    private fun draw(input: Input) {
        try {
            if (input !== current) return
            val started = SystemClock.elapsedRealtimeNanos()
            input.st.updateTexImage()
            input.st.getTransformMatrix(texMatrix)
            val timestamp = input.st.timestamp
            // The matrix from the producer may carry rotation and a mirror, which differ between cameras.
            // Sample the buffer as stored (sensor orientation) and rotate by the camera's own
            // sensor orientation instead; it is kept only for the diagnostics line.
            texRotation = 0
            contentW = input.width
            contentH = input.height
            var sent = Size(0, 0)

            server?.let { s ->
                val rot = remaining(deviceRotation)
                val sideways = rot % 180 != 0
                val rw = if (sideways) contentH else contentW
                val rh = if (sideways) contentW else contentH
                var cw = rw
                var ch = rh
                if (streamLandscape != (rw > rh)) { if (streamLandscape) ch = rw * rw / rh else cw = rh * rh / rw }
                // Cap the long side at 1920 and keep both sides even, as AVC encoders expect.
                val scale = minOf(1f, 1920f / maxOf(cw, ch))
                val w = (cw * scale).toInt() and 1.inv()
                val h = (ch * scale).toInt() and 1.inv()
                val surface = s.configureEncoder(w, h)
                if (surface != null && w > 0 && h > 0) {
                    if (surface !== encFor) {
                        if (encSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, encSurface)
                        encSurface = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
                        encFor = surface
                    }
                    render(encSurface, input, w, h, rot, rw, rh)
                    EGLExt.eglPresentationTimeANDROID(display, encSurface, timestamp)
                    EGL14.eglSwapBuffers(display, encSurface)
                    sent = Size(w, h)
                }
            }
            if (previewSurface != EGL14.EGL_NO_SURFACE) {
                // Same rotation as the stream; the size is read from the surface being drawn to,
                // so the picture cannot be stretched by a stale view size.
                val dims = IntArray(1)
                EGL14.eglQuerySurface(display, previewSurface, EGL14.EGL_WIDTH, dims, 0)
                val pw = dims[0]
                EGL14.eglQuerySurface(display, previewSurface, EGL14.EGL_HEIGHT, dims, 0)
                val ph = dims[0]
                val rot = remaining(deviceRotation)
                val sideways = rot % 180 != 0
                val now = SystemClock.elapsedRealtime()
                if (debug && now - lastDebug > 1000) {
                    lastDebug = now
                    val tex = String.format("%.1f %.1f %.1f %.1f", texMatrix[0], texMatrix[1], texMatrix[4], texMatrix[5])
                    onDebug("view ${previewW}x$previewH | surface ${pw}x$ph | rot $rot (sensor $sensorDegrees, " +
                        "device $deviceRotation, front $front, texture $texRotation) | input ${input.width}x${input.height} | tex $tex | fill $fillScreen")
                }
                if (pw > 0 && ph > 0) render(previewSurface, input, pw, ph, rot,
                    if (sideways) contentH else contentW, if (sideways) contentW else contentH, fillScreen, front && mirrorFront)
                EGL14.eglSwapBuffers(display, previewSurface)
            }
            if (sent.width > 0) {
                val done = SystemClock.elapsedRealtimeNanos()
                onFrame(sent, (started - timestamp) / 1e6f, (done - started) / 1e6f)
            }
        } catch (e: Exception) {
            Log.e("GlPipeline", "draw failed", e)
            onError(e)
        }
    }

    /** Draws the camera texture rotated upright and scaled to cover the output (center-crop). */
    private fun render(target: EGLSurface, input: Input, ow: Int, oh: Int, rot: Int, rw: Int, rh: Int, fill: Boolean = true, mirror: Boolean = false) {
        EGL14.eglMakeCurrent(display, target, target, context)
        EGL14.eglSwapInterval(display, 0)
        GLES20.glViewport(0, 0, ow, oh)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val cover = if (fill) maxOf(ow.toFloat() / rw, oh.toFloat() / rh) else minOf(ow.toFloat() / rw, oh.toFloat() / rh)
        Matrix.setIdentityM(mvp, 0)
        Matrix.scaleM(mvp, 0, cover / (ow / 2f), cover / (oh / 2f), 1f)
        if (mirror) Matrix.scaleM(mvp, 0, -1f, 1f, 1f) // selfie view
        Matrix.rotateM(mvp, 0, -rot.toFloat(), 0f, 0f, 1f)
        Matrix.scaleM(mvp, 0, contentW / 2f, contentH / 2f, 1f)
        GLES20.glUseProgram(program)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uMvp"), 1, false, mvp, 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uTexMatrix"), 1, false, baseTexMatrix, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, input.texture)
        val pos = GLES20.glGetAttribLocation(program, "aPos")
        val tex = GLES20.glGetAttribLocation(program, "aTex")
        quad.position(0)
        GLES20.glEnableVertexAttribArray(pos)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 16, quad)
        quad.position(2)
        GLES20.glEnableVertexAttribArray(tex)
        GLES20.glVertexAttribPointer(tex, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun setup() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "EGL init failed" }
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE)
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, count, 0)
        config = configs[0]
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        pbuffer = EGL14.eglCreatePbufferSurface(display, config,
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        program = link(
            "uniform mat4 uMvp; uniform mat4 uTexMatrix; attribute vec4 aPos; attribute vec2 aTex;" +
                "varying vec2 vTex; void main() { gl_Position = uMvp * aPos;" +
                "vTex = (uTexMatrix * vec4(aTex, 0.0, 1.0)).xy; }",
            "#extension GL_OES_EGL_image_external : require\\nprecision mediump float;" +
                "varying vec2 vTex; uniform samplerExternalOES uTex;" +
                "void main() { gl_FragColor = texture2D(uTex, vTex); }")
    }

    private fun link(vertex: String, fragment: String): Int {
        fun compile(type: Int, source: String) = GLES20.glCreateShader(type).also {
            GLES20.glShaderSource(it, source.replace("\\n", "\n"))
            GLES20.glCompileShader(it)
            val ok = IntArray(1).also { r -> GLES20.glGetShaderiv(it, GLES20.GL_COMPILE_STATUS, r, 0) }
            check(ok[0] != 0) { "shader: " + GLES20.glGetShaderInfoLog(it) }
        }
        return GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, compile(GLES20.GL_VERTEX_SHADER, vertex))
            GLES20.glAttachShader(it, compile(GLES20.GL_FRAGMENT_SHADER, fragment))
            GLES20.glLinkProgram(it)
        }
    }
}
