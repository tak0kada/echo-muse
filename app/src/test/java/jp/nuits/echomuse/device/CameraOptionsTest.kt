package jp.nuits.echomuse.device

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraOptionsTest {
    @Test
    fun clipDurationDefaultsToFive() {
        assertEquals(5, cameraClipDurationSeconds(JSONObject()))
    }

    @Test
    fun clipDurationAcceptsOneToTen() {
        assertEquals(1, cameraClipDurationSeconds(JSONObject().put("duration_sec", 1)))
        assertEquals(10, cameraClipDurationSeconds(JSONObject().put("duration_sec", 10)))
    }

    @Test
    fun clipDurationRejectsOutOfRangeAndWrongType() {
        assertNull(cameraClipDurationSeconds(JSONObject().put("duration_sec", 0)))
        assertNull(cameraClipDurationSeconds(JSONObject().put("duration_sec", 11)))
        assertNull(cameraClipDurationSeconds(JSONObject().put("duration_sec", 5.5)))
        assertNull(cameraClipDurationSeconds(JSONObject().put("duration_sec", "5")))
    }

    @Test
    fun booleanParamsAcceptOnlyBooleans() {
        assertEquals(true, cameraBooleanParam(JSONObject(), "save", true))
        assertEquals(false, cameraBooleanParam(JSONObject().put("save", false), "save", true))
        assertNull(cameraBooleanParam(JSONObject().put("save", "false"), "save", true))
        assertNull(cameraBooleanParam(JSONObject().put("save", 1), "save", true))
    }

    @Test
    fun pruningKeepsNewestCaptures() {
        assertEquals(emptyList<Long>(), captureIdsToPrune(listOf(1L, 2L, 3L), 3))
        assertEquals(listOf(1L, 2L), captureIdsToPrune(listOf(1L, 2L, 3L, 4L), 2))
        assertEquals(listOf(1L, 2L, 3L), captureIdsToPrune(listOf(1L, 2L, 3L), 0))
    }

    @Test
    fun darkReasonUsesAmbientLight() {
        assertNull(darkReasonFor(6, 100f))
        assertEquals("shutter_closed", darkReasonFor(2, 30f))
        assertEquals("dark_room", darkReasonFor(2, 3f))
        assertEquals("unknown", darkReasonFor(2, null))
        assertEquals("unknown", darkReasonFor(2, -1f))
    }

    @Test
    fun likelyShutterClosedExcludesKnownDarkRoom() {
        assertEquals(false, likelyShutterClosed(darkReasonFor(10, 30f)))
        assertEquals(true, likelyShutterClosed(darkReasonFor(2, 30f)))
        assertEquals(false, likelyShutterClosed(darkReasonFor(2, 3f)))
        assertEquals(true, likelyShutterClosed(darkReasonFor(2, null)))
    }
}
