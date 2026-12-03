package com.meshcall.music

/*
 * Shared playlists are a state-based CRDT: every phone keeps a full copy, edits made anywhere (even
 * while phones are apart) are merged field by field, and merging is order-independent and
 * idempotent, so phones converge on the same playlist no matter how the edits travel.
 *
 *  - name, deleted: last-writer-wins registers.
 *  - songs: one last-writer-wins "is in the playlist" flag per song. Adding and removing the same
 *    song on two phones resolves to whichever happened later; everything else just unions.
 */

/** When an edit happened. Ties (same millisecond) are broken by phone id so every phone picks the same winner. */
data class Stamp(val time: Long, val node: Int) : Comparable<Stamp> {
    override fun compareTo(other: Stamp): Int =
        if (time != other.time) time.compareTo(other.time) else node.compareTo(other.node)
}

/**
 * Hybrid logical clock: wall time, but never behind any edit we've already seen, so a phone with a
 * slow clock can still overrule an older edit from a phone with a fast one.
 */
class Clock(private val node: Int, private val wall: () -> Long = System::currentTimeMillis) {
    private var last = 0L

    @Synchronized
    fun now(): Stamp {
        last = maxOf(wall(), last + 1)
        return Stamp(last, node)
    }

    @Synchronized
    fun observe(s: Stamp) {
        // A phone whose clock is days ahead must not drag everyone's clock with it.
        if (s.time > last && s.time < wall() + MAX_SKEW_MS) last = s.time
    }

    @Synchronized
    fun restore(time: Long) {
        last = maxOf(last, time)
    }

    val lastTime: Long @Synchronized get() = last

    private companion object {
        const val MAX_SKEW_MS = 24 * 3600_000L
    }
}

/** A YouTube track. [id] is the video id, the same on every phone, so it doubles as the file's name. */
data class Song(val id: String, val title: String, val artist: String, val durationSec: Int) {
    companion object {
        private val ID = Regex("^[A-Za-z0-9_-]{6,20}$")

        /** Song ids come from other phones and end up in file names: only plain video ids are allowed. */
        fun isValidId(id: String) = ID.matches(id)
    }
}

data class Lww<T>(val value: T, val stamp: Stamp) {
    fun merge(other: Lww<T>): Lww<T> = if (other.stamp > stamp) other else this
}

/** One song's membership in a playlist. Removed songs stay as [present] = false so the removal can win a merge. */
data class Entry(val song: Song, val present: Boolean, val stamp: Stamp)

/**
 * [shared] is local: shared playlists sync with every phone in the mesh, the others stay on this phone.
 * Anything that arrives from the mesh is shared.
 */
data class Playlist(
    val id: String,
    val name: Lww<String>,
    val deleted: Lww<Boolean>,
    val shared: Boolean,
    val entries: Map<String, Entry>,
) {
    val isDeleted: Boolean get() = deleted.value

    /** In the order they were (last) added. */
    val songs: List<Song> get() = entries.values.filter { it.present }.sortedBy { it.stamp }.map { it.song }

    fun contains(songId: String) = entries[songId]?.present == true

    fun merge(other: Playlist): Playlist {
        require(other.id == id) { "different playlists" }
        val merged = HashMap(entries)
        for ((songId, e) in other.entries) {
            val mine = merged[songId]
            if (mine == null || e.stamp > mine.stamp) merged[songId] = e
        }
        return Playlist(id, name.merge(other.name), deleted.merge(other.deleted), shared || other.shared, merged)
    }

    fun rename(newName: String, at: Stamp) = copy(name = Lww(newName, at))

    fun delete(at: Stamp) = copy(deleted = Lww(true, at))

    fun add(song: Song, at: Stamp) = copy(entries = entries + (song.id to Entry(song, true, at)))

    fun remove(songId: String, at: Stamp): Playlist {
        val e = entries[songId] ?: return this
        return copy(entries = entries + (songId to e.copy(present = false, stamp = at)))
    }

    /** Every stamp in here, so a restored clock never goes behind its own edits. */
    fun latestStamp(): Long =
        maxOf(name.stamp.time, deleted.stamp.time, entries.values.maxOfOrNull { it.stamp.time } ?: 0L)

    /**
     * Same on every phone that holds the same state (FNV-1a over a canonical form). Two phones only
     * exchange a playlist when their digests differ.
     */
    fun digest(): Long {
        var h = FNV_OFFSET
        fun mix(v: Long) {
            for (i in 0 until 8) {
                h = h xor ((v ushr (i * 8)) and 0xFF)
                h *= FNV_PRIME
            }
        }
        fun mix(s: String) {
            for (b in s.toByteArray(Charsets.UTF_8)) {
                h = h xor (b.toLong() and 0xFF)
                h *= FNV_PRIME
            }
            mix(s.length.toLong())
        }
        mix(id)
        mix(name.value); mix(name.stamp.time); mix(name.stamp.node.toLong())
        mix(if (deleted.value) 1L else 0L); mix(deleted.stamp.time); mix(deleted.stamp.node.toLong())
        for (songId in entries.keys.sorted()) {
            val e = entries.getValue(songId)
            mix(songId); mix(if (e.present) 1L else 0L); mix(e.stamp.time); mix(e.stamp.node.toLong())
        }
        return h
    }

    companion object {
        private const val FNV_OFFSET = -0x340d631b7bdddcdbL // 0xcbf29ce484222325
        private const val FNV_PRIME = 0x100000001b3L

        fun create(id: String, name: String, shared: Boolean, at: Stamp) =
            Playlist(id, Lww(name, at), Lww(false, at), shared, emptyMap())
    }
}
