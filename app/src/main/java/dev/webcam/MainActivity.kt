package dev.webcam

import android.Manifest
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
import android.util.Size
import android.graphics.ImageFormat
import android.content.res.Configuration
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Bundle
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
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.Executors

private const val LOOPBACK = "127.0.0.1"

class MainActivity : ComponentActivity() {
    @Volatile private var server: StreamServer? = null
    @Volatile private var h264 = true
    private lateinit var formatButton: Button
    private lateinit var portStatus: TextView
    private val analyzerThread = Executors.newSingleThreadExecutor()
    private lateinit var preview: PreviewView
    private lateinit var status: TextView
    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var analysis: ImageAnalysis? = null
    private var resolution = "VGA"
    private var frameSize = ""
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
            }
        }
    }
    private lateinit var root: LinearLayout
    private lateinit var controls: ScrollView
    private lateinit var frameStatus: TextView

    private val permission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera() else status.text = "Camera permission denied"
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        status = TextView(this)
        preview = PreviewView(this)
        portStatus = TextView(this)
        frameStatus = TextView(this)
        val prefs = getPreferences(MODE_PRIVATE)
        resolution = prefs.getString("resolution", resolution)!!
        streamLandscape = prefs.getBoolean("streamLandscape", false)
        val resolutionButton = Button(this).apply {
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
        formatButton = Button(this).apply {
            text = formatLabel()
            setOnClickListener {
                h264 = !h264
                prefs.edit().putBoolean("h264", h264).apply()
                text = formatLabel()
                server?.let { startServer(it.host, it.port) }
            }
        }
        val addressButton = Button(this).apply {
            text = "Listen address"
            setOnClickListener { chooseAddress() }
        }
        fun streamLabel() = "Stream: " + if (streamLandscape) "Landscape" else "Portrait"
        val orientationButton = Button(this).apply {
            text = streamLabel()
            setOnClickListener {
                streamLandscape = !streamLandscape
                prefs.edit().putBoolean("streamLandscape", streamLandscape).apply()
                text = streamLabel()
            }
        }
        val portInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "Port (1024-65535)"
            setText(prefs.getInt("port", 8080).toString())
        }
        val apply = Button(this).apply {
            text = "Apply port"
            setOnClickListener {
                val port = portInput.text.toString().toIntOrNull()
                if (port == null || port !in 1024..65535) portInput.error = "Enter 1024-65535"
                else if (startServer(server?.host ?: LOOPBACK, port)) prefs.edit().putInt("port", port).apply()
            }
        }
        val switch = Button(this).apply {
            text = "Switch camera"
            setOnClickListener {
                lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK)
                    CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
                startCamera()
            }
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            listOf(status, switch, resolutionButton, orientationButton, formatButton, addressButton, portInput, apply,
                portStatus, frameStatus).forEach { addView(it) }
        }
        controls = ScrollView(this).apply { addView(column) }
        root = LinearLayout(this).apply {
            addView(controls)
            addView(preview)
        }
        arrange()
        setContentView(root)
        val port = prefs.getInt("port", 8080)
        val host = prefs.getString("address", LOOPBACK)!!
        // A saved Wi-Fi address may be gone; fall back to USB only.
        if (!startServer(host, port)) startServer(LOOPBACK, port)
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            startCamera()
        else permission.launch(Manifest.permission.CAMERA)
    }

    /** Controls above the preview in portrait, beside it in landscape. */
    private fun arrange() {
        val portrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        root.orientation = if (portrait) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        val w = if (portrait) -1 else 0
        val h = if (portrait) 0 else -1
        controls.layoutParams = LinearLayout.LayoutParams(w, h, 1f)
        preview.layoutParams = LinearLayout.LayoutParams(w, h, 1f)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        arrange()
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
            ?.getOutputSizes(ImageFormat.YUV_420_888) ?: return emptyMap()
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

    private fun useAddress(host: String) {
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
        portStatus.append("\nH.264 failed, using MJPEG: $reason")
        frameSize = ""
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
                val view = Preview.Builder().build()
                view.setSurfaceProvider(preview.surfaceProvider)
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(resolutionSelector())
                    .setTargetRotation(deviceRotation)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(analyzerThread, ::forward)
                this.analysis = analysis
                val selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()
                provider.unbindAll()
                provider.bindToLifecycle(this, selector, view, analysis)
            } catch (e: Exception) {
                status.text = "Camera error: ${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun forward(image: ImageProxy) = image.use {
        val raw = it.toBitmap()
        val rotation = Matrix().apply { postRotate(it.imageInfo.rotationDegrees.toFloat()) }
        val turned = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, rotation, true)
        val upright = cropToStream(turned)
        when (val target = server) {
            is H264Server -> try {
                target.encode(upright)
            } catch (e: Exception) {
                runOnUiThread { if (server === target) fallBackToMjpeg(e.toString()) }
            }
            is MjpegServer -> {
                val jpeg = ByteArrayOutputStream()
                upright.compress(Bitmap.CompressFormat.JPEG, 80, jpeg)
                target.publish(jpeg.toByteArray())
            }
        }
        val size = "${upright.width}x${upright.height}"
        if (size != frameSize) {
            frameSize = size
            runOnUiThread { frameStatus.text = "Sending $size" }
        }
        // Large frames would otherwise pile up until the next garbage collection.
        if (upright !== turned) upright.recycle()
        if (turned !== raw) turned.recycle()
        raw.recycle()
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
        analyzerThread.shutdown()
        super.onDestroy()
    }
}
