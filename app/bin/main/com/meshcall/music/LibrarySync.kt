package com.meshcall.music

import android.os.SystemClock
import android.util.Log
import com.meshcall.core.Frame
import com.meshcall.core.FrameType
import com.meshcall.core.Protocol
import com.meshcall.mesh.MeshRouter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * "Sync all songs": every phone ends up with every song any phone in the mesh has downloaded.
 *
 * When a phone joins, each side asks the other for its song list. If either is missing songs, a
 * prompt offers to sync. Tapping Sync Now on any phone floods SYNC_START: the starter opens one
 * Wi-Fi Direct group for everybody, every phone joins it, asks everyone for their song list again
 * and fetches what it lacks, one song at a time, from a phone that has it. Each phone shows what
 * it's receiving from whom and what it's sending to whom.
 */
class LibrarySync(
    private val router: MeshRouter,
    private val myName: () -> String,
    private val store: MusicStore,
    private val sync: MusicSync,
    private val transfers: StateFlow<Map<String, Transfer>>,
) {
    /** Offer to sync: [toReceive] songs would come here, [toSend] would go from here to them. */
    data class Prompt(val peers: Set<Int>, val names: List<String>, val toReceive: Int, val toSend: Int)

    data class Item(val song: Song, val from: String, val state: State, val note: String? = null) {
        enum class State { WAITING, RECEIVING, DONE, FAILED }
    }

    data class Outgoing(val song: Song, val to: String, val done: Boolean)

    data class Session(
        val id: Int,
        val startedBy: String,
        val phase: Phase,
        val status: String,
        val items: List<Item> = emptyList(),
        val sending: List<Outgoing> = emptyList(),
    ) {
        enum class Phase { PREPARING, SYNCING, DONE }

        val received: Int get() = items.count { it.state == Item.State.DONE }
        val failed: Int get() = items.count { it.state == Item.State.FAILED }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val libraries = ConcurrentHashMap<Int, Library>()
    private val pages = ConcurrentHashMap<Int, PageBuffer>()
    private val snoozed = ConcurrentHashMap<Int, Long>()
    private var sessionJob: Job? = null

    private class Library(val reqId: Int, val songs: Map<String, Song>, val at: Long)
    private class PageBuffer(val reqId: Int, val total: Int) {
        val got = ConcurrentHashMap<Int, List<Song>>()
    }

    private val _prompt = MutableStateFlow<Prompt?>(null)
    val prompt: StateFlow<Prompt?> = _prompt.asStateFlow()

    private val _session = MutableStateFlow<Session?>(null)
    val session: StateFlow<Session?> = _session.asStateFlow()

    val isSyncing: Boolean get() = _session.value?.phase.let { it == Session.Phase.PREPARING || it == Session.Phase.SYNCING }

    init {
        router.addHandler(::onFrame)
        sync.onPeerJoined = { peer -> scope.launch { checkPeer(peer) } }
        sync.onServing = { peer, songId, done -> onServing(peer, songId, done) }
    }

    // ================================================================== user actions

    fun syncNow() {
        if (isSyncing) return
        _prompt.value = null
        val id = Protocol.randomInt()
        startSession(id, startedBy = myName(), starter = true, ssid = null, passphrase = null)
    }

    /** "Not now": don't ask again about these phones for a while. */
    fun dismissPrompt() {
        val until = SystemClock.elapsedRealtime() + SNOOZE_MS
        _prompt.value?.peers?.forEach { snoozed[it] = until }
        _prompt.value = null
    }

    fun stop() {
        sessionJob?.cancel()
        _session.update { it?.copy(phase = Session.Phase.DONE, status = "Stopped") }
    }

    fun closeSession() {
        if (!isSyncing) _session.value = null
    }

    // ================================================================== mesh

    private fun onFrame(f: Frame) {
        when (f.type) {
            FrameType.MUSIC_LIB_REQ -> MusicWire.decodeLibRequest(f)?.let { reqId ->
                val from = f.origin
                scope.launch {
                    for (page in MusicWire.encodeLibrary(reqId, store.downloaded.value.values)) {
                        router.send(from, FrameType.MUSIC_LIB, page)
                        delay(80)
                    }
                }
            }
            FrameType.MUSIC_LIB -> MusicWire.decodeLibPage(f)?.let { onLibPage(f.origin, it) }
            FrameType.MUSIC_SYNC_START -> MusicWire.decodeSyncStart(f)?.let { m ->
                val cur = _session.value
                if (cur?.id == m.syncId) return@let
                if (isSyncing) {
                    // Two phones tapped Sync Now at once (both got the prompt). The lower id wins; the
                    // other drops its own session and joins, so everyone ends up on one Wi-Fi link.
                    val yieldToThem = startedHere && cur != null && cur.phase == Session.Phase.PREPARING && m.syncId < cur.id
                    if (!yieldToThem) return@let
                }
                _prompt.value = null
                startSession(m.syncId, m.startedBy, starter = false, ssid = m.ssid, passphrase = m.passphrase)
            }
            else -> Unit
        }
    }

    private fun onLibPage(from: Int, p: MusicWire.LibPage) {
        val buf = pages[from]?.takeIf { it.reqId == p.reqId && it.total == p.pages }
            ?: PageBuffer(p.reqId, p.pages).also { pages[from] = it }
        buf.got[p.page] = p.songs
        if (buf.got.size == buf.total) {
            pages.remove(from)
            val songs = buf.got.values.flatten().associateBy { it.id }
            libraries[from] = Library(p.reqId, songs, SystemClock.elapsedRealtime())
        }
    }

    /** Ask [peers] for their song lists and wait (a few seconds at most) for the answers. */
    private suspend fun fetchLibraries(peers: Set<Int>): Map<Int, Map<String, Song>> {
        if (peers.isEmpty()) return emptyMap()
        val reqId = Protocol.randomInt()
        val req = MusicWire.encodeLibRequest(reqId)
        peers.forEach { router.send(it, FrameType.MUSIC_LIB_REQ, req) }
        withTimeoutOrNull(LIBRARY_WAIT_MS) {
            while (peers.any { libraries[it]?.reqId != reqId }) delay(150)
        }
        return peers.mapNotNull { p -> libraries[p]?.takeIf { it.reqId == reqId }?.let { p to it.songs } }.toMap()
    }

    // ================================================================== the prompt

    private suspend fun checkPeer(peer: Int) {
        if (isSyncing) return
        if ((snoozed[peer] ?: 0L) > SystemClock.elapsedRealtime()) return
        delay(1_500) // let the link settle
        val theirs = fetchLibraries(setOf(peer))[peer] ?: return
        val mine = store.downloaded.value.keys
        val toReceive = theirs.keys.count { it !in mine }
        val toSend = mine.count { it !in theirs }
        if (toReceive == 0 && toSend == 0) return
        val name = router.node(peer)?.name ?: "A nearby phone"
        _prompt.update { cur ->
            if (cur == null) Prompt(setOf(peer), listOf(name), toReceive, toSend)
            else if (peer in cur.peers) cur
            else Prompt(cur.peers + peer, cur.names + name, cur.toReceive + toReceive, cur.toSend + toSend)
        }
    }

    // ================================================================== a sync session

    @Volatile private var startedHere = false

    private fun startSession(id: Int, startedBy: String, starter: Boolean, ssid: String?, passphrase: String?) {
        sessionJob?.cancel()
        startedHere = starter
        _session.value = Session(id, startedBy, Session.Phase.PREPARING, "Getting ready…")
        sessionJob = scope.launch {
            try {
                runSession(id, startedBy, starter, ssid, passphrase)
            } catch (e: Exception) {
                Log.w(TAG, "sync session failed", e)
                status(Session.Phase.DONE, "Sync stopped: ${e.message ?: "error"}")
            }
        }
    }

    private suspend fun runSession(id: Int, startedBy: String, starter: Boolean, ssid0: String?, pass0: String?) {
        var ssid = ssid0
        var pass = pass0
        var shared = false

        // 1. One Wi-Fi Direct group for everybody, so any phone can reach any other directly.
        if (starter) {
            status(Session.Phase.PREPARING, "Opening a Wi-Fi link for everyone…")
            sync.startSharedGroup()?.let { (s, p) ->
                ssid = s
                pass = p
                shared = true
            }
            router.broadcast(FrameType.MUSIC_SYNC_START, MusicWire.encodeSyncStart(MusicWire.SyncStart(id, startedBy, ssid, pass)))
        } else if (ssid != null && pass != null) {
            status(Session.Phase.PREPARING, "Joining $startedBy's Wi-Fi link…")
            val why = sync.joinSharedGroup(ssid!!, pass!!)
            shared = why == null
            if (why != null) Log.i(TAG, "couldn't join the shared group: $why")
        }

        // 2. Who has what.
        status(Session.Phase.PREPARING, "Asking every phone which songs it has…")
        if (shared) delay(2_000) // Wi-Fi beacons introduce the phones to each other
        val peers = sync.musicPeers()
        val libs = fetchLibraries(peers)
        val mine = store.downloaded.value.keys
        val holders = LinkedHashMap<String, MutableList<Int>>()
        val songs = HashMap<String, Song>()
        for ((peer, lib) in libs) {
            for ((songId, song) in lib) {
                if (songId in mine) continue
                holders.getOrPut(songId) { ArrayList() } += peer
                songs.putIfAbsent(songId, song)
            }
        }
        if (holders.isEmpty()) {
            snoozeAll(peers)
            status(
                Session.Phase.DONE,
                if (libs.isEmpty()) "No phone answered. Make sure the others have the latest MeshCall"
                else "You already have every song. Others are fetching what they need from you",
            )
            return
        }

        // Group by phone so we stay on one connection as long as possible.
        val order = holders.entries.sortedBy { it.value.first() }.map { it.key }
        fun name(peer: Int) = router.node(peer)?.name ?: "a nearby phone"
        _session.update { s ->
            s?.copy(
                phase = Session.Phase.SYNCING,
                status = "Getting ${order.size} song${if (order.size == 1) "" else "s"}",
                items = order.map { Item(songs.getValue(it), name(holders.getValue(it).first()), Item.State.WAITING) },
            )
        }

        // 3. One song at a time, from whichever phone that has it we can reach.
        for (songId in order) {
            val song = songs.getValue(songId)
            if (store.has(songId)) {
                setItem(songId) { it.copy(state = Item.State.DONE) }
                continue
            }
            var ok = false
            var lastWhy = "No phone with it could be reached"
            val candidates = holders.getValue(songId).sortedBy { peer ->
                when {
                    sync.addressOf(peer) != null && sync.addressOf(peer) == sync.groupOwnerAddress() -> 0
                    sync.addressOf(peer) != null -> 1
                    else -> 2
                }
            }
            for (peer in candidates) {
                if (peer !in router.nodes.value.map { it.id }) continue
                val from = name(peer)
                setItem(songId) { it.copy(from = from, state = Item.State.RECEIVING, note = null) }
                ok = if (shared) {
                    val addr = withTimeoutOrNull(ADDRESS_WAIT_MS) {
                        var a = sync.addressOf(peer)
                        while (a == null) {
                            delay(250)
                            a = sync.addressOf(peer)
                        }
                        a
                    }
                    if (addr == null) {
                        lastWhy = "$from isn't on the shared Wi-Fi link"
                        false
                    } else {
                        sync.receiveFrom(song, addr, from)
                    }
                } else {
                    sync.fetchBlocking(song, peer)
                }
                if (ok) break
                transfers.value[songId]?.let { t -> (t.error ?: t.note).let { lastWhy = it } }
            }
            setItem(songId) {
                if (ok) it.copy(state = Item.State.DONE, note = null) else it.copy(state = Item.State.FAILED, note = lastWhy)
            }
            _session.update { s -> s?.copy(status = "Got ${s.received} of ${s.items.size}") }
        }

        snoozeAll(peers)
        val s = _session.value ?: return
        status(
            Session.Phase.DONE,
            when {
                s.failed == 0 -> "Done: got ${s.received} song${if (s.received == 1) "" else "s"}"
                s.received == 0 -> "Couldn't get any of the ${s.failed} songs"
                else -> "Got ${s.received}, ${s.failed} couldn't be synced"
            },
        )
        // Others may still be fetching from us; MusicSync leaves the shared group once it's been idle a while.
    }

    private fun snoozeAll(peers: Set<Int>) {
        val until = SystemClock.elapsedRealtime() + SNOOZE_MS
        peers.forEach { snoozed[it] = until }
    }

    private fun status(phase: Session.Phase, text: String) {
        _session.update { it?.copy(phase = phase, status = text) }
    }

    private fun setItem(songId: String, change: (Item) -> Item) {
        _session.update { s -> s?.copy(items = s.items.map { if (it.song.id == songId) change(it) else it }) }
    }

    private fun onServing(peer: Int?, songId: String, done: Boolean) {
        if (_session.value == null) return
        val song = store.song(songId) ?: Song(songId, songId, "", 0)
        val to = peer?.let { router.node(it)?.name } ?: "a nearby phone"
        _session.update { s ->
            if (s == null) return@update null
            val rest = s.sending.filterNot { it.song.id == songId && it.to == to }
            s.copy(sending = (listOf(Outgoing(song, to, done)) + rest).take(MAX_SENDING_SHOWN))
        }
    }

    private companion object {
        const val TAG = "LibrarySync"
        const val LIBRARY_WAIT_MS = 6_000L
        const val ADDRESS_WAIT_MS = 8_000L
        /** After "Not now" or a finished sync, don't ask about the same phones for this long. */
        const val SNOOZE_MS = 30 * 60_000L
        const val MAX_SENDING_SHOWN = 30
    }
}
