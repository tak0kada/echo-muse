package jp.nuits.echomuse.device

import android.content.Context
import android.media.MediaActionSound
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import jp.nuits.echomuse.service.EchoMuseRuntime
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * The visible part of a capture shared by photos and clips: one capture at a time behind a
 * full-screen notice with a live preview, the countdown, the completion notice and the sounds.
 * See docs/device-commands.md for the whole flow with a voice call.
 */
internal object CaptureFlow {
    const val PREVIEW_TIMEOUT_MS = 1_500L
    private const val CAPTURE_COUNTDOWN_SEC = 3
    private const val NOTICE_TIMEOUT_SEC = 120
    private val busy = AtomicBoolean(false)
    private val nextNoticeId = AtomicLong()

    /** The notice shown once a capture has finished. */
    class Completion(val title: String, val body: String, val timeoutSec: Int)

    /**
     * Runs [block] as the only capture, behind a visible notice. [block] must release the camera
     * and recorder before it returns, because the notice is closed right after it.
     *
     * In a voice call Muse finishes speaking first and stays quiet from the capture screen until the
     * completion notice closes. The result is returned only then, so Muse's comment on it starts
     * after the hold and plays on the Muse screen.
     */
    fun run(
        ctx: Context,
        scope: CommandScope,
        title: String,
        body: String,
        notCaptured: String,
        block: (CaptureGuard, Surface) -> Pair<JSONObject, Completion>,
    ): JSONObject {
        if (!busy.compareAndSet(false, true)) return DeviceResult.error("busy", "another capture is in progress")
        val guard = CaptureGuard(scope, "camera-${nextNoticeId.incrementAndGet()}")
        var callHold: AutoCloseable? = null
        try {
            callHold = EchoMuseRuntime.holdCallForCapture { scope.ensureValid() }
            if (!showCaptureNotice(ctx, guard, title, body)) {
                throw CaptureException("indicator_unavailable", "the on-screen notice could not be shown, so $notCaptured")
            }
            guard.ensureActive()
            val preview = CapturePreview.await(guard.noticeId, PREVIEW_TIMEOUT_MS)
            guard.ensureActive()
            if (preview == null) {
                throw CaptureException("indicator_unavailable", "the camera preview could not be shown, so $notCaptured")
            }
            val (payload, completion) = block(guard, preview)
            showCompletion(ctx, guard, completion, inCall = callHold != null)
            return DeviceResult.ok(payload)
        } catch (e: CaptureException) {
            e.notice?.let { showCompletion(ctx, guard, it, inCall = callHold != null) }
            return DeviceResult.error(e.code, e.message ?: "")
        } finally {
            NoticeActivity.setCountdown(guard.noticeId, null)
            NoticeActivity.setRecording(guard.noticeId, null)
            CapturePreview.release(guard.noticeId)
            NoticeActivity.dismissNotice(guard.noticeId)
            callHold?.close()
            busy.set(false)
        }
    }

    /** Replaces the capture notice with [completion]; in a call, waits until it has closed. */
    private fun showCompletion(ctx: Context, guard: CaptureGuard, completion: Completion, inCall: Boolean) {
        val noticeId = "${guard.noticeId}-done"
        NoticeActivity.dismissNotice(guard.noticeId)
        postNotice(ctx, guard.scope, completion.title, completion.body, completion.timeoutSec, noticeId)
        if (inCall) awaitNoticeClosed(noticeId, completion.timeoutSec)
    }

    /** Shows the countdown on the capture notice, aborting as soon as the capture is not allowed. */
    fun runCountdown(guard: CaptureGuard) {
        try {
            for (remaining in CAPTURE_COUNTDOWN_SEC downTo 1) {
                guard.ensureActive()
                NoticeActivity.setCountdown(guard.noticeId, remaining)
                val until = SystemClock.elapsedRealtime() + 1000L
                while (true) {
                    guard.ensureActive()
                    val left = until - SystemClock.elapsedRealtime()
                    if (left <= 0L) break
                    Thread.sleep(minOf(left, 50L))
                }
            }
        } finally {
            NoticeActivity.setCountdown(guard.noticeId, null)
        }
    }

    /** Loaded once and kept for the process, so each sound plays without a fresh SoundPool. */
    private val sounds by lazy {
        MediaActionSound().apply {
            load(MediaActionSound.SHUTTER_CLICK)
            load(MediaActionSound.START_VIDEO_RECORDING)
            load(MediaActionSound.STOP_VIDEO_RECORDING)
        }
    }

    fun playSound(sound: Int) {
        runCatching { sounds.play(sound) }
    }

    /** Waits until the completion notice [noticeId] has appeared and closed again. */
    private fun awaitNoticeClosed(noticeId: String, timeoutSec: Int) {
        val start = SystemClock.elapsedRealtime()
        val deadline = start + timeoutSec * 1000L + 1_000L
        // The notice takes a moment to appear; stop waiting for it after 2 s.
        while (!NoticeActivity.isNoticeVisible(noticeId) && SystemClock.elapsedRealtime() < start + 2_000L) {
            Thread.sleep(50)
        }
        while (NoticeActivity.isNoticeVisible(noticeId) && SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(50)
        }
    }

    private fun showCaptureNotice(ctx: Context, guard: CaptureGuard, title: String, body: String): Boolean {
        guard.scope.ensureValid()
        val done = CountDownLatch(1)
        val shown = AtomicBoolean(false)
        postNotice(ctx, guard.scope, title, body, NOTICE_TIMEOUT_SEC, guard.noticeId, preview = true) { ok ->
            shown.set(ok)
            done.countDown()
        }
        val completed = done.await(3, TimeUnit.SECONDS)
        guard.scope.ensureValid()
        return completed && shown.get() && NoticeActivity.isNoticeVisible(guard.noticeId)
    }

    private fun postNotice(
        ctx: Context,
        scope: CommandScope,
        title: String,
        body: String,
        timeoutSec: Int,
        noticeId: String = "",
        preview: Boolean = false,
        onShown: ((Boolean) -> Unit)? = null,
    ) {
        Handler(Looper.getMainLooper()).post {
            if (scope.isValid()) {
                NoticeActivity.show(ctx, title, body, timeoutSec = timeoutSec, noticeId = noticeId, preview = preview, onShown = onShown)
            } else {
                onShown?.invoke(false)
            }
        }
    }
}
