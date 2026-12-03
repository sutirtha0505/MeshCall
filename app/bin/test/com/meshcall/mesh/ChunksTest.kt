package com.meshcall.mesh

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class ChunksTest {

    private fun roundTrip(frames: List<ByteArray>, capacity: Int): List<ByteArray> {
        val packer = ChunkPacker(maxQueue = 10_000)
        frames.forEach { packer.enqueue(it, droppable = false) }
        val out = mutableListOf<ByteArray>()
        val rx = ChunkReassembler(maxFrame = 100_000)
        while (true) {
            val chunk = packer.next(capacity) ?: break
            assertTrue("chunk ${chunk.size} > capacity $capacity", chunk.size <= capacity)
            rx.onChunk(chunk) { b, off, len -> out += b.copyOfRange(off, off + len) }
        }
        assertTrue(packer.isEmpty)
        return out
    }

    @Test
    fun randomFramesSurviveEveryMtu() {
        val rnd = Random(7)
        for (capacity in listOf(20, 23, 100, 185, 244, 512)) {
            repeat(20) {
                val frames = List(rnd.nextInt(1, 60)) { rnd.nextBytes(rnd.nextInt(1, 700)) }
                val got = roundTrip(frames, capacity)
                assertEquals(frames.size, got.size)
                frames.zip(got).forEach { (a, b) -> assertArrayEquals(a, b) }
            }
        }
    }

    @Test
    fun smallFramesShareAChunk() {
        val packer = ChunkPacker(16)
        repeat(3) { packer.enqueue(ByteArray(50) { 1 }, droppable = true) }
        val chunk = packer.next(244)!!
        assertEquals(3 * (2 + 50), chunk.size)
        assertNull(packer.next(244))
    }

    @Test
    fun aFrameThatFitsTheNextChunkIsNotSplit() {
        val packer = ChunkPacker(16)
        packer.enqueue(ByteArray(150), droppable = false)
        packer.enqueue(ByteArray(150), droppable = false)
        assertEquals(152, packer.next(244)!!.size)
        assertEquals(152, packer.next(244)!!.size)
    }

    @Test
    fun congestedLinkDropsAudioButKeepsControl() {
        val packer = ChunkPacker(maxQueue = 2)
        assertTrue(packer.enqueue(byteArrayOf(1), droppable = true))
        assertTrue(packer.enqueue(byteArrayOf(2), droppable = true))
        assertFalse("audio dropped when full", packer.enqueue(byteArrayOf(3), droppable = true))
        assertTrue("control evicts the oldest instead", packer.enqueue(byteArrayOf(4), droppable = false))
        val got = mutableListOf<Byte>()
        ChunkReassembler().onChunk(packer.next(244)!!) { b, off, _ -> got += b[off] }
        assertEquals(listOf<Byte>(2, 4), got)
    }

    @Test
    fun refusedChunkIsResentUnchanged() {
        val packer = ChunkPacker(16)
        packer.enqueue(ByteArray(10) { 9 }, droppable = false)
        val first = packer.next(244)!!
        packer.pushBack(first)
        assertArrayEquals(first, packer.next(244))
        assertNull(packer.next(244))
    }

    @Test
    fun corruptChunkIsDiscardedAndTheLinkRecovers() {
        val rx = ChunkReassembler()
        val got = mutableListOf<Int>()
        rx.onChunk(byteArrayOf(0x00, 0x50, 1, 2)) { _, _, len -> got += len } // claims 80 bytes, has 2
        rx.onChunk(byteArrayOf(0x00, 0x02, 7, 8)) { _, _, len -> got += len }
        assertEquals(listOf(2), got)
    }
}
