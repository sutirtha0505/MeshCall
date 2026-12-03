package com.meshcall.music

import android.os.SystemClock
import android.util.Log
import com.meshcall.core.Frame
import com.meshcall.core.FrameType
import com.meshcall.core.Protocol
import com.meshcall.core.RadioMonitor
import com.meshcall.mesh.MeshRouter
import com.meshcall.mesh.WifiLinks
import com.meshcall.wifi.GroupResult
import com.meshcall.wifi.JoinResult
import com.meshcall.wifi.LinkState
import com.meshcall.wifi.WifiDirectLink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * A song on its way to this phone. [progress] is null while connecting. [waiting] = the background
 * pass couldn't get it yet ([note] says why) and will try again by itself.
 */
data class Transfer(
    val song: Song,
    val note: String,
    val progress: Float? = null,
    val error: String? = null,
    val waiting: Boolean = false,
) {
    /** Actually moving (or about to), as opposed to failed or waiting for a retry. */
    val active: Boolean get() = error == null && !waiting
}

/**
 * Who we're syncing music with. [musicPeers] = phones in the mesh that answer music sync,
 * [silentPeers] = phones in the mesh that never have (an older app version, most likely),
 * [synced] = playlist id -> phones holding exactly our copy.
 */
data class SyncStatus(
    val musicPeers: Set<Int> = emptySet(),
    val silentPeers: Set<Int> = emptySet(),
    val synced: Map<String, Set<Int>> = emptyMap(),
)

/**
 * Keeps shared playlists in sync across the mesh and moves audio files between phones.
 *
 * Playlists: every phone floods a digest (one hash per shared playlist) every few seconds and right
 * after a change. A phone whose hash differs pushes its copy to the sender; a phone missing a
 * playlist pulls it. Both sides merge (see [Playlist.merge]), so a few exchanges converge everyone,
 * and edits made while out of range catch up as soon as any path exists again.
 *
 * Files: too big for Bluetooth, so they go over Wi-Fi Direct TCP, only when someone taps a song.
 * The asker floods WANT, holders answer HAVE. If the holder isn't already on our Wi-Fi Direct group
 * it starts one (or shares the one it's on) and we join it, unless a call is using Wi-Fi.
 */
class MusicSync(
    private val router: MeshRouter,
    private val wifi: WifiDirectLink,
    private val wifiLinks: WifiLinks,
    private val radios: RadioMonitor,
    private val store: MusicStore,
    private val inCall: () -> Boolean,
    private val transfers: MutableStateFlow<Map<String, Transfer>>,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reqIds = AtomicInteger(Protocol.randomInt())

    // ------------------------------------------------------------ playlist sync state
    private var digestJob: Job? = null
    private val lastPush = ConcurrentHashMap<String, Long>()
    private var knownNodes = emptySet<Int>()
    private val nodeSince = ConcurrentHashMap<Int, Long>()
    private val peerDigests = ConcurrentHashMap<Int, Pair<Map<String, Long>, Long>>()
    private val _status = MutableStateFlow(SyncStatus())
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    // ------------------------------------------------------------ file transfer state
    private val queries = ConcurrentHashMap<Int, ConcurrentHashMap<String, MutableSet<Int>>>()
    private val hostReplies = ConcurrentHashMap<Int, CompletableDeferred<MusicWire.HostReply>>()
    private val holderSeen = ConcurrentHashMap<String, ConcurrentHashMap<Int, Long>>()
    private val _holders = MutableStateFlow<Map<String, Set<Int>>>(emptyMap())
    /** Who in the mesh said they have a song, from recent WANT/HAVE rounds. */
    val holders: StateFlow<Map<String, Set<Int>>> = _holders.asStateFlow()

    private val fetchQueue = Channel<Song>(Channel.UNLIMITED)
    private val queued = ConcurrentHashMap.newKeySet<String>()
    /** Queued by the background "every phone gets every shared song" pass: quiet, no error rows. */
    private val autoQueued = ConcurrentHashMap.newKeySet<String>()
    private val lastAsked = ConcurrentHashMap<String, Long>()
    /** Being transferred right now (queued ones may still be waiting their turn). */
    private val running = ConcurrentHashMap.newKeySet<String>()

    /** The Wi-Fi Direct group music brought us onto (created or joined), which we leave when idle. */
    @Volatile private var ownGroup: Pair<String, String>? = null
    @Volatile private var lastFileActivity = 0L
    private val activeFileStreams = AtomicInteger()
    @Volatile private var server: ServerSocket? = null

    /** Songs no nearby phone has (auto = background pass). The owner of this class falls back to YouTube. */
    @Volatile var onNotNearby: ((song: Song, auto: Boolean) -> Unit)? = null

    init {
        router.addHandler(::onFrame)
        store.onSharedChange = {
            scheduleDigest()
            publishStatus()
        }
        scope.launch {
            while (isActive) {
                delay(DIGEST_INTERVAL_MS)
                broadcastDigest()
                publishStatus()
            }
        }
        scope.launch {
            // Someone new in the mesh: tell them what we have right away.
            router.nodes.collect { nodes ->
                val ids = nodes.map { it.id }.toSet()
                if ((ids - knownNodes).isNotEmpty()) scheduleDigest()
                val now = SystemClock.elapsedRealtime()
                ids.forEach { nodeSince.putIfAbsent(it, now) }
                nodeSince.keys.retainAll(ids)
                peerDigests.keys.retainAll(ids)
                knownNodes = ids
                publishStatus()
            }
        }
        scope.launch {
            wifi.state.collect { st ->
                if (st is LinkState.Connected) {
                    startServer()
                } else {
                    stopServer()
                    ownGroup = null
                }
            }
        }
        scope.launch { leaveIdleGroupLoop() }
        scope.launch { for (song in fetchQueue) runFetch(song) }
    }

    // ================================================================== mesh frames

    private fun onFrame(f: Frame) {
        val from = f.origin
        when (f.type) {
            FrameType.MUSIC_DIGEST -> MusicWire.decodeDigest(f)?.let { onDigest(from, it) }
            FrameType.MUSIC_STATE -> MusicWire.decodeState(f)?.let { store.merge(it) }
            FrameType.MUSIC_PULL -> MusicWire.decodePull(f)?.forEach { id ->
                store.sharedState(id)?.let { push(from, it) }
            }
            FrameType.MUSIC_WANT -> MusicWire.decodeSongQuery(f)?.let { (reqId, ids) ->
                val have = ids.filter(store::has)
                if (have.isNotEmpty()) router.send(from, FrameType.MUSIC_HAVE, MusicWire.encodeSongQuery(reqId, have))
            }
            FrameType.MUSIC_HAVE -> MusicWire.decodeSongQuery(f)?.let { (reqId, ids) -> onHave(from, reqId, ids) }
            FrameType.MUSIC_HOST -> MusicWire.decodeHostRequest(f)?.let { reqId -> scope.launch { host(from, reqId) } }
            FrameType.MUSIC_HOST_REPLY -> MusicWire.decodeHostReply(f)?.let { hostReplies.remove(it.reqId)?.complete(it) }
            else -> Unit
        }
    }

    // ================================================================== playlists

    private fun scheduleDigest() {
        digestJob?.cancel()
        digestJob = scope.launch {
            delay(DIGEST_DEBOUNCE_MS)
            broadcastDigest()
        }
    }

    /** Sent even when we share nothing: it tells the others this phone takes part in music sync. */
    private fun broadcastDigest() {
        val shared = store.sharedStates()
        if (router.nodes.value.isEmpty()) return
        router.broadcast(FrameType.MUSIC_DIGEST, MusicWire.encodeDigest(shared.associate { it.id to it.digest() }))
    }

    private fun onDigest(from: Int, digests: Map<String, Long>) {
        val firstTime = peerDigests.put(from, digests to SystemClock.elapsedRealtime()) == null
        if (firstTime) {
            scheduleDigest() // let them know about us too
            onPeerJoined?.invoke(from)
        }
        publishStatus()
        val missing = ArrayList<String>()
        for ((id, hash) in digests) {
            if (!MusicWire.isValidPlaylistId(id)) continue
            val mine = store.sharedState(id)
            when {
                mine == null -> if (store.playlist(id) == null) missing += id
                mine.digest() != hash -> push(from, mine)
            }
        }
        if (missing.isNotEmpty()) router.send(from, FrameType.MUSIC_PULL, MusicWire.encodeIds(missing))
    }

    private fun publishStatus() {
        val now = SystemClock.elapsedRealtime()
        val reachable = router.nodes.value.map { it.id }.toSet()
        val fresh = peerDigests.filter { (id, v) -> id in reachable && now - v.second < PEER_DIGEST_TTL_MS }
        val silent = reachable.filter { it !in fresh && now - (nodeSince[it] ?: now) > SILENT_AFTER_MS }.toSet()
        val synced = store.sharedStates().associate { p ->
            val h = p.digest()
            p.id to fresh.filterValues { it.first[p.id] == h }.keys
        }
        val next = SyncStatus(fresh.keys, silent, synced)
        if (next != _status.value) _status.value = next
    }

    /** Send our copy of [p] to [to]. At most every few seconds per (phone, playlist), paced so BLE keeps up. */
    private fun push(to: Int, p: Playlist) {
        val key = "$to:${p.id}"
        val now = SystemClock.elapsedRealtime()
        val last = lastPush[key]
        if (last != null && now - last < PUSH_MIN_INTERVAL_MS) return
        lastPush[key] = now
        scope.launch {
            for (part in MusicWire.encodeState(p)) {
                router.send(to, FrameType.MUSIC_STATE, part)
                delay(PART_PACING_MS)
            }
        }
    }

    // ================================================================== who has which song

    private fun onHave(from: Int, reqId: Int, ids: List<String>) {
        val now = SystemClock.elapsedRealtime()
        for (id in ids) holderSeen.getOrPut(id) { ConcurrentHashMap() }[from] = now
        queries[reqId]?.let { q -> ids.forEach { q.getOrPut(it) { ConcurrentHashMap.newKeySet() } += from } }
        publishHolders()
    }

    /** Ask the mesh who has [songIds]. Answers keep arriving into [holders] after this returns. */
    suspend fun findHolders(songIds: Collection<String>, waitMs: Long = QUERY_WAIT_MS): Map<String, Set<Int>> {
        if (songIds.isEmpty() || router.nodes.value.isEmpty()) return emptyMap()
        val reqId = reqIds.incrementAndGet()
        val answers = ConcurrentHashMap<String, MutableSet<Int>>()
        queries[reqId] = answers
        for (batch in songIds.chunked(48)) {
            router.broadcast(FrameType.MUSIC_WANT, MusicWire.encodeSongQuery(reqId, batch))
        }
        delay(waitMs)
        queries.remove(reqId)
        return answers.mapValues { it.value.toSet() }
    }

    private fun publishHolders() {
        val now = SystemClock.elapsedRealtime()
        val reachable = router.nodes.value.map { it.id }.toSet()
        _holders.value = holderSeen.mapNotNull { (song, seen) ->
            seen.entries.removeIf { now - it.value > HOLDER_TTL_MS }
            seen.keys.filter { it in reachable }.toSet().takeIf { it.isNotEmpty() }?.let { song to it }
        }.toMap()
    }

    private fun freshHolders(songId: String): Set<Int> {
        publishHolders()
        return _holders.value[songId].orEmpty()
    }

    // ================================================================== fetching files

    /**
     * Fetch songs from nearby phones, one after another. Ones nobody has go to [onNotNearby].
     * [auto] = the background pass that brings every shared song to every phone: it stays quiet
     * (no error rows) and simply tries again on its next round.
     */
    fun fetch(songs: List<Song>, auto: Boolean = false) {
        for (song in songs) {
            if (store.has(song.id)) continue
            if (!queued.add(song.id)) {
                if (!auto) autoQueued.remove(song.id) // the user asked for it: show its progress and errors
                continue
            }
            if (auto) autoQueued += song.id else setTransfer(Transfer(song, "Waiting…"))
            fetchQueue.trySend(song)
        }
    }

    /** Right now, from [holder] (listening together: the host has the song that's playing). */
    fun fetchNow(song: Song, holder: Int) {
        if (store.has(song.id) || !running.add(song.id)) return
        queued += song.id // if it's also waiting in the queue, the queue skips it once it's here
        autoQueued.remove(song.id)
        scope.launch {
            try {
                fetchFrom(song, holder)
            } catch (e: Exception) {
                fail(song, e.message ?: "Transfer failed")
            } finally {
                running.remove(song.id)
                queued.remove(song.id)
            }
        }
    }

    fun isFetching(songId: String) = songId in queued

    private suspend fun runFetch(song: Song) {
        val auto = song.id in autoQueued
        if (!running.add(song.id)) return // already being fetched right now
        try {
            if (store.has(song.id)) {
                clearTransfer(song.id)
                return
            }
            if (!auto) setTransfer(Transfer(song, "Looking for it on nearby phones…"))
            var holders = freshHolders(song.id)
            val now = SystemClock.elapsedRealtime()
            if (holders.isEmpty() && now - (lastAsked[song.id] ?: 0L) > ASK_AGAIN_MS) {
                // Ask about everything still waiting at once.
                val ids = queued.toList()
                ids.forEach { lastAsked[it] = now }
                findHolders(ids)
                holders = freshHolders(song.id)
            }
            if (holders.isEmpty()) {
                clearTransfer(song.id)
                onNotNearby?.invoke(song, auto) ?: fail(song, "No nearby phone has this song")
                return
            }
            val holder = holders.minByOrNull { id ->
                if (wifiLinks.addressOf(id) != null) 0 else router.node(id)?.hops ?: 99
            }!!
            fetchFrom(song, holder)
        } catch (e: Exception) {
            Log.w(TAG, "fetch ${song.id} failed", e)
            fail(song, e.message ?: "Transfer failed")
        } finally {
            running.remove(song.id)
            queued.remove(song.id)
            autoQueued.remove(song.id)
        }
    }

    private suspend fun fetchFrom(song: Song, holder: Int): Boolean {
        val name = router.node(holder)?.name ?: "a nearby phone"
        val address = wifiLinks.addressOf(holder) ?: connectTo(song, holder, name) ?: return false
        return receive(song, address, name)
    }

    // ================================================================== for LibrarySync ("sync all songs")

    /** A phone answered music sync for the first time (it just joined, or this app just started). */
    @Volatile var onPeerJoined: ((Int) -> Unit)? = null

    /** We're sending [songId] to [peer] (null if we can't tell who), finished when [done]. */
    @Volatile var onServing: ((peer: Int?, songId: String, done: Boolean) -> Unit)? = null

    fun musicPeers(): Set<Int> = _status.value.musicPeers

    fun addressOf(peer: Int): InetAddress? = wifiLinks.addressOf(peer)

    /** The group owner's address if we're a client of a Wi-Fi Direct group. */
    fun groupOwnerAddress(): InetAddress? = (wifi.state.value as? LinkState.Connected)?.takeIf { !it.isGroupOwner }?.groupOwner

    fun canUseWifi(): Boolean = !inCall() && radios.state.value.wifiBoost

    /** Open a Wi-Fi Direct group for the whole mesh to join (or reuse ours). Null if we can't. */
    suspend fun startSharedGroup(): Pair<String, String>? {
        if (!canUseWifi()) return null
        val st = wifi.state.value
        ownGroup?.let { if (st is LinkState.Connected && st.isGroupOwner) return it }
        val (ssid, pass) = Protocol.newGroupCredentials()
        val created = wifi.lock.withLock { if (inCall()) null else wifi.createGroup(ssid, pass) }
        return (created as? GroupResult.Created)?.let { c ->
            (c.ssid to c.passphrase).also {
                ownGroup = it
                lastFileActivity = SystemClock.elapsedRealtime()
            }
        }
    }

    /** Join someone's shared group. Null on success, else why not. */
    suspend fun joinSharedGroup(ssid: String, passphrase: String): String? {
        if (inCall()) return "In a call"
        if (!radios.state.value.wifiBoost) return if (!radios.state.value.wifiOn) "Wi-Fi is off" else "Location is off (needed for Wi-Fi Direct here)"
        if (ownGroup == (ssid to passphrase) && wifi.state.value is LinkState.Connected) return null
        val joined = wifi.lock.withLock { if (inCall()) null else wifi.joinGroup(ssid, passphrase, Protocol.WIFI_JOIN_TIMEOUT_MS) }
        return when (joined) {
            null -> "A call started"
            is JoinResult.Failed -> joined.reason
            is JoinResult.Joined -> {
                ownGroup = ssid to passphrase
                lastFileActivity = SystemClock.elapsedRealtime()
                null
            }
        }
    }

    /** Fetch [song] from [holder] at [address] (on our Wi-Fi Direct group). True if it arrived. */
    suspend fun receiveFrom(song: Song, address: InetAddress, holderName: String): Boolean =
        withContext(Dispatchers.IO) { receive(song, address, holderName) }

    /** Fetch [song] from [holder] however it takes (opening a link if needed). True if it arrived. */
    suspend fun fetchBlocking(song: Song, holder: Int): Boolean {
        if (store.has(song.id)) return true
        if (!running.add(song.id)) return false
        return try {
            fetchFrom(song, holder)
        } catch (e: Exception) {
            fail(song, e.message ?: "Transfer failed")
            false
        } finally {
            running.remove(song.id)
        }
    }

    /** Get onto a Wi-Fi Direct group with [holder]. Null (after reporting why) if we can't. */
    private suspend fun connectTo(song: Song, holder: Int, name: String): InetAddress? {
        if (inCall()) return null.also { fail(song, "$name isn't on your call's Wi-Fi link. Try again after the call.") }
        if (!radios.state.value.wifiBoost) {
            return null.also {
                fail(song, if (!radios.state.value.wifiOn) "Turn on Wi-Fi to receive songs" else "Turn on Location to use Wi-Fi Direct on this Android version")
            }
        }
        setTransfer(Transfer(song, "Asking $name to open a Wi-Fi link…"))
        val reqId = reqIds.incrementAndGet()
        val reply = CompletableDeferred<MusicWire.HostReply>()
        hostReplies[reqId] = reply
        router.send(holder, FrameType.MUSIC_HOST, MusicWire.encodeHostRequest(reqId))
        val r = withTimeoutOrNull(HOST_REPLY_TIMEOUT_MS) { reply.await() }
        hostReplies.remove(reqId)
        when (r) {
            null -> return null.also { fail(song, "$name didn't answer") }
            is MusicWire.HostReply.No -> return null.also { fail(song, r.reason) }
            is MusicWire.HostReply.Ok -> Unit
        }

        val creds = r.ssid to r.passphrase
        val onIt = ownGroup == creds && wifi.state.value is LinkState.Connected
        if (!onIt) {
            if (activeFileStreams.get() > 0) return null.also { fail(song, "Busy sending a song to someone else, try again in a moment") }
            setTransfer(Transfer(song, "Joining $name's Wi-Fi link…"))
            val joined = wifi.lock.withLock {
                if (inCall()) null else wifi.joinGroup(r.ssid, r.passphrase, Protocol.WIFI_JOIN_TIMEOUT_MS)
            }
            when (joined) {
                null -> return null.also { fail(song, "A call started; try again after it") }
                is JoinResult.Failed -> return null.also { fail(song, "Couldn't join $name's Wi-Fi link: ${joined.reason}") }
                is JoinResult.Joined -> {
                    ownGroup = creds
                    lastFileActivity = SystemClock.elapsedRealtime()
                }
            }
        }
        // Their address on the group: learned from their Wi-Fi beacons within a second or two.
        val addr = withTimeoutOrNull(ADDRESS_WAIT_MS) {
            var a = wifiLinks.addressOf(holder)
            while (a == null) {
                delay(250)
                a = wifiLinks.addressOf(holder)
            }
            a
        } ?: (wifi.state.value as? LinkState.Connected)?.takeIf { !it.isGroupOwner }?.groupOwner
        if (addr == null) fail(song, "Couldn't find $name on the Wi-Fi link")
        return addr
    }

    /** A phone wants a file from us: put us both on a Wi-Fi Direct group. */
    private suspend fun host(from: Int, reqId: Int) {
        val reply: MusicWire.HostReply = run {
            if (inCall()) return@run MusicWire.HostReply.No(reqId, "The phone with this song is in a call. Try again after it.")
            if (!radios.state.value.wifiBoost) return@run MusicWire.HostReply.No(reqId, "Wi-Fi is off on the phone with this song")
            ownGroup?.let { g ->
                if (wifi.state.value is LinkState.Connected) return@run MusicWire.HostReply.Ok(reqId, g.first, g.second)
            }
            if (wifi.state.value is LinkState.Connected) return@run MusicWire.HostReply.No(reqId, "The phone with this song is busy on another Wi-Fi link")
            val (ssid, pass) = Protocol.newGroupCredentials()
            val created = wifi.lock.withLock { if (inCall()) null else wifi.createGroup(ssid, pass) }
            when (created) {
                null -> MusicWire.HostReply.No(reqId, "The phone with this song just started a call")
                is GroupResult.Failed -> MusicWire.HostReply.No(reqId, "The phone with this song couldn't start Wi-Fi Direct (${created.reason})")
                is GroupResult.Created -> {
                    ownGroup = created.ssid to created.passphrase
                    lastFileActivity = SystemClock.elapsedRealtime()
                    Log.i(TAG, "Hosting a Wi-Fi Direct group for file transfers")
                    MusicWire.HostReply.Ok(reqId, created.ssid, created.passphrase)
                }
            }
        }
        router.send(from, FrameType.MUSIC_HOST_REPLY, MusicWire.encodeHostReply(reply))
    }

    /** Leave a group we only joined for music once nothing has moved for a while. */
    private suspend fun leaveIdleGroupLoop() {
        while (scope.isActive) {
            delay(5_000)
            if (ownGroup == null || inCall() || activeFileStreams.get() > 0 || queued.isNotEmpty()) continue
            if (SystemClock.elapsedRealtime() - lastFileActivity < GROUP_IDLE_MS) continue
            wifi.lock.withLock {
                if (ownGroup != null && !inCall()) {
                    Log.i(TAG, "Music Wi-Fi link idle, leaving it")
                    wifi.teardown()
                    ownGroup = null
                }
            }
        }
    }

    // ================================================================== TCP file streams

    private fun startServer() {
        if (server != null) return
        scope.launch {
            // The p2p interface address shows up a moment after the group forms.
            var local: InetAddress? = null
            repeat(20) {
                local = groupAddress()
                if (local != null || wifi.state.value !is LinkState.Connected) return@repeat
                delay(250)
            }
            val bindTo = local ?: return@launch
            val ss = try {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(bindTo, Protocol.FILE_PORT))
                }
            } catch (e: IOException) {
                Log.e(TAG, "file server failed", e)
                return@launch
            }
            server = ss
            while (!ss.isClosed) {
                val s = try { ss.accept() } catch (_: IOException) { break }
                scope.launch { serve(s) }
            }
        }
    }

    private fun stopServer() {
        runCatching { server?.close() }
        server = null
    }

    /** Our address on the Wi-Fi Direct group (always 192.168.49.x on Android). */
    private fun groupAddress(): InetAddress? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.hostAddress?.startsWith("192.168.49.") == true }
    }.getOrNull()

    /** Request: | magic (4) | song id (UTF) |. Response: | length (8), -1 = don't have it | extension (UTF) | bytes |. */
    private fun serve(sock: Socket) {
        activeFileStreams.incrementAndGet()
        var servingId: String? = null
        var servingPeer: Int? = null
        try {
            sock.use { s ->
                s.soTimeout = SOCKET_TIMEOUT_MS
                val input = DataInputStream(s.getInputStream().buffered())
                val out = DataOutputStream(s.getOutputStream().buffered())
                val magic = input.readInt()
                if (magic != MAGIC && magic != MAGIC_THUMB) return
                val id = input.readUTF()
                val file = if (magic == MAGIC_THUMB) store.thumbFor(id) else store.fileFor(id)
                if (file == null) {
                    out.writeLong(-1)
                    out.flush()
                    return
                }
                out.writeLong(file.length())
                out.writeUTF(file.extension)
                if (magic == MAGIC) {
                    servingId = id
                    servingPeer = wifiLinks.peerAt(s.inetAddress)
                    onServing?.invoke(servingPeer, id, false)
                }
                file.inputStream().use { fin ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = fin.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        lastFileActivity = SystemClock.elapsedRealtime()
                    }
                }
                out.flush()
                Log.i(TAG, "Sent $id (${file.length() / 1024} KB)")
            }
        } catch (e: IOException) {
            Log.w(TAG, "serving a file failed: ${e.message}")
        } finally {
            servingId?.let { onServing?.invoke(servingPeer, it, true) }
            activeFileStreams.decrementAndGet()
            lastFileActivity = SystemClock.elapsedRealtime()
        }
    }

    private fun receive(song: Song, address: InetAddress, name: String): Boolean {
        setTransfer(Transfer(song, "From $name", 0f))
        activeFileStreams.incrementAndGet()
        var part: File? = null
        try {
            Socket().use { s ->
                s.connect(InetSocketAddress(address, Protocol.FILE_PORT), CONNECT_TIMEOUT_MS)
                s.soTimeout = SOCKET_TIMEOUT_MS
                val out = DataOutputStream(s.getOutputStream())
                out.writeInt(MAGIC)
                out.writeUTF(song.id)
                out.flush()
                val input = DataInputStream(s.getInputStream().buffered())
                val length = input.readLong()
                if (length < 0) throw IOException("$name doesn't have it any more")
                if (length > MAX_FILE_BYTES) throw IOException("File too big")
                val ext = input.readUTF().takeIf { it.length in 1..5 && it.all(Char::isLetterOrDigit) } ?: "m4a"
                val tmp = File(store.audioDir, "${song.id}.$ext.part").also { part = it }
                tmp.outputStream().use { fout ->
                    val buf = ByteArray(64 * 1024)
                    var got = 0L
                    var shown = 0f
                    while (got < length) {
                        val n = input.read(buf, 0, minOf(buf.size.toLong(), length - got).toInt())
                        if (n < 0) throw IOException("$name went out of range")
                        fout.write(buf, 0, n)
                        got += n
                        lastFileActivity = SystemClock.elapsedRealtime()
                        val p = if (length == 0L) 1f else got.toFloat() / length
                        if (p - shown >= 0.02f) {
                            shown = p
                            setTransfer(Transfer(song, "From $name", p))
                        }
                    }
                }
                if (!tmp.renameTo(File(store.audioDir, "${song.id}.$ext"))) throw IOException("Couldn't save the file")
                part = null
            }
            store.fileAdded(song)
            clearTransfer(song.id)
            Log.i(TAG, "Got ${song.id} from $name")
            if (store.thumbFor(song.id) == null) receiveThumb(song.id, address)
            return true
        } catch (e: IOException) {
            fail(song, e.message ?: "Transfer failed")
            return false
        } finally {
            part?.delete()
            activeFileStreams.decrementAndGet()
            lastFileActivity = SystemClock.elapsedRealtime()
        }
    }

    /** The cover, from the same phone, so phones without internet show it too. Best effort. */
    private fun receiveThumb(songId: String, address: InetAddress) {
        val dest = store.thumbFile(songId) ?: return
        runCatching {
            Socket().use { s ->
                s.connect(InetSocketAddress(address, Protocol.FILE_PORT), CONNECT_TIMEOUT_MS)
                s.soTimeout = SOCKET_TIMEOUT_MS
                val out = DataOutputStream(s.getOutputStream())
                out.writeInt(MAGIC_THUMB)
                out.writeUTF(songId)
                out.flush()
                val input = DataInputStream(s.getInputStream().buffered())
                val length = input.readLong()
                if (length <= 0 || length > MAX_THUMB_BYTES) return
                input.readUTF()
                val bytes = ByteArray(length.toInt())
                input.readFully(bytes)
                val tmp = File(dest.parentFile, dest.name + ".tmp")
                tmp.writeBytes(bytes)
                tmp.renameTo(dest)
                store.thumbChanged()
            }
        }.onFailure { Log.w(TAG, "thumbnail for $songId failed: ${it.message}") }
    }

    // ================================================================== transfer state

    private fun setTransfer(t: Transfer) = transfers.update { it + (t.song.id to t) }

    private fun clearTransfer(id: String) = transfers.update { it - id }

    private fun fail(song: Song, why: String) {
        if (song.id in autoQueued) setTransfer(Transfer(song, why, waiting = true)) // the background pass retries by itself
        else setTransfer(Transfer(song, why, error = why))
    }

    private companion object {
        const val TAG = "MusicSync"
        const val DIGEST_INTERVAL_MS = 10_000L
        const val PEER_DIGEST_TTL_MS = 35_000L
        /** In the mesh this long without a single music digest = not running a music-capable version. */
        const val SILENT_AFTER_MS = 30_000L
        const val DIGEST_DEBOUNCE_MS = 1_500L
        const val PUSH_MIN_INTERVAL_MS = 4_000L
        const val PART_PACING_MS = 120L
        const val QUERY_WAIT_MS = 2_500L
        const val HOLDER_TTL_MS = 90_000L
        const val HOST_REPLY_TIMEOUT_MS = 30_000L
        const val ADDRESS_WAIT_MS = 10_000L
        const val GROUP_IDLE_MS = 45_000L
        const val CONNECT_TIMEOUT_MS = 8_000
        const val SOCKET_TIMEOUT_MS = 15_000
        const val MAX_FILE_BYTES = 300L * 1024 * 1024
        const val MAGIC = 0x4D434631 // "MCF1"
        const val MAGIC_THUMB = 0x4D435431 // "MCT1"
        const val MAX_THUMB_BYTES = 2L * 1024 * 1024
        const val ASK_AGAIN_MS = 10_000L
    }
}
