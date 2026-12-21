package jp.nuits.echomuse.device

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale

internal interface SpeechEngine {
    /** Selects a Japanese voice; false if there is none. */
    fun useJapanese(): Boolean

    /**
     * Queues [text]; false if the engine refused it. Once queued, [onStart] reports that it is being
     * read and [onEnd] that it finished, failed or was stopped. Both may come from any thread.
     */
    fun speak(text: String, onStart: () -> Unit, onEnd: () -> Unit): Boolean

    fun shutdown()
}

/**
 * Reads a notice aloud over a ringing alarm. The alarm is paused only once an engine is ready to
 * speak and resumes when the engine reports the end or a failure, so a missing or broken engine
 * never silences it for long. Use from the main thread.
 */
internal class NoticeSpeaker(
    private val post: (delayMs: Long, action: () -> Unit) -> Unit,
    private val pauseRinging: () -> Unit,
    private val resumeRinging: () -> Unit,
) {
    companion object {
        /** Give up on an engine that accepted the text but never starts reading it. */
        const val START_TIMEOUT_MS = 5_000L

        /** Give up on an engine that never reports the end; far longer than reading should take. */
        fun endTimeoutMs(text: String): Long = 10_000L + text.length * 400L
    }

    private var engine: SpeechEngine? = null
    private var started = false
    private var finished = false

    /** [create] may report its result before it returns, as [TextToSpeech] is allowed to. */
    fun start(text: String, create: (onInit: (ready: Boolean) -> Unit) -> SpeechEngine) {
        // Posting makes sure [engine] is assigned before the result is handled.
        engine = create { ready -> post(0L) { onReady(ready, text) } }
    }

    private fun onReady(ready: Boolean, text: String) {
        val e = engine
        if (finished || e == null || !ready || !e.useJapanese()) return
        pauseRinging()
        val queued = e.speak(
            text,
            onStart = { post(0L) { onStarted(text) } },
            onEnd = { post(0L) { finish() } },
        )
        if (queued) post(START_TIMEOUT_MS) { if (!started) finish() } else finish()
    }

    private fun onStarted(text: String) {
        if (started || finished) return
        started = true
        post(endTimeoutMs(text)) { finish() }
    }

    private fun finish() {
        if (finished) return
        stop() // a late engine must not talk over the alarm
        resumeRinging()
    }

    fun stop() {
        finished = true
        engine?.shutdown()
        engine = null
    }
}

internal class AndroidSpeechEngine(ctx: Context, onInit: (Boolean) -> Unit) : SpeechEngine {
    private val tts = TextToSpeech(ctx) { status ->
        if (status != TextToSpeech.SUCCESS) Log.w(TAG, "No text-to-speech engine; notice is shown without speech")
        onInit(status == TextToSpeech.SUCCESS)
    }

    override fun useJapanese(): Boolean {
        val ok = tts.setLanguage(Locale.JAPAN) >= TextToSpeech.LANG_AVAILABLE
        if (!ok) Log.w(TAG, "Text-to-speech engine has no Japanese voice")
        return ok
    }

    override fun speak(text: String, onStart: () -> Unit, onEnd: () -> Unit): Boolean {
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = onStart()

            override fun onDone(utteranceId: String?) = onEnd()

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = onEnd()

            override fun onError(utteranceId: String?, errorCode: Int) {
                Log.w(TAG, "Text-to-speech failed ($errorCode)")
                onEnd()
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) = onEnd()
        })
        return tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "notice") == TextToSpeech.SUCCESS
    }

    override fun shutdown() {
        tts.runCatching { stop(); shutdown() }
    }

    private companion object {
        const val TAG = "EchoMuse"
    }
}
