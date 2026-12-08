package com.airdraw.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.util.Size
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity(), HandTracker.Listener {

    private lateinit var previewView: PreviewView
    private lateinit var drawingView: DrawingView
    private lateinit var statusText: TextView
    private lateinit var cameraExecutor: ExecutorService
    private var tracker: HandTracker? = null
    private var usingFrontCamera = true

    private val colors = intArrayOf(
        Color.rgb(33, 150, 243),   // blue
        Color.rgb(244, 67, 54),    // red
        Color.rgb(76, 175, 80),    // green
        Color.rgb(255, 193, 7),    // amber
        Color.rgb(156, 39, 176),   // purple
        Color.rgb(0, 0, 0)         // black
    )
    private val sizes = floatArrayOf(6f, 10f, 18f, 30f)
    private val cameraAlphas = floatArrayOf(1f, 0.35f, 0f)
    private var colorIdx = 0
    private var sizeIdx = 1
    private var brushIdx = 0
    private var camIdx = 0

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera() else statusText.text = "Camera permission is required"
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        previewView = findViewById(R.id.previewView)
        drawingView = findViewById(R.id.drawingView)
        statusText = findViewById(R.id.statusText)
        cameraExecutor = Executors.newSingleThreadExecutor()

        setupButtons()

        drawingView.onModeChanged = { mode ->
            statusText.text = when (mode) {
                DrawingView.Mode.NO_HAND -> "Show your hand"
                DrawingView.Mode.HOVER -> "Hover  (pinch to draw, peace sign to erase)"
                DrawingView.Mode.DRAW -> "Drawing"
                DrawingView.Mode.ERASE -> "Erasing"
            }
        }

        tracker = HandTracker(this, this)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) startCamera() else permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    private fun setupButtons() {
        val btnColor = findViewById<Button>(R.id.btnColor)
        val btnSize = findViewById<Button>(R.id.btnSize)
        val btnBrush = findViewById<Button>(R.id.btnBrush)
        val btnCamera = findViewById<Button>(R.id.btnCamera)

        fun refresh() {
            drawingView.brushColor = colors[colorIdx]
            drawingView.brushWidth = sizes[sizeIdx]
            drawingView.brush = DrawingView.Brush.values()[brushIdx]
            previewView.alpha = cameraAlphas[camIdx]
            btnColor.setTextColor(colors[colorIdx])
            btnSize.text = "Size ${sizes[sizeIdx].toInt()}"
            btnBrush.text = drawingView.brush.label
            btnCamera.text = "Cam ${(cameraAlphas[camIdx] * 100).toInt()}%"
        }

        findViewById<Button>(R.id.btnUndo).setOnClickListener { drawingView.undo() }
        findViewById<Button>(R.id.btnClear).setOnClickListener { drawingView.clearAll() }
        btnColor.setOnClickListener { colorIdx = (colorIdx + 1) % colors.size; refresh() }
        btnSize.setOnClickListener { sizeIdx = (sizeIdx + 1) % sizes.size; refresh() }
        btnBrush.setOnClickListener {
            brushIdx = (brushIdx + 1) % DrawingView.Brush.values().size; refresh()
        }
        btnCamera.setOnClickListener { camIdx = (camIdx + 1) % cameraAlphas.size; refresh() }
        refresh()
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()

            val preview = Preview.Builder().build()
                .also { it.setSurfaceProvider(previewView.surfaceProvider) }

            val resolution = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(640, 480),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                    )
                ).build()

            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(resolution)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()

            usingFrontCamera = provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)
            val selector = if (usingFrontCamera) CameraSelector.DEFAULT_FRONT_CAMERA
            else CameraSelector.DEFAULT_BACK_CAMERA

            analysis.setAnalyzer(cameraExecutor) { proxy ->
                val t = tracker
                if (t == null) proxy.close() else t.detect(proxy, mirror = usingFrontCamera)
            }

            try {
                provider.unbindAll()
                provider.bindToLifecycle(this, selector, preview, analysis)
            } catch (e: Exception) {
                statusText.text = "Camera error: ${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    // ---- HandTracker.Listener (background thread -> hop to UI thread) ----

    override fun onResults(landmarks: List<NormalizedLandmark>?, imageWidth: Int, imageHeight: Int) {
        runOnUiThread {
            if (landmarks == null) drawingView.onHandLost()
            else drawingView.onHand(landmarks, imageWidth, imageHeight)
        }
    }

    override fun onError(message: String) {
        runOnUiThread { statusText.text = message }
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
        tracker?.close()
    }
}
