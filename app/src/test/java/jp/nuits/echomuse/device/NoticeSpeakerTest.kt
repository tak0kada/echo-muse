package jp.nuits.echomuse.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NoticeSpeakerTest {
    private class Task(val at: Long, val action: () -> Unit)

    private val text = "起床"
    private val tasks = mutableListOf<Task>()
    private var now = 0L
    private var ringing = true
    private var pauses = 0
    private var resumes = 0
    private val speaker = NoticeSpeaker(
        post = { delayMs, action -> tasks += Task(now + delayMs, action) },
        pauseRinging = { ringing = false; pauses++ },
        resumeRinging = { ringing = true; resumes++ },
    )

    private class FakeEngine(val japanese: Boolean = true, val accepts: Boolean = true) : SpeechEngine {
        val spoken = mutableListOf<String>()
        var shutdowns = 0
        var onStart: () -> Unit = {}
        var onEnd: () -> Unit = {}
        override fun useJapanese() = japanese
        override fun speak(text: String, onStart: () -> Unit, onEnd: () -> Unit): Boolean {
            spoken += text
            this.onStart = onStart
            this.onEnd = onEnd
            return accepts
        }
        override fun shutdown() { shutdowns++ }
    }

    /** Runs everything due within [ms], like the main thread's message queue. */
    private fun advance(ms: Long = 0L) {
        val end = now + ms
        while (true) {
            val next = tasks.filter { it.at <= end }.minByOrNull { it.at } ?: break
            tasks.remove(next)
            now = next.at
            next.action()
        }
        now = end
    }

    /** Reports the init result before the engine is returned, the order that silenced the alarm. */
    private fun start(ready: Boolean, engine: FakeEngine = FakeEngine()): FakeEngine {
        speaker.start(text) { onInit -> onInit(ready); engine }
        return engine
    }

    @Test
    fun keepsRingingWhenInitFailsInsideConstructor() {
        start(ready = false)
        advance()
        assertTrue(ringing)
        assertEquals(0, pauses)
    }

    @Test
    fun keepsRingingWithoutJapaneseVoice() {
        start(ready = true, engine = FakeEngine(japanese = false))
        advance()
        assertTrue(ringing)
        assertEquals(0, pauses)
    }

    @Test
    fun resumesRingingWhenSpeakIsRefused() {
        start(ready = true, engine = FakeEngine(accepts = false))
        advance()
        assertTrue(ringing)
        assertEquals(1, resumes)
    }

    @Test
    fun resumesAtOnceWhenQueuedSpeechFailsBeforeStarting() {
        val engine = start(ready = true)
        advance()
        assertFalse(ringing)
        engine.onEnd()
        advance()
        assertTrue(ringing)
    }

    @Test
    fun resumesAtOnceWhenSpeechFailsWhileReading() {
        val engine = start(ready = true)
        advance()
        engine.onStart()
        advance(500L)
        assertFalse(ringing)
        engine.onEnd()
        advance()
        assertTrue(ringing)
    }

    @Test
    fun staysPausedUntilSlowSpeechEnds() {
        val engine = start(ready = true)
        advance()
        engine.onStart()
        advance(NoticeSpeaker.START_TIMEOUT_MS + 1_000L)
        assertFalse(ringing)
        assertEquals(listOf(text), engine.spoken)
        engine.onEnd()
        advance()
        assertTrue(ringing)
        advance(NoticeSpeaker.endTimeoutMs(text))
        assertEquals(1, resumes)
    }

    @Test
    fun resumesWhenEngineNeverStarts() {
        val engine = start(ready = true)
        advance(NoticeSpeaker.START_TIMEOUT_MS - 1L)
        assertFalse(ringing)
        advance(1L)
        assertTrue(ringing)
        assertEquals(1, engine.shutdowns)
    }

    @Test
    fun resumesWhenEngineNeverReportsTheEnd() {
        val engine = start(ready = true)
        advance()
        engine.onStart()
        advance(NoticeSpeaker.endTimeoutMs(text))
        assertTrue(ringing)
        assertEquals(1, engine.shutdowns)
    }

    @Test
    fun ignoresLateInitAfterStop() {
        val engine = start(ready = true)
        speaker.stop()
        advance()
        assertEquals(0, pauses)
        assertTrue(engine.spoken.isEmpty())
    }

    @Test
    fun ignoresSpeechEndAfterStop() {
        val engine = start(ready = true)
        advance()
        speaker.stop()
        engine.onEnd()
        advance(NoticeSpeaker.START_TIMEOUT_MS)
        assertEquals(0, resumes)
    }
}
