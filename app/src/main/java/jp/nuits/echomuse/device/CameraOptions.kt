package jp.nuits.echomuse.device

import org.json.JSONObject

internal const val CAMERA_DEFAULT_CLIP_SEC = 5
internal const val CAMERA_MAX_CLIP_SEC = 10
internal const val DARK_LUMA_THRESHOLD = 6
internal const val LIT_ROOM_LUX_THRESHOLD = 15f

internal fun cameraClipDurationSeconds(params: JSONObject): Int? {
    if (!params.has("duration_sec") || params.isNull("duration_sec")) return CAMERA_DEFAULT_CLIP_SEC
    return when (val raw = params.opt("duration_sec")) {
        is Int -> raw.takeIf { it in 1..CAMERA_MAX_CLIP_SEC }
        is Long -> raw.takeIf { it in 1..CAMERA_MAX_CLIP_SEC }?.toInt()
        else -> null
    }
}

internal fun cameraBooleanParam(params: JSONObject, name: String, default: Boolean): Boolean? {
    if (!params.has(name) || params.isNull(name)) return default
    return when (val raw = params.opt(name)) {
        is Boolean -> raw
        else -> null
    }
}

internal fun captureIdsToPrune(idsOldestFirst: List<Long>, keep: Int): List<Long> =
    idsOldestFirst.dropLast(keep.coerceAtLeast(0))

/**
 * Classifies a dark photo using the ambient light sensor. Returns null when the photo is not dark;
 * otherwise "shutter_or_obstructed", "dark_room", or "unknown" when no lux reading is available.
 */
internal fun darkReasonFor(meanLuma: Int, ambientLux: Float?): String? {
    if (meanLuma >= DARK_LUMA_THRESHOLD) return null
    if (ambientLux == null || ambientLux < 0f) return "unknown"
    return if (ambientLux >= LIT_ROOM_LUX_THRESHOLD) "shutter_or_obstructed" else "dark_room"
}

internal fun likelyShutterClosed(meanLuma: Int, ambientLux: Float?): Boolean {
    val reason = darkReasonFor(meanLuma, ambientLux)
    return reason == "shutter_or_obstructed" || reason == "unknown"
}
