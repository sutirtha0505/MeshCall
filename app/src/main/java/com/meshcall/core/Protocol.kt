package com.meshcall.core

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.UUID

/** Everything two MeshCall phones must agree on. */
object Protocol {
    // BLE
    val SERVICE_UUID: UUID = UUID.fromString("7a1c0001-5e3d-4b8e-9c2a-6d4f00c0ffee")
    /** Mesh link: centrals write (no response), peripherals notify. */
    val MESH_CHAR_UUID: UUID = UUID.fromString("7a1c0003-5e3d-4b8e-9c2a-6d4f00c0ffee")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    /** 0xFFFF = "no company / testing" in the Bluetooth SIG registry. Fine for an MVP. */
    const val MANUFACTURER_ID = 0xFFFF
    const val MAX_ADVERTISED_NAME_BYTES = 20
    /** BLE mesh links per phone (central + peripheral). Most phones manage 7+ connections. */
    const val MAX_BLE_LINKS = 7
    const val BLE_MTU = 247

    // Wi-Fi Direct boost
    const val UDP_PORT = 47800
    /** Music files are fetched over TCP on the group subnet. */
    const val FILE_PORT = 47801
    const val WIFI_JOIN_TIMEOUT_MS = 15_000L

    // Audio. 40 ms frames halve the packet rate, which is what multi-hop BLE cares about.
    const val SAMPLE_RATE = 16_000
    const val FRAME_MS = 40
    const val BITRATE = 16_000
    const val JITTER_TARGET_FRAMES = 3

    // Mesh
    const val DEFAULT_TTL = 8
    const val HELLO_INTERVAL_MS = 1_000L
    /** A link that's been quiet this long is dead (neighbours say hello every second). */
    const val LINK_TIMEOUT_MS = 4_000L
    /** A link heard from within this window is preferred (Wi-Fi over BLE). */
    const val LINK_FRESH_MS = 2_000L
    const val ANNOUNCE_INTERVAL_MS = 4_000L
    /** A phone we've had no announcement from for this long is out of the mesh. */
    const val NODE_TIMEOUT_MS = 10_000L

    // Calls
    const val MAX_PARTICIPANTS = 6
    const val RING_TIMEOUT_MS = 45_000L
    const val INVITE_RETRY_MS = 2_000L
    const val PRESENCE_INTERVAL_MS = 1_000L
    /** No presence from someone for this long = they lost signal. Everyone else carries on. */
    const val DROP_AFTER_MS = 5_000L
    /** A ringing phone that goes silent this long is unreachable. */
    const val RINGING_SILENCE_TIMEOUT_MS = 10_000L
    /** How long a phone cut off from everyone stays in the call by itself. */
    const val REJOIN_WINDOW_MS = 10 * 60_000L
    /** How long the others keep a dropped phone's seat and ring it back in once it's reachable. */
    const val SEAT_HOLD_MS = 15 * 60_000L
    const val REINVITE_INTERVAL_MS = 15_000L

    private val random = SecureRandom()
    private const val ALNUM = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789"

    fun randomString(length: Int): String =
        buildString { repeat(length) { append(ALNUM[random.nextInt(ALNUM.length)]) } }

    fun randomInt(): Int {
        var v = 0
        while (v == 0) v = random.nextInt()
        return v
    }

    /** Wi-Fi Direct group names must start with "DIRECT-xy". */
    fun newGroupCredentials(): Pair<String, String> =
        "DIRECT-mc-${randomString(8)}" to randomString(16)
}

// ====================================================================== mesh frames

enum class FrameType(val code: Int) {
    HELLO(1),     // link-local, every second: my name + my neighbours. Never relayed
    BEACON(2),    // Wi-Fi broadcast "I'm here"; the receiver answers with a unicast HELLO. Never relayed
    ANNOUNCE(3),  // flooded every few seconds: my name + my neighbours, so everyone knows the whole mesh
    INVITE(10),   // to one phone: join this call
    REPLY(11),    // to the inviter: ringing / accept / reject / busy
    PRESENCE(12), // flooded every second by each call member: I'm here, this is who I hear
    LEAVE(13),    // flooded: I hung up
    AUDIO(14),    // flooded: one Opus frame

    // Music (see music/MusicWire.kt)
    MUSIC_DIGEST(20),     // flooded every few seconds: a hash of each shared playlist I hold
    MUSIC_STATE(21),      // to one phone: (part of) a playlist's full state, merged on arrival
    MUSIC_PULL(22),       // to one phone: send me these playlists
    MUSIC_WANT(23),       // flooded: who has these songs?
    MUSIC_HAVE(24),       // to the asker: I have these
    MUSIC_HOST(25),       // to a holder: put us on a Wi-Fi Direct group so I can fetch files
    MUSIC_HOST_REPLY(26), // to the asker: group credentials, or why not
    MUSIC_LIB_REQ(27),    // flooded or to one phone: list your downloaded songs
    MUSIC_LIB(28),        // to the asker: one page of my downloaded songs
    MUSIC_SYNC_START(29), // flooded: everyone sync all songs now (optionally: join this Wi-Fi Direct group)

    // Listening together (see music/Party.kt)
    PARTY_STATE(30), // flooded twice a second by the host: song, position, playing, host clock
    PARTY_PING(31),  // listener to host: clock sync
    PARTY_PONG(32),  // host to listener: its clock
    PARTY_END(33);   // flooded: the host stopped

    companion object {
        private val byCode = entries.associateBy { it.code }
        fun from(code: Int): FrameType? = byCode[code]
    }
}

/**
 * Mesh frame (big endian), 16-byte header:
 * | version (1) | type (1) | ttl (1) | flags (1) | origin (4) | seq (4) | dst (4) | payload ... |
 * (origin, seq) is unique per frame, so every phone relays each frame at most once.
 * dst = [BROADCAST] for everyone, else the one phone that should act on it (others still relay).
 */
class Frame(
    val type: FrameType,
    val ttl: Int,
    val origin: Int,
    val seq: Int,
    val dst: Int,
    val data: ByteArray,
    val payloadOffset: Int,
    val payloadLength: Int,
) {
    fun reader() = WireReader(data, payloadOffset, payloadLength)

    companion object {
        const val HEADER_SIZE = 16
        const val BROADCAST = 0
        const val TTL_OFFSET = 2
        private const val ORIGIN_OFFSET = 4
        private const val VERSION: Byte = 3

        fun encode(type: FrameType, ttl: Int, origin: Int, seq: Int, dst: Int, payload: ByteArray): ByteArray {
            val out = ByteArray(HEADER_SIZE + payload.size)
            ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN).apply {
                put(VERSION)
                put(type.code.toByte())
                put(ttl.coerceIn(0, 255).toByte())
                put(0)
                putInt(origin)
                putInt(seq)
                putInt(dst)
                put(payload)
            }
            return out
        }

        fun decode(buf: ByteArray, off: Int, len: Int): Frame? {
            if (len < HEADER_SIZE || off < 0 || off + len > buf.size) return null
            val bb = ByteBuffer.wrap(buf, off, len).order(ByteOrder.BIG_ENDIAN)
            if (bb.get() != VERSION) return null
            val type = FrameType.from(bb.get().toInt() and 0xFF) ?: return null
            val ttl = bb.get().toInt() and 0xFF
            bb.get() // flags, unused
            val origin = bb.int
            val seq = bb.int
            val dst = bb.int
            return Frame(type, ttl, origin, seq, dst, buf, off + HEADER_SIZE, len - HEADER_SIZE)
        }

        /** Cheap peek so transports can ignore their own broadcasts. */
        fun originOf(buf: ByteArray, off: Int, len: Int): Int? =
            if (len < HEADER_SIZE) null else ByteBuffer.wrap(buf, off + ORIGIN_OFFSET, 4).order(ByteOrder.BIG_ENDIAN).int
    }
}

// ====================================================================== payload encoding

class WireWriter {
    private val out = ByteArrayOutputStream(64)

    fun u8(v: Int) = apply { out.write(v and 0xFF) }
    fun u16(v: Int) = apply { u8(v shr 8); u8(v) }
    fun i32(v: Int) = apply { u8(v ushr 24); u8(v ushr 16); u8(v ushr 8); u8(v) }
    fun i64(v: Long) = apply { i32((v ushr 32).toInt()); i32(v.toInt()) }
    fun bool(v: Boolean) = u8(if (v) 1 else 0)
    fun bytes(b: ByteArray, off: Int = 0, len: Int = b.size) = apply { out.write(b, off, len) }

    /** Length-prefixed UTF-8, cut to [maxBytes] without splitting a character. */
    fun str(s: String, maxBytes: Int = 255) = apply {
        val b = s.utf8Truncate(minOf(maxBytes, 255))
        u8(b.size)
        bytes(b)
    }

    fun ids(ids: Collection<Int>, max: Int = 32) = apply {
        val list = ids.take(max)
        u8(list.size)
        list.forEach { i32(it) }
    }

    fun toByteArray(): ByteArray = out.toByteArray()
}

/** Throws [IndexOutOfBoundsException] on truncated input; decoders catch it. */
class WireReader(private val buf: ByteArray, offset: Int, length: Int) {
    var pos = offset
        private set
    private val end = offset + length

    val remaining get() = end - pos

    private fun need(n: Int) {
        if (pos + n > end) throw IndexOutOfBoundsException("truncated")
    }

    fun u8(): Int { need(1); return buf[pos++].toInt() and 0xFF }
    fun u16(): Int = (u8() shl 8) or u8()
    fun i32(): Int = (u8() shl 24) or (u8() shl 16) or (u8() shl 8) or u8()
    fun i64(): Long = (i32().toLong() shl 32) or (i32().toLong() and 0xFFFFFFFFL)
    fun bool(): Boolean = u8() != 0

    fun str(): String {
        val n = u8()
        need(n)
        return String(buf, pos, n, Charsets.UTF_8).also { pos += n }
    }

    fun ids(): List<Int> = List(u8()) { i32() }
}

// ====================================================================== messages

/** HELLO and ANNOUNCE payload. */
data class NodeInfo(val name: String, val neighbors: List<Int>) {
    fun encode(): ByteArray = WireWriter().str(name, 24).ids(neighbors).toByteArray()

    companion object {
        fun decode(f: Frame): NodeInfo? = runCatching { f.reader().let { NodeInfo(it.str(), it.ids()) } }.getOrNull()
    }
}

data class MemberRef(val id: Int, val name: String)

private fun WireWriter.members(list: List<MemberRef>) = apply {
    val l = list.take(Protocol.MAX_PARTICIPANTS + 2)
    u8(l.size)
    l.forEach { i32(it.id); str(it.name, 16) }
}

private fun WireReader.members(): List<MemberRef> = List(u8()) { MemberRef(i32(), str()) }

/**
 * A Wi-Fi Direct group some call member runs as a fast lane. Higher [epoch] wins; on a tie the lower owner id.
 * Plaintext like the rest of the mesh: see README, security.
 */
data class WifiGroup(val epoch: Int, val owner: Int, val ssid: String, val passphrase: String) {
    fun beats(other: WifiGroup?): Boolean =
        other == null || epoch > other.epoch || (epoch == other.epoch && owner < other.owner)
}

private fun WireWriter.wifi(g: WifiGroup?) = apply {
    bool(g != null)
    if (g != null) i32(g.epoch).i32(g.owner).str(g.ssid, 32).str(g.passphrase, 63)
}

private fun WireReader.wifi(): WifiGroup? =
    if (!bool()) null else WifiGroup(i32(), i32(), str(), str()).takeIf { it.ssid.startsWith("DIRECT-") && it.passphrase.length in 8..63 }

/** [members] = who's in the call right now (including the inviter). [rejoin] = you were in this call and dropped out. */
data class InviteMsg(val callId: Int, val fromName: String, val members: List<MemberRef>, val wifi: WifiGroup?, val rejoin: Boolean) {
    fun encode(): ByteArray = WireWriter().i32(callId).str(fromName, 24).members(members).wifi(wifi).bool(rejoin).toByteArray()

    companion object {
        fun decode(f: Frame): InviteMsg? = runCatching {
            f.reader().let { InviteMsg(it.i32(), it.str(), it.members(), it.wifi(), it.bool()) }
        }.getOrNull()
    }
}

enum class ReplyCode(val code: Int) { RINGING(1), ACCEPT(2), REJECT(3), BUSY(4) }

data class ReplyMsg(val callId: Int, val code: ReplyCode) {
    fun encode(): ByteArray = WireWriter().i32(callId).u8(code.code).toByteArray()

    companion object {
        fun decode(f: Frame): ReplyMsg? = runCatching {
            val r = f.reader()
            val callId = r.i32()
            val code = r.u8()
            ReplyMsg(callId, ReplyCode.entries.first { it.code == code })
        }.getOrNull()
    }
}

/** [members] = the members this phone currently hears, so others learn about people they can't reach yet. */
data class PresenceMsg(val callId: Int, val name: String, val members: List<MemberRef>, val wifi: WifiGroup?) {
    fun encode(): ByteArray = WireWriter().i32(callId).str(name, 24).members(members).wifi(wifi).toByteArray()

    companion object {
        fun decode(f: Frame): PresenceMsg? = runCatching {
            f.reader().let { PresenceMsg(it.i32(), it.str(), it.members(), it.wifi()) }
        }.getOrNull()
    }
}

data class LeaveMsg(val callId: Int) {
    fun encode(): ByteArray = WireWriter().i32(callId).toByteArray()

    companion object {
        fun decode(f: Frame): LeaveMsg? = runCatching { LeaveMsg(f.reader().i32()) }.getOrNull()
    }
}

/** AUDIO payload: | callId (4) | audio seq (2) | Opus frame ... |. Decoded in place, no copy. */
class AudioMsg(val callId: Int, val seq: Int, val opusOffset: Int, val opusLength: Int) {
    companion object {
        fun encode(callId: Int, seq: Int, opus: ByteArray, len: Int): ByteArray =
            WireWriter().i32(callId).u16(seq).bytes(opus, 0, len).toByteArray()

        fun decode(f: Frame): AudioMsg? = runCatching {
            val r = f.reader()
            val callId = r.i32()
            val seq = r.u16()
            AudioMsg(callId, seq, r.pos, r.remaining).takeIf { it.opusLength > 0 }
        }.getOrNull()
    }
}
