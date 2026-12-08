import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCancellableCoroutine

object CameraUploader {

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    /**
     * Uploads one JPEG frame. cameraLabel is "front" or "back" so the server
     * can tell the two streams apart (sent as a query param).
     * Failures are swallowed on purpose -- a dropped frame every 10s should
     * never crash or stall the capture loop.
     */
    suspend fun upload(jpeg: ByteArray, cameraLabel: String) {
        val url = "${AppConfig.SERVER_URL}?cam=$cameraLabel"
        val body = jpeg.toRequestBody("image/jpeg".toMediaType())
        val request = Request.Builder().url(url).post(body).build()

        suspendCancellableCoroutine<Unit> { cont ->
            val call = client.newCall(request)
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(Unit)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.close()
                    if (cont.isActive) cont.resume(Unit)
                }
            })
            cont.invokeOnCancellation { call.cancel() }
        }
    }
}
