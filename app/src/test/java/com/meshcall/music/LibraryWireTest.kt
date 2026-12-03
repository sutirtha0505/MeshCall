package com.meshcall.music

import com.meshcall.core.Frame
import com.meshcall.core.FrameType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryWireTest {

    private fun frame(type: FrameType, payload: ByteArray): Frame {
        val raw = Frame.encode(type, 8, 1, 1, 0, payload)
        return Frame.decode(raw, 0, raw.size)!!
    }

    @Test
    fun bigLibrarySplitsIntoPagesAndComesBackWhole() {
        val songs = (0 until 300).map { Song("song${it.toString().padStart(7, '0')}", "A fairly long song title number $it", "Some Artist", 200 + it) }
        val pages = MusicWire.encodeLibrary(77, songs)
        assertTrue(pages.size > 5)
        pages.forEach { assertTrue(it.size + Frame.HEADER_SIZE <= 4096) }
        val decoded = pages.map { MusicWire.decodeLibPage(frame(FrameType.MUSIC_LIB, it))!! }
        decoded.forEachIndexed { i, p ->
            assertEquals(77, p.reqId)
            assertEquals(i, p.page)
            assertEquals(pages.size, p.pages)
        }
        assertEquals(songs, decoded.flatMap { it.songs })
    }

    @Test
    fun emptyLibraryIsOneEmptyPage() {
        val pages = MusicWire.encodeLibrary(1, emptyList())
        assertEquals(1, pages.size)
        val p = MusicWire.decodeLibPage(frame(FrameType.MUSIC_LIB, pages[0]))!!
        assertEquals(1, p.pages)
        assertTrue(p.songs.isEmpty())
    }

    @Test
    fun syncStartRoundTrips() {
        val withWifi = MusicWire.SyncStart(5, "Tirth", "DIRECT-mc-abcdefgh", "passphrase123456")
        assertEquals(withWifi, MusicWire.decodeSyncStart(frame(FrameType.MUSIC_SYNC_START, MusicWire.encodeSyncStart(withWifi))))
        val without = MusicWire.SyncStart(6, "Rahul", null, null)
        assertEquals(without, MusicWire.decodeSyncStart(frame(FrameType.MUSIC_SYNC_START, MusicWire.encodeSyncStart(without))))
        val bad = MusicWire.SyncStart(7, "X", "evil-net", "short")
        assertEquals(MusicWire.SyncStart(7, "X", null, null), MusicWire.decodeSyncStart(frame(FrameType.MUSIC_SYNC_START, MusicWire.encodeSyncStart(bad))))
    }
}
