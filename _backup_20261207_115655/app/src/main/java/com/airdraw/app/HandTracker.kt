package com.airdraw.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult

/** Wraps MediaPipe HandLandmarker in LIVE_STREAM mode (fully on-device, CPU). */
class HandTracker(context: Context, private val listener: Listener) {

    interface Listener {
        /** landmarks == null means no hand visible. Called on a background thread. */
        fun onResults(landmarks: List<NormalizedLandmark>?, imageWidth: Int, imageHeight: Int)
        fun onError(message: String)
    }

    private var landmarker: HandLandmarker? = null

    init {
        try {
            val base = BaseOptions.builder()
                .setModelAssetPath(MODEL_FILE)
                .setDelegate(Delegate.CPU)
                .build()
            val options = HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(base)
                .setNumHands(1)
                .setMinHandDetectionConfidence(0.5f)
                .setMinHandPresenceConfidence(0.5f)
                .setMinTrackingConfidence(0.5f)
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setResultListener(this::onLandmarkerResult)
                .setErrorListener(this::onLandmarkerError)
                .build()
            landmarker = HandLandmarker.createFromOptions(context, options)
        } catch (e: Exception) {
            listener.onError("Model load failed: ${e.message}")
        }
    }

    /**
     * Converts the camera frame (RGBA_8888) to an upright, optionally mirrored bitmap and
     * sends it to MediaPipe. Mirroring here means landmark x already matches the mirrored
     * front-camera preview, so no extra flipping is needed later.
     */
    fun detect(imageProxy: ImageProxy, mirror: Boolean) {
        val lm = landmarker
        if (lm == null) {
            imageProxy.close()
            return
        }
        val frameTime = SystemClock.uptimeMillis()
        val width = imageProxy.width
        val height = imageProxy.height
        val rotation = imageProxy.imageInfo.rotationDegrees.toFloat()

        val rowStridePixels = imageProxy.planes[0].rowStride / 4
        val raw = Bitmap.createBitmap(rowStridePixels, height, Bitmap.Config.ARGB_8888)
        imageProxy.use { raw.copyPixelsFromBuffer(it.planes[0].buffer) }

        val matrix = Matrix().apply {
            postRotate(rotation)
            if (mirror) postScale(-1f, 1f, width / 2f, height / 2f)
        }
        // Crops away any row padding and applies rotation/mirror in one step.
        val upright = Bitmap.createBitmap(raw, 0, 0, width, height, matrix, true)
        raw.recycle()

        lm.detectAsync(BitmapImageBuilder(upright).build(), frameTime)
    }

    private fun onLandmarkerResult(result: HandLandmarkerResult, input: MPImage) {
        listener.onResults(result.landmarks().firstOrNull(), input.width, input.height)
    }

    private fun onLandmarkerError(error: RuntimeException) {
        listener.onError(error.message ?: "Unknown MediaPipe error")
    }

    fun close() {
        landmarker?.close()
        landmarker = null
    }

    companion object {
        private const val MODEL_FILE = "hand_landmarker.task"
    }
}
