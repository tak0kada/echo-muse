package jp.nuits.echomuse.device

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.ImageReader
import android.media.MediaActionSound
import android.media.MediaRecorder
import android.net.Uri
import android.view.Surface
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import android.util.Size
import jp.nuits.echomuse.service.EchoMuseRuntime
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Still photos and short video clips on explicit request. Never silent: each capture waits for a
 * full-screen notice to be visible and focused, keeps that notice alive until capture ends, and
 * aborts if the user closes it or the pairing owner changes. It plays shutter/recording sounds and
 * saves results in MediaStore with a bounded retention count. A dark photo is classified with the
 * ambient light sensor as a dark room, a likely closed shutter, or unknown when no
 * ambient reading is available. Video is rejected when a preflight still shows a likely closed
 * shutter, and returns that still as a thumbnail because the clip itself remains on the device.
 *
 * Needs `adb shell pm grant jp.nuits.echomuse android.permission.CAMERA` and, for video with audio,
 * RECORD_AUDIO.
 */
object CameraModule : DeviceCommandModule {
    private const val TAG = "EchoMuse"
    private const val TARGET_W = 640
    private const val TARGET_H = 480
    private const val CAPTURE_COUNTDOWN_SEC = 3
    private const val PREVIEW_TIMEOUT_MS = 1_500L
    private const val MAX_CLIP_BYTES = 20L * 1024L * 1024L
    private const val MAX_SAVED_PHOTOS = 20
    private const val MAX_SAVED_VIDEOS = 5
    private const val CAPTURE_PREFIX = "echomuse-"
    private const val NOTICE_TIMEOUT_SEC = 120
    private const val CAMERA_TIMEOUT_MS = 8_000L
    private val busy = AtomicBoolean(false)
    private val nextNoticeId = AtomicLong()

    override val guide: String = """
- Supports `camera.snapshot` to take one photo with the Echo Show camera only when the user explicitly asks (e.g. "is the light on in the room?"). The device shows a live preview notice with a 3-second countdown and plays a shutter sound. Returns a small JPEG (base64 by default), average brightness, and saves it under Pictures/EchoMuse unless save=false. An almost black image includes dark_reason: shutter_closed when the ambient light sensor reports a lit room, dark_room when it is dark, or unknown without an ambient reading. likely_shutter_closed is true only for shutter_closed or unknown. Use dark_reason to tell the user whether the room is dark or the physical shutter may be closed.
    - Supports `camera.clip` to record one short video clip only when the user explicitly asks. Duration is 1-10 seconds (default 5); audio is included by default and can be disabled with include_audio=false. Shows a live preview notice with a 3-second countdown, a red REC indicator while recording, and start/stop sounds. A preflight frame rejects a likely closed shutter. Call it directly from an ongoing voice call, the same way as camera.snapshot: do not end or hand off the call first. The device keeps the call open while it records with its own microphone and returns the result to the same conversation. Saves MP4 under Movies/EchoMuse and returns thumbnail_jpeg_base64, a preview still taken just before recording, because video itself is not sent to the model. Audio clips are refused with busy during a video call (use a voice call or include_audio=false). Never records continuously or silently."""

    override fun specs(): Map<String, JSONObject> = linkedMapOf(
        "camera.snapshot" to spec("Take one photo with the Echo Show camera, only when the user explicitly asks. Returns a small JPEG (base64) and its average brightness. Saves the image under Pictures/EchoMuse by default.") {
            optional("include_image", "boolean", "false to return only brightness information (default true)")
            optional("save", "boolean", "false to skip saving the image under Pictures/EchoMuse (default true)")
            timeout(25_000)
        },
        "camera.clip" to spec("Record one short video clip (1-10 seconds) with the Echo Show camera and microphone, only when the user explicitly asks. Works during a voice call without ending it. Saves MP4 under Movies/EchoMuse.") {
            optional("duration_sec", "integer", "clip length in seconds, 1-10 (default 5)")
            optional("include_audio", "boolean", "false to record without microphone audio (default true)")
            timeout(30_000)
        },
    )

    override fun execute(ctx: Context, name: String, params: JSONObject, scope: CommandScope): JSONObject {
        return when (name) {
            "camera.snapshot" -> snapshot(ctx, params, scope)
            "camera.clip" -> clip(ctx, params, scope)
            else -> DeviceResult.error("unknown_command", name)
        }
    }

    private fun snapshot(ctx: Context, params: JSONObject, scope: CommandScope): JSONObject {
        if (!hasPermission(ctx, Manifest.permission.CAMERA)) {
            return DeviceResult.error("not_permitted", "CAMERA permission is not granted on the device")
        }
        val includeImage = cameraBooleanParam(params, "include_image", true)
            ?: return DeviceResult.error("invalid_params", "include_image must be boolean")
        val save = cameraBooleanParam(params, "save", true)
            ?: return DeviceResult.error("invalid_params", "save must be boolean")
        return withCapture(ctx, scope, "撮影します", "Muse の依頼で写真を1枚撮影します", "no photo was taken") { guard, preview ->
            val jpeg = capturePhotoWithCountdown(ctx, guard, preview)
            guard.ensureActive()
            val payload = snapshotPayload(ctx, guard, jpeg, includeImage, save)
            val completion = when (payload.optString("dark_reason", "")) {
                "shutter_closed" -> Completion(
                    "シャッターが閉じている可能性があります",
                    "室内は明るいのに画像が暗いです。シャッターを確認してください",
                    4,
                )
                "dark_room" -> Completion("部屋が暗いようです", "照明が消えている可能性があります。照明をつけて再試行してください", 4)
                "unknown" -> Completion("画像が暗いです", "シャッターと照明を確認してください", 4)
                else -> if (save) Completion("写真を保存しました", "写真をPictures/EchoMuseに保存しました", 3) else Completion("撮影しました", "写真は保存していません", 3)
            }
            payload to completion
        }
    }

    private fun clip(ctx: Context, params: JSONObject, scope: CommandScope): JSONObject {
        if (!hasPermission(ctx, Manifest.permission.CAMERA)) {
            return DeviceResult.error("not_permitted", "CAMERA permission is not granted on the device")
        }
        val durationSec = cameraClipDurationSeconds(params)
            ?: return DeviceResult.error("invalid_params", "duration_sec must be an integer from 1 to $CAMERA_MAX_CLIP_SEC")
        val includeAudio = cameraBooleanParam(params, "include_audio", true)
            ?: return DeviceResult.error("invalid_params", "include_audio must be boolean")
        if (includeAudio && !hasPermission(ctx, Manifest.permission.RECORD_AUDIO)) {
            return DeviceResult.error("not_permitted", "RECORD_AUDIO permission is not granted on the device")
        }
        if (includeAudio && EchoMuseRuntime.isHardwareMicMuted()) {
            return DeviceResult.error("mic_muted", "the hardware microphone switch is muted")
        }
        if (includeAudio && EchoMuseRuntime.isInVideoCall()) {
            return DeviceResult.error("busy", "a clip with audio cannot be recorded during a video call; use a voice call or include_audio=false")
        }
        val audioLabel = if (includeAudio) "（音声あり）" else ""
        val body = "Muse の依頼で ${durationSec} 秒の動画を撮影します${audioLabel}"
        return withCapture(ctx, scope, "動画を撮影します", body, "no video was recorded") { guard, preview ->
            val temp = File(ctx.cacheDir, "echomuse-clip-${System.currentTimeMillis()}.mp4")
            try {
                val payload = recordClip(ctx, guard, temp, durationSec, includeAudio, preview)
                guard.ensureActive()
                val saved = saveMedia(
                    ctx,
                    "mp4",
                    "video/mp4",
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    "${Environment.DIRECTORY_MOVIES}/EchoMuse",
                    MAX_SAVED_VIDEOS,
                ) { out -> temp.inputStream().use { it.copyTo(out) } }
                    ?: throw CaptureException("storage_failed", "could not save the video to Movies/EchoMuse")
                payload
                    .put("include_audio", includeAudio)
                    .put("mime", "video/mp4")
                    .put("file_size", temp.length())
                    .put("saved_uri", saved.uri)
                    .put("saved_path", saved.path)
                payload to Completion("動画を保存しました", "${durationSec}秒の動画をMovies/EchoMuseに保存しました", 3)
            } finally {
                NoticeActivity.setRecording(guard.noticeId, null)
                temp.delete()
            }
        }
    }

    private fun runCountdown(guard: CaptureGuard) {
        try {
            for (remaining in CAPTURE_COUNTDOWN_SEC downTo 1) {
                guard.ensureActive()
                NoticeActivity.setCountdown(guard.noticeId, remaining)
                val until = SystemClock.elapsedRealtime() + 1000L
                while (true) {
                    guard.ensureActive()
                    val left = until - SystemClock.elapsedRealtime()
                    if (left <= 0L) break
                    Thread.sleep(minOf(left, 50L))
                }
            }
        } finally {
            NoticeActivity.setCountdown(guard.noticeId, null)
        }
    }

    /** The notice shown once a capture has finished. */
    private class Completion(val title: String, val body: String, val timeoutSec: Int)

    /**
     * Runs [block] as the only capture, behind a visible notice. [block] must release the camera
     * and recorder before it returns, because the notice is closed right after it.
     *
     * In a voice call Muse finishes speaking first and stays quiet from the capture screen until the
     * completion notice closes; its comment on the result then plays on the Muse screen.
     */
    private fun withCapture(
        ctx: Context,
        scope: CommandScope,
        title: String,
        body: String,
        notCaptured: String,
        block: (CaptureGuard, Surface) -> Pair<JSONObject, Completion>,
    ): JSONObject {
        if (!busy.compareAndSet(false, true)) return DeviceResult.error("busy", "another capture is in progress")
        val guard = CaptureGuard(scope, "camera-${nextNoticeId.incrementAndGet()}")
        var callHold: AutoCloseable? = null
        try {
            callHold = EchoMuseRuntime.holdCallForCapture { scope.ensureValid() }
            if (!showCaptureNotice(ctx, guard, title, body)) {
                throw CaptureException("indicator_unavailable", "the on-screen notice could not be shown, so $notCaptured")
            }
            guard.ensureActive()
            val preview = CapturePreview.await(guard.noticeId, PREVIEW_TIMEOUT_MS)
            guard.ensureActive()
            if (preview == null) {
                throw CaptureException("indicator_unavailable", "the camera preview could not be shown, so $notCaptured")
            }
            val (payload, completion) = block(guard, preview)
            val noticeId = "${guard.noticeId}-done"
            NoticeActivity.dismissNotice(guard.noticeId)
            postNotice(ctx, scope, completion.title, completion.body, completion.timeoutSec, noticeId)
            callHold?.let { releaseAfterNotice(it, noticeId, completion.timeoutSec) }
            callHold = null
            return DeviceResult.ok(payload)
        } catch (e: CaptureException) {
            return DeviceResult.error(e.code, e.message ?: "")
        } finally {
            NoticeActivity.setCountdown(guard.noticeId, null)
            NoticeActivity.setRecording(guard.noticeId, null)
            CapturePreview.release(guard.noticeId)
            NoticeActivity.dismissNotice(guard.noticeId)
            callHold?.close()
            busy.set(false)
        }
    }

    /** Resumes the voice call once the completion notice [noticeId] has closed. */
    private fun releaseAfterNotice(callHold: AutoCloseable, noticeId: String, timeoutSec: Int) {
        thread(name = "echomuse-capture-release", isDaemon = true) {
            val start = SystemClock.elapsedRealtime()
            val deadline = start + timeoutSec * 1000L + 1_000L
            // The notice takes a moment to appear; stop waiting for it after 2 s.
            while (!NoticeActivity.isNoticeVisible(noticeId) && SystemClock.elapsedRealtime() < start + 2_000L) {
                Thread.sleep(50)
            }
            while (NoticeActivity.isNoticeVisible(noticeId) && SystemClock.elapsedRealtime() < deadline) {
                Thread.sleep(50)
            }
            callHold.close()
        }
    }

    /**
     * Records into [temp] and returns the clip size and length. Throws if any stage fails. One camera
     * session carries both outputs from the start; only the preview streams until recording begins,
     * so the field of view never changes.
     */
    private fun recordClip(
        ctx: Context,
        guard: CaptureGuard,
        temp: File,
        durationSec: Int,
        includeAudio: Boolean,
        preview: Surface,
    ): JSONObject {
        val cm = ctx.getSystemService(CameraManager::class.java)
        val cameraId = firstCameraId(cm)
        val size = nearestSize(streamMap(cm, cameraId)?.getOutputSizes(MediaRecorder::class.java))
        @Suppress("DEPRECATION")
        val rec = MediaRecorder()
        val recorderFailed = AtomicBoolean(false)
        val videoTemp = File(temp.parentFile, "${temp.nameWithoutExtension}-video.mp4")
        var audio: ClipAudioRecorder? = null
        var audioSuspended = false
        try {
            rec.setOnErrorListener { _, what, extra ->
                Log.w(TAG, "MediaRecorder error: what=$what extra=$extra")
                recorderFailed.set(true)
            }
            // MediaRecorder records video only; audio goes through ClipAudioRecorder (see there).
            rec.prepareClip(if (includeAudio) videoTemp else temp, size, durationSec)
            CameraSession(cm, cameraId, guard).use { camera ->
                camera.open(
                    listOf(rec.surface, preview),
                    CameraDevice.TEMPLATE_RECORD,
                    repeatingTargets = listOf(preview),
                )
                runCountdown(guard)
                camera.await(camera.ready, SystemClock.elapsedRealtime() + CAMERA_TIMEOUT_MS)
                guard.ensureActive()
                val preflight = previewFramePayload(ctx, guard)
                if (preflight.optString("dark_reason", "") == "shutter_closed") {
                    throw CaptureException("shutter_closed", "the camera shutter appears to be closed")
                }
                val thumbnail = preflight.optString("jpeg_base64", "")
                if (includeAudio) {
                    EchoMuseRuntime.suspendAudioForCapture()
                    audioSuspended = true
                    audio = openClipAudio()
                }
                guard.ensureActive()
                try {
                    rec.start()
                } catch (e: Exception) {
                    Log.w(TAG, "Clip start failed", e)
                    throw CaptureException("capture_failed", "could not start recording")
                }
                // Before the recorder target streams; a failure here leaves reset() to stop the recorder.
                guard.ensureActive()
                try {
                    camera.setRepeating(listOf(rec.surface, preview), CameraDevice.TEMPLATE_RECORD)
                    audio?.begin()
                    NoticeActivity.setRecording(guard.noticeId, durationSec)
                    playSound(MediaActionSound.START_VIDEO_RECORDING)
                    val startMs = SystemClock.elapsedRealtime()
                    val limitMs = durationSec * 1000L
                    var lastShownSec = -1
                    while (SystemClock.elapsedRealtime() - startMs < limitMs) {
                        guard.ensureActive()
                        if (camera.failed || recorderFailed.get() || audio?.failed == true) break
                        val leftMs = limitMs - (SystemClock.elapsedRealtime() - startMs)
                        val remainingSec = ((leftMs + 999L) / 1000L).toInt().coerceAtLeast(0)
                        if (remainingSec != lastShownSec) {
                            lastShownSec = remainingSec
                            NoticeActivity.setRecording(guard.noticeId, remainingSec)
                        }
                        Thread.sleep(50)
                    }
                    val elapsedMs = minOf(SystemClock.elapsedRealtime() - startMs, limitMs)
                    val stopped = runCatching { rec.stop() }.onFailure { Log.w(TAG, "Clip stop failed", it) }.isSuccess
                    if (!stopped) throw CaptureException("capture_failed", "could not finish recording")
                    camera.check("camera failed during recording")
                    if (recorderFailed.get()) throw CaptureException("capture_failed", "recorder failed during recording")
                    audio?.let { mic ->
                        try {
                            val (format, samples) = mic.finish()
                            muxClip(videoTemp, format, samples, temp)
                        } catch (e: IOException) {
                            Log.w(TAG, "Clip audio could not be added", e)
                            throw CaptureException("capture_failed", "could not record the microphone audio")
                        }
                    }
                    val out = JSONObject()
                        .put("width", size.width)
                        .put("height", size.height)
                        .put("duration_ms", elapsedMs)
                    if (thumbnail.isNotEmpty()) out.put("thumbnail_jpeg_base64", thumbnail)
                    return out
                } finally {
                    NoticeActivity.setRecording(guard.noticeId, null)
                    playSound(MediaActionSound.STOP_VIDEO_RECORDING)
                }
            }
        } finally {
            runCatching { audio?.close() }
            if (audioSuspended) EchoMuseRuntime.resumeAudioAfterCapture()
            // reset() also stops a recording that was aborted.
            runCatching { rec.reset() }
            runCatching { rec.release() }
            videoTemp.delete()
        }
    }

    private fun openClipAudio(): ClipAudioRecorder =
        try {
            ClipAudioRecorder()
        } catch (e: Exception) {
            Log.w(TAG, "Clip microphone could not be opened", e)
            throw CaptureException("capture_failed", "could not open the microphone")
        }

    private fun MediaRecorder.prepareClip(output: File, size: Size, durationSec: Int) {
        setVideoSource(MediaRecorder.VideoSource.SURFACE)
        setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        setOutputFile(output.absolutePath)
        setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        setVideoSize(size.width, size.height)
        setVideoFrameRate(24)
        setVideoEncodingBitRate(2_000_000)
        setMaxDuration(durationSec * 1000 + 1_000)
        setMaxFileSize(MAX_CLIP_BYTES)
        prepare()
    }

    /** Streams only the preview during the countdown, then sends one JPEG capture request. */
    private fun capturePhotoWithCountdown(ctx: Context, guard: CaptureGuard, preview: Surface): ByteArray {
        val cm = ctx.getSystemService(CameraManager::class.java)
        val cameraId = firstCameraId(cm)
        val map = streamMap(cm, cameraId)
            ?: throw CaptureException("camera_unavailable", "no camera configuration")
        val size = nearestSize(map.getOutputSizes(ImageFormat.JPEG))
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
                runCountdown(guard)
                camera.await(camera.ready, SystemClock.elapsedRealtime() + CAMERA_TIMEOUT_MS)
                guard.ensureActive()
                playSound(MediaActionSound.SHUTTER_CLICK)
                camera.capture(listOf(reader.surface), CameraDevice.TEMPLATE_STILL_CAPTURE)
                camera.await(captured, SystemClock.elapsedRealtime() + CAMERA_TIMEOUT_MS)
            }
        }
        return result.get() ?: throw CaptureException("capture_failed", "no image captured")
    }

    private fun previewFramePayload(ctx: Context, guard: CaptureGuard): JSONObject {
        val bitmap = NoticeActivity.capturePreviewBitmap(guard.noticeId, PREVIEW_TIMEOUT_MS)
            ?: throw CaptureException("capture_failed", "no preview frame")
        return imagePayload(ctx, guard, bitmap, original = null, includeImage = true, save = false)
    }

    private fun firstCameraId(cm: CameraManager): String =
        cm.cameraIdList.firstOrNull() ?: throw CaptureException("camera_unavailable", "no camera found")

    private fun streamMap(cm: CameraManager, cameraId: String): StreamConfigurationMap? =
        cm.getCameraCharacteristics(cameraId).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)

    private fun nearestSize(sizes: Array<Size>?): Size =
        sizes?.minByOrNull { abs(it.width * it.height - TARGET_W * TARGET_H) } ?: Size(TARGET_W, TARGET_H)

    private fun snapshotPayload(
        ctx: Context,
        guard: CaptureGuard,
        jpeg: ByteArray,
        includeImage: Boolean,
        save: Boolean,
    ): JSONObject {
        val full = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            ?: throw CaptureException("decode_failed", "")
        return imagePayload(ctx, guard, full, jpeg, includeImage, save)
    }

    /**
     * Measures [full] (recycled here) and returns the payload. Muse gets a JPEG at quality 70 to keep
     * the response small; the saved file is [original] when no downscaling was needed.
     */
    private fun imagePayload(
        ctx: Context,
        guard: CaptureGuard,
        full: Bitmap,
        original: ByteArray?,
        includeImage: Boolean,
        save: Boolean,
    ): JSONObject {
        val scale = minOf(1f, TARGET_W.toFloat() / full.width, TARGET_H.toFloat() / full.height)
        val bmp = if (scale < 1f) {
            Bitmap.createScaledBitmap(full, (full.width * scale).toInt(), (full.height * scale).toInt(), true)
        } else {
            full
        }
        try {
            val mean = meanLuma(bmp)
            val ambientLux = if (mean < DARK_LUMA_THRESHOLD) readAmbientLux(ctx) else null
            guard.ensureActive()
            val darkReason = darkReasonFor(mean, ambientLux)
            val out = JSONObject()
                .put("width", bmp.width)
                .put("height", bmp.height)
                .put("mean_brightness", mean)
                .put("likely_shutter_closed", likelyShutterClosed(darkReason))
                .put("saved", save)
            if (ambientLux != null) out.put("ambient_lux", ambientLux.toDouble())
            if (darkReason != null) out.put("dark_reason", darkReason)
            if (!includeImage && !save) return out
            val small by lazy { ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 70, it) }.toByteArray() }
            if (includeImage) {
                out.put("mime", "image/jpeg")
                    .put("jpeg_base64", Base64.encodeToString(small, Base64.NO_WRAP))
            }
            val bytes = if (bmp === full && original != null) original else small
            if (save) {
                guard.ensureActive()
                val saved = saveMedia(
                    ctx,
                    "jpg",
                    "image/jpeg",
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    "${Environment.DIRECTORY_PICTURES}/EchoMuse",
                    MAX_SAVED_PHOTOS,
                ) { it.write(bytes) }
                    ?: throw CaptureException("storage_failed", "could not save the photo to Pictures/EchoMuse")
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

    private fun readAmbientLux(ctx: Context): Float? {
        val sm = ctx.getSystemService(SensorManager::class.java) ?: return null
        val sensor = sm.getDefaultSensor(Sensor.TYPE_LIGHT) ?: return null
        val done = CountDownLatch(1)
        val value = AtomicReference<Float?>(null)
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (event.sensor.type != Sensor.TYPE_LIGHT || event.values.isEmpty()) return
                if (value.compareAndSet(null, event.values[0])) done.countDown()
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        return try {
            sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL, Handler(Looper.getMainLooper()))
            if (done.await(700, TimeUnit.MILLISECONDS)) value.get() else null
        } catch (e: Exception) {
            Log.w(TAG, "Ambient light sensor unavailable", e)
            null
        } finally {
            runCatching { sm.unregisterListener(listener) }
        }
    }

    private fun showCaptureNotice(ctx: Context, guard: CaptureGuard, title: String, body: String): Boolean {
        guard.scope.ensureValid()
        val done = CountDownLatch(1)
        val shown = AtomicBoolean(false)
        postNotice(ctx, guard.scope, title, body, NOTICE_TIMEOUT_SEC, guard.noticeId, preview = true) { ok ->
            shown.set(ok)
            done.countDown()
        }
        val completed = done.await(3, TimeUnit.SECONDS)
        guard.scope.ensureValid()
        return completed && shown.get() && NoticeActivity.isNoticeVisible(guard.noticeId)
    }

    /** Replaces the capture notice, so call it only after the camera and recorder are released. */

    private fun postNotice(
        ctx: Context,
        scope: CommandScope,
        title: String,
        body: String,
        timeoutSec: Int,
        noticeId: String = "",
        preview: Boolean = false,
        onShown: ((Boolean) -> Unit)? = null,
    ) {
        Handler(Looper.getMainLooper()).post {
            if (scope.isValid()) {
                NoticeActivity.show(ctx, title, body, timeoutSec = timeoutSec, noticeId = noticeId, preview = preview, onShown = onShown)
            } else {
                onShown?.invoke(false)
            }
        }
    }

    /** Loaded once and kept for the process, so each sound plays without a fresh SoundPool. */
    private val sounds by lazy {
        MediaActionSound().apply {
            load(MediaActionSound.SHUTTER_CLICK)
            load(MediaActionSound.START_VIDEO_RECORDING)
            load(MediaActionSound.STOP_VIDEO_RECORDING)
        }
    }

    private fun playSound(sound: Int) {
        runCatching { sounds.play(sound) }
    }

    private fun hasPermission(ctx: Context, permission: String): Boolean =
        ctx.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private data class SavedFile(val uri: String, val path: String)

    /** Saves one capture and prunes old ones beyond [keep]. Returns null if it could not be saved. */
    @Suppress("DEPRECATION")
    private fun saveMedia(
        ctx: Context,
        extension: String,
        mime: String,
        collection: Uri,
        relativePath: String,
        keep: Int,
        write: (OutputStream) -> Unit,
    ): SavedFile? {
        // pruneCaptures finds captures by this prefix.
        val name = "$CAPTURE_PREFIX${System.currentTimeMillis()}.$extension"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = ctx.contentResolver.insert(collection, values) ?: return null
        return try {
            ctx.contentResolver.openOutputStream(uri)?.use(write)
                ?: throw IOException("openOutputStream returned null")
            markComplete(ctx, uri)
            pruneCaptures(ctx, collection, keep)
            SavedFile(uri.toString(), File(Environment.getExternalStorageDirectory(), "$relativePath/$name").absolutePath)
        } catch (e: Exception) {
            Log.w(TAG, "Could not save capture ($mime)", e)
            runCatching { ctx.contentResolver.delete(uri, null, null) }
            null
        }
    }

    private fun markComplete(ctx: Context, uri: Uri) {
        val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        ctx.contentResolver.update(uri, values, null, null)
    }

    private fun pruneCaptures(ctx: Context, collection: Uri, keep: Int) {
        runCatching {
            val projection = arrayOf(MediaStore.MediaColumns._ID)
            val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?"
            val args = arrayOf("$CAPTURE_PREFIX%")
            val ids = mutableListOf<Long>()
            ctx.contentResolver.query(
                collection,
                projection,
                selection,
                args,
                "${MediaStore.MediaColumns.DATE_ADDED} ASC",
            )?.use { cursor ->
                while (cursor.moveToNext()) ids.add(cursor.getLong(0))
            }
            for (id in captureIdsToPrune(ids, keep)) {
                val uri = ContentUris.withAppendedId(collection, id)
                ctx.contentResolver.delete(uri, null, null)
            }
        }.onFailure { Log.w(TAG, "Could not prune old captures", it) }
    }
}
