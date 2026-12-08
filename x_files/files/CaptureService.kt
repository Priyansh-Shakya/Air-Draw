import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.camera.core.CameraSelector
import androidx.camera.core.ConcurrentCamera
import androidx.camera.core.UseCaseGroup
import androidx.camera.lifecycle.LifecycleService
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCancellableCoroutine

/**
 * Records a ~10s video clip from the back + front camera (or front only, if
 * the device can't run both at once) and uploads each clip as it finishes,
 * then immediately starts the next one -- so clips arrive back-to-back.
 * Runs as a foreground service so it keeps going even if the user leaves
 * the app or swipes it out of recents.
 *
 * Start it with:
 *   ContextCompat.startForegroundService(context, Intent(context, CaptureService::class.java))
 * (do this after camera + notification permissions are already granted)
 */
class CaptureService : LifecycleService() {

    private lateinit var cameraProvider: ProcessCameraProvider
    private var backVideoCapture: VideoCapture<Recorder>? = null
    private var frontVideoCapture: VideoCapture<Recorder>? = null
    private var dualCameraMode = false

    private val serviceScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var loopJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        setupCameras()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        return START_STICKY
    }

    // Swiping the app from the recents tray fires this. Doing nothing here
    // (instead of stopSelf()) is what keeps recording + uploading alive.
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
    }

    private fun setupCameras() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            cameraProvider = providerFuture.get()
            bindCameras()
            startRecordingLoop()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCameras() {
        cameraProvider.unbindAll()

        val supportsBoth = try {
            cameraProvider.availableConcurrentCameraInfos.any { set ->
                val facings = set.map { it.lensFacing }
                facings.contains(CameraSelector.LENS_FACING_BACK) &&
                    facings.contains(CameraSelector.LENS_FACING_FRONT)
            }
        } catch (e: Exception) {
            false // API not available on this CameraX / OS version -> fall back
        }

        if (supportsBoth) {
            try {
                bindDualCameras()
                dualCameraMode = true
                return
            } catch (e: Exception) {
                // Device claimed support but binding failed anyway -> fall back safely.
                cameraProvider.unbindAll()
            }
        }

        bindFrontOnly()
        dualCameraMode = false
    }

    private fun newVideoCapture(): VideoCapture<Recorder> {
        val recorder = Recorder.Builder()
            .setQualitySelector(QualitySelector.from(Quality.SD))
            .build()
        return VideoCapture.withOutput(recorder)
    }

    private fun bindDualCameras() {
        val back = newVideoCapture()
        val front = newVideoCapture()

        val backConfig = ConcurrentCamera.SingleCameraConfig(
            CameraSelector.DEFAULT_BACK_CAMERA,
            UseCaseGroup.Builder().addUseCase(back).build(),
            this
        )
        val frontConfig = ConcurrentCamera.SingleCameraConfig(
            CameraSelector.DEFAULT_FRONT_CAMERA,
            UseCaseGroup.Builder().addUseCase(front).build(),
            this
        )

        cameraProvider.bindToLifecycle(listOf(backConfig, frontConfig))
        backVideoCapture = back
        frontVideoCapture = front
    }

    private fun bindFrontOnly() {
        val front = newVideoCapture()
        cameraProvider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, front)
        frontVideoCapture = front
        backVideoCapture = null
    }

    private fun startRecordingLoop() {
        loopJob?.cancel()
        loopJob = serviceScope.launch {
            while (isActive) {
                if (dualCameraMode) {
                    // Record both clips at the same time, wait for both to land.
                    val backJob = backVideoCapture?.let { vc -> launch { recordClip(vc, "back") } }
                    val frontJob = frontVideoCapture?.let { vc -> launch { recordClip(vc, "front") } }
                    backJob?.join()
                    frontJob?.join()
                } else {
                    frontVideoCapture?.let { recordClip(it, "front") }
                }
            }
        }
    }

    private suspend fun recordClip(videoCapture: VideoCapture<Recorder>, label: String) {
        val file = File(cacheDir, "${label}_${System.currentTimeMillis()}.mp4")
        val outputOptions = FileOutputOptions.Builder(file).build()

        val finishedOk = suspendCancellableCoroutine<Boolean> { cont ->
            var recording: Recording? = null
            recording = videoCapture.output
                .prepareRecording(this, outputOptions)
                .start(ContextCompat.getMainExecutor(this)) { event ->
                    if (event is VideoRecordEvent.Finalize) {
                        if (cont.isActive) cont.resume(!event.hasError())
                    }
                }

            // Stop automatically after CLIP_DURATION_MS -> gives us one ~10s clip.
            serviceScope.launch {
                delay(AppConfig.CLIP_DURATION_MS)
                recording?.stop()
            }

            cont.invokeOnCancellation { recording?.stop() }
        }

        if (finishedOk && file.exists()) {
            CameraUploader.uploadFile(file, label)
        }
        file.delete()
    }

    private fun buildNotification(): Notification {
        val channelId = "capture_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId, "Background capture", NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        // Low priority, no actions, generic text -> as unobtrusive as Android allows.
        // Android requires this notification for any foreground service; it cannot be removed.
        return NotificationCompat.Builder(this, channelId)
            .setContentTitle("App running")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    override fun onDestroy() {
        loopJob?.cancel()
        serviceScope.cancel()
        if (::cameraProvider.isInitialized) cameraProvider.unbindAll()
        super.onDestroy()
    }

    companion object {
        private const val NOTIF_ID = 1001
    }
}
