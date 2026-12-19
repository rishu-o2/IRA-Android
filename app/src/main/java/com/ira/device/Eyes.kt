package com.ira.device

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * IRA's eyes: "IRA, what is this?" takes one photo with the back camera (no tap needed) and asks
 * the brain about it. The photo is sent to the owner's brain, which passes it to Gemini to be
 * described; it isn't saved on the phone. Android only lets an app use the camera while it is on
 * screen, so IRA comes to the front for the moment it looks.
 */
object Eyes {
    /** A question waiting for a photo; the IRA screen takes it when it is showing. */
    val pending = MutableStateFlow<String?>(null)

    private val http = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    private const val TAG = "IRA-eyes"

    fun ask(context: Context, question: String) {
        pending.value = question.ifBlank { "What is this?" }
        if (!IraLink.appVisible) context.startActivity(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }

    /** The brain address for a photo question: ws(s)://host/v1/device -> http(s)://host/v1/see. */
    fun seeUrl(deviceUrl: String): String? = Speaker.speakUrl(deviceUrl)?.removeSuffix("/speak")?.plus("/see")

    /** Take a photo and ask the brain [question] about it; always returns something to say. */
    suspend fun look(context: Context, question: String): String {
        val photo = capture(context) ?: return "I couldn't use the camera just now."
        val settings = DeviceSettings(context)
        val url = seeUrl(IraLink.link?.activeUrl ?: settings.url) ?: return "I'm not paired with my brain."
        return withContext(Dispatchers.IO) {
            runCatching {
                val body = JSONObject().put("text", question.take(500)).put("device_id", settings.deviceId)
                    .put("image", Base64.encodeToString(photo, Base64.NO_WRAP))
                val request = Request.Builder().url(url).header("Authorization", "Bearer ${settings.token}")
                    .post(body.toString().toRequestBody("application/json".toMediaType())).build()
                http.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) "My brain couldn't look at that (${response.code})."
                    else JSONObject(response.body?.string().orEmpty()).optString("reply").ifBlank { "I couldn't make that out." }
                }
            }.getOrElse { Log.w(TAG, "see failed", it); "I couldn't reach my brain to look at that." }
        }
    }

    /**
     * One JPEG from the back camera, about 1280 pixels wide, or null. The first frames are thrown
     * away so exposure and focus can settle; gives up after 6 seconds.
     */
    @SuppressLint("MissingPermission")  // the caller checks CAMERA
    suspend fun capture(context: Context): ByteArray? = suspendCancellableCoroutine { continuation ->
        val manager = context.getSystemService(CameraManager::class.java)
        val thread = HandlerThread("ira-eyes").apply { start() }
        val handler = Handler(thread.looper)
        var device: CameraDevice? = null
        var reader: ImageReader? = null
        var finished = false
        fun finish(photo: ByteArray?) {
            if (finished) return
            finished = true
            runCatching { device?.close() }
            runCatching { reader?.close() }
            thread.quitSafely()
            if (continuation.isActive) continuation.resume(photo)
        }
        try {
            val id = manager.cameraIdList.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: manager.cameraIdList.firstOrNull() ?: return@suspendCancellableCoroutine finish(null)
            val traits = manager.getCameraCharacteristics(id)
            val sizes = traits.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.JPEG)
            val size = sizes?.minByOrNull { abs(it.width - 1280) } ?: return@suspendCancellableCoroutine finish(null)
            val images = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2).also { reader = it }
            var frames = 0
            images.setOnImageAvailableListener({ source ->
                val image = source.acquireLatestImage() ?: return@setOnImageAvailableListener
                frames++
                if (frames >= 6 && !finished) {
                    val buffer = image.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
                    image.close()
                    finish(bytes)
                } else image.close()
            }, handler)
            handler.postDelayed({ finish(null) }, 6_000)
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    device = camera
                    @Suppress("DEPRECATION")
                    camera.createCaptureSession(listOf(images.surface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            runCatching {
                                val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                    addTarget(images.surface)
                                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                                    set(CaptureRequest.JPEG_ORIENTATION, traits.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90)
                                    set(CaptureRequest.JPEG_QUALITY, 80.toByte())
                                }.build()
                                session.setRepeatingRequest(request, null, handler)
                            }.onFailure { finish(null) }
                        }
                        override fun onConfigureFailed(session: CameraCaptureSession) = finish(null)
                    }, handler)
                }
                override fun onDisconnected(camera: CameraDevice) = finish(null)
                override fun onError(camera: CameraDevice, error: Int) = finish(null)
            }, handler)
        } catch (e: Exception) {
            Log.w(TAG, "camera failed", e)
            finish(null)
        }
        continuation.invokeOnCancellation { finish(null) }
    }
}
