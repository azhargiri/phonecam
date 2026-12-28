package dev.webcam

import android.Manifest
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowCompat
import androidx.core.view.ViewCompat
import android.widget.FrameLayout
import android.view.Gravity
import android.view.View
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.SurfaceTexture
import java.net.NetworkInterface
import java.net.Inet4Address
import android.widget.Toast
import android.util.Patterns
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import android.widget.ScrollView
import android.view.OrientationEventListener
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.util.Size
import android.graphics.ImageFormat
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.Executors

private const val LOOPBACK = "127.0.0.1"

class MainActivity : ComponentActivity() {
    @Volatile private var server: StreamServer? = null
        set(value) {
            field = value
            pipeline.setServer(value as? H264Server)
            if (::portButton.isInitialized) refreshLabels()
        }
    @Volatile private var h264 = true
    private lateinit var formatButton: Button
    private lateinit var portStatus: TextView
    private val analyzerThread = Executors.newSingleThreadExecutor()
    private lateinit var preview: SurfaceView
    private lateinit var pipeline: GlPipeline
    private lateinit var debugStatus: TextView
    private lateinit var serverButton: Button
    private lateinit var addressButton: Button
    private lateinit var portButton: Button
    private lateinit var status: TextView
    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var analysis: ImageAnalysis? = null
    private var resolution = "VGA"
    private var avgAge = 0f
    private var avgWork = 0f
    private var lastReport = 0L
    @Volatile private var streamLandscape = false
    private var deviceRotation = Surface.ROTATION_0

    /** Tracks how the phone is physically held, even with auto-rotate off. */
    private val orientationListener by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(angle: Int) {
                if (angle == ORIENTATION_UNKNOWN) return
                deviceRotation = when (angle) {
                    in 45..134 -> Surface.ROTATION_270
                    in 135..224 -> Surface.ROTATION_180
                    in 225..314 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                analysis?.targetRotation = deviceRotation
                pipeline.deviceRotation = deviceRotation
            }
        }
    }
    private lateinit var root: FrameLayout
    private lateinit var frameStatus: TextView

    private val permission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera() else status.text = "Camera permission denied"
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        status = TextView(this)
        pipeline = GlPipeline(
            onFrame = ::report,
            onError = { e -> runOnUiThread { fallBackToMjpeg(e.toString()) } },
            onDebug = { s -> runOnUiThread { debugStatus.text = s } })
        preview = SurfaceView(this).apply {
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(h: SurfaceHolder) = Unit
                override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) {
                    pipeline.setPreview(h.surface, width, height)
                }
                override fun surfaceDestroyed(h: SurfaceHolder) {
                    pipeline.setPreview(null, 0, 0)
                }
            })
        }
        portStatus = TextView(this)
        frameStatus = TextView(this)
        debugStatus = TextView(this).apply { textSize = 10f }
        val prefs = getPreferences(MODE_PRIVATE)
        resolution = prefs.getString("resolution", resolution)!!
        streamLandscape = prefs.getBoolean("streamLandscape", false)
        pipeline.streamLandscape = streamLandscape
        val resolutionButton = SettingButton(this).apply {
            text = "Resolution: $resolution"
            setOnClickListener {
                val options = resolutionOptions()
                val labels = options.map { (name, s) -> "$name (${s.width}x${s.height})" }
                AlertDialog.Builder(this@MainActivity)
                    .setItems(labels.toTypedArray()) { _, i ->
                        resolution = options.keys.elementAt(i)
                        text = "Resolution: $resolution"
                        prefs.edit().putString("resolution", resolution).apply()
                        startCamera()
                    }.show()
            }
        }
        h264 = prefs.getBoolean("h264", true)
        formatButton = SettingButton(this).apply {
            text = formatLabel()
            setOnClickListener {
                h264 = !h264
                prefs.edit().putBoolean("h264", h264).apply()
                text = formatLabel()
                server?.let { startServer(it.host, it.port) }
                startCamera()
            }
        }
        fun previewLabel() = "Preview: " + if (pipeline.fillScreen) "Fill screen (cropped)" else "Full size (uncropped)"
        pipeline.fillScreen = prefs.getBoolean("previewFill", true)
        val previewButton = SettingButton(this).apply {
            text = previewLabel()
            setOnClickListener {
                pipeline.fillScreen = !pipeline.fillScreen
                prefs.edit().putBoolean("previewFill", pipeline.fillScreen).apply()
                text = previewLabel()
            }
        }
        fun mirrorLabel() = "Mirror front preview: " + if (pipeline.mirrorFront) "On" else "Off"
        pipeline.mirrorFront = prefs.getBoolean("mirror", false)
        val mirrorButton = SettingButton(this).apply {
            text = mirrorLabel()
            setOnClickListener {
                pipeline.mirrorFront = !pipeline.mirrorFront
                prefs.edit().putBoolean("mirror", pipeline.mirrorFront).apply()
                text = mirrorLabel()
            }
        }
        serverButton = SettingButton(this).apply {
            setOnClickListener {
                if (server != null) {
                    server?.stop()
                    server = null
                    portStatus.text = "Server stopped"
                } else {
                    startServer(prefs.getString("address", LOOPBACK)!!, prefs.getInt("port", 8080))
                }
            }
        }
        fun diagLabel() = "Diagnostics: " + if (pipeline.debug) "On" else "Off"
        pipeline.debug = prefs.getBoolean("debug", false)
        debugStatus.visibility = if (pipeline.debug) View.VISIBLE else View.GONE
        val diagButton = SettingButton(this).apply {
            text = diagLabel()
            setOnClickListener {
                pipeline.debug = !pipeline.debug
                prefs.edit().putBoolean("debug", pipeline.debug).apply()
                debugStatus.visibility = if (pipeline.debug) View.VISIBLE else View.GONE
                text = diagLabel()
            }
        }
        addressButton = SettingButton(this).apply { setOnClickListener { chooseAddress() } }
        portButton = SettingButton(this).apply { setOnClickListener { choosePort() } }
        refreshLabels()
        fun streamLabel() = "Stream: " + if (streamLandscape) "Landscape" else "Portrait"
        val orientationButton = SettingButton(this).apply {
            text = streamLabel()
            setOnClickListener {
                streamLandscape = !streamLandscape
                pipeline.streamLandscape = streamLandscape
                prefs.edit().putBoolean("streamLandscape", streamLandscape).apply()
                text = streamLabel()
            }
        }
        fun cameraLabel() = "Camera: " + if (lensFacing == CameraSelector.LENS_FACING_BACK) "Back" else "Front"
        val switch = SettingButton(this).apply {
            text = cameraLabel()
            setOnClickListener {
                lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK)
                    CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
                text = cameraLabel()
                startCamera()
            }
        }
        fun header(label: String) = TextView(this).apply {
            text = label.uppercase()
            textSize = 12f
            letterSpacing = 0.1f
            setTextColor(Ui.ACCENT)
            setPadding(dp(4), dp(16), 0, dp(4))
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(20)
            setPadding(pad, pad, pad, dp(8))
            addView(TextView(this@MainActivity).apply {
                text = "Settings"
                textSize = 22f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
            })
            val sections = listOf(
                "Video" to listOf(switch, resolutionButton, orientationButton, previewButton, mirrorButton),
                "Streaming" to listOf(formatButton, serverButton, addressButton, portButton),
                "Advanced" to listOf(diagButton))
            for ((name, items) in sections) {
                addView(header(name))
                items.forEach {
                    addView(it, LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(4), 0, dp(4)) })
                }
            }
        }
        val settings = AlertDialog.Builder(this)
            .setView(ScrollView(this).apply { addView(column) })
            .setPositiveButton("Close", null)
            .create()
            .apply { window?.setBackgroundDrawable(Ui.rounded(Ui.SHEET, dp(24))) }

        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(Ui.OVERLAY, dp(16))
            val pad = dp(12)
            setPadding(pad, pad, pad, pad)
            listOf(status, portStatus, frameStatus, debugStatus).forEach {
                it.setTextColor(Color.WHITE)
                if (it !== debugStatus) it.textSize = 12f
                addView(it)
            }
        }
        val settingsButton = Button(this).apply {
            text = "\u2699"
            textSize = 24f
            contentDescription = "Settings"
            setTextColor(Color.WHITE)
            background = Ui.oval(Ui.OVERLAY)
            stateListAnimator = null
            setPadding(0, 0, 0, 0)
            setOnClickListener { settings.show() }
        }
        root = FrameLayout(this).apply {
            addView(preview, FrameLayout.LayoutParams(-1, -1))
            addView(info, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            addView(settingsButton,
                FrameLayout.LayoutParams(dp(56), dp(56), Gravity.TOP or Gravity.END))
        }
        // Keep the overlay and button clear of notches and rounded edges.
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            for (view in listOf(info, settingsButton)) {
                view.layoutParams = (view.layoutParams as FrameLayout.LayoutParams).apply {
                    setMargins(safe.left + dp(12), safe.top + dp(12), safe.right + dp(12), safe.bottom + dp(12))
                }
            }
            insets
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(root)
        val port = prefs.getInt("port", 8080)
        val host = prefs.getString("address", LOOPBACK)!!
        // A saved Wi-Fi address may be gone; fall back to USB only.
        if (!startServer(host, port)) startServer(LOOPBACK, port)
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            startCamera()
        else permission.launch(Manifest.permission.CAMERA)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    /** Hides the system bars again whenever the window regains focus, e.g. after a dialog. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        WindowInsetsControllerCompat(window, root).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    /** Presets the selected camera supports exactly, plus its largest size. */
    private fun resolutionOptions(): Map<String, Size> {
        val manager = getSystemService(CameraManager::class.java)
        val id = manager.cameraIdList.firstOrNull {
            val facing = manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING)
            (facing == CameraCharacteristics.LENS_FACING_FRONT) ==
                (lensFacing == CameraSelector.LENS_FACING_FRONT)
        } ?: return emptyMap()
        val sizes = manager.getCameraCharacteristics(id)
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            // H.264 mode feeds the preview stream; MJPEG mode feeds image analysis.
            ?.let { if (h264) it.getOutputSizes(SurfaceTexture::class.java) else it.getOutputSizes(ImageFormat.YUV_420_888) }
            ?: return emptyMap()
        val options = linkedMapOf("VGA" to Size(640, 480), "HD" to Size(1280, 720),
            "Full HD" to Size(1920, 1080))
        options.values.retainAll { it in sizes }
        sizes.maxByOrNull { it.width.toLong() * it.height }?.let { options["Max"] = it }
        return options
    }

    private fun resolutionSelector(): ResolutionSelector {
        val options = resolutionOptions()
        val wanted = options[resolution] ?: options["Max"] ?: Size(640, 480)
        val ratio = if (wanted.width * 3 == wanted.height * 4)
            AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        else AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
        return ResolutionSelector.Builder()
            .setAspectRatioStrategy(ratio)
            .setResolutionStrategy(ResolutionStrategy(wanted,
                ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
            .setResolutionFilter { sizes, _ -> sizes.sortedBy { it != wanted } }
            .build()
    }

    /** IPv4 addresses the phone currently has, excluding loopback. */
    private fun localAddresses(): List<String> =
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }

    private fun chooseAddress() {
        val hosts = listOf(LOOPBACK, "0.0.0.0") + localAddresses()
        val labels = hosts.map {
            when (it) {
                LOOPBACK -> "$it (USB only)"
                "0.0.0.0" -> "$it (all networks and USB)"
                else -> "$it (this network)"
            }
        } + "Custom..."
        AlertDialog.Builder(this)
            .setTitle("Listen address")
            .setItems(labels.toTypedArray()) { _, i ->
                if (i < hosts.size) useAddress(hosts[i]) else enterAddress()
            }.show()
    }

    private fun enterAddress() {
        val input = EditText(this).apply { hint = "IPv4 address of this phone" }
        AlertDialog.Builder(this)
            .setTitle("Custom address")
            .setView(input)
            .setPositiveButton("Use") { _, _ ->
                val host = input.text.toString().trim()
                // Literal addresses only: a host name lookup is not allowed on the UI thread.
                if (Patterns.IP_ADDRESS.matcher(host).matches()) useAddress(host)
                else Toast.makeText(this, "Not a valid IPv4 address", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Every setting button shows its current value next to its name. */
    private fun refreshLabels() {
        val prefs = getPreferences(MODE_PRIVATE)
        val host = server?.host ?: prefs.getString("address", LOOPBACK)!!
        val port = server?.port ?: prefs.getInt("port", 8080)
        serverButton.text = "Server: " + if (server != null) "Running" else "Stopped"
        addressButton.text = "Listen address: " + when (host) {
            LOOPBACK -> "$host (USB only)"
            "0.0.0.0" -> "$host (all networks)"
            else -> host
        }
        portButton.text = "Port: $port"
    }

    private fun choosePort() {
        val prefs = getPreferences(MODE_PRIVATE)
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText((server?.port ?: prefs.getInt("port", 8080)).toString())
            setSelectAllOnFocus(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Port (1024-65535)")
            .setView(input)
            .setPositiveButton("Set") { _, _ ->
                val port = input.text.toString().toIntOrNull()
                if (port == null || port !in 1024..65535) {
                    Toast.makeText(this, "Enter a number from 1024 to 65535", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                if (server == null) {
                    prefs.edit().putInt("port", port).apply()
                    refreshLabels()
                    portStatus.text = "Port $port saved; server stopped"
                } else if (startServer(server?.host ?: LOOPBACK, port)) {
                    prefs.edit().putInt("port", port).apply()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun useAddress(host: String) {
        if (server == null) {
            getPreferences(MODE_PRIVATE).edit().putString("address", host).apply()
            refreshLabels()
            portStatus.text = "Address $host saved; server stopped"
            return
        }
        if (startServer(host, server?.port ?: getPreferences(MODE_PRIVATE).getInt("port", 8080)))
            getPreferences(MODE_PRIVATE).edit().putString("address", host).apply()
    }

    /** Restarts the server; if the new address or port fails, the previous one is restored. */
    private fun startServer(host: String, port: Int): Boolean {
        val old = server
        if (old?.host == host && old.port == port && (old is H264Server) == h264) return true
        // Stop first: 0.0.0.0 and a specific address cannot both hold the same port.
        old?.stop()
        return try {
            server = createServer(host, port).also { it.start() }
            showAddress(host, port)
            true
        } catch (e: IOException) {
            server = old?.let {
                try {
                    (if (it is H264Server) H264Server(it.host, it.port) else MjpegServer(it.host, it.port))
                        .apply { start() }
                } catch (_: IOException) { null }
            }
            val kept = server?.let { ", still on ${it.host}:${it.port}" } ?: ""
            portStatus.text = "Cannot listen on $host:$port$kept: ${e.message}"
            false
        }
    }

    private fun formatLabel() = "Format: " + if (h264) "H.264" else "MJPEG"

    private fun createServer(host: String, port: Int): StreamServer =
        if (h264) H264Server(host, port) else MjpegServer(host, port)

    private fun showAddress(host: String, port: Int) {
        val scheme = if (h264) "tcp" else "http"
        val hosts = when (host) {
            LOOPBACK -> listOf("localhost")
            "0.0.0.0" -> localAddresses()
            else -> listOf(host)
        }
        val urls = hosts.joinToString(" or ") { "$scheme://$it:$port" }.ifEmpty { "port $port (no network)" }
        portStatus.text = if (host == LOOPBACK) "USB: adb forward tcp:$port tcp:$port, then open $urls"
            else "Open $urls\nNo password: anyone on the network can watch."
    }

    /** Used when the H.264 encoder fails; the saved format choice is left as it is. */
    private fun fallBackToMjpeg(reason: String?) {
        if (!h264) return
        h264 = false
        formatButton.text = formatLabel()
        server?.let { startServer(it.host, it.port) }
        startCamera()
        portStatus.append("\nH.264 failed, using MJPEG: $reason")
    }

    private fun detectCameras(): String {
        val manager = getSystemService(CameraManager::class.java)
        return manager.cameraIdList.joinToString("\n") { id ->
            val facing = manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.LENS_FACING)
            val name = when (facing) {
                CameraCharacteristics.LENS_FACING_BACK -> "back"
                CameraCharacteristics.LENS_FACING_FRONT -> "front"
                else -> "external"
            }
            "Camera $id: $name"
        }.ifEmpty { "No camera detected" }
    }

    private fun startCamera() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        status.text = detectCameras()
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val main = ContextCompat.getMainExecutor(this)
                // The camera draws into a GL texture; GlPipeline sends it to the preview and encoder.
                val view = Preview.Builder().setResolutionSelector(resolutionSelector()).build()
                view.setSurfaceProvider(main) { request -> pipeline.provide(request) }
                val cases = mutableListOf<UseCase>(view)
                analysis = null
                if (!h264) {
                    // MJPEG still takes frames into memory to compress them as JPEG.
                    val frames = ImageAnalysis.Builder()
                        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                        .setResolutionSelector(resolutionSelector())
                        .setTargetRotation(deviceRotation)
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                    frames.setAnalyzer(analyzerThread, ::forward)
                    analysis = frames
                    cases += frames
                }
                val selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()
                provider.unbindAll()
                val camera = provider.bindToLifecycle(this, selector, *cases.toTypedArray())
                pipeline.sensorDegrees = camera.cameraInfo.sensorRotationDegrees
                pipeline.front = lensFacing == CameraSelector.LENS_FACING_FRONT
            } catch (e: Exception) {
                status.text = "Camera error: ${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun forward(image: ImageProxy) = image.use {
        val started = SystemClock.elapsedRealtimeNanos()
        // Frame age when it reached the app; only meaningful if the camera clock is realtime.
        val ageMs = (started - it.imageInfo.timestamp) / 1e6f
        val rotation = it.imageInfo.rotationDegrees
        val raw = it.toBitmap()
        var size: Size? = null
        when (val target = server) {
            is H264Server -> Unit // frames reach the encoder through GlPipeline
            is MjpegServer -> size = publishJpeg(target, raw, rotation)
            else -> Unit
        }
        raw.recycle()
        size?.let { s -> report(s, ageMs, (SystemClock.elapsedRealtimeNanos() - started) / 1e6f) }
    }

    private fun publishJpeg(target: MjpegServer, raw: Bitmap, rotation: Int): Size {
        val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
        val turned = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
        val upright = cropToStream(turned)
        val jpeg = ByteArrayOutputStream()
        upright.compress(Bitmap.CompressFormat.JPEG, 80, jpeg)
        target.publish(jpeg.toByteArray())
        val size = Size(upright.width, upright.height)
        if (upright !== turned) upright.recycle()
        if (turned !== raw) turned.recycle()
        return size
    }

    /** Shows smoothed timings in the overlay twice a second. */
    private fun report(size: Size, ageMs: Float, workMs: Float) {
        avgAge = avgAge * 0.9f + ageMs * 0.1f
        avgWork = avgWork * 0.9f + workMs * 0.1f
        val now = SystemClock.elapsedRealtime()
        if (now - lastReport < 500) return
        lastReport = now
        val age = if (avgAge in 0f..2000f) " | camera ${avgAge.toInt()} ms" else ""
        val text = "Sending ${size.width}x${size.height}$age | processing ${avgWork.toInt()} ms"
        runOnUiThread { frameStatus.text = text }
    }

    /** Center-crops when the stream shape differs from how the phone is held. */
    private fun cropToStream(source: Bitmap): Bitmap {
        val w = source.width
        val h = source.height
        if (streamLandscape == (w > h)) return source
        return if (streamLandscape) {
            val height = w * w / h
            Bitmap.createBitmap(source, 0, (h - height) / 2, w, height)
        } else {
            val width = h * h / w
            Bitmap.createBitmap(source, (w - width) / 2, 0, width, h)
        }
    }

    override fun onStart() {
        super.onStart()
        orientationListener.enable()
    }

    override fun onStop() {
        orientationListener.disable()
        super.onStop()
    }

    override fun onDestroy() {
        server?.stop()
        pipeline.release()
        analyzerThread.shutdown()
        super.onDestroy()
    }
}
