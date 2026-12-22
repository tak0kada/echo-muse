package jp.nuits.echomuse.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraObstructionTest {
    private fun detect(luma: Int, lux: Float?) = CameraObstruction.detect(luma) { lux }

    @Test
    fun combinesImageBrightnessAndAmbientLight() {
        assertEquals(CameraObstruction.SHUTTER_CLOSED, detect(5, 15f))
        assertEquals(CameraObstruction.DARK_ROOM, detect(5, 14f))
        assertEquals(CameraObstruction.DARK_ROOM, detect(5, 0f))
        assertEquals(CameraObstruction.UNDETERMINED, detect(5, null))
        assertEquals(CameraObstruction.UNDETERMINED, detect(5, -1f))
        for (lux in listOf(0f, 400f, null)) assertNull(detect(6, lux))
    }

    @Test
    fun readsAmbientLightOnlyForABlackImage() {
        var reads = 0
        CameraObstruction.detect(6) { reads++; 400f }
        assertEquals(0, reads)
        CameraObstruction.detect(5) { reads++; 400f }
        assertEquals(1, reads)
    }

    @Test
    fun everyObstructionTellsMuseAndTheUser() {
        val codes = CameraObstruction.values().map { obstruction ->
            val error = obstruction.toException("no photo was taken")
            assertTrue(error.message!!.endsWith("; no photo was taken"))
            assertTrue(error.notice!!.body.startsWith("撮影を中止しました。"))
            error.code
        }
        assertEquals(listOf("shutter_closed", "dark_room", "shutter_closed_or_dark_room"), codes)
    }
}
