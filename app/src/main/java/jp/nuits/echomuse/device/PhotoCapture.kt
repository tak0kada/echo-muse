package jp.nuits.echomuse.device

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.media.ImageReader
import android.media.MediaActionSound
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.Surface
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Takes a still and turns an image into the payload Muse gets: size, brightness and JPEG. Before
 * anything is captured or saved, [CameraObstruction] checks that the camera can see.
 */
internal object PhotoCapture {
    private const val TAG = "EchoMuse"

    /** The last reading the light sensor sent; see [readAmbientLux]. */
    @Volatile private var lastAmbientLux: Float? = null

    /** Streams only the preview during the countdown, then sends one JPEG request unless the camera cannot see. */
    fun capture(ctx: Context, guard: CaptureGuard, preview: Surface): ByteArray {
        val cm = ctx.getSystemService(CameraManager::class.java)
        val cameraId = firstCameraId(cm)
        val map = streamMap(cm, cameraId)
            ?: throw CaptureException("camera_unavailable", "no camera configuration")
        val size = nearestCaptureSize(map.getOutputSizes(ImageFormat.JPEG))
        val result = AtomicReference<ByteArray?>(null)
        val captured = CountDownLatch(1)
        ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 1).use { reader ->
            CameraSession(cm, cameraId, guard).use { camera ->
                reader.setOnImageAvailableListener({ r ->
                    r.acquireLatestImage()?.use { img ->
                        val buf = img.planes[0].buffer
                        val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
                        if (result.compareAndSet(null, bytes)) captured.countDown()
                    }
                }, camera.handler)
                camera.open(
                    listOf(reader.surface, preview),
                    CameraDevice.TEMPLATE_PREVIEW,
                    repeatingTargets = listOf(preview),
                )
                CaptureFlow.runCountdown(guard)
                camera.await(camera.ready, SystemClock.elapsedRealtime() + CAMERA_TIMEOUT_MS)
                guard.ensureActive()
                preflight(ctx, guard, "no photo was taken")
                guard.ensureActive()
                CaptureFlow.playSound(MediaActionSound.SHUTTER_CLICK)
                camera.capture(listOf(reader.surface), CameraDevice.TEMPLATE_STILL_CAPTURE)
                camera.await(captured, SystemClock.elapsedRealtime() + CAMERA_TIMEOUT_MS)
            }
        }
        return result.get() ?: throw CaptureException("capture_failed", "no image captured")
    }

    /** The payload for a captured JPEG, saved under Pictures/EchoMuse when [save] is true. */
    fun payload(ctx: Context, guard: CaptureGuard, jpeg: ByteArray, includeImage: Boolean, save: Boolean): JSONObject {
        val full = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            ?: throw CaptureException("decode_failed", "")
        return imagePayload(ctx, guard, full, jpeg, includeImage, save, "no photo was saved")
    }

    /**
     * Checks the frame now on the capture notice's preview and returns its payload, with its JPEG;
     * nothing is saved. Throws when the camera cannot see, so the capture never starts.
     */
    fun preflight(ctx: Context, guard: CaptureGuard, notCaptured: String): JSONObject {
        val bitmap = NoticeActivity.capturePreviewBitmap(guard.noticeId, CaptureFlow.PREVIEW_TIMEOUT_MS)
            ?: throw CaptureException("capture_failed", "no preview frame")
        return imagePayload(ctx, guard, bitmap, original = null, includeImage = true, save = false, notCaptured)
    }

    /**
     * Measures [full] (recycled here) and returns the payload. Muse gets a JPEG at quality 70 to keep
     * the response small; the saved file is [original] when no downscaling was needed. Throws, saving
     * nothing, when the camera could not see.
     */
    private fun imagePayload(
        ctx: Context,
        guard: CaptureGuard,
        full: Bitmap,
        original: ByteArray?,
        includeImage: Boolean,
        save: Boolean,
        notCaptured: String,
    ): JSONObject {
        val scale = minOf(1f, CAPTURE_TARGET_W.toFloat() / full.width, CAPTURE_TARGET_H.toFloat() / full.height)
        val bmp = if (scale < 1f) {
            Bitmap.createScaledBitmap(full, (full.width * scale).toInt(), (full.height * scale).toInt(), true)
        } else {
            full
        }
        try {
            val mean = meanLuma(bmp)
            val obstruction = CameraObstruction.detect(mean) { readAmbientLux(ctx) }
            Log.i(TAG, "Camera image: brightness=$mean obstruction=$obstruction")
            guard.ensureActive()
            if (obstruction != null) throw obstruction.toException(notCaptured)
            val out = JSONObject()
                .put("width", bmp.width)
                .put("height", bmp.height)
                .put("mean_brightness", mean)
                .put("saved", save)
            if (!includeImage && !save) return out
            val small by lazy { ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 70, it) }.toByteArray() }
            if (includeImage) {
                out.put("mime", "image/jpeg")
                    .put("jpeg_base64", Base64.encodeToString(small, Base64.NO_WRAP))
            }
            if (save) {
                guard.ensureActive()
                val saved = CaptureStorage.savePhoto(ctx, if (bmp === full && original != null) original else small)
                out.put("saved_uri", saved.uri).put("saved_path", saved.path)
            }
            return out
        } finally {
            if (bmp !== full) bmp.recycle()
            full.recycle()
        }
    }

    private fun meanLuma(b: Bitmap): Int {
        var sum = 0L
        var n = 0
        val stepX = maxOf(1, b.width / 40)
        val stepY = maxOf(1, b.height / 30)
        var y = 0
        while (y < b.height) {
            var x = 0
            while (x < b.width) {
                val c = b.getPixel(x, y)
                sum += (((c shr 16) and 0xff) * 299 + ((c shr 8) and 0xff) * 587 + (c and 0xff) * 114) / 1000
                n++
                x += stepX
            }
            y += stepY
        }
        return if (n == 0) 0 else (sum / n).toInt()
    }

    /**
     * The Echo Show light sensor sends a placeholder 0 lux right before the real reading, so 0 is
     * only believed when nothing brighter arrives before the timeout. It can also send nothing when the
     * light has not changed since the last registration; the last reading is used then.
     */
    private fun readAmbientLux(ctx: Context): Float? {
        val sm = ctx.getSystemService(SensorManager::class.java) ?: return null
        val sensor = sm.getDefaultSensor(Sensor.TYPE_LIGHT) ?: return null
        val done = CountDownLatch(1)
        val value = AtomicReference<Float?>(null)
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (event.sensor.type != Sensor.TYPE_LIGHT || event.values.isEmpty()) return
                value.set(event.values[0])
                if (event.values[0] > 0f) done.countDown()
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        return try {
            sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL, Handler(Looper.getMainLooper()))
            done.await(700, TimeUnit.MILLISECONDS)
            val lux = value.get()?.also { lastAmbientLux = it } ?: lastAmbientLux
            Log.i(TAG, "Ambient light: $lux lux (new reading: ${value.get()})")
            lux
        } catch (e: Exception) {
            Log.w(TAG, "Ambient light sensor unavailable", e)
            null
        } finally {
            runCatching { sm.unregisterListener(listener) }
        }
    }
}
