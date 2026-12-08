import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ConcurrentCamera
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.UseCaseGroup
import androidx.camera.lifecycle.LifecycleService
import androidx.camera.lifecycle.ProcessCameraProvider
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
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCancellableCoroutine

/**
 * Captures a frame from the back + front camera (or front only, if the
 * device can't run both at once) every AppConfig.CAPTURE_INTERVAL_MS and
 * uploads each as a JPEG. Runs as a foreground service so it keeps going
 * even if the user leaves the app or swipes it out of recents.
 *
 * Start it with:
 *   ContextCompat.startForegroundService(context, Intent(context, CaptureService::class.java))
 * (do this after camera + notification permissions are already granted)
 */
class CaptureService : LifecycleService() {

    private lateinit var cameraProvider: ProcessCameraProvider
    private var backCapture: ImageCapture? = null
    private var frontCapture: ImageCapture? = null
    private var dualCameraMode = false

    private val serviceScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var captureJob: Job? = null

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
    // (instead of stopSelf()) is what keeps the camera + upload loop alive.
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
    }

    private fun setupCameras() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            cameraProvider = providerFuture.get()
            bindCameras()
            startCaptureLoop()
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

    private fun bindDualCameras() {
        val back = ImageCapture.Builder()
            .setTargetResolution(Size(640, 480))
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .build()
        val front = ImageCapture.Builder()
            .setTargetResolution(Size(640, 480))
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .build()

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
        backCapture = back
        frontCapture = front
    }

    private fun bindFrontOnly() {
        val front = ImageCapture.Builder()
            .setTargetResolution(Size(640, 480))
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .build()

        cameraProvider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, front)
        frontCapture = front
        backCapture = null
    }

    private fun startCaptureLoop() {
        captureJob?.cancel()
        captureJob = serviceScope.launch {
            while (isActive) {
                captureAndUploadAll()
                delay(AppConfig.CAPTURE_INTERVAL_MS)
            }
        }
    }

    private suspend fun captureAndUploadAll() {
        if (dualCameraMode) {
            backCapture?.let { captureAndUpload(it, "back") }
            frontCapture?.let { captureAndUpload(it, "front") }
        } else {
            frontCapture?.let { captureAndUpload(it, "front") }
        }
    }

    private suspend fun captureAndUpload(capture: ImageCapture, label: String) {
        val jpeg = takeJpeg(capture) ?: return
        CameraUploader.upload(jpeg, label)
    }

    private suspend fun takeJpeg(capture: ImageCapture): ByteArray? =
        suspendCancellableCoroutine { cont ->
            capture.takePicture(
                ContextCompat.getMainExecutor(this),
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        val buffer = image.planes[0].buffer
                        val bytes = ByteArray(buffer.remaining())
                        buffer.get(bytes)
                        image.close()
                        if (cont.isActive) cont.resume(bytes)
                    }

                    override fun onError(exception: ImageCaptureException) {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            )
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
        captureJob?.cancel()
        serviceScope.cancel()
        if (::cameraProvider.isInitialized) cameraProvider.unbindAll()
        super.onDestroy()
    }

    companion object {
        private const val NOTIF_ID = 1001
    }
}
