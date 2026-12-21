package jp.nuits.echomuse.device

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import jp.nuits.echomuse.device.CaptureFlow.Completion
import jp.nuits.echomuse.service.EchoMuseRuntime
import org.json.JSONObject
import java.io.File

/**
 * Still photos and short video clips on explicit request. Never silent: each capture waits for a
 * full-screen notice to be visible and focused, keeps that notice alive until capture ends, and
 * aborts if the user closes it or the pairing owner changes. It plays shutter/recording sounds and
 * saves results in MediaStore with a bounded retention count. A dark photo is classified with the
 * ambient light sensor as a dark room, a likely closed shutter, or unknown when no
 * ambient reading is available. Video is rejected when a preflight still shows a likely closed
 * shutter, and returns that still as a thumbnail because the clip itself remains on the device.
 *
 * This file holds the commands. [CaptureFlow] runs the notice, countdown and voice-call hold,
 * [PhotoCapture] and [ClipCapture] drive the camera, and [CaptureStorage] saves the results.
 *
 * Needs `adb shell pm grant jp.nuits.echomuse android.permission.CAMERA` and, for video with audio,
 * RECORD_AUDIO.
 */
object CameraModule : DeviceCommandModule {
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
        return CaptureFlow.run(ctx, scope, "撮影します", "Muse の依頼で写真を1枚撮影します", "no photo was taken") { guard, preview ->
            val jpeg = PhotoCapture.capture(ctx, guard, preview)
            guard.ensureActive()
            val payload = PhotoCapture.payload(ctx, guard, jpeg, includeImage, save)
            payload to photoCompletion(payload.optString("dark_reason", ""), save)
        }
    }

    private fun photoCompletion(darkReason: String, saved: Boolean): Completion = when (darkReason) {
        "shutter_closed" -> Completion(
            "シャッターが閉じている可能性があります",
            "室内は明るいのに画像が暗いです。シャッターを確認してください",
            4,
        )
        "dark_room" -> Completion("部屋が暗いようです", "照明が消えている可能性があります。照明をつけて再試行してください", 4)
        "unknown" -> Completion("画像が暗いです", "シャッターと照明を確認してください", 4)
        else -> if (saved) Completion("写真を保存しました", "写真をPictures/EchoMuseに保存しました", 3) else Completion("撮影しました", "写真は保存していません", 3)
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
        return CaptureFlow.run(ctx, scope, "動画を撮影します", body, "no video was recorded") { guard, preview ->
            val temp = File(ctx.cacheDir, "echomuse-clip-${System.currentTimeMillis()}.mp4")
            try {
                val payload = ClipCapture.record(ctx, guard, temp, durationSec, includeAudio, preview)
                guard.ensureActive()
                val saved = CaptureStorage.saveVideo(ctx, temp)
                payload
                    .put("include_audio", includeAudio)
                    .put("mime", "video/mp4")
                    .put("file_size", temp.length())
                    .put("saved_uri", saved.uri)
                    .put("saved_path", saved.path)
                payload to Completion("動画を保存しました", "${durationSec}秒の動画をMovies/EchoMuseに保存しました", 3)
            } finally {
                temp.delete()
            }
        }
    }

    private fun hasPermission(ctx: Context, permission: String): Boolean =
        ctx.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
}
