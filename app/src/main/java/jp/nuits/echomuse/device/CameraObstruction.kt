package jp.nuits.echomuse.device

/**
 * Why the camera cannot see anything, judged from the image and the ambient light together. This is
 * the only place that decides it; the error for Muse and the notice for the user both come from here.
 *
 * | Image  | Ambient light | Result           |
 * |--------|---------------|------------------|
 * | bright | any           | null (can see)   |
 * | black  | lit room      | [SHUTTER_CLOSED] |
 * | black  | dark room     | [DARK_ROOM]      |
 * | black  | no reading    | [UNDETERMINED]   |
 */
internal enum class CameraObstruction(
    private val code: String,
    private val message: String,
    private val noticeTitle: String,
    private val noticeAdvice: String,
) {
    SHUTTER_CLOSED(
        "shutter_closed",
        "the room is lit but the camera sees nothing, so the camera shutter appears to be closed",
        "シャッターが閉じているようです",
        "シャッターを開けて、もう一度お試しください",
    ),

    /** The shutter may be closed as well: an image taken in a dark room cannot tell. */
    DARK_ROOM(
        "dark_room",
        "the room is too dark for the camera; turn on a light (the shutter cannot be checked in the dark)",
        "部屋が暗いようです",
        "照明をつけて、もう一度お試しください",
    ),
    UNDETERMINED(
        "shutter_closed_or_dark_room",
        "the camera sees nothing: either the shutter is closed or the room is dark (no ambient light reading)",
        "シャッターが閉じているか、部屋が暗いようです",
        "シャッターと照明を確認して、もう一度お試しください",
    );

    /** Ends the capture with this reason; [notCaptured] says what was not done, for Muse. */
    fun toException(notCaptured: String) = CaptureException(
        code,
        "$message; $notCaptured",
        CaptureFlow.Completion(noticeTitle, "撮影を中止しました。$noticeAdvice", 4),
    )

    companion object {
        private const val BLACK_IMAGE_LUMA = 6
        private const val LIT_ROOM_LUX = 15f

        /** Null when the camera can see. [readAmbientLux] takes time, so it is called only for a black image. */
        fun detect(meanLuma: Int, readAmbientLux: () -> Float?): CameraObstruction? {
            if (meanLuma >= BLACK_IMAGE_LUMA) return null
            val lux = readAmbientLux()
            return when {
                lux == null || lux < 0f -> UNDETERMINED
                lux >= LIT_ROOM_LUX -> SHUTTER_CLOSED
                else -> DARK_ROOM
            }
        }
    }
}
