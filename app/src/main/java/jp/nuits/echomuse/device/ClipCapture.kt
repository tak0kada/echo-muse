package jp.nuits.echomuse.device

import android.content.Context
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.media.MediaActionSound
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import jp.nuits.echomuse.service.EchoMuseRuntime
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Records a short clip. MediaRecorder records video only; with audio, [ClipAudioRecorder] captures
 * the microphone and [muxClip] combines both into one MP4 (see docs/device-commands.md for why).
 */
internal object ClipCapture {
    private const val TAG = "EchoMuse"
    private const val MAX_CLIP_BYTES = 20L * 1024L * 1024L

    /**
     * Records into [out] and returns the clip size and length. Throws if any stage fails. One camera
     * session carries both outputs from the start; only the preview streams until recording begins,
     * so the field of view never changes.
     */
    fun record(
        ctx: Context,
        guard: CaptureGuard,
        out: File,
        durationSec: Int,
        includeAudio: Boolean,
        preview: Surface,
    ): JSONObject {
        val cm = ctx.getSystemService(CameraManager::class.java)
        val cameraId = firstCameraId(cm)
        val size = nearestCaptureSize(streamMap(cm, cameraId)?.getOutputSizes(MediaRecorder::class.java))
        @Suppress("DEPRECATION")
        val rec = MediaRecorder()
        val recorderFailed = AtomicBoolean(false)
        val videoTemp = File(out.parentFile, "${out.nameWithoutExtension}-video.mp4")
        var audio: ClipAudioRecorder? = null
        var audioSuspended = false
        try {
            rec.setOnErrorListener { _, what, extra ->
                Log.w(TAG, "MediaRecorder error: what=$what extra=$extra")
                recorderFailed.set(true)
            }
            rec.prepareClip(if (includeAudio) videoTemp else out, size, durationSec)
            CameraSession(cm, cameraId, guard).use { camera ->
                camera.open(
                    listOf(rec.surface, preview),
                    CameraDevice.TEMPLATE_RECORD,
                    repeatingTargets = listOf(preview),
                )
                CaptureFlow.runCountdown(guard)
                camera.await(camera.ready, SystemClock.elapsedRealtime() + CAMERA_TIMEOUT_MS)
                guard.ensureActive()
                val preflight = PhotoCapture.previewPayload(ctx, guard)
                if (preflight.optString("dark_reason", "") == "shutter_closed") {
                    throw CaptureException("shutter_closed", "the camera shutter appears to be closed")
                }
                val thumbnail = preflight.optString("jpeg_base64", "")
                if (includeAudio) {
                    // The wake-word loop also reads the microphone; hand it to the clip.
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
                    CaptureFlow.playSound(MediaActionSound.START_VIDEO_RECORDING)
                    val elapsedMs = awaitClip(guard, camera, durationSec) { recorderFailed.get() || audio?.failed == true }
                    val stopped = runCatching { rec.stop() }.onFailure { Log.w(TAG, "Clip stop failed", it) }.isSuccess
                    if (!stopped) throw CaptureException("capture_failed", "could not finish recording")
                    camera.check("camera failed during recording")
                    if (recorderFailed.get()) throw CaptureException("capture_failed", "recorder failed during recording")
                    audio?.let { mic ->
                        try {
                            val (format, samples) = mic.finish()
                            muxClip(videoTemp, format, samples, out)
                        } catch (e: IOException) {
                            Log.w(TAG, "Clip audio could not be added", e)
                            throw CaptureException("capture_failed", "could not record the microphone audio")
                        }
                    }
                    val result = JSONObject()
                        .put("width", size.width)
                        .put("height", size.height)
                        .put("duration_ms", elapsedMs)
                    if (thumbnail.isNotEmpty()) result.put("thumbnail_jpeg_base64", thumbnail)
                    return result
                } finally {
                    NoticeActivity.setRecording(guard.noticeId, null)
                    CaptureFlow.playSound(MediaActionSound.STOP_VIDEO_RECORDING)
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

    /** Shows `REC N s` until [durationSec] has passed or something failed; returns the recorded length. */
    private fun awaitClip(guard: CaptureGuard, camera: CameraSession, durationSec: Int, failed: () -> Boolean): Long {
        val startMs = SystemClock.elapsedRealtime()
        val limitMs = durationSec * 1000L
        var lastShownSec = -1
        while (SystemClock.elapsedRealtime() - startMs < limitMs) {
            guard.ensureActive()
            if (camera.failed || failed()) break
            val leftMs = limitMs - (SystemClock.elapsedRealtime() - startMs)
            val remainingSec = ((leftMs + 999L) / 1000L).toInt().coerceAtLeast(0)
            if (remainingSec != lastShownSec) {
                lastShownSec = remainingSec
                NoticeActivity.setRecording(guard.noticeId, remainingSec)
            }
            Thread.sleep(50)
        }
        return minOf(SystemClock.elapsedRealtime() - startMs, limitMs)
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
}
