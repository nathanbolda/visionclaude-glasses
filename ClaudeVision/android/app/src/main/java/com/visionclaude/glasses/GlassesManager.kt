package com.visionclaude.glasses

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import com.meta.wearable.dat.camera.Camera
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.types.PhotoData
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.StreamState
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.core.types.RegistrationState
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Meta glasses through Meta's Wearables Device Access Toolkit (via the Meta AI app):
 * registration, one device session, the capture button, and photos on demand.
 *
 * The camera is off until a photo is needed, then stays on for [CAMERA_IDLE_MS] so
 * follow-up questions are quick, then turns off again to save the glasses' battery.
 */
class GlassesManager(private val context: Context, private val scope: CoroutineScope) {

    data class Status(
        val initialized: Boolean = false,
        val registration: RegistrationState = RegistrationState.UNAVAILABLE,
        val session: DeviceSessionState? = null,
        val cameraOn: Boolean = false,
        val message: String = "",
    ) {
        val isRegistered: Boolean get() = registration == RegistrationState.REGISTERED
        val isReady: Boolean get() = session == DeviceSessionState.STARTED
    }

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    /** Capture button: single press = talk, double press = look and talk. */
    var onButton: ((look: Boolean) -> Unit)? = null

    private var session: DeviceSession? = null
    private var sessionJobs = mutableListOf<Job>()
    private val inputs = GlassesInputs(scope) { look -> onButton?.invoke(look) }
    private var camera: Camera? = null
    private var cameraOffJob: Job? = null
    /** One camera start at a time ("look" prewarm and the photo can overlap). */
    private val cameraLock = Mutex()
    private var wantSession = false

    /** Call once Android's Bluetooth permission has been granted. */
    fun initialize() {
        if (_status.value.initialized) return
        var failed: String? = null
        Wearables.initialize(context).onFailure { error, _ -> failed = error.description }
        if (failed != null) {
            setMessage("Glasses SDK didn't start: $failed")
            return
        }
        _status.value = _status.value.copy(initialized = true)
        scope.launch {
            Wearables.registrationState.collect { reg ->
                _status.value = _status.value.copy(registration = reg)
                if (reg == RegistrationState.REGISTERED && wantSession) startSession()
            }
        }
        scope.launch {
            Wearables.devices.collect { devices ->
                // Glasses came back (switched on, unfolded): restart the session if it ended.
                if (devices.isNotEmpty() && wantSession && session == null && _status.value.isRegistered) startSession()
            }
        }
    }

    /** Opens Meta AI to approve this app for your glasses. */
    fun register(activity: Activity) {
        if (!_status.value.initialized) initialize()
        Wearables.startRegistration(activity)
    }

    fun unregister(activity: Activity) {
        wantSession = false // don't let the stopped session restart itself
        stopSession()
        Wearables.startUnregistration(activity)
    }

    fun start() {
        wantSession = true
        if (_status.value.isRegistered) startSession()
    }

    fun stop() {
        wantSession = false
        stopSession()
    }

    private fun startSession() {
        if (session != null || !_status.value.initialized) return
        Wearables.createSession(AutoDeviceSelector())
            .onSuccess { created ->
                session = created
                // Subscribe before start() so no transition is missed.
                sessionJobs += scope.launch {
                    created.state.collect { state ->
                        _status.value = _status.value.copy(session = state)
                        when (state) {
                            DeviceSessionState.STARTED -> inputs.attach(created)
                            DeviceSessionState.STOPPED -> onSessionStopped(created)
                            else -> Unit
                        }
                    }
                }
                sessionJobs += scope.launch {
                    created.errors.collect { error -> setMessage(error.description) }
                }
                created.start()
            }
            .onFailure { error, _ -> setMessage("Couldn't start glasses session: ${error.description}") }
    }

    private fun onSessionStopped(stopped: DeviceSession) {
        if (session !== stopped) return
        // STOPPED is terminal: drop everything and make a new session next time.
        inputs.detach()
        camera = null
        cameraOffJob?.cancel()
        sessionJobs.forEach { it.cancel() }
        sessionJobs.clear()
        session = null
        _status.value = _status.value.copy(session = DeviceSessionState.STOPPED, cameraOn = false)
        if (wantSession) scope.launch {
            delay(5_000)
            if (wantSession && session == null && _status.value.isRegistered) startSession()
        }
    }

    private fun stopSession() {
        val s = session ?: return
        stopCamera()
        inputs.detach()
        s.stop() // the state collector finishes cleanup on STOPPED
    }

    // MARK: - Camera

    suspend fun cameraPermissionGranted(): Boolean {
        var granted = false
        Wearables.checkPermissionStatus(Permission.CAMERA).onSuccess { granted = it == PermissionStatus.Granted }
        return granted
    }

    /** Starts the camera early (e.g. when the user says "look") so the photo is ready sooner. */
    fun prewarmCamera() {
        scope.launch { ensureStreaming() }
    }

    /**
     * One JPEG of what the wearer is looking at, at most ~1280 px on the long side,
     * or null (with [Status.message] set) if the glasses can't take one right now.
     */
    suspend fun takePhoto(): ByteArray? {
        val cam = ensureStreaming() ?: return null
        var photo: PhotoData? = null
        var error: String? = null
        cam.stream.capturePhoto()
            .onSuccess { photo = it }
            .onFailure { e, _ -> error = e.description }
        scheduleCameraOff()
        val p = photo ?: run { setMessage("Photo failed: ${error ?: "unknown"}"); return null }
        return withContext(Dispatchers.Default) { toJpeg(p) }
    }

    private suspend fun ensureStreaming(): Camera? = cameraLock.withLock { ensureStreamingLocked() }

    private suspend fun ensureStreamingLocked(): Camera? {
        val s = session
        if (s == null || _status.value.session != DeviceSessionState.STARTED) {
            setMessage("Glasses aren't connected.")
            return null
        }
        if (!cameraPermissionGranted()) {
            setMessage("Allow the glasses camera: tap \"Allow glasses camera\" in the app.")
            return null
        }
        val cam = camera ?: run {
            var added: Camera? = null
            s.addCamera(StreamConfiguration(videoQuality = VideoQuality.MEDIUM, frameRate = 15))
                .onSuccess { added = it }
                .onFailure { e, _ -> setMessage("Camera: ${e.description}") }
            val c = added ?: return null
            camera = c
            c.stream.start().onFailure { e, _ -> setMessage("Camera: ${e.description}") }
            c
        }
        _status.value = _status.value.copy(cameraOn = true)
        scheduleCameraOff()
        val streaming = withTimeoutOrNull(8_000) { cam.stream.state.first { it == StreamState.STREAMING } }
        if (streaming == null) {
            setMessage("The glasses camera didn't start. Wear the glasses with the arms unfolded.")
            stopCamera()
            return null
        }
        return cam
    }

    private fun scheduleCameraOff() {
        cameraOffJob?.cancel()
        cameraOffJob = scope.launch {
            delay(CAMERA_IDLE_MS)
            stopCamera()
        }
    }

    private fun stopCamera() {
        cameraOffJob?.cancel()
        val c = camera ?: return
        camera = null
        // close() stops the camera and its stream and detaches it from the session, so the
        // next addCamera() works (same as Meta's CameraAccess sample).
        runCatching { c.close() }
        _status.value = _status.value.copy(cameraOn = false)
    }

    private fun toJpeg(photo: PhotoData): ByteArray? {
        val bitmap = when (photo) {
            is PhotoData.Bitmap -> photo.bitmap
            is PhotoData.HEIC -> decodeHeic(photo.data)
        } ?: return null
        val scaled = scaleDown(bitmap, 1280)
        return ByteArrayOutputStream().use { out ->
            scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
            out.toByteArray()
        }
    }

    /** HEIC from the glasses keeps its rotation in EXIF, which BitmapFactory ignores. */
    private fun decodeHeic(data: ByteBuffer): Bitmap? {
        val buf = data.duplicate().apply { rewind() }
        val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val orientation = runCatching {
            ExifInterface(ByteArrayInputStream(bytes))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val degrees = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> return bmp
        }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(degrees) }, true)
    }

    private fun scaleDown(b: Bitmap, maxSide: Int): Bitmap {
        val longest = maxOf(b.width, b.height)
        if (longest <= maxSide) return b
        val f = maxSide.toFloat() / longest
        return Bitmap.createScaledBitmap(b, (b.width * f).toInt(), (b.height * f).toInt(), true)
    }

    private fun setMessage(m: String) {
        Log.w(TAG, m)
        _status.value = _status.value.copy(message = m)
    }

    private companion object {
        const val TAG = "Glasses"
        const val CAMERA_IDLE_MS = 20_000L
    }
}
