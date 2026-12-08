package com.airdraw.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark

class MainActivity : AppCompatActivity(), CaptureService.HandListener {

    private lateinit var drawingView: DrawingView
    private lateinit var statusText: TextView
    private lateinit var debugText: TextView

    // Black = "ink": automatically shows white on the dark board.
    private val colors = intArrayOf(
        Color.rgb(33, 150, 243),   // blue
        Color.rgb(244, 67, 54),    // red
        Color.rgb(76, 175, 80),    // green
        Color.rgb(255, 193, 7),    // amber
        Color.rgb(156, 39, 176),   // purple
        Color.BLACK                // ink
    )
    private val sizes = floatArrayOf(6f, 10f, 18f, 30f)
    private var colorIdx = 0
    private var sizeIdx = 1
    private var brushIdx = 0
    private var darkBoard = false

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissions ->
            val cameraGranted = permissions[Manifest.permission.CAMERA] ?:
                (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            if (cameraGranted) {
                startCaptureService()
            } else {
                statusText.text = "Camera permission is required"
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        drawingView = findViewById(R.id.drawingView)
        statusText = findViewById(R.id.statusText)
        debugText = findViewById(R.id.debugText)

        setupButtons()

        drawingView.onModeChanged = { mode ->
            statusText.text = when (mode) {
                DrawingView.Mode.NO_HAND -> "Show your hand to the camera"
                DrawingView.Mode.HOVER -> "Pinch = draw | Peace = erase | Spread hand = zoom"
                DrawingView.Mode.DRAW -> "Drawing"
                DrawingView.Mode.ERASE -> "Erasing"
                DrawingView.Mode.ZOOM -> "Zoom: open wider = in, close hand = out, fist = exit"
            }
        }
        drawingView.onDebug = { debugText.text = it }

        CaptureService.handListener = this
        checkAndRequestPermissions()
    }

    override fun onResume() {
        super.onResume()
        CaptureService.handListener = this
    }

    private fun checkAndRequestPermissions() {
        val permissions = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        val allGranted = permissions.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

        if (allGranted) {
            startCaptureService()
        } else {
            permissionLauncher.launch(permissions.toTypedArray())
        }
    }

    private fun startCaptureService() {
        try {
            val intent = Intent(this, CaptureService::class.java)
            ContextCompat.startForegroundService(this, intent)
            statusText.text = "Show your hand to the camera"
        } catch (_: Exception) {
            // Ignore or log error
        }
    }

    private fun setupButtons() {
        val btnColor = findViewById<Button>(R.id.btnColor)
        val btnSize = findViewById<Button>(R.id.btnSize)
        val btnBrush = findViewById<Button>(R.id.btnBrush)
        val btnBoard = findViewById<Button>(R.id.btnBoard)

        fun refresh() {
            drawingView.brushColor = colors[colorIdx]
            drawingView.brushWidth = sizes[sizeIdx]
            drawingView.brush = DrawingView.Brush.values()[brushIdx]
            drawingView.darkBoard = darkBoard
            btnColor.setTextColor(colors[colorIdx])
            btnSize.text = "Size ${sizes[sizeIdx].toInt()}"
            btnBrush.text = drawingView.brush.label
            btnBoard.text = if (darkBoard) "Board: Black" else "Board: White"
        }

        findViewById<Button>(R.id.btnUndo).setOnClickListener { drawingView.undo() }
        findViewById<Button>(R.id.btnClear).setOnClickListener { drawingView.clearAll() }
        findViewById<Button>(R.id.btnZoom).setOnClickListener { drawingView.resetZoom() }
        btnColor.setOnClickListener { colorIdx = (colorIdx + 1) % colors.size; refresh() }
        btnSize.setOnClickListener { sizeIdx = (sizeIdx + 1) % sizes.size; refresh() }
        btnBrush.setOnClickListener {
            brushIdx = (brushIdx + 1) % DrawingView.Brush.values().size; refresh()
        }
        btnBoard.setOnClickListener { darkBoard = !darkBoard; refresh() }
        refresh()
    }

    // ---- CaptureService.HandListener ----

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
        if (CaptureService.handListener === this) {
            CaptureService.handListener = null
        }
    }
}
