package com.meshcall.music

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import com.meshcall.core.RadioMonitor
import com.meshcall.mesh.MeshRouter
import com.meshcall.mesh.WifiLinks
import com.meshcall.wifi.WifiDirectLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The Music tab's back end: library, YouTube, mesh sync and playback. */
class Music(
    context: Context,
    myId: Int,
    myName: () -> String,
    router: MeshRouter,
    wifi: WifiDirectLink,
    wifiLinks: WifiLinks,
    radios: RadioMonitor,
    inCall: () -> Boolean,
) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("music", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _transfers = MutableStateFlow<Map<String, Transfer>>(emptyMap())
    /** Songs on their way to this phone (from YouTube or a nearby phone), by song id. */
    val transfers: StateFlow<Map<String, Transfer>> = _transfers.asStateFlow()

    val store = MusicStore(context, myId)
    val youtube = YouTube(context)
    val player = MusicPlayer(context, store)
    val sync = MusicSync(router, wifi, wifiLinks, radios, store, inCall, _transfers)

    val party = Party(router, myId, myName, player, store, sync)
    val library = LibrarySync(router, myName, store, sync, transfers)

    private val _autoDownload = MutableStateFlow(prefs.getBoolean(KEY_AUTO, true))
    /** Every song in a shared playlist comes to this phone by itself, from whichever phone has it. */
    val autoDownload: StateFlow<Boolean> = _autoDownload.asStateFlow()

    init {
        // Nobody nearby has it: try YouTube, which works whenever this phone has internet.
        sync.onNotNearby = { song, auto ->
            if (!auto || hasInternet()) {
                download(song, fallback = true, quiet = auto)
            } else {
                _transfers.update { it + (song.id to Transfer(song, "No nearby phone has it yet", waiting = true)) }
            }
        }
        scope.launch {
            // Whenever a shared playlist changes (here or merged in from another phone), and every so
            // often in case a phone with the songs came into range.
            launch { store.playlists.collect { autoFetchSoon() } }
            launch { router.nodes.map { it.size }.distinctUntilChanged().collect { autoFetchSoon() } }
            while (isActive) {
                delay(AUTO_INTERVAL_MS)
                autoFetch()
            }
        }
    }

    fun setAutoDownload(on: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO, on).apply()
        _autoDownload.value = on
        if (on) autoFetchSoon()
    }

    private var autoJob: Job? = null

    private fun autoFetchSoon() {
        autoJob?.cancel()
        autoJob = scope.launch {
            delay(2_000)
            autoFetch()
        }
    }

    private fun autoFetch() {
        if (!_autoDownload.value || library.isSyncing) return // a full sync is already fetching everything
        val busy = _transfers.value.filterValues { it.active }.keys
        val missing = store.sharedStates().filter { !it.isDeleted }
            .flatMap { it.songs }
            .distinctBy { it.id }
            .filter { !store.has(it.id) && it.id !in busy && !sync.isFetching(it.id) }
        if (missing.isNotEmpty()) sync.fetch(missing, auto = true)
    }

    private fun hasInternet(): Boolean {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    /** Straight from YouTube (search results). [quiet] = background pass, no error row if it fails. */
    fun download(song: Song, fallback: Boolean = false, quiet: Boolean = false) {
        if (store.has(song.id)) return
        val current = _transfers.value[song.id]
        if (current != null && current.active && !fallback) return
        store.rememberSong(song)
        var stage = "Downloading from YouTube…"
        _transfers.update { it + (song.id to Transfer(song, stage)) }
        scope.launch {
            try {
                youtube.download(
                    song.id, store.audioDir,
                    onStage = { st ->
                        stage = st
                        _transfers.update { it + (song.id to Transfer(song, st)) }
                    },
                    onProgress = { p -> _transfers.update { it + (song.id to Transfer(song, stage, p)) } },
                )
                if (store.thumbFor(song.id) == null) {
                    store.thumbFile(song.id)?.let { youtube.downloadThumbnail(song.id, it) }
                    store.thumbChanged()
                }
                store.fileAdded(song)
                _transfers.update { it - song.id }
            } catch (e: CancellationException) {
                _transfers.update { it - song.id }
            } catch (e: Throwable) {
                Log.w(TAG, "download ${song.id} failed", e)
                if (quiet) {
                    val why = "Not on any nearby phone; YouTube: ${e.message ?: "failed"}"
                    _transfers.update { it + (song.id to Transfer(song, why, waiting = true)) }
                } else {
                    val reason = e.message ?: e.javaClass.simpleName
                    val why = if (fallback) "Not on any nearby phone, and YouTube failed: $reason" else reason
                    _transfers.update { it + (song.id to Transfer(song, why, error = why)) }
                }
            }
        }
    }

    /** For songs in playlists: from a nearby phone if any has it, else YouTube. */
    fun get(songs: List<Song>) {
        val busy = _transfers.value.filterValues { it.active }.keys
        val missing = songs.filter { !store.has(it.id) && it.id !in busy }
        missing.forEach { s -> _transfers.update { it - s.id } } // clear old errors
        sync.fetch(missing)
    }

    fun cancel(songId: String) {
        youtube.cancel(songId)
        _transfers.update { it - songId }
    }

    fun dismiss(songId: String) = _transfers.update { m -> m.filterNot { it.key == songId && !it.value.active } }

    /** For the UI's cover images: the saved cover, else YouTube's (needs internet). */
    fun artFor(songId: String): Any = store.thumbFor(songId) ?: youtube.thumbnailUrl(songId)

    /** Main thread (touches the player). */
    fun deleteFile(songId: String) {
        player.forget(songId)
        store.deleteFile(songId)
    }

    private companion object {
        const val TAG = "Music"
        const val KEY_AUTO = "autoDownload"
        const val AUTO_INTERVAL_MS = 30_000L
    }
}
