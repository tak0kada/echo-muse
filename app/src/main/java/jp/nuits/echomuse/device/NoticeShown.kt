package jp.nuits.echomuse.device

import java.util.concurrent.ConcurrentHashMap

/** Tracks whether a notice is resumed and focused before confirming it was shown. */
internal class NoticeShownTracker {
    private var resumed = false
    private var focused = false
    private var pendingId = ""

    val isShown: Boolean get() = resumed && focused

    fun setPendingId(id: String) {
        pendingId = id
    }

    fun onResume() {
        resumed = true
    }

    fun onPause() {
        resumed = false
        focused = false
    }

    fun onWindowFocusChanged(hasFocus: Boolean) {
        focused = hasFocus
    }

    /** Returns the pending id once, only after both resume and window focus. */
    fun takeConfirmedId(): String? {
        if (!isShown || pendingId.isEmpty()) return null
        return pendingId.also { pendingId = "" }
    }
}

/** Delivers a single true/false result per notice request, including timeout. */
internal class NoticeShownCallbacks(
    private val post: (delayMs: Long, action: () -> Unit) -> Unit,
) {
    private val pending = ConcurrentHashMap<String, (Boolean) -> Unit>()

    fun register(id: String, timeoutMs: Long, callback: (Boolean) -> Unit) {
        pending[id] = callback
        post(timeoutMs) { pending.remove(id)?.invoke(false) }
    }

    fun confirm(id: String) {
        pending.remove(id)?.invoke(true)
    }

    fun fail(id: String) {
        pending.remove(id)?.invoke(false)
    }
}
