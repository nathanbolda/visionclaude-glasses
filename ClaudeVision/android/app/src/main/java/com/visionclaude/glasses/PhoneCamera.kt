package com.visionclaude.glasses

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import android.util.Size
import java.util.concurrent.Executors
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * The phone's back camera, used instead of the glasses when Camera is set to Phone.
 * It runs only while the app's main screen shows its preview (Android doesn't let a
 * background app use the camera), so point the phone at what you're asking about.
 */
class PhoneCamera(private val context: Context) {

    private var provider: ProcessCameraProvider? = null
    private var capture: ImageCapture? = null
    /** Bumped on every bind/unbind, so a slow start can't bind after the preview has gone. */
    private var generation = 0
    /** Photos are decoded off the main thread so the screen doesn't stutter. */
    private val photoExecutor = Executors.newSingleThreadExecutor()

    val isReady: Boolean get() = capture != null

    /** Starts the camera with a live preview; called by the preview on screen. */
    fun bind(owner: LifecycleOwner, view: PreviewView) {
        val myGeneration = ++generation
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (myGeneration != generation) return@addListener // preview left the screen meanwhile
            val p = runCatching { future.get() }.getOrNull() ?: return@addListener
            provider = p
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(view.surfaceProvider) }
            // ~1280x960 is plenty for Claude and avoids decoding 12+ MP photos.
            val cap = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setResolutionStrategy(
                            ResolutionStrategy(Size(1280, 960), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
                        )
                        .build(),
                )
                .build()
            runCatching {
                p.unbindAll()
                p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, cap)
                capture = cap
            }.onFailure { Log.w(TAG, "camera failed to start: ${it.message}") }
        }, ContextCompat.getMainExecutor(context))
    }

    /** Stops the camera when the preview leaves the screen. */
    fun unbind() {
        generation++
        capture = null
        provider?.unbindAll()
    }

    /** One JPEG from the back camera, ~1280 px on the long side, or null. */
    suspend fun takePhoto(): ByteArray? {
        val cap = capture ?: return null
        val bitmap = suspendCancellableCoroutine<Bitmap?> { cont ->
            cap.takePicture(
                photoExecutor,
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        val b = runCatching { upright(image) }.getOrNull()
                        image.close()
                        if (cont.isActive) cont.resume(b)
                    }
                    override fun onError(exception: ImageCaptureException) {
                        Log.w(TAG, "photo failed: ${exception.message}")
                        if (cont.isActive) cont.resume(null)
                    }
                },
            )
        } ?: return null
        return withContext(Dispatchers.Default) {
            val longest = maxOf(bitmap.width, bitmap.height)
            val scaled = if (longest > 1280) {
                val f = 1280f / longest
                Bitmap.createScaledBitmap(bitmap, (bitmap.width * f).toInt(), (bitmap.height * f).toInt(), true)
            } else bitmap
            ByteArrayOutputStream().use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
                out.toByteArray()
            }
        }
    }

    private fun upright(image: ImageProxy): Bitmap {
        val b = image.toBitmap()
        val deg = image.imageInfo.rotationDegrees
        if (deg == 0) return b
        return Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(deg.toFloat()) }, true)
    }

    private companion object { const val TAG = "PhoneCamera" }
}
