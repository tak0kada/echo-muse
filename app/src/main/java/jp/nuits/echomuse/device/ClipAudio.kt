package jp.nuits.echomuse.device

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Microphone track for a camera clip, recorded beside a video-only MediaRecorder.
 *
 * On the Echo Show 5 (2nd gen) audio HAL a newly opened input can report capture timestamps
 * many seconds in the past. MediaRecorder's AudioSource drops every buffer stamped before the
 * recording start, so its audio track ends with 0 frames and stop() fails with -1007; whether a
 * clip survived depended on a timestamp lookup happening to fail on the first buffer. Here sample
 * times come from the sample count, so the HAL clock is never used.
 *
 * Audio is read from construction on, but only encoded after [begin], which marks the moment the
 * camera starts feeding the recorder.
 */
internal class ClipAudioRecorder : Closeable {
    class Sample(val data: ByteArray, val timeUs: Long, val flags: Int)

    private val record: AudioRecord
    private val codec: MediaCodec
    private val thread: Thread
    private val samples = ArrayList<Sample>()
    @Volatile private var running = true
    @Volatile private var capturing = false
    @Volatile private var error: Throwable? = null
    @Volatile private var outputFormat: MediaFormat? = null
    private var framesQueued = 0L
    private var released = false

    val failed: Boolean get() = error != null

    init {
        record = openRecord()
        try {
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            try {
                val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK_BYTES)
                }
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                record.startRecording()
                if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IOException("AudioRecord did not start")
                }
            } catch (e: Exception) {
                codec.release()
                throw e
            }
        } catch (e: Exception) {
            record.release()
            throw e
        }
        thread = Thread(::run, "EchoMuseClipAudio").apply { start() }
    }

    /** Starts keeping audio; everything read before this call is discarded. */
    fun begin() {
        capturing = true
    }

    /** Stops capture and returns the AAC track. Throws if nothing usable was recorded. */
    fun finish(): Pair<MediaFormat, List<Sample>> {
        running = false
        thread.join(JOIN_TIMEOUT_MS)
        error?.let { throw IOException("audio capture failed", it) }
        if (thread.isAlive) throw IOException("audio capture did not stop")
        val format = outputFormat ?: throw IOException("audio encoder produced no format")
        if (samples.isEmpty()) throw IOException("no audio was captured")
        Log.i(TAG, "Clip audio: ${samples.size} AAC frames, ${framesQueued * 1000L / SAMPLE_RATE}ms")
        return format to samples
    }

    override fun close() {
        if (released) return
        released = true
        running = false
        runCatching { thread.join(JOIN_TIMEOUT_MS) }
        runCatching { record.stop() }
        record.release()
        runCatching { codec.stop() }
        codec.release()
    }

    private fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val buf = ByteArray(CHUNK_BYTES)
        val info = MediaCodec.BufferInfo()
        try {
            while (running) {
                val n = record.read(buf, 0, buf.size)
                if (n < 0) throw IOException("AudioRecord.read returned $n")
                if (n > 0 && capturing) queue(buf, n, info)
                drain(info, untilEos = false)
            }
            if (capturing) {
                queueEos(info)
                drain(info, untilEos = true)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Clip audio capture failed", e)
            error = e
        }
    }

    private fun queue(buf: ByteArray, length: Int, info: MediaCodec.BufferInfo) {
        var offset = 0
        val deadline = SystemClock.elapsedRealtime() + JOIN_TIMEOUT_MS / 2
        while (offset < length) {
            val index = codec.dequeueInputBuffer(CODEC_WAIT_US)
            if (index < 0) {
                if (SystemClock.elapsedRealtime() > deadline) throw IOException("audio encoder stalled")
                drain(info, untilEos = false)
                continue
            }
            val input = codec.getInputBuffer(index) ?: throw IOException("no encoder input buffer")
            input.clear()
            val count = minOf(length - offset, input.remaining()) and 1.inv()
            input.put(buf, offset, count)
            codec.queueInputBuffer(index, 0, count, framesQueued * 1_000_000L / SAMPLE_RATE, 0)
            framesQueued += count / BYTES_PER_FRAME
            offset += count
        }
    }

    private fun queueEos(info: MediaCodec.BufferInfo) {
        val deadline = SystemClock.elapsedRealtime() + JOIN_TIMEOUT_MS / 2
        while (SystemClock.elapsedRealtime() < deadline) {
            val index = codec.dequeueInputBuffer(CODEC_WAIT_US)
            if (index >= 0) {
                val timeUs = framesQueued * 1_000_000L / SAMPLE_RATE
                codec.queueInputBuffer(index, 0, 0, timeUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                return
            }
            drain(info, untilEos = false)
        }
        throw IOException("audio encoder did not accept end of stream")
    }

    private fun drain(info: MediaCodec.BufferInfo, untilEos: Boolean) {
        val deadline = SystemClock.elapsedRealtime() + JOIN_TIMEOUT_MS / 2
        while (true) {
            val index = codec.dequeueOutputBuffer(info, if (untilEos) CODEC_WAIT_US else 0L)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!untilEos) return
                    if (SystemClock.elapsedRealtime() > deadline) throw IOException("audio encoder did not finish")
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> outputFormat = codec.outputFormat
                index >= 0 -> {
                    val output = codec.getOutputBuffer(index)
                    val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (output != null && info.size > 0 && !isConfig) {
                        output.position(info.offset)
                        output.limit(info.offset + info.size)
                        val data = ByteArray(info.size).also { output.get(it) }
                        samples.add(Sample(data, info.presentationTimeUs, info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM.inv()))
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    companion object {
        private const val TAG = "EchoMuse"
        private const val SAMPLE_RATE = 48_000
        private const val BIT_RATE = 128_000
        private const val BYTES_PER_FRAME = 2
        private const val CHUNK_BYTES = SAMPLE_RATE / 50 * BYTES_PER_FRAME // 20 ms of mono PCM16
        private const val CODEC_WAIT_US = 10_000L
        private const val JOIN_TIMEOUT_MS = 3_000L

        @SuppressLint("MissingPermission")
        private fun openRecord(): AudioRecord {
            val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, 0) * 2 + CHUNK_BYTES * 10,
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                throw IOException("AudioRecord could not be initialized")
            }
            return rec
        }
    }
}

/**
 * Writes [video]'s video track and the [audio] AAC track into [out]. Video times are rebased so
 * the first frame is 0, matching the audio, which starts when the camera began feeding the
 * recorder. Audio past the last video frame is dropped so both tracks end together.
 */
internal fun muxClip(video: File, audioFormat: MediaFormat, audio: List<ClipAudioRecorder.Sample>, out: File) {
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(video.absolutePath)
        val videoTrack = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
        } ?: throw IOException("recorded file has no video track")
        extractor.selectTrack(videoTrack)
        val videoFormat = extractor.getTrackFormat(videoTrack)
        val maxSize = if (videoFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
            maxOf(videoFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE), 256 * 1024)
        } else {
            1024 * 1024
        }
        val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var started = false
        try {
            val videoOut = muxer.addTrack(videoFormat)
            val audioOut = muxer.addTrack(audioFormat)
            muxer.start()
            started = true
            val buffer = ByteBuffer.allocate(maxSize)
            val info = MediaCodec.BufferInfo()
            var nextAudio = 0
            fun writeAudioUpTo(limitUs: Long) {
                while (nextAudio < audio.size && audio[nextAudio].timeUs <= limitUs) {
                    val s = audio[nextAudio++]
                    info.set(0, s.data.size, s.timeUs, s.flags)
                    muxer.writeSampleData(audioOut, ByteBuffer.wrap(s.data), info)
                }
            }
            var baseUs = -1L
            var lastVideoUs = 0L
            var videoFrames = 0
            while (true) {
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                if (baseUs < 0) baseUs = extractor.sampleTime
                lastVideoUs = extractor.sampleTime - baseUs
                writeAudioUpTo(lastVideoUs)
                val key = extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                info.set(0, size, lastVideoUs, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                muxer.writeSampleData(videoOut, buffer, info)
                videoFrames++
                extractor.advance()
            }
            if (videoFrames == 0) throw IOException("recorded file has no video frames")
            writeAudioUpTo(lastVideoUs + 50_000L)
            if (nextAudio == 0) throw IOException("no audio overlaps the video")
            muxer.stop()
            started = false
        } finally {
            if (started) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
    } finally {
        extractor.release()
    }
}
