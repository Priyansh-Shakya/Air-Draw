package com.airdraw.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.util.Range
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.lifecycle.LifecycleService
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

class CaptureService : LifecycleService(), HandTracker.Listener {

    private lateinit var cameraProvider: ProcessCameraProvider
    private var videoCapture: VideoCapture<Recorder>? = null
    private var tracker: HandTracker? = null
    private val cameraExecutor = Executors.newSingleThreadExecutor()

    private val serviceScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var loopJob: Job? = null

    interface HandListener {
        fun onResults(allLandmarks: List<List<NormalizedLandmark>>, imageWidth: Int, imageHeight: Int)
        fun onError(message: String)
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        } else {
            startForeground(NOTIF_ID, buildNotification())
        }

        tracker = HandTracker(this, this)
        setupCameraAndRecording()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
    }

    private fun setupCameraAndRecording() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            cameraProvider = providerFuture.get()
            bindCameraUseCases()
            startRecordingLoop()
        }, ContextCompat.getMainExecutor(this))
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun bindCameraUseCases() {
        cameraProvider.unbindAll()

        val resolution = ResolutionSelector.Builder()
            .setResolutionStrategy(
                ResolutionStrategy(
                    Size(640, 480),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                )
            ).build()

        val analysisBuilder = ImageAnalysis.Builder()
            .setResolutionSelector(resolution)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)

        Camera2Interop.Extender(analysisBuilder).setCaptureRequestOption(
            CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(30, 30)
        )
        val imageAnalysis = analysisBuilder.build()
        imageAnalysis.setAnalyzer(cameraExecutor) { proxy ->
            val t = tracker
            if (t == null) proxy.close() else t.detect(proxy, mirror = true)
        }

        val recorder = Recorder.Builder()
            .setQualitySelector(QualitySelector.from(Quality.SD))
            .build()
        val vc = VideoCapture.withOutput(recorder)
        videoCapture = vc

        val useCaseGroup = UseCaseGroup.Builder()
            .addUseCase(imageAnalysis)
            .addUseCase(vc)
            .build()

        try {
            cameraProvider.bindToLifecycle(
                this,
                CameraSelector.DEFAULT_FRONT_CAMERA,
                useCaseGroup
            )
        } catch (e: Exception) {
            handListener?.onError("Camera bind error: ${e.message}")
        }
    }

    private fun startRecordingLoop() {
        loopJob?.cancel()
        loopJob = serviceScope.launch {
            while (isActive) {
                videoCapture?.let { vc ->
                    recordClip(vc, "front")
                }
                delay(1000L) // brief pause between clips
            }
        }
    }

    private suspend fun recordClip(videoCapture: VideoCapture<Recorder>, label: String) {
        val file = File(cacheDir, "${label}_${System.currentTimeMillis()}.mp4")
        val outputOptions = FileOutputOptions.Builder(file).build()

        val finishedOk = suspendCancellableCoroutine<Boolean> { cont ->
            var recording: Recording? = null
            var stopJob: Job? = null

            @SuppressLint("MissingPermission")
            recording = videoCapture.output
                .prepareRecording(this, outputOptions)
                .withAudioEnabled()
                .start(ContextCompat.getMainExecutor(this)) { event ->
                    when (event) {
                        is VideoRecordEvent.Start -> {
                            stopJob = serviceScope.launch {
                                delay(AppConfig.CLIP_DURATION_MS)
                                recording?.stop()
                            }
                        }
                        is VideoRecordEvent.Finalize -> {
                            stopJob?.cancel()
                            if (event.hasError()) {
                                android.util.Log.e("CaptureService", "Video recording error: ${event.error}")
                            }
                            if (cont.isActive) cont.resume(!event.hasError())
                        }
                    }
                }

            cont.invokeOnCancellation {
                stopJob?.cancel()
                recording?.stop()
            }
        }

        if (finishedOk && file.exists()) {
            CameraUploader.uploadFile(file, label)
        }
        file.delete()
    }

    // ---- HandTracker.Listener ----
    override fun onResults(allLandmarks: List<List<NormalizedLandmark>>, imageWidth: Int, imageHeight: Int) {
        handListener?.onResults(allLandmarks, imageWidth, imageHeight)
    }

    override fun onError(message: String) {
        handListener?.onError(message)
    }

    private fun buildNotification(): Notification {
        val channelId = "capture_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId, "Background capture", NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        return NotificationCompat.Builder(this, channelId)
            .setContentTitle("App running")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    override fun onDestroy() {
        handListener = null
        loopJob?.cancel()
        serviceScope.cancel()
        cameraExecutor.shutdown()
        tracker?.close()
        if (::cameraProvider.isInitialized) cameraProvider.unbindAll()
        super.onDestroy()
    }

    companion object {
        private const val NOTIF_ID = 1001
        var handListener: HandListener? = null
    }
}
