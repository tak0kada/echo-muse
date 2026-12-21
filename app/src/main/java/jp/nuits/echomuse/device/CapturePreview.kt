package jp.nuits.echomuse.device

import android.os.SystemClock
import android.view.Surface

/** Shares the live preview surface of the active capture notice with the camera module. */
internal object CapturePreview {
    private val lock = Object()
    private var ownerId = ""
    private var surface: Surface? = null

    fun publish(noticeId: String, surface: Surface) {
        if (noticeId.isEmpty() || !surface.isValid) return
        synchronized(lock) {
            ownerId = noticeId
            this.surface = surface
            lock.notifyAll()
        }
    }

    fun release(noticeId: String, surface: Surface? = null) {
        synchronized(lock) {
            if (ownerId == noticeId && (surface == null || this.surface === surface)) {
                ownerId = ""
                this.surface = null
                lock.notifyAll()
            }
        }
    }

    fun await(noticeId: String, timeoutMs: Long): Surface? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        synchronized(lock) {
            while (true) {
                val current = surface
                if (ownerId == noticeId && current != null && current.isValid) return current
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0) return null
                try {
                    lock.wait(minOf(remaining, 100L))
                } catch (_: InterruptedException) {
                    return null
                }
            }
        }
    }
}
