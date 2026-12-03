package com.meshcall.mesh

import java.io.ByteArrayOutputStream

/*
 * BLE link framing. A GATT write/notification carries at most (MTU - 3) bytes, so whole mesh frames
 * are packed into chunks of records:  | hdr (2) | bytes |  where hdr = record length, top bit set
 * when the frame continues in the next record. Small frames share a chunk; big ones are split.
 * GATT keeps each link ordered and reliable, so the receiver just appends.
 */

/** Sender side. Not thread-safe: the link holds its own lock around every call. */
class ChunkPacker(private val maxQueue: Int) {
    private val queue = ArrayDeque<ByteArray>()
    private var partial: ByteArray? = null
    private var partialOff = 0
    private var retry: ByteArray? = null

    val isEmpty get() = retry == null && partial == null && queue.isEmpty()

    /** Queue a whole frame. Returns false if it was dropped because the link is congested. */
    fun enqueue(frame: ByteArray, droppable: Boolean): Boolean {
        if (queue.size >= maxQueue) {
            if (droppable) return false // late audio is worse than lost audio
            queue.removeFirst()
        }
        queue.addLast(frame)
        return true
    }

    /** The stack refused [chunk]: it goes out first next time, unchanged. */
    fun pushBack(chunk: ByteArray) {
        retry = chunk
    }

    /** The next chunk of at most [capacity] bytes, or null if there's nothing to send. */
    fun next(capacity: Int): ByteArray? {
        retry?.let {
            retry = null
            return it
        }
        if (capacity < 3) return null
        val out = ByteArrayOutputStream(capacity)
        var room = capacity
        while (room > 2) {
            val frame = partial ?: queue.removeFirstOrNull()?.also { partial = it; partialOff = 0 } ?: break
            val left = frame.size - partialOff
            // Don't start splitting a frame that would fit whole in the next chunk.
            if (partialOff == 0 && left > room - 2 && left <= capacity - 2 && out.size() > 0) break
            val take = minOf(left, room - 2, MAX_RECORD)
            val more = take < left
            val hdr = take or (if (more) MORE else 0)
            out.write(hdr shr 8)
            out.write(hdr and 0xFF)
            out.write(frame, partialOff, take)
            room -= take + 2
            if (more) {
                partialOff += take
                break
            }
            partial = null
        }
        return if (out.size() == 0) null else out.toByteArray()
    }

    companion object {
        const val MORE = 0x8000
        const val MAX_RECORD = 0x7FFF
    }
}

/** Receiver side. Not thread-safe: one link's chunks arrive in order on one thread at a time. */
class ChunkReassembler(private val maxFrame: Int = 4096) {
    private val buf = ByteArrayOutputStream()

    /** Feeds one chunk; calls [deliver] (bytes, offset, length) for every complete frame in it. */
    fun onChunk(data: ByteArray, deliver: (ByteArray, Int, Int) -> Unit) {
        var i = 0
        while (i + 2 <= data.size) {
            val hdr = ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
            i += 2
            val len = hdr and ChunkPacker.MAX_RECORD
            val more = hdr and ChunkPacker.MORE != 0
            if (i + len > data.size) {
                buf.reset() // corrupt chunk: drop whatever was in flight
                return
            }
            if (more || buf.size() > 0) {
                buf.write(data, i, len)
                if (!more) {
                    val frame = buf.toByteArray()
                    buf.reset()
                    deliver(frame, 0, frame.size)
                } else if (buf.size() > maxFrame) {
                    buf.reset()
                }
            } else {
                deliver(data, i, len)
            }
            i += len
        }
    }
}
