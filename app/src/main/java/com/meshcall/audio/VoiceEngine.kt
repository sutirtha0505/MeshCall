package com.meshcall.audio

import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Kotlin face of the native engine (app/src/main/cpp): Opus encoder/decoder + jitter buffer.
 * Thread-safe: encode() from the capture thread, push() from the network thread and
 * pull() from the playback thread may run at the same time; close() waits for them.
 */
class VoiceEngine(
    sampleRate: Int,
    channels: Int,
    frameMs: Int,
    bitrate: Int,
    targetFrames: Int,
) : AutoCloseable {

    private val lock = ReentrantReadWriteLock()
    private var handle: Long = nativeCreate(sampleRate, channels, frameMs, bitrate, targetFrames)

    init {
        check(handle != 0L) { "Native Opus engine failed to start" }
    }

    /** PCM samples per 20 ms frame (320 at 16 kHz mono). */
    val frameSamples: Int = nativeFrameSamples(handle)

    /** Encodes one frame. Returns the Opus packet length, or <= 0 on error. */
    fun encode(pcm: ShortArray, out: ByteArray): Int = lock.read {
        if (handle == 0L) -1 else nativeEncode(handle, pcm, out)
    }

    fun push(seq: Int, data: ByteArray, offset: Int, length: Int) {
        lock.read {
            if (handle != 0L) nativePush(handle, seq, data, offset, length)
        }
    }

    /** Always fills one frame. Returns 0 silence, 1 audio, 2 FEC-recovered, 3 concealed. */
    fun pull(pcm: ShortArray): Int = lock.read {
        if (handle == 0L) {
            pcm.fill(0)
            0
        } else {
            nativePull(handle, pcm)
        }
    }

    fun stats(): EngineStats = lock.read {
        val a = IntArray(6)
        if (handle != 0L) nativeStats(handle, a)
        EngineStats(a[0], a[1], a[2], a[3], a[4], a[5])
    }

    override fun close() {
        lock.write {
            if (handle != 0L) {
                nativeDestroy(handle)
                handle = 0L
            }
        }
    }

    private external fun nativeCreate(sampleRate: Int, channels: Int, frameMs: Int, bitrate: Int, targetFrames: Int): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeFrameSamples(handle: Long): Int
    private external fun nativeEncode(handle: Long, pcm: ShortArray, out: ByteArray): Int
    private external fun nativePush(handle: Long, seq: Int, data: ByteArray, offset: Int, length: Int)
    private external fun nativePull(handle: Long, pcm: ShortArray): Int
    private external fun nativeStats(handle: Long, out: IntArray)

    companion object {
        init {
            System.loadLibrary("meshcall")
        }
    }
}

data class EngineStats(
    val received: Int,
    val lost: Int,
    val recoveredFec: Int,
    val late: Int,
    val dropped: Int,
    val buffered: Int,
) {
    val lossPercent: Float
        get() {
            val total = received + lost
            return if (total == 0) 0f else lost * 100f / total
        }
}
