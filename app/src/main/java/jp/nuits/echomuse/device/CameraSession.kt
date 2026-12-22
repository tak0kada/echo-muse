package jp.nuits.echomuse.device

import android.annotation.SuppressLint
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.StreamConfigurationMap
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** How long to wait for the camera to open, stream or deliver a frame. */
internal const val CAMERA_TIMEOUT_MS = 8_000L

/** Photos, clips and their thumbnails aim for about this size. */
internal const val CAPTURE_TARGET_W = 640
internal const val CAPTURE_TARGET_H = 480

internal fun firstCameraId(cm: CameraManager): String =
    cm.cameraIdList.firstOrNull() ?: throw CaptureException("camera_unavailable", "no camera found")

internal fun streamMap(cm: CameraManager, cameraId: String): StreamConfigurationMap? =
    cm.getCameraCharacteristics(cameraId).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)

/** The output size closest in area to 640x480. */
internal fun nearestCaptureSize(sizes: Array<Size>?): Size =
    sizes?.minByOrNull { abs(it.width * it.height - CAPTURE_TARGET_W * CAPTURE_TARGET_H) }
        ?: Size(CAPTURE_TARGET_W, CAPTURE_TARGET_H)

/** A capture failure reported to Muse as `code: message`. */
/** Ends a capture with an error for Muse and, when [notice] is set, a notice telling the user why. */
internal class CaptureException(
    val code: String,
    message: String,
    val notice: CaptureFlow.Completion? = null,
) : Exception(message)

/** A capture may only run while its owner is still paired and its on-screen notice is visible. */
internal class CaptureGuard(val scope: CommandScope, val noticeId: String) {
    fun isActive(): Boolean = scope.isValid() && NoticeActivity.isNoticeVisible(noticeId)

    /** Throws [OwnerChangedException] when unpaired, so it is reported as `unpaired`. */
    fun ensureActive() {
        scope.ensureValid()
        if (!NoticeActivity.isNoticeVisible(noticeId)) {
            throw CaptureException("notice_closed", "the capture notice was closed, so the capture was cancelled")
        }
    }
}

/**
 * One Camera2 device streaming into one surface. [ready] only means that streaming was requested;
 * callers that need a frame must wait for it separately with [await].
 */
internal class CameraSession(
    private val manager: CameraManager,
    private val cameraId: String,
    private val guard: CaptureGuard,
) : AutoCloseable {
    private companion object {
        const val TAG = "EchoMuse"
        const val POLL_MS = 100L
    }

    private val thread = HandlerThread("echomuse-camera").apply { start() }
    private val characteristics: CameraCharacteristics = manager.getCameraCharacteristics(cameraId)
    val handler = Handler(thread.looper)
    val ready = CountDownLatch(1)

    // Guarded by this: close() must not run between the closed check and storing a new device.
    private var opening = false
    private var closed = false
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null

    @Volatile
    var failed = false
        private set

    @SuppressLint("MissingPermission")
    fun open(
        surfaces: List<Surface>,
        template: Int,
        repeatingTargets: List<Surface> = surfaces,
    ) {
        synchronized(this) { opening = true }
        try {
            manager.openCamera(cameraId, DeviceCallback(surfaces, repeatingTargets, template), handler)
        } catch (e: Exception) {
            synchronized(this) { opening = false }
            Log.w(TAG, "Could not open camera", e)
            throw CaptureException("capture_failed", "could not open camera: ${e.javaClass.simpleName}")
        }
    }

    /** Switches the repeating request on the already open session without closing the preview. */
    fun setRepeating(surfaces: List<Surface>, template: Int) = submit { d, s ->
        s.setRepeatingRequest(buildRequest(d, surfaces, template), null, handler)
    }

    /** Sends one capture request to [surfaces] on the open session; the repeating request keeps running. */
    fun capture(surfaces: List<Surface>, template: Int) = submit { d, s ->
        s.capture(buildRequest(d, surfaces, template), null, handler)
    }

    private fun submit(request: (CameraDevice, CameraCaptureSession) -> Unit) {
        val d: CameraDevice
        val s: CameraCaptureSession
        synchronized(this) {
            d = device ?: throw CaptureException("capture_failed", "camera is not open")
            s = session ?: throw CaptureException("capture_failed", "camera session is not ready")
        }
        failOnException("Camera request failed") { request(d, s) }
        if (failed) throw CaptureException("capture_failed", "camera request failed")
    }

    /** Waits for [latch], aborting as soon as the capture is no longer allowed or the camera fails. */
    fun await(latch: CountDownLatch, deadlineMs: Long) {
        while (true) {
            check("camera capture failed")
            if (latch.await(POLL_MS, TimeUnit.MILLISECONDS)) break
            if (SystemClock.elapsedRealtime() >= deadlineMs) {
                throw CaptureException("capture_failed", "camera did not respond")
            }
        }
        check("camera capture failed")
    }

    /** Reports a closed notice or an unpaired owner in preference to the failure it caused. */
    fun check(failureMessage: String) {
        val cameraFailed = failed
        guard.ensureActive()
        if (cameraFailed) throw CaptureException("capture_failed", failureMessage)
    }

    /**
     * Closes the camera. If the open request is still pending, the thread is kept until its
     * callback arrives, because that callback has to close the device.
     */
    override fun close() {
        synchronized(this) {
            closed = true
            runCatching { session?.close() }
            runCatching { device?.close() }
            session = null
            device = null
            if (!opening) thread.quitSafely()
        }
    }

    /** Full sensor crop and no stabilization, so preview, photo and video share one field of view. */
    private fun buildRequest(d: CameraDevice, surfaces: List<Surface>, template: Int): CaptureRequest =
        d.createCaptureRequest(template).apply {
            surfaces.forEach { addTarget(it) }
            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            val stabModes = characteristics.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
            if (stabModes?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF) == true) {
                set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            }
            characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.let {
                set(CaptureRequest.SCALER_CROP_REGION, it)
            }
        }.build()

    private fun startStreaming(
        d: CameraDevice,
        configuredSurfaces: List<Surface>,
        repeatingTargets: List<Surface>,
        template: Int,
    ) {
        @Suppress("DEPRECATION")
        d.createCaptureSession(configuredSurfaces, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (!accept { session = s }) {
                    runCatching { s.close() }
                    failed = true
                    return
                }
                failOnException("Camera request failed") {
                    s.setRepeatingRequest(buildRequest(d, repeatingTargets, template), null, handler)
                    ready.countDown()
                }
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                failed = true
            }
        }, handler)
    }

    /** Runs [store] unless the capture was closed or is no longer allowed. */
    private fun accept(store: () -> Unit): Boolean {
        val active = guard.isActive()
        return synchronized(this) {
            (active && !closed).also { if (it) store() }
        }
    }

    private fun failOnException(message: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.w(TAG, message, e)
            failed = true
        }
    }

    private inner class DeviceCallback(
        private val configuredSurfaces: List<Surface>,
        private val repeatingTargets: List<Surface>,
        private val template: Int,
    ) : CameraDevice.StateCallback() {
        override fun onOpened(d: CameraDevice) {
            if (!accept { device = d }) {
                discard(d)
                return
            }
            openResolved()
            failOnException("Camera session failed") {
                startStreaming(d, configuredSurfaces, repeatingTargets, template)
            }
        }

        override fun onDisconnected(d: CameraDevice) = discard(d)

        override fun onError(d: CameraDevice, error: Int) {
            Log.w(TAG, "Camera error $error")
            discard(d)
        }

        private fun discard(d: CameraDevice) {
            failed = true
            runCatching { d.close() }
            openResolved()
        }

        private fun openResolved() {
            synchronized(this@CameraSession) {
                opening = false
                if (closed) thread.quitSafely()
            }
        }
    }
}
