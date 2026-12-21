package jp.nuits.echomuse.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NoticeShownTest {
    @Test
    fun resumeWithoutFocusDoesNotConfirm() {
        val tracker = NoticeShownTracker()
        tracker.setPendingId("notice-1")
        tracker.onResume()
        assertNull(tracker.takeConfirmedId())

        tracker.onWindowFocusChanged(true)
        assertEquals("notice-1", tracker.takeConfirmedId())
        assertNull(tracker.takeConfirmedId())
    }

    @Test
    fun pauseClearsConfirmationState() {
        val tracker = NoticeShownTracker()
        tracker.setPendingId("notice-1")
        tracker.onResume()
        tracker.onWindowFocusChanged(true)
        tracker.onPause()
        assertNull(tracker.takeConfirmedId())

        tracker.onResume()
        tracker.onWindowFocusChanged(true)
        assertEquals("notice-1", tracker.takeConfirmedId())
    }

    @Test
    fun isShownRequiresResumeAndFocus() {
        val tracker = NoticeShownTracker()
        tracker.onResume()
        assertFalse(tracker.isShown)
        tracker.onWindowFocusChanged(true)
        assertTrue(tracker.isShown)
        tracker.onPause()
        assertFalse(tracker.isShown)
        tracker.onResume()
        assertFalse(tracker.isShown)
    }

    @Test
    fun timeoutFailsOnce() {
        val actions = mutableListOf<() -> Unit>()
        val callbacks = NoticeShownCallbacks { _, action -> actions.add(action) }
        val results = mutableListOf<Boolean>()
        callbacks.register("notice-1", 2_000L, { results.add(it) })
        assertTrue(results.isEmpty())

        actions.single().invoke()
        assertEquals(listOf(false), results)
        actions.single().invoke()
        assertEquals(listOf(false), results)
    }

    @Test
    fun confirmPreventsTimeoutFailure() {
        val actions = mutableListOf<() -> Unit>()
        val callbacks = NoticeShownCallbacks { _, action -> actions.add(action) }
        val results = mutableListOf<Boolean>()
        callbacks.register("notice-1", 2_000L, { results.add(it) })
        callbacks.confirm("notice-1")
        actions.single().invoke()
        assertEquals(listOf(true), results)
    }
}
