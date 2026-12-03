package com.meshcall.music

import android.os.SystemClock
import com.meshcall.core.Frame
import com.meshcall.core.FrameType
import com.meshcall.core.Protocol
import com.meshcall.core.WireReader
import com.meshcall.core.WireWriter
import com.meshcall.mesh.MeshRouter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Listening together: one phone hosts, everyone who joins hears the same song at the same moment.
 *
 * The host floods its player state (song, position, playing, at which instant of its clock) twice a
 * second. Each listener measures the offset between its clock and the host's with ping/pong (keeping
 * the fastest round trip, like NTP), works out where the host is *now*, and steers its own player
 * there: big gaps by seeking, small ones by playing up to 10% faster or slower until it's caught up,
 * which you don't hear. Songs a listener doesn't have come from the host over Wi-Fi Direct first.
 */
class Party(
    private val router: MeshRouter,
    private val myId: Int,
    private val myName: () -> String,
    private val player: MusicPlayer,
    private val store: MusicStore,
    private val sync: MusicSync,
) {
    /** A listening session someone nearby is hosting. */
    data class Session(val hostId: Int, val hostName: String, val song: Song?, val playing: Boolean)

    sealed interface Mode {
        data object Off : Mode
        data class Hosting(val listeners: Int) : Mode
        data class Following(val hostId: Int, val hostName: String, val status: String, val driftMs: Int? = null) : Mode
    }

    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val states = ConcurrentHashMap<Int, Received>()
    private val listeners = ConcurrentHashMap<Int, Long>()
    private var clock = ClockSync()

    private class Received(val state: PartyWire.State, val at: Long)

    private val _mode = MutableStateFlow<Mode>(Mode.Off)
    val mode: StateFlow<Mode> = _mode.asStateFlow()

    private val _nearby = MutableStateFlow<List<Session>>(emptyList())
    /** Sessions hosted by other phones in the mesh right now. */
    val nearby: StateFlow<List<Session>> = _nearby.asStateFlow()

    private val _notice = MutableStateFlow<String?>(null)
    /** Why listening together just ended, if it wasn't the user's doing. */
    val notice: StateFlow<String?> = _notice.asStateFlow()

    @Volatile private var partyId = 0
    private var lastBroadcast = 0L
    private var lastPing = 0L
    private var pings = 0
    private var lastSeek = 0L
    private var lastCommand = 0L
    private var commandedPlay = false

    init {
        router.addHandler(::onFrame)
        player.onEvents = {
            if (_mode.value is Mode.Hosting && SystemClock.elapsedRealtime() - lastBroadcast > 150) main.launch { broadcastState() }
        }
        main.launch {
            while (isActive) {
                delay(TICK_MS)
                tick()
            }
        }
    }

    // ================================================================== user actions (main thread)

    fun host() {
        if (player.currentSongId == null) return
        leave()
        partyId = Protocol.randomInt()
        listeners.clear()
        _mode.value = Mode.Hosting(0)
        broadcastState()
    }

    fun join(hostId: Int) {
        val r = states[hostId] ?: return
        stopHosting()
        clock = ClockSync()
        pings = 0
        lastPing = 0
        commandedPlay = false
        _notice.value = null
        _mode.value = Mode.Following(hostId, r.state.hostName, "Syncing…")
        player.onUserAction = { leave() } // taking over the controls means leaving
        tick()
    }

    /** Stop hosting or following. Whatever is playing keeps playing here. */
    fun leave() {
        when (_mode.value) {
            is Mode.Hosting -> stopHosting()
            is Mode.Following -> stopFollowing(null)
            Mode.Off -> Unit
        }
    }

    fun dismissNotice() {
        _notice.value = null
    }

    private fun stopHosting() {
        if (_mode.value !is Mode.Hosting) return
        router.broadcast(FrameType.PARTY_END, PartyWire.encodeEnd(partyId))
        partyId = 0
        _mode.value = Mode.Off
    }

    private fun stopFollowing(why: String?) {
        player.onUserAction = null
        player.setSpeed(1f)
        _mode.value = Mode.Off
        _notice.value = why
    }

    // ================================================================== mesh (transport threads)

    private fun onFrame(f: Frame) {
        when (f.type) {
            FrameType.PARTY_STATE -> PartyWire.decodeState(f)?.let { st ->
                states[f.origin] = Received(st, SystemClock.elapsedRealtime())
                main.launch { publishNearby() }
            }
            FrameType.PARTY_PING -> PartyWire.decodePing(f)?.let { (id, t0) ->
                // Answer straight away on this thread: any delay here is clock error over there.
                if (id == partyId && partyId != 0) {
                    router.send(f.origin, FrameType.PARTY_PONG, PartyWire.encodePong(t0, SystemClock.elapsedRealtime()))
                    listeners[f.origin] = SystemClock.elapsedRealtime()
                }
            }
            FrameType.PARTY_PONG -> PartyWire.decodePong(f)?.let { (t0, hostTime) ->
                val following = _mode.value as? Mode.Following ?: return@let
                if (f.origin == following.hostId) clock.add(t0, hostTime, SystemClock.elapsedRealtime())
            }
            FrameType.PARTY_END -> {
                states.remove(f.origin)
                main.launch {
                    publishNearby()
                    val m = _mode.value
                    if (m is Mode.Following && m.hostId == f.origin) stopFollowing("${m.hostName} stopped listening together")
                }
            }
            else -> Unit
        }
    }

    // ================================================================== the loop (main thread)

    private fun tick() {
        val now = SystemClock.elapsedRealtime()
        if (states.entries.removeIf { now - it.value.at > SESSION_TIMEOUT_MS }) publishNearby()
        when (val m = _mode.value) {
            is Mode.Hosting -> {
                if (player.currentSongId == null) {
                    stopHosting()
                    return
                }
                listeners.entries.removeIf { now - it.value > LISTENER_TIMEOUT_MS }
                if (m.listeners != listeners.size) _mode.value = Mode.Hosting(listeners.size)
                if (now - lastBroadcast >= BROADCAST_MS) broadcastState()
            }
            is Mode.Following -> follow(m, now)
            Mode.Off -> Unit
        }
    }

    private fun broadcastState() {
        if (partyId == 0) return
        val song = player.currentSong() ?: return
        lastBroadcast = SystemClock.elapsedRealtime()
        val st = PartyWire.State(
            partyId = partyId,
            hostName = myName(),
            playing = player.isPlaying,
            positionMs = player.positionMs,
            sampledAt = SystemClock.elapsedRealtime(),
            song = song,
            upcoming = player.upcoming(3),
        )
        router.broadcast(FrameType.PARTY_STATE, PartyWire.encodeState(st))
    }

    private fun follow(m: Mode.Following, now: Long) {
        val r = states[m.hostId]
        if (r == null) {
            stopFollowing("Lost ${m.hostName}. The song keeps playing here")
            return
        }
        val st = r.state

        // Clock: ping fast at first, then now and then to keep the estimate fresh.
        if (now - lastPing >= (if (pings < 8) 500L else 3_000L)) {
            lastPing = now
            pings++
            router.send(m.hostId, FrameType.PARTY_PING, PartyWire.encodePing(st.partyId, now))
        }
        // Before the first pong, assume the state took no time to arrive (off by one mesh latency).
        val offset = clock.offset ?: (st.sampledAt - r.at)

        if (st.upcoming.isNotEmpty()) sync.fetch(st.upcoming.filter { !store.has(it.id) }, auto = true)

        val song = st.song
        if (!store.has(song.id)) {
            if (!sync.isFetching(song.id)) sync.fetchNow(song, m.hostId)
            if (player.isPlaying) player.pauseForParty()
            update(m, "Getting \"${song.title}\" from ${st.hostName}…")
            return
        }

        val hostNow = now + offset
        val target = if (st.playing) st.positionMs + (hostNow - st.sampledAt) else st.positionMs

        if (player.currentSongId != song.id) {
            player.playForParty(song, target + START_LEAD_MS, st.playing)
            commandedPlay = st.playing
            lastSeek = now
            lastCommand = now
            update(m, "Starting \"${song.title}\"…")
            return
        }

        if (!st.playing) {
            if (player.playWhenReady) player.pauseForParty()
            commandedPlay = false
            if (abs(player.positionMs - target) > 500) player.seekForParty(target)
            player.setSpeed(1f)
            update(m, "${st.hostName} paused")
            return
        }

        if (!player.playWhenReady) {
            // We told it to play and something else paused it: the notification, unplugged headphones.
            if (commandedPlay && now - lastCommand > 1_500) {
                stopFollowing("Paused here, so you left ${st.hostName}'s session")
                return
            }
            player.resumeForParty()
            commandedPlay = true
            lastCommand = now
        }
        if (now - lastSeek < SETTLE_MS) return

        val drift = player.positionMs - target
        when {
            abs(drift) > SEEK_THRESHOLD_MS -> {
                player.seekForParty(target + SEEK_LEAD_MS)
                player.setSpeed(1f)
                lastSeek = now
            }
            abs(drift) > IN_SYNC_MS -> player.setSpeed((1f - drift / 2_000f).coerceIn(0.9f, 1.1f))
            else -> player.setSpeed(1f)
        }
        update(m, if (abs(drift) <= IN_SYNC_MS * 2) "In sync with ${st.hostName}" else "Catching up with ${st.hostName}…", drift.toInt())
    }

    private fun update(m: Mode.Following, status: String, drift: Int? = null) {
        val next = m.copy(status = status, driftMs = drift)
        if (next != m) _mode.value = next
    }

    private fun publishNearby() {
        val list = states.entries.filter { it.key != myId }.map { (id, r) ->
            Session(id, r.state.hostName, r.state.song, r.state.playing)
        }.sortedBy { it.hostName.lowercase() }
        if (list != _nearby.value) _nearby.value = list
    }

    private companion object {
        const val TICK_MS = 250L
        const val BROADCAST_MS = 500L
        const val SESSION_TIMEOUT_MS = 6_000L
        const val LISTENER_TIMEOUT_MS = 10_000L
        /** Starting a song takes a moment; aim slightly ahead. */
        const val START_LEAD_MS = 150L
        const val SEEK_LEAD_MS = 60L
        const val SETTLE_MS = 1_200L
        const val SEEK_THRESHOLD_MS = 800L
        const val IN_SYNC_MS = 30L
    }
}

/**
 * Offset between our clock and the host's, NTP style: send t0, host replies with its time h, we
 * receive at t1. Assuming the trip each way takes the same time, offset = h - (t0 + t1) / 2. The
 * sample with the shortest round trip is the most trustworthy one.
 */
class ClockSync(private val keep: Int = 12) {
    private class Sample(val offset: Long, val rtt: Long)

    private val samples = ArrayDeque<Sample>()

    @Synchronized
    fun add(t0: Long, hostTime: Long, t1: Long) {
        val rtt = t1 - t0
        if (rtt < 0 || rtt > 5_000) return
        samples.addLast(Sample(hostTime - (t0 + t1) / 2, rtt))
        while (samples.size > keep) samples.removeFirst()
    }

    /** Host clock minus ours, or null before the first answer. */
    val offset: Long? @Synchronized get() = samples.minByOrNull { it.rtt }?.offset

    val bestRtt: Long? @Synchronized get() = samples.minOfOrNull { it.rtt }
}

object PartyWire {
    data class State(
        val partyId: Int,
        val hostName: String,
        val playing: Boolean,
        val positionMs: Long,
        /** Host's elapsedRealtime when [positionMs] was read. */
        val sampledAt: Long,
        val song: Song,
        val upcoming: List<Song>,
    )

    private fun WireWriter.song(s: Song) = str(s.id, 20).str(s.title, 96).str(s.artist, 48).i32(s.durationSec)
    private fun WireReader.song() = Song(str(), str(), str(), i32())

    fun encodeState(s: State): ByteArray {
        val w = WireWriter().i32(s.partyId).str(s.hostName, 24).bool(s.playing).i64(s.positionMs).i64(s.sampledAt).song(s.song)
        val up = s.upcoming.take(3)
        w.u8(up.size)
        up.forEach { w.song(it) }
        return w.toByteArray()
    }

    fun decodeState(f: Frame): State? = runCatching {
        val r = f.reader()
        val st = State(r.i32(), r.str(), r.bool(), r.i64(), r.i64(), r.song(), List(r.u8()) { r.song() })
        st.takeIf { Song.isValidId(it.song.id) }?.copy(upcoming = st.upcoming.filter { Song.isValidId(it.id) })
    }.getOrNull()

    fun encodePing(partyId: Int, t0: Long): ByteArray = WireWriter().i32(partyId).i64(t0).toByteArray()
    fun decodePing(f: Frame): Pair<Int, Long>? = runCatching { f.reader().let { it.i32() to it.i64() } }.getOrNull()

    fun encodePong(t0: Long, hostTime: Long): ByteArray = WireWriter().i64(t0).i64(hostTime).toByteArray()
    fun decodePong(f: Frame): Pair<Long, Long>? = runCatching { f.reader().let { it.i64() to it.i64() } }.getOrNull()

    fun encodeEnd(partyId: Int): ByteArray = WireWriter().i32(partyId).toByteArray()
}
