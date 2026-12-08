package com.airdraw.app

import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

object CameraUploader {

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS) // video clips are bigger than a single JPEG
        .build()

    /**
     * Uploads one ~10s video clip. cameraLabel is "front" or "back" so the
     * server can tell the two streams apart (sent as a query param).
     * Failures are swallowed on purpose -- a dropped clip should never
     * crash or stall the recording loop.
     */
    suspend fun uploadFile(file: File, cameraLabel: String) {
        val url = "${AppConfig.SERVER_URL}?cam=$cameraLabel"
        val body = file.asRequestBody("video/mp4".toMediaType())
        val request = Request.Builder()
            .url(url)
            .addHeader("X-API-Key", AppConfig.API_KEY)
            .post(body)
            .build()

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
