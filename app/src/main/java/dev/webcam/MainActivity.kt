package dev.webcam

import android.Manifest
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
        val prefs = getPreferences(MODE_PRIVATE)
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
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(status)
            addView(switch)
            addView(portInput)
            addView(apply)
            addView(portStatus)
            addView(preview, LinearLayout.LayoutParams(-1, 0, 1f))
        })
        startServer(prefs.getInt("port", 8080))
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            startCamera()
        else permission.launch(Manifest.permission.CAMERA)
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
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(analyzerThread, ::forward)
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
    }

    override fun onDestroy() {
        server?.stop()
        analyzerThread.shutdown()
        super.onDestroy()
    }
}
