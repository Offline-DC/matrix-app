package com.offline.dpadmessenger.backend.smarttxt.vowifi

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One call's audio: the microphone to the line, and the line to the earpiece.
 *
 * The native side moves AMR frames between RTP and here (ims_call.rs); the codec is
 * Android's own AMR-NB / AMR-WB MediaCodec, which every phone with a radio has. That
 * split is deliberate: the previous native audio pipeline linked NDK media symbols
 * newer than API 27 and stopped Smart Txt's library loading on the HIT slider at all.
 *
 * Frames cross in storage format — one header byte (`FT << 3 | Q << 2`) and the
 * speech bits — which is exactly what the platform's AMR encoder emits and its decoder
 * takes, so neither side converts anything.
 *
 * Audio routing (earpiece / speaker) and the audio mode are the caller's: this only
 * opens a voice-communication record source and a voice-communication track, which
 * follow wherever the call's audio is routed.
 */
class ImsAudio(
    private val line: ImsLine,
    private val callId: String,
    private val codec: ImsCodec,
    /** Called at most once, from an audio thread, when the audio can't run. */
    private val onFailure: (String) -> Unit,
) {
    private val running = AtomicBoolean(false)
    private val failed = AtomicBoolean(false)
    private var threads: List<Thread> = emptyList()

    private val frameSamples = codec.sampleRate / 50 // 20 ms

    fun start() {
        if (!running.compareAndSet(false, true)) return
        threads = listOf(
            Thread({ guarded("capture") { capture() } }, "ims-audio-tx"),
            Thread({ guarded("playback") { playback() } }, "ims-audio-rx"),
        ).onEach { it.start() }
        Log.i(TAG, "audio started (${codec.mime} @ ${codec.sampleRate} Hz, ${codec.bitRate} bps)")
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        threads.forEach { runCatching { it.join(500) } }
        threads = emptyList()
        Log.i(TAG, "audio stopped")
    }

    private inline fun guarded(what: String, block: () -> Unit) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            block()
        } catch (t: Throwable) {
            Log.w(TAG, "$what failed: ${t.javaClass.simpleName}: ${t.message}")
            fail("$what failed")
        }
    }

    private fun fail(reason: String) {
        if (running.get() && failed.compareAndSet(false, true)) onFailure(reason)
    }

    // RECORD_AUDIO is the host's: the launcher declares and holds it as the phone's dialer.
    @SuppressLint("MissingPermission")
    private fun capture() {
        val minBuf = AudioRecord.getMinBufferSize(codec.sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = AudioRecord(
            // Voice communication: the platform's echo canceller and noise suppression
            // apply to this source on every handset that has them.
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            codec.sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuf, frameSamples * 2 * 4),
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            fail("microphone unavailable")
            return
        }
        val encoder = MediaCodec.createEncoderByType(codec.mime)
        try {
            encoder.configure(
                MediaFormat.createAudioFormat(codec.mime, codec.sampleRate, 1).apply {
                    setInteger(MediaFormat.KEY_BIT_RATE, codec.bitRate)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, frameSamples * 2)
                },
                null, null, MediaCodec.CONFIGURE_FLAG_ENCODE,
            )
            encoder.start()
            record.startRecording()
            val pcm = ByteArray(frameSamples * 2)
            val info = MediaCodec.BufferInfo()
            var ptsUs = 0L
            while (running.get()) {
                var read = 0
                while (read < pcm.size && running.get()) {
                    val n = record.read(pcm, read, pcm.size - read)
                    if (n <= 0) {
                        fail("microphone stopped ($n)")
                        return
                    }
                    read += n
                }
                val inIdx = encoder.dequeueInputBuffer(INPUT_WAIT_US)
                if (inIdx >= 0) {
                    encoder.getInputBuffer(inIdx)?.apply { clear(); put(pcm, 0, read) }
                    encoder.queueInputBuffer(inIdx, 0, read, ptsUs, 0)
                    ptsUs += FRAME_US
                }
                drain(encoder, info) { bytes ->
                    for (frame in AmrFrames.split(bytes, codec.wide)) line.writeFrame(callId, frame)
                }
            }
        } finally {
            runCatching { record.stop() }
            record.release()
            runCatching { encoder.stop() }
            encoder.release()
        }
    }

    private fun playback() {
        val decoder = MediaCodec.createDecoderByType(codec.mime)
        val minBuf = AudioTrack.getMinBufferSize(codec.sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(codec.sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build(),
            )
            // A few frames of slack against scheduling jitter; more is delay you hear.
            .setBufferSizeInBytes(maxOf(minBuf, frameSamples * 2 * 6))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        try {
            decoder.configure(MediaFormat.createAudioFormat(codec.mime, codec.sampleRate, 1), null, null, 0)
            decoder.start()
            track.play()
            val info = MediaCodec.BufferInfo()
            var ptsUs = 0L
            while (running.get()) {
                val asked = SystemClock.elapsedRealtime()
                val frame = line.readFrame(callId, READ_WAIT_MS)
                if (frame == null) {
                    // Null at once means the call's audio is gone on the native side;
                    // don't spin on it while this thread is being stopped.
                    if (SystemClock.elapsedRealtime() - asked < 5) SystemClock.sleep(10)
                } else {
                    val inIdx = decoder.dequeueInputBuffer(INPUT_WAIT_US)
                    if (inIdx >= 0) {
                        decoder.getInputBuffer(inIdx)?.apply { clear(); put(frame) }
                        decoder.queueInputBuffer(inIdx, 0, frame.size, ptsUs, 0)
                        ptsUs += FRAME_US
                    }
                }
                drain(decoder, info) { pcm -> track.write(pcm, 0, pcm.size) }
            }
        } finally {
            runCatching { track.stop() }
            track.release()
            runCatching { decoder.stop() }
            decoder.release()
        }
    }

    /** Hand every ready output buffer's bytes to [sink], without blocking. */
    private inline fun drain(mc: MediaCodec, info: MediaCodec.BufferInfo, sink: (ByteArray) -> Unit) {
        while (true) {
            val idx = mc.dequeueOutputBuffer(info, 0)
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
            if (idx < 0) return
            val buf = mc.getOutputBuffer(idx)
            if (buf != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                val bytes = ByteArray(info.size)
                buf.position(info.offset)
                buf.get(bytes)
                sink(bytes)
            }
            mc.releaseOutputBuffer(idx, false)
        }
    }

    private companion object {
        const val TAG = "ImsAudio"
        const val FRAME_US = 20_000L
        const val INPUT_WAIT_US = 10_000L
        const val READ_WAIT_MS = 60
    }
}

/**
 * Splitting AMR storage-format output into frames. An encoder output buffer normally
 * holds exactly one frame, but nothing in MediaCodec's contract promises that, and a
 * buffer holding two would otherwise go to the line as one malformed frame.
 */
internal object AmrFrames {
    /** Speech bits per frame type (RFC 4867 §3.6); -1 for the reserved types. */
    private val NB_BITS = intArrayOf(95, 103, 118, 134, 148, 159, 204, 244, 39, 43, 38, 37, -1, -1, -1, 0)
    private val WB_BITS = intArrayOf(132, 177, 253, 285, 317, 365, 397, 461, 477, 40, -1, -1, -1, -1, 0, 0)

    fun split(bytes: ByteArray, wide: Boolean): List<ByteArray> {
        val table = if (wide) WB_BITS else NB_BITS
        val frames = ArrayList<ByteArray>(1)
        var pos = 0
        while (pos < bytes.size) {
            val bits = table[(bytes[pos].toInt() shr 3) and 0x0f]
            if (bits < 0) break
            val len = 1 + (bits + 7) / 8
            if (pos + len > bytes.size) break
            frames += bytes.copyOfRange(pos, pos + len)
            pos += len
        }
        return frames
    }
}
