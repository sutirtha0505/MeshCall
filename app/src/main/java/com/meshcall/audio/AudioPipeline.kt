package com.meshcall.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import android.util.Log
import com.meshcall.core.Protocol
import java.util.concurrent.ConcurrentHashMap

/**
 * Mic -> Opus -> [sendAudio]   and   [onAudioPacket] -> per-speaker jitter buffer -> Opus -> mix -> speaker.
 *
 * Group calls: every remote speaker gets their own native engine (jitter buffer + decoder), created
 * on their first packet. The playback thread pulls one frame from each and sums them.
 *
 * Two dedicated threads at audio priority. VOICE_COMMUNICATION capture turns on the phone's
 * hardware echo cancellation, which is what makes full-duplex (both talk at once) usable.
 * Which speaker/mic/headset is used is up to [AudioRouter]; capture and playback follow it.
 */
class AudioPipeline(
    /** Called on the capture thread with (sequence number, Opus bytes, length). */
    private val sendAudio: (seq: Int, data: ByteArray, length: Int) -> Unit,
) {
    private val encoder = newEngine()
    private val streams = ConcurrentHashMap<String, VoiceEngine>()
    private val streamLock = Any()

    @Volatile private var running = false
    @Volatile var muted = false

    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null

    fun start() {
        if (running) return
        running = true
        captureThread = Thread(::captureLoop, "MeshCall-capture").apply { start() }
        playbackThread = Thread(::playbackLoop, "MeshCall-playback").apply { start() }
    }

    fun stop() {
        if (!running) return
        running = false
        captureThread?.join(500)
        playbackThread?.join(500)
        captureThread = null
        playbackThread = null
        clearStreams()
        encoder.close()
    }

    /** Network thread hands every AUDIO packet here, tagged with who spoke. */
    fun onAudioPacket(from: String, seq: Int, data: ByteArray, offset: Int, length: Int) {
        if (!running) return
        val engine = streams[from] ?: synchronized(streamLock) {
            if (!running) return
            streams.getOrPut(from) { newEngine() }
        }
        engine.push(seq, data, offset, length)
    }

    /** Forget a speaker (they left or dropped). If they come back they get a fresh jitter buffer. */
    fun removeStream(from: String) {
        synchronized(streamLock) { streams.remove(from)?.close() }
    }

    fun clearStreams() {
        synchronized(streamLock) {
            streams.values.forEach { it.close() }
            streams.clear()
        }
    }

    /** Summed over all speakers; buffer depth is the deepest one. */
    fun stats(): EngineStats {
        var total = EngineStats(0, 0, 0, 0, 0, 0)
        for (e in streams.values) {
            val s = e.stats()
            total = EngineStats(
                total.received + s.received, total.lost + s.lost, total.recoveredFec + s.recoveredFec,
                total.late + s.late, total.dropped + s.dropped, maxOf(total.buffered, s.buffered),
            )
        }
        return total
    }

    private fun newEngine() = VoiceEngine(
        Protocol.SAMPLE_RATE, 1, Protocol.FRAME_MS, Protocol.BITRATE, Protocol.JITTER_TARGET_FRAMES,
    )

    // ------------------------------------------------------------------ capture

    @SuppressLint("MissingPermission") // RECORD_AUDIO is a required permission
    private fun captureLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val frame = encoder.frameSamples
        val minBuf = AudioRecord.getMinBufferSize(
            Protocol.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                Protocol.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, frame * 2 * 4),
            )
        } catch (e: Exception) {
            Log.e(TAG, "AudioRecord failed", e)
            return
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord not initialised")
            record.release()
            return
        }

        // Ask for the platform's voice processing explicitly too (no-op where unavailable).
        val effects = buildList {
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(record.audioSessionId)?.let { add(it) }
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(record.audioSessionId)?.let { add(it) }
            if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(record.audioSessionId)?.let { add(it) }
        }
        effects.forEach { runCatching { it.enabled = true } }

        val pcm = ShortArray(frame)
        val opus = ByteArray(1275) // max size of one Opus frame
        var seq = 0
        try {
            record.startRecording()
            while (running) {
                var filled = 0
                while (filled < frame && running) {
                    val n = record.read(pcm, filled, frame - filled)
                    if (n < 0) {
                        Log.e(TAG, "AudioRecord.read error $n")
                        return
                    }
                    filled += n
                }
                if (!running) break
                if (muted) continue // nothing on the wire; CallManager sends keepalives
                val len = encoder.encode(pcm, opus)
                if (len > 0) {
                    sendAudio(seq, opus, len)
                    seq = (seq + 1) and 0xFFFF
                }
            }
        } finally {
            runCatching { record.stop() }
            record.release()
            effects.forEach { runCatching { it.release() } }
        }
    }

    // ------------------------------------------------------------------ playback

    private fun playbackLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val frame = encoder.frameSamples
        val minBuf = AudioTrack.getMinBufferSize(
            Protocol.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(Protocol.SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf, frame * 2 * 2))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            Log.e(TAG, "AudioTrack failed", e)
            return
        }

        val pcm = ShortArray(frame)
        val mix = IntArray(frame)
        val out = ShortArray(frame)
        try {
            track.play()
            while (running) {
                mix.fill(0)
                for (engine in streams.values) {
                    if (engine.pull(pcm) == 0) continue // silence
                    for (i in 0 until frame) mix[i] += pcm[i]
                }
                for (i in 0 until frame) out[i] = mix[i].coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                // Blocking write paces this loop at real time (one frame per 20 ms).
                if (track.write(out, 0, frame, AudioTrack.WRITE_BLOCKING) < 0) break
            }
        } finally {
            runCatching { track.stop() }
            track.release()
        }
    }

    private companion object {
        const val TAG = "AudioPipeline"
    }
}
