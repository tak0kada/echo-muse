package jp.nuits.echomuse.device

import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.media.MediaActionSound
import android.media.MediaRecorder
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import android.util.Size
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * Still photos and short video clips on explicit request. Never silent: each capture first waits
 * for a full-screen notice to be visible, plays a shutter/recording sound, and saves the result in
 * MediaStore. The physical privacy shutter can still produce a black photo, reported separately.
 *
 * Needs `adb shell pm grant jp.nuits.echomuse android.permission.CAMERA` and, for video with audio,
 * RECORD_AUDIO.
 */
object CameraModule : DeviceCommandModule {
    private const val TAG = "EchoMuse"
    private const val TARGET_W = 640
    private const val TARGET_H = 480
    private const val WARMUP_FRAMES = 6
    private const val MAX_CLIP_BYTES = 20L * 1024L * 1024L
    private const val MAX_SAVED_PHOTOS = 20
    private const val MAX_SAVED_VIDEOS = 5
    private const val CAPTURE_PREFIX = "echomuse-"
    private val busy = AtomicBoolean(false)

    override val guide: String = """
- Supports `camera.snapshot` to take one photo with the Echo Show camera only when the user explicitly asks (e.g. "is the light on in the room?"). The device shows a notice and plays a shutter sound. Returns a small JPEG (base64 by default), average brightness, and saves it under Pictures/EchoMuse unless save=false. If the privacy shutter is closed the photo is black and likely_shutter_closed is true; tell the user to open it. Prefer `device.status` light level for simple light questions.
- Supports `camera.clip` to record one short video clip only when the user explicitly asks. Duration is 1-10 seconds (default 5); audio is included by default and can be disabled with include_audio=false. Shows a notice and start/stop sounds, and saves MP4 under Movies/EchoMuse. Never records continuously or silently."""

    override fun specs(): Map<String, JSONObject> = linkedMapOf(
        "camera.snapshot" to spec("Take one photo with the Echo Show camera, only when the user explicitly asks. Returns a small JPEG (base64) and its average brightness. Saves the image under Pictures/EchoMuse by default.") {
            optional("include_image", "boolean", "false to return only brightness information (default true)")
            optional("save", "boolean", "false to skip saving the image under Pictures/EchoMuse (default true)")
            timeout(15_000)
        },
        "camera.clip" to spec("Record one short video clip (1-10 seconds) with the Echo Show camera and microphone, only when the user explicitly asks. Saves MP4 under Movies/EchoMuse.") {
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
        if (!hasPermission(ctx, android.Manifest.permission.CAMERA)) {
            return DeviceResult.error("not_permitted", "CAMERA permission is not granted on the device")
        }
        val includeImage = cameraBooleanParam(params, "include_image", true)
            ?: return DeviceResult.error("invalid_params", "include_image must be boolean")
        val save = cameraBooleanParam(params, "save", true)
            ?: return DeviceResult.error("invalid_params", "save must be boolean")
        if (!busy.compareAndSet(false, true)) return DeviceResult.error("busy", "another capture is in progress")
        try {
            if (!showNotice(ctx, scope, "撮影します", "Muse の依頼でカメラを1枚撮影します", 5)) {
                return DeviceResult.error("indicator_unavailable", "the on-screen notice could not be shown, so no photo was taken")
            }
            scope.ensureValid()
            playSound(MediaActionSound.SHUTTER_CLICK)
            val jpeg = captureStill(ctx) ?: return DeviceResult.error("capture_failed")
            scope.ensureValid()
            val result = snapshotResult(ctx, jpeg, includeImage, save)
            val payload = result.optJSONObject("payload")
            if (payload != null) {
                val closed = payload.optBoolean("likely_shutter_closed", false)
                Handler(Looper.getMainLooper()).post {
                    if (!scope.isValid()) return@post
                    if (closed) {
                        NoticeActivity.show(
                            ctx,
                            "シャッターが閉じています",
                            "カメラの物理シャッターを開けてから、もう一度お試しください",
                            timeoutSec = 4,
                        )
                    } else {
                        NoticeActivity.show(ctx, "撮影しました", "写真を保存しました", timeoutSec = 3)
                    }
                }
            }
            return result
        } finally {
            busy.set(false)
        }
    }

    private fun clip(ctx: Context, params: JSONObject, scope: CommandScope): JSONObject {
        if (!hasPermission(ctx, android.Manifest.permission.CAMERA)) {
            return DeviceResult.error("not_permitted", "CAMERA permission is not granted on the device")
        }
        val durationSec = cameraClipDurationSeconds(params)
            ?: return DeviceResult.error("invalid_params", "duration_sec must be an integer from 1 to $CAMERA_MAX_CLIP_SEC")
        val includeAudio = cameraBooleanParam(params, "include_audio", true)
            ?: return DeviceResult.error("invalid_params", "include_audio must be boolean")
        if (includeAudio && !hasPermission(ctx, android.Manifest.permission.RECORD_AUDIO)) {
            return DeviceResult.error("not_permitted", "RECORD_AUDIO permission is not granted on the device")
        }
        if (!busy.compareAndSet(false, true)) return DeviceResult.error("busy", "another capture is in progress")

        val temp = File(ctx.cacheDir, "echomuse-clip-${System.currentTimeMillis()}.mp4")
        var recorder: MediaRecorder? = null
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var thread: HandlerThread? = null
        var started = false
        try {
            val audioLabel = if (includeAudio) "（音声あり）" else ""
            if (!showNotice(ctx, scope, "動画を撮影します", "Muse の依頼で ${durationSec} 秒の動画を撮影します${audioLabel}", durationSec + 2)) {
                return DeviceResult.error("indicator_unavailable", "the on-screen notice could not be shown, so no video was recorded")
            }
            scope.ensureValid()

            val cm = ctx.getSystemService(CameraManager::class.java)
            val cameraId = cm.cameraIdList.firstOrNull()
                ?: return DeviceResult.error("camera_unavailable", "no camera found")
            val map = cm.getCameraCharacteristics(cameraId)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val size = selectRecorderSize(map)
            val rec = newRecorder()
            recorder = rec
            rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            if (includeAudio) rec.setAudioSource(MediaRecorder.AudioSource.MIC)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            rec.setOutputFile(temp.absolutePath)
            rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            rec.setVideoSize(size.width, size.height)
            rec.setVideoFrameRate(24)
            rec.setVideoEncodingBitRate(2_000_000)
            if (includeAudio) {
                rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                rec.setAudioChannels(1)
                rec.setAudioSamplingRate(48_000)
                rec.setAudioEncodingBitRate(128_000)
            }
            rec.setMaxDuration(durationSec * 1000 + 1_000)
            rec.setMaxFileSize(MAX_CLIP_BYTES)
            rec.prepare()

            thread = HandlerThread("echomuse-camera").apply { start() }
            val handler = Handler(thread.looper)
            val surface = rec.surface
            val ready = CountDownLatch(1)
            val configured = AtomicBoolean(false)
            scope.ensureValid()
            cm.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    device = d
                    try {
                        d.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                session = s
                                try {
                                    val request = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                        addTarget(surface)
                                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                    }.build()
                                    s.setRepeatingRequest(request, null, handler)
                                    configured.set(true)
                                } catch (e: Exception) {
                                    Log.w(TAG, "Camera record request failed", e)
                                } finally {
                                    ready.countDown()
                                }
                            }

                            override fun onConfigureFailed(s: CameraCaptureSession) {
                                ready.countDown()
                            }
                        }, handler)
                    } catch (e: Exception) {
                        Log.w(TAG, "Camera record session failed", e)
                        ready.countDown()
                    }
                }

                override fun onDisconnected(d: CameraDevice) {
                    ready.countDown()
                }

                override fun onError(d: CameraDevice, error: Int) {
                    Log.w(TAG, "Camera record error $error")
                    ready.countDown()
                }
            }, handler)

            if (!ready.await(8, TimeUnit.SECONDS) || !configured.get()) {
                return DeviceResult.error("capture_failed", "camera did not start")
            }
            scope.ensureValid()
            try {
                rec.start()
            } catch (e: Exception) {
                Log.w(TAG, "Clip start failed", e)
                return DeviceResult.error("capture_failed", "could not start recording")
            }
            started = true
            playSound(MediaActionSound.START_VIDEO_RECORDING)
            val startMs = SystemClock.elapsedRealtime()
            val limitMs = durationSec * 1000L
            var cancelled = false
            while (SystemClock.elapsedRealtime() - startMs < limitMs) {
                if (!scope.isValid()) {
                    cancelled = true
                    break
                }
                Thread.sleep(100)
            }
            val elapsedMs = minOf(SystemClock.elapsedRealtime() - startMs, limitMs)
            try {
                rec.stop()
            } catch (e: RuntimeException) {
                Log.w(TAG, "Clip stop failed", e)
                return DeviceResult.error("capture_failed", "could not finish recording")
            } finally {
                started = false
            }
            playSound(MediaActionSound.STOP_VIDEO_RECORDING)
            if (cancelled) scope.ensureValid()
            scope.ensureValid()
            val saved = saveFile(
                ctx,
                temp,
                "echomuse-${System.currentTimeMillis()}.mp4",
                "video/mp4",
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                "${Environment.DIRECTORY_MOVIES}/EchoMuse",
                MAX_SAVED_VIDEOS,
            ) ?: return DeviceResult.error("storage_failed", "could not save the video to Movies/EchoMuse")
            return DeviceResult.ok(
                JSONObject()
                    .put("width", size.width)
                    .put("height", size.height)
                    .put("duration_ms", elapsedMs)
                    .put("include_audio", includeAudio)
                    .put("mime", "video/mp4")
                    .put("file_size", temp.length())
                    .put("saved_uri", saved.uri)
                    .put("saved_path", saved.path)
            )
        } finally {
            if (started) runCatching { recorder?.stop() }
            runCatching { recorder?.reset() }
            runCatching { recorder?.release() }
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { thread?.quitSafely() }
            temp.delete()
            busy.set(false)
        }
    }

    private fun snapshotResult(ctx: Context, jpeg: ByteArray, includeImage: Boolean, save: Boolean): JSONObject {
        val full = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            ?: return DeviceResult.error("decode_failed")
        val scale = minOf(1f, TARGET_W.toFloat() / full.width, TARGET_H.toFloat() / full.height)
        val bmp = if (scale < 1f) {
            Bitmap.createScaledBitmap(full, (full.width * scale).toInt(), (full.height * scale).toInt(), true)
        } else {
            full
        }
        try {
            val mean = meanLuma(bmp)
            val bos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 70, bos)
            val out = JSONObject()
                .put("width", bmp.width)
                .put("height", bmp.height)
                .put("mean_brightness", mean)
                .put("likely_shutter_closed", mean < 6)
            if (includeImage) {
                out.put("mime", "image/jpeg")
                    .put("jpeg_base64", Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP))
            }
            if (save) {
                val saved = saveBytes(
                    ctx,
                    bos.toByteArray(),
                    "echomuse-${System.currentTimeMillis()}.jpg",
                    "image/jpeg",
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    "${Environment.DIRECTORY_PICTURES}/EchoMuse",
                    MAX_SAVED_PHOTOS,
                ) ?: return DeviceResult.error("storage_failed", "could not save the photo to Pictures/EchoMuse")
                out.put("saved", true).put("saved_uri", saved.uri).put("saved_path", saved.path)
            } else {
                out.put("saved", false)
            }
            return DeviceResult.ok(out)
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

    private fun showNotice(
        ctx: Context,
        scope: CommandScope,
        title: String,
        body: String,
        timeoutSec: Int,
    ): Boolean {
        scope.ensureValid()
        val done = CountDownLatch(1)
        val shown = AtomicBoolean(false)
        Handler(Looper.getMainLooper()).post {
            if (!scope.isValid()) {
                done.countDown()
                return@post
            }
            NoticeActivity.show(
                ctx,
                title,
                body,
                timeoutSec = timeoutSec,
                onShown = { ok ->
                    shown.set(ok)
                    done.countDown()
                },
            )
        }
        return done.await(3, TimeUnit.SECONDS) && shown.get()
    }

    private fun playSound(sound: Int) {
        val player = MediaActionSound()
        runCatching { player.play(sound) }
        Handler(Looper.getMainLooper()).postDelayed({ runCatching { player.release() } }, 3000L)
    }

    @SuppressLint("MissingPermission")
    private fun captureStill(ctx: Context): ByteArray? {
        val cm = ctx.getSystemService(CameraManager::class.java)
        val id = cm.cameraIdList.firstOrNull() ?: return null
        val map = cm.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val size = map.getOutputSizes(android.graphics.ImageFormat.JPEG)?.minByOrNull {
            abs(it.width * it.height - TARGET_W * TARGET_H)
        } ?: Size(TARGET_W, TARGET_H)

        val thread = HandlerThread("echomuse-camera").apply { start() }
        val handler = Handler(thread.looper)
        val reader = ImageReader.newInstance(size.width, size.height, android.graphics.ImageFormat.JPEG, 2)
        val result = AtomicReference<ByteArray?>(null)
        val done = CountDownLatch(1)
        val frames = AtomicInteger(0)
        val deviceRef = AtomicReference<CameraDevice?>(null)

        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                if (frames.incrementAndGet() >= WARMUP_FRAMES && result.get() == null) {
                    val buf = img.planes[0].buffer
                    result.set(ByteArray(buf.remaining()).also { buf.get(it) })
                    done.countDown()
                }
            } finally {
                img.close()
            }
        }, handler)

        try {
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    deviceRef.set(device)
                    try {
                        @Suppress("DEPRECATION")
                        device.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) {
                                try {
                                    val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                        addTarget(reader.surface)
                                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                    }.build()
                                    session.setRepeatingRequest(req, null, handler)
                                } catch (e: Exception) {
                                    Log.w(TAG, "Camera request failed", e)
                                    done.countDown()
                                }
                            }

                            override fun onConfigureFailed(session: CameraCaptureSession) {
                                done.countDown()
                            }
                        }, handler)
                    } catch (e: Exception) {
                        Log.w(TAG, "Camera session failed", e)
                        done.countDown()
                    }
                }

                override fun onDisconnected(device: CameraDevice) {
                    done.countDown()
                }

                override fun onError(device: CameraDevice, error: Int) {
                    Log.w(TAG, "Camera error $error")
                    done.countDown()
                }
            }, handler)
            done.await(8, TimeUnit.SECONDS)
            return result.get()
        } catch (e: Exception) {
            Log.w(TAG, "Camera capture failed", e)
            return null
        } finally {
            deviceRef.get()?.runCatching { close() }
            reader.close()
            thread.quitSafely()
        }
    }

    private fun selectRecorderSize(map: android.hardware.camera2.params.StreamConfigurationMap?): Size {
        val sizes = runCatching { map?.getOutputSizes(MediaRecorder::class.java) }.getOrNull()
        return sizes?.minByOrNull { abs(it.width * it.height - TARGET_W * TARGET_H) } ?: Size(TARGET_W, TARGET_H)
    }

    @Suppress("DEPRECATION")
    private fun newRecorder(): MediaRecorder = MediaRecorder()

    private fun hasPermission(ctx: Context, permission: String): Boolean =
        ctx.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private data class SavedFile(val uri: String, val path: String)

    @Suppress("DEPRECATION")
    private fun saveBytes(
        ctx: Context,
        bytes: ByteArray,
        name: String,
        mime: String,
        collection: Uri,
        relativePath: String,
        keep: Int,
    ): SavedFile? {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = ctx.contentResolver.insert(collection, values) ?: return null
        return try {
            ctx.contentResolver.openOutputStream(uri)?.use { out -> out.write(bytes) }
                ?: throw IOException("openOutputStream returned null")
            markComplete(ctx, uri)
            pruneCaptures(ctx, collection, keep)
            SavedFile(uri.toString(), File(Environment.getExternalStorageDirectory(), "$relativePath/$name").absolutePath)
        } catch (e: Exception) {
            Log.w(TAG, "Could not save captured photo", e)
            runCatching { ctx.contentResolver.delete(uri, null, null) }
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun saveFile(
        ctx: Context,
        file: File,
        name: String,
        mime: String,
        collection: Uri,
        relativePath: String,
        keep: Int,
    ): SavedFile? {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = ctx.contentResolver.insert(collection, values) ?: return null
        return try {
            ctx.contentResolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { input -> input.copyTo(out) }
            } ?: throw IOException("openOutputStream returned null")
            markComplete(ctx, uri)
            pruneCaptures(ctx, collection, keep)
            SavedFile(uri.toString(), File(Environment.getExternalStorageDirectory(), "$relativePath/$name").absolutePath)
        } catch (e: Exception) {
            Log.w(TAG, "Could not save captured video", e)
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
