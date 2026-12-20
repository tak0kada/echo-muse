package jp.nuits.echomuse.device

import org.json.JSONObject

internal const val CAMERA_DEFAULT_CLIP_SEC = 5
internal const val CAMERA_MAX_CLIP_SEC = 10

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

internal fun captureIdsToPrune(idsOldestFirst: List<Long>, keep: Int): List<Long> {
    if (keep <= 0) return idsOldestFirst
    if (idsOldestFirst.size <= keep) return emptyList()
    return idsOldestFirst.take(idsOldestFirst.size - keep)
}
