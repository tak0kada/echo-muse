package jp.nuits.echomuse.device

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Full-screen notice shared by device features: alarms and timers (ringing), messages
 * Muse asks to show, and the camera indicator. Tapping anywhere or the button closes it.
 *
 * Launched from a background service, so the app needs "display over other apps"
 * (SYSTEM_ALERT_WINDOW) granted: `adb shell appops set jp.nuits.echomuse SYSTEM_ALERT_WINDOW allow`.
 */
class NoticeActivity : Activity() {
    companion object {
        private const val TAG = "EchoMuse"
        const val EXTRA_TITLE = "title"
        const val EXTRA_BODY = "body"
        const val EXTRA_RING = "ring"
        const val EXTRA_SPEAK = "speak"
        const val EXTRA_TIMEOUT_SEC = "timeout_sec"
        const val EXTRA_NOTICE_ID = "notice_id"
        const val EXTRA_CONFIRM_ID = "confirm_id"
        const val SHOW_CONFIRM_TIMEOUT_MS = 2_000L

        private val nextRequestId = AtomicLong()
        private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
        private val shownCallbacks = NoticeShownCallbacks { delayMs, action ->
            mainHandler.postDelayed(action, delayMs)
        }

        @Volatile
        private var activeActivity: NoticeActivity? = null

        @Volatile
        private var visibleNoticeId = ""

        private val dismissedNotices = ConcurrentHashMap.newKeySet<String>()

        /** True while the notice with [noticeId] is resumed, focused and not finishing. */
        fun isNoticeVisible(noticeId: String): Boolean =
            noticeId.isNotEmpty() && visibleNoticeId == noticeId

        /** Closes the notice with [noticeId]; remembers it if the activity has not been created yet. */
        fun dismissNotice(noticeId: String) {
            if (noticeId.isEmpty()) return
            dismissedNotices.add(noticeId)
            Handler(Looper.getMainLooper()).post {
                val activity = activeActivity
                if (activity != null && activity.noticeId == noticeId) {
                    dismissedNotices.remove(noticeId)
                    activity.finish()
                }
            }
        }

        /** Callbacks for whoever launched a notice (e.g. alarms that track dismissal). */
        @Volatile
        var onDismissed: ((noticeId: String, byUser: Boolean) -> Unit)? = null

        /**
         * Starts the notice. [onShown] receives true after the notice window is resumed and
         * focused, or false if starting fails or display is not confirmed within
         * [SHOW_CONFIRM_TIMEOUT_MS]. Callers that require a visible notice must wait for
         * onShown(true) before continuing.
         *
         * @return true if startActivity was accepted; this alone does not confirm display.
         */
        fun show(
            ctx: Context,
            title: String,
            body: String,
            ring: Boolean = false,
            speak: Boolean = false,
            timeoutSec: Int = 30,
            noticeId: String = "",
            onShown: ((Boolean) -> Unit)? = null,
        ): Boolean {
            if (noticeId.isNotEmpty() && dismissedNotices.remove(noticeId)) {
                onShown?.invoke(false)
                return false
            }
            val requestId = if (onShown != null) {
                val id = "notice-${nextRequestId.incrementAndGet()}"
                shownCallbacks.register(id, SHOW_CONFIRM_TIMEOUT_MS, onShown)
                id
            } else {
                ""
            }
            return try {
                ctx.startActivity(
                    Intent(ctx, NoticeActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        .putExtra(EXTRA_TITLE, title)
                        .putExtra(EXTRA_BODY, body)
                        .putExtra(EXTRA_RING, ring)
                        .putExtra(EXTRA_SPEAK, speak)
                        .putExtra(EXTRA_TIMEOUT_SEC, timeoutSec)
                        .putExtra(EXTRA_NOTICE_ID, noticeId)
                        .putExtra(EXTRA_CONFIRM_ID, requestId)
                )
                true
            } catch (e: Exception) {
                if (requestId.isNotEmpty()) shownCallbacks.fail(requestId)
                Log.w(TAG, "Could not show notice", e)
                false
            }
        }

        private fun confirmShown(id: String) {
            if (id.isEmpty()) return
            shownCallbacks.confirm(id)
        }
    }

    private val shownTracker = NoticeShownTracker()

    private val handler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var tone: ToneGenerator? = null
    private var speaker: NoticeSpeaker? = null
    private var beepsPaused = false
    private var noticeId = ""
    private var dismissedReported = false
    private lateinit var titleView: TextView
    private lateinit var bodyView: TextView
    private lateinit var closeButton: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        activeActivity = this
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        buildLayout()
        apply(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            reportDismissed(byUser = false)
            stopSound()
            apply(intent)
            updateNoticeVisibility()
            confirmCurrentNotice()
        }
    }

    override fun onResume() {
        super.onResume()
        shownTracker.onResume()
        shownTracker.onWindowFocusChanged(hasWindowFocus())
        updateNoticeVisibility()
        confirmCurrentNotice()
    }

    override fun onPause() {
        shownTracker.onPause()
        updateNoticeVisibility()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        shownTracker.onWindowFocusChanged(hasFocus)
        updateNoticeVisibility()
        if (hasFocus) confirmCurrentNotice()
    }

    private fun updateNoticeVisibility() {
        if (activeActivity !== this) return
        visibleNoticeId = if (shownTracker.isShown && !isFinishing) noticeId else ""
    }

    private fun confirmCurrentNotice() {
        val id = shownTracker.takeConfirmedId()
        if (id.isNullOrEmpty()) return
        confirmShown(id)
    }

    private fun buildLayout() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.rgb(12, 16, 24))
            setPadding(40, 24, 40, 24)
            setOnClickListener { finishByUser() }
        }
        titleView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 40f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        bodyView = TextView(this).apply {
            setTextColor(Color.rgb(220, 230, 240))
            textSize = 24f
            gravity = Gravity.CENTER
            maxLines = 6
        }
        closeButton = TextView(this).apply {
            setTextColor(Color.BLACK)
            textSize = 24f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = 40f
                setColor(Color.rgb(120, 230, 190))
            }
            setOnClickListener { finishByUser() }
        }
        root.addView(titleView, LinearLayout.LayoutParams(-1, -2))
        root.addView(bodyView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 16 })
        root.addView(closeButton, LinearLayout.LayoutParams(260, 80).apply { topMargin = 28 })
        setContentView(root)
    }

    private fun apply(intent: Intent) {
        dismissedReported = false
        noticeId = intent.getStringExtra(EXTRA_NOTICE_ID) ?: ""
        if (noticeId.isNotEmpty() && dismissedNotices.remove(noticeId)) {
            Handler(Looper.getMainLooper()).post { finish() }
            return
        }
        shownTracker.setPendingId(intent.getStringExtra(EXTRA_CONFIRM_ID) ?: "")
        val title = intent.getStringExtra(EXTRA_TITLE) ?: ""
        val body = intent.getStringExtra(EXTRA_BODY) ?: ""
        titleView.text = title
        bodyView.text = body
        bodyView.visibility = if (body.isEmpty()) View.GONE else View.VISIBLE
        handler.removeCallbacksAndMessages(null)
        val ring = intent.getBooleanExtra(EXTRA_RING, false)
        val speak = intent.getBooleanExtra(EXTRA_SPEAK, false)
        closeButton.text = if (ring) "止める" else "閉じる"
        if (ring) startRinging()
        if (speak) {
            val text = listOf(title, body).filter { it.isNotBlank() }.joinToString("。")
            handler.postDelayed({ speak(text) }, if (ring) 2500L else 0L)
        }
        val timeout = intent.getIntExtra(EXTRA_TIMEOUT_SEC, 30).coerceIn(3, 600)
        handler.postDelayed({ finishByTimeout() }, timeout * 1000L)
    }

    private fun startRinging() {
        val uri = RingtoneManager.getActualDefaultRingtoneUri(this, RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
        val mp = try {
            MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(this@NoticeActivity, uri)
                isLooping = true
                prepare()
                start()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Alarm sound unavailable, falling back to beeps", e)
            null
        }
        if (mp != null) {
            player = mp
        } else {
            tone = ToneGenerator(AudioManager.STREAM_ALARM, 90)
            beepLoop()
        }
    }

    private fun beepLoop() {
        val t = tone ?: return
        if (!beepsPaused) t.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 600)
        handler.postDelayed({ beepLoop() }, 1500L)
    }

    private fun pauseAlarmSound() {
        if (player?.isPlaying == true) player?.pause()
        beepsPaused = true
    }

    private fun resumeAlarmSound() {
        player?.start()
        beepsPaused = false
    }

    private fun speak(text: String) {
        if (text.isBlank()) return
        speaker = NoticeSpeaker(
            post = { delayMs, action -> handler.postDelayed(action, delayMs) },
            pauseRinging = ::pauseAlarmSound,
            resumeRinging = ::resumeAlarmSound,
        ).also { it.start(text) { onInit -> AndroidSpeechEngine(this, onInit) } }
    }

    private fun stopSound() {
        handler.removeCallbacksAndMessages(null)
        player?.runCatching { stop(); release() }
        player = null
        tone?.release()
        tone = null
        speaker?.stop()
        speaker = null
        beepsPaused = false
    }

    private fun reportDismissed(byUser: Boolean) {
        if (dismissedReported) return
        dismissedReported = true
        if (noticeId.isNotEmpty()) onDismissed?.invoke(noticeId, byUser)
    }

    private fun finishByUser() {
        reportDismissed(byUser = true)
        finish()
    }

    private fun finishByTimeout() {
        reportDismissed(byUser = false)
        finish()
    }

    override fun onDestroy() {
        if (activeActivity === this) {
            activeActivity = null
            visibleNoticeId = ""
        }
        reportDismissed(byUser = false)
        stopSound()
        super.onDestroy()
    }
}
