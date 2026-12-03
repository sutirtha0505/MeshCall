package com.meshcall.music

import com.meshcall.core.Frame
import com.meshcall.core.WireReader
import com.meshcall.core.WireWriter

/** Payloads of the MUSIC_* frames. Decoders return null on garbage. */
object MusicWire {
    /** Frames must fit a Wi-Fi datagram buffer and the BLE reassembler (4 KB), header included. */
    const val MAX_PAYLOAD = 3_000
    private const val MAX_IDS = 64

    private fun WireWriter.stamp(s: Stamp) = i64(s.time).i32(s.node)
    private fun WireReader.stamp() = Stamp(i64(), i32())

    // ------------------------------------------------------------ playlist state

    /**
     * A playlist's state split into frames of at most [maxBytes]. Every part carries the name and
     * deleted registers plus some of the songs; since merging is per field, each part merges on its own.
     */
    fun encodeState(p: Playlist, maxBytes: Int = MAX_PAYLOAD): List<ByteArray> {
        fun header() = WireWriter().str(p.id, 32)
            .str(p.name.value, 64).stamp(p.name.stamp)
            .bool(p.deleted.value).stamp(p.deleted.stamp)

        val headerSize = header().toByteArray().size + 2
        val parts = ArrayList<ByteArray>()
        var batch = ArrayList<ByteArray>()
        var size = headerSize

        fun flush() {
            val w = header().u16(batch.size)
            batch.forEach { w.bytes(it) }
            parts += w.toByteArray()
            batch = ArrayList()
            size = headerSize
        }

        for (e in p.entries.values.sortedBy { it.stamp }) {
            val b = WireWriter().str(e.song.id, 20).str(e.song.title, 96).str(e.song.artist, 48)
                .i32(e.song.durationSec).bool(e.present).stamp(e.stamp).toByteArray()
            if (batch.isNotEmpty() && size + b.size > maxBytes) flush()
            batch += b
            size += b.size
        }
        if (batch.isNotEmpty() || parts.isEmpty()) flush()
        return parts
    }

    /** A received state part, as a (shared) playlist holding just the songs in that part. */
    fun decodeState(f: Frame): Playlist? = runCatching {
        val r = f.reader()
        val id = r.str()
        val name = Lww(r.str(), r.stamp())
        val deleted = Lww(r.bool(), r.stamp())
        val entries = HashMap<String, Entry>()
        repeat(r.u16()) {
            val song = Song(r.str(), r.str(), r.str(), r.i32())
            val e = Entry(song, r.bool(), r.stamp())
            if (Song.isValidId(song.id)) entries[song.id] = e
        }
        if (!isValidPlaylistId(id)) return null
        Playlist(id, name, deleted, shared = true, entries)
    }.getOrNull()

    fun isValidPlaylistId(id: String) = id.length in 8..32 && id.all { it.isLetterOrDigit() }

    // ------------------------------------------------------------ digest / pull

    fun encodeDigest(digests: Map<String, Long>): ByteArray {
        val list = digests.entries.take(120)
        val w = WireWriter().u16(list.size)
        list.forEach { (id, h) -> w.str(id, 32).i64(h) }
        return w.toByteArray()
    }

    fun decodeDigest(f: Frame): Map<String, Long>? = runCatching {
        val r = f.reader()
        val out = LinkedHashMap<String, Long>()
        repeat(r.u16()) { out[r.str()] = r.i64() }
        out
    }.getOrNull()

    fun encodeIds(ids: Collection<String>): ByteArray {
        val list = ids.take(MAX_IDS)
        val w = WireWriter().u8(list.size)
        list.forEach { w.str(it, 32) }
        return w.toByteArray()
    }

    fun decodeIds(r: WireReader): List<String> = List(r.u8()) { r.str() }

    fun decodePull(f: Frame): List<String>? = runCatching { decodeIds(f.reader()) }.getOrNull()

    // ------------------------------------------------------------ files

    /** WANT and HAVE: | request id (4) | song ids |. */
    fun encodeSongQuery(reqId: Int, songIds: Collection<String>): ByteArray =
        WireWriter().i32(reqId).bytes(encodeIds(songIds)).toByteArray()

    fun decodeSongQuery(f: Frame): Pair<Int, List<String>>? = runCatching {
        val r = f.reader()
        r.i32() to decodeIds(r).filter(Song::isValidId)
    }.getOrNull()

    fun encodeHostRequest(reqId: Int): ByteArray = WireWriter().i32(reqId).toByteArray()

    fun decodeHostRequest(f: Frame): Int? = runCatching { f.reader().i32() }.getOrNull()

    sealed interface HostReply {
        val reqId: Int
        data class Ok(override val reqId: Int, val ssid: String, val passphrase: String) : HostReply
        data class No(override val reqId: Int, val reason: String) : HostReply
    }

    fun encodeHostReply(reply: HostReply): ByteArray = when (reply) {
        is HostReply.Ok -> WireWriter().i32(reply.reqId).bool(true).str(reply.ssid, 32).str(reply.passphrase, 63)
        is HostReply.No -> WireWriter().i32(reply.reqId).bool(false).str(reply.reason, 80)
    }.toByteArray()

    fun decodeHostReply(f: Frame): HostReply? = runCatching {
        val r = f.reader()
        val reqId = r.i32()
        if (r.bool()) {
            HostReply.Ok(reqId, r.str(), r.str()).takeIf { it.ssid.startsWith("DIRECT-") && it.passphrase.length in 8..63 }
        } else {
            HostReply.No(reqId, r.str())
        }
    }.getOrNull()

    // ------------------------------------------------------------ whole-library sync

    fun encodeLibRequest(reqId: Int): ByteArray = WireWriter().i32(reqId).toByteArray()

    fun decodeLibRequest(f: Frame): Int? = runCatching { f.reader().i32() }.getOrNull()

    data class LibPage(val reqId: Int, val page: Int, val pages: Int, val songs: List<Song>)

    /** Every downloaded song, split into pages that fit a frame. An empty library is one empty page. */
    fun encodeLibrary(reqId: Int, songs: Collection<Song>, maxBytes: Int = MAX_PAYLOAD): List<ByteArray> {
        val encoded = songs.map { WireWriter().str(it.id, 20).str(it.title, 64).str(it.artist, 32).i32(it.durationSec).toByteArray() }
        val pages = ArrayList<List<ByteArray>>()
        var cur = ArrayList<ByteArray>()
        var size = 8
        for (b in encoded) {
            if (cur.isNotEmpty() && size + b.size > maxBytes) {
                pages += cur
                cur = ArrayList()
                size = 8
            }
            cur += b
            size += b.size
        }
        if (cur.isNotEmpty() || pages.isEmpty()) pages += cur
        val total = pages.size.coerceAtMost(255)
        return pages.take(total).mapIndexed { i, list ->
            val w = WireWriter().i32(reqId).u8(i).u8(total).u16(list.size)
            list.forEach { w.bytes(it) }
            w.toByteArray()
        }
    }

    fun decodeLibPage(f: Frame): LibPage? = runCatching {
        val r = f.reader()
        val reqId = r.i32()
        val page = r.u8()
        val pages = r.u8()
        val songs = List(r.u16()) { Song(r.str(), r.str(), r.str(), r.i32()) }.filter { Song.isValidId(it.id) }
        LibPage(reqId, page, pages, songs).takeIf { pages in 1..255 && page < pages }
    }.getOrNull()

    data class SyncStart(val syncId: Int, val startedBy: String, val ssid: String?, val passphrase: String?)

    fun encodeSyncStart(m: SyncStart): ByteArray {
        val w = WireWriter().i32(m.syncId).str(m.startedBy, 24).bool(m.ssid != null && m.passphrase != null)
        if (m.ssid != null && m.passphrase != null) w.str(m.ssid, 32).str(m.passphrase, 63)
        return w.toByteArray()
    }

    fun decodeSyncStart(f: Frame): SyncStart? = runCatching {
        val r = f.reader()
        val id = r.i32()
        val by = r.str()
        if (r.bool()) {
            val ssid = r.str()
            val pass = r.str()
            if (ssid.startsWith("DIRECT-") && pass.length in 8..63) SyncStart(id, by, ssid, pass) else SyncStart(id, by, null, null)
        } else {
            SyncStart(id, by, null, null)
        }
    }.getOrNull()
}
