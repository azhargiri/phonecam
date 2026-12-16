package dev.webcam

import android.Manifest
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import android.widget.ScrollView
import android.view.Surface
import android.util.Size
import android.graphics.ImageFormat
import android.content.res.Configuration
import android.content.pm.ActivityInfo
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

class MainActivity : ComponentActivity() {
    @Volatile private var server: MjpegServer? = null
    private lateinit var portStatus: TextView
    private val analyzerThread = Executors.newSingleThreadExecutor()
    private lateinit var preview: PreviewView
    private lateinit var status: TextView
    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var analysis: ImageAnalysis? = null
    private var resolution = "VGA"
    private var frameSize = ""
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
        requestedOrientation = prefs.getInt("orientation", ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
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
        val orientationButton = Button(this).apply {
            text = "Portrait / Landscape"
            setOnClickListener {
                val next = if (resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT)
                    ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                prefs.edit().putInt("orientation", next).apply()
                requestedOrientation = next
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
                else if (startServer(port)) prefs.edit().putInt("port", port).apply()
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
            listOf(status, switch, resolutionButton, orientationButton, portInput, apply,
                portStatus, frameStatus).forEach { addView(it) }
        }
        controls = ScrollView(this).apply { addView(column) }
        root = LinearLayout(this).apply {
            addView(controls)
            addView(preview)
        }
        arrange()
        setContentView(root)
        startServer(prefs.getInt("port", 8080))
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
        preview.post { preview.display?.let { analysis?.targetRotation = it.rotation } }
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

    /** Starts a server on the new port before stopping the old one, so a failure keeps the stream. */
    private fun startServer(port: Int): Boolean {
        val old = server
        if (old?.port == port) return true
        return try {
            server = MjpegServer(port).also { it.start() }
            old?.stop()
            portStatus.text = "Streaming on port $port: adb forward tcp:$port tcp:$port"
            true
        } catch (e: IOException) {
            val kept = old?.let { ", still on ${it.port}" } ?: ""
            portStatus.text = "Cannot use port $port$kept: ${e.message}"
            false
        }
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
                    .setTargetRotation(preview.display?.rotation ?: Surface.ROTATION_0)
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
        val upright = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, rotation, true)
        val jpeg = ByteArrayOutputStream()
        upright.compress(Bitmap.CompressFormat.JPEG, 80, jpeg)
        server?.publish(jpeg.toByteArray())
        val size = "${upright.width}x${upright.height}"
        if (size != frameSize) {
            frameSize = size
            runOnUiThread { frameStatus.text = "Sending $size" }
        }
        // Large frames would otherwise pile up until the next garbage collection.
        if (upright !== raw) upright.recycle()
        raw.recycle()
    }

    override fun onDestroy() {
        server?.stop()
        analyzerThread.shutdown()
        super.onDestroy()
    }
}
