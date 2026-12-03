package com.meshcall.music

import com.meshcall.core.Frame
import com.meshcall.core.FrameType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class MusicModelTest {

    private fun song(i: Int) = Song("vid${i.toString().padStart(8, '0')}", "Song $i", "Artist $i", 180 + i)

    private fun frame(type: FrameType, payload: ByteArray): Frame {
        val raw = Frame.encode(type, 8, 1, 1, 0, payload)
        return Frame.decode(raw, 0, raw.size)!!
    }

    @Test
    fun editsOnDifferentPhonesAllSurviveTheMerge() {
        var t = 1_000L
        val a = Clock(1) { t }
        val b = Clock(2) { t }
        val base = Playlist.create("abcdef0123456789", "Trip", shared = true, at = a.now())
        t += 10
        val onA = base.add(song(1), a.now()).add(song(2), a.now())
        val onB = base.add(song(3), b.now()).rename("Road trip", b.now())
        val merged = onA.merge(onB)
        assertEquals(setOf(song(1), song(2), song(3)), merged.songs.toSet())
        assertEquals("Road trip", merged.name.value)
        assertEquals(merged, onB.merge(onA))
    }

    @Test
    fun laterRemoveBeatsEarlierAddAndViceVersa() {
        var t = 1_000L
        val a = Clock(1) { t }
        val b = Clock(2) { t }
        val base = Playlist.create("abcdef0123456789", "P", true, a.now()).add(song(1), a.now())
        t = 2_000
        val removedOnA = base.remove(song(1).id, a.now())
        t = 3_000
        val readdedOnB = base.add(song(1), b.now())
        assertTrue(removedOnA.merge(readdedOnB).contains(song(1).id))

        t = 4_000
        val removedAgain = readdedOnB.remove(song(1).id, a.now())
        assertFalse(removedAgain.merge(readdedOnB).contains(song(1).id))
    }

    @Test
    fun clockNeverGoesBehindSeenEdits() {
        var wall = 5_000L
        val slow = Clock(1) { wall }
        slow.observe(Stamp(9_000, 2)) // a phone with a fast clock edited something
        val mine = slow.now()
        assertTrue(mine > Stamp(9_000, 2))
        wall = 1 // clock jumps back
        assertTrue(slow.now() > mine)
    }

    @Test
    fun clockIgnoresWildlyFutureStamps() {
        val c = Clock(1) { 1_000L }
        c.observe(Stamp(1_000L + 10L * 24 * 3600_000, 2))
        assertTrue(c.now().time < 10_000)
    }

    /** Three phones edit independently, then exchange states in random order: all end up identical. */
    @Test
    fun randomEditsConvergeRegardlessOfMergeOrder() {
        val rnd = Random(42)
        repeat(100) {
            var t = 1_000L
            val clocks = List(3) { i -> Clock(i + 1) { t } }
            val base = Playlist.create("0123456789abcdef", "Mix", true, clocks[0].now())
            val replicas = MutableList(3) { base }
            repeat(40) {
                t += rnd.nextLong(0, 3)
                val i = rnd.nextInt(3)
                val c = clocks[i]
                val s = song(rnd.nextInt(8))
                replicas[i] = when (rnd.nextInt(5)) {
                    0, 1 -> replicas[i].add(s, c.now())
                    2 -> replicas[i].remove(s.id, c.now())
                    3 -> replicas[i].rename("Name ${rnd.nextInt(100)}", c.now())
                    else -> {
                        // partial sync between two phones mid-way
                        val j = rnd.nextInt(3)
                        replicas[i].merge(replicas[j])
                    }
                }
            }
            val orders = listOf(listOf(0, 1, 2), listOf(2, 1, 0), listOf(1, 0, 2))
            val results = orders.map { o -> o.drop(1).fold(replicas[o[0]]) { acc, k -> acc.merge(replicas[k]) } }
            assertEquals(results[0], results[1])
            assertEquals(results[0], results[2])
            assertEquals(results[0].digest(), results[1].digest())
            assertEquals(results[0], results[0].merge(replicas[1])) // idempotent
        }
    }

    @Test
    fun digestChangesWithContent() {
        val c = Clock(1) { 1_000L }
        val p = Playlist.create("0123456789abcdef", "A", true, c.now())
        val q = p.add(song(1), c.now())
        assertTrue(p.digest() != q.digest())
        assertEquals(q.digest(), q.copy().digest())
    }

    @Test
    fun bigPlaylistSplitsIntoFramesThatMergeBack() {
        var t = 1_000L
        val c = Clock(7) { t++ }
        var p = Playlist.create("feedfacecafebeef", "Huge ✨ playlist", true, c.now())
        for (i in 0 until 200) p = p.add(song(i), c.now())
        p = p.remove(song(5).id, c.now()).delete(c.now()).copy(deleted = Lww(false, c.now()))

        val parts = MusicWire.encodeState(p)
        assertTrue("expected several frames, got ${parts.size}", parts.size > 3)
        parts.forEach { assertTrue(it.size <= MusicWire.MAX_PAYLOAD) }

        val decoded = parts.map { assertNotNull(MusicWire.decodeState(frame(FrameType.MUSIC_STATE, it))); MusicWire.decodeState(frame(FrameType.MUSIC_STATE, it))!! }
        val rebuilt = decoded.drop(1).fold(decoded[0]) { acc, x -> acc.merge(x) }
        assertEquals(p, rebuilt)
        assertEquals(p.digest(), rebuilt.digest())
    }

    @Test
    fun emptyPlaylistStillSendsItsName() {
        val c = Clock(1) { 1_000L }
        val p = Playlist.create("feedfacecafebeef", "Empty", true, c.now())
        val parts = MusicWire.encodeState(p)
        assertEquals(1, parts.size)
        assertEquals(p, MusicWire.decodeState(frame(FrameType.MUSIC_STATE, parts[0])))
    }

    @Test
    fun hostileIdsAreDropped() {
        assertFalse(Song.isValidId("../../etc/passwd"))
        assertFalse(Song.isValidId("abc"))
        assertTrue(Song.isValidId("dQw4w9WgXcQ"))
        val q = MusicWire.decodeSongQuery(frame(FrameType.MUSIC_WANT, MusicWire.encodeSongQuery(9, listOf("dQw4w9WgXcQ", "../x/../../y"))))!!
        assertEquals(9, q.first)
        assertEquals(listOf("dQw4w9WgXcQ"), q.second)
    }

    @Test
    fun digestAndHostMessagesRoundTrip() {
        val d = mapOf("0123456789abcdef" to 42L, "feedfacecafebeef" to -1L)
        assertEquals(d, MusicWire.decodeDigest(frame(FrameType.MUSIC_DIGEST, MusicWire.encodeDigest(d))))

        val ok = MusicWire.HostReply.Ok(5, "DIRECT-mc-abcdefgh", "passphrase123456")
        assertEquals(ok, MusicWire.decodeHostReply(frame(FrameType.MUSIC_HOST_REPLY, MusicWire.encodeHostReply(ok))))
        val no = MusicWire.HostReply.No(6, "busy")
        assertEquals(no, MusicWire.decodeHostReply(frame(FrameType.MUSIC_HOST_REPLY, MusicWire.encodeHostReply(no))))
        val bad = MusicWire.HostReply.Ok(7, "evil", "short")
        assertEquals(null, MusicWire.decodeHostReply(frame(FrameType.MUSIC_HOST_REPLY, MusicWire.encodeHostReply(bad))))
    }
}
