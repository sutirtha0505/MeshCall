package com.meshcall.music

import android.content.Context
import android.util.Log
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
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom

/**
 * This phone's music: playlists (local and shared), and the audio files it holds. Playlists live in
 * one JSON file, audio files are `<video id>.<ext>` in [audioDir].
 */
class MusicStore(context: Context, private val myId: Int) {

    private val root = File(context.filesDir, "music").apply { mkdirs() }
    val audioDir = File(root, "audio").apply { mkdirs() }
    private val thumbDir = File(root, "thumbs").apply { mkdirs() }
    private val libraryFile = File(root, "library.json")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val clock = Clock(myId)
    private val lock = Any()

    private var playlistMap = HashMap<String, Playlist>()
    private var songMap = HashMap<String, Song>()

    private val _playlists = MutableStateFlow<List<Playlist>>(emptyList())
    /** Not deleted, by name. */
    val playlists: StateFlow<List<Playlist>> = _playlists.asStateFlow()

    private val _downloaded = MutableStateFlow<Map<String, Song>>(emptyMap())
    /** Songs whose audio file is on this phone, by id. */
    val downloaded: StateFlow<Map<String, Song>> = _downloaded.asStateFlow()

    /** A shared playlist changed (locally or by a merge): the sync layer re-announces. */
    @Volatile var onSharedChange: (() -> Unit)? = null

    private var saveJob: Job? = null

    init {
        load()
    }

    // ================================================================== playlists

    fun playlist(id: String): Playlist? = synchronized(lock) { playlistMap[id]?.takeUnless { it.isDeleted } }

    /** Shared playlists including deletions, which have to keep travelling too. */
    fun sharedStates(): List<Playlist> = synchronized(lock) { playlistMap.values.filter { it.shared } }

    fun sharedState(id: String): Playlist? = synchronized(lock) { playlistMap[id]?.takeIf { it.shared } }

    fun create(name: String, shared: Boolean): Playlist = edit { map ->
        val p = Playlist.create(newPlaylistId(), name.trim().ifEmpty { "Playlist" }, shared, clock.now())
        map[p.id] = p
        p
    }

    fun rename(id: String, name: String) = update(id) { it.rename(name.trim().ifEmpty { it.name.value }, clock.now()) }

    fun share(id: String) = update(id) { it.copy(shared = true) }

    fun delete(id: String) = update(id) { it.delete(clock.now()) }

    fun add(id: String, song: Song) {
        rememberSong(song)
        update(id) { it.add(song, clock.now()) }
    }

    fun remove(id: String, songId: String) = update(id) { it.remove(songId, clock.now()) }

    /** Merge a playlist (or part of one) from another phone. True if anything changed here. */
    fun merge(remote: Playlist): Boolean {
        clock.observe(remote.name.stamp)
        clock.observe(remote.deleted.stamp)
        remote.entries.values.forEach { clock.observe(it.stamp) }
        return edit { map ->
            val mine = map[remote.id]
            if (mine != null && !mine.shared) return@edit false // not ours to sync
            val merged = mine?.merge(remote) ?: remote
            if (merged == mine) return@edit false
            map[remote.id] = merged
            true
        }
    }

    private fun update(id: String, change: (Playlist) -> Playlist) {
        edit { map ->
            val p = map[id] ?: return@edit
            map[id] = change(p)
        }
    }

    private inline fun <T> edit(block: (HashMap<String, Playlist>) -> T): T {
        val sharedBefore: Map<String, Playlist>
        val result: T
        synchronized(lock) {
            sharedBefore = playlistMap.filterValues { it.shared }
            result = block(playlistMap)
            publish()
        }
        val sharedAfter = synchronized(lock) { playlistMap.filterValues { it.shared } }
        if (sharedAfter != sharedBefore) onSharedChange?.invoke()
        scheduleSave()
        return result
    }

    // ================================================================== files

    fun fileFor(songId: String): File? {
        if (!Song.isValidId(songId)) return null
        return audioDir.listFiles()?.firstOrNull { f ->
            f.isFile && f.name.startsWith("$songId.") && f.extension !in PARTIAL_EXTENSIONS
        }
    }

    fun has(songId: String) = songId in _downloaded.value

    /** Where a song's cover image lives on this phone (it may not exist yet). */
    fun thumbFile(songId: String): File? = if (Song.isValidId(songId)) File(thumbDir, "$songId.jpg") else null

    private val _thumbVersion = MutableStateFlow(0)
    /** Bumped when a cover image arrives, so the UI reloads it. */
    val thumbVersion: StateFlow<Int> = _thumbVersion.asStateFlow()

    fun thumbChanged() = _thumbVersion.update { it + 1 }

    fun thumbFor(songId: String): File? = thumbFile(songId)?.takeIf { it.isFile && it.length() > 0 }

    /** Called after a download or transfer has put the file in [audioDir]. */
    fun fileAdded(song: Song) {
        rememberSong(song)
        refreshDownloaded()
    }

    fun deleteFile(songId: String) {
        fileFor(songId)?.delete()
        thumbFor(songId)?.delete()
        refreshDownloaded()
    }

    /** Metadata for a song, from playlists or past downloads. */
    fun song(id: String): Song? = synchronized(lock) {
        songMap[id] ?: playlistMap.values.firstNotNullOfOrNull { it.entries[id]?.song }
    }

    /** Keep a song's title/artist around (search results, before the file exists). */
    fun rememberSong(song: Song) {
        synchronized(lock) { songMap[song.id] = song }
        scheduleSave()
    }

    private fun refreshDownloaded() {
        val files = audioDir.listFiles().orEmpty()
            .filter { it.isFile && it.extension !in PARTIAL_EXTENSIONS }
            .map { it.name.substringBefore('.') }
            .filter(Song::isValidId)
        _downloaded.value = files.associateWith { id -> song(id) ?: Song(id, id, "", 0) }
    }

    // ================================================================== persistence

    private fun publish() {
        _playlists.value = playlistMap.values.filter { !it.isDeleted }.sortedBy { it.name.value.lowercase() }
    }

    private fun scheduleSave() {
        saveJob?.cancel()
        saveJob = scope.launch {
            delay(400)
            save()
        }
    }

    private fun save() {
        val json = synchronized(lock) {
            JSONObject().apply {
                put("clock", clock.lastTime)
                put("playlists", JSONArray().apply { playlistMap.values.forEach { put(it.toJson()) } })
                put("songs", JSONArray().apply { songMap.values.forEach { put(it.toJson()) } })
            }
        }
        try {
            val tmp = File(root, "library.json.tmp")
            tmp.writeText(json.toString())
            tmp.renameTo(libraryFile)
        } catch (e: Exception) {
            Log.e(TAG, "saving library failed", e)
        }
    }

    private fun load() {
        try {
            if (libraryFile.exists()) {
                val json = JSONObject(libraryFile.readText())
                clock.restore(json.optLong("clock"))
                json.optJSONArray("playlists")?.let { arr ->
                    for (i in 0 until arr.length()) arr.getJSONObject(i).toPlaylist()?.let { playlistMap[it.id] = it }
                }
                json.optJSONArray("songs")?.let { arr ->
                    for (i in 0 until arr.length()) arr.getJSONObject(i).toSong()?.let { songMap[it.id] = it }
                }
                playlistMap.values.forEach { clock.restore(it.latestStamp()) }
            }
        } catch (e: Exception) {
            Log.e(TAG, "library unreadable, starting empty", e)
        }
        // Half-finished downloads from a previous run are useless.
        audioDir.listFiles()?.filter { it.extension in PARTIAL_EXTENSIONS }?.forEach { it.delete() }
        publish()
        refreshDownloaded()
    }

    private fun newPlaylistId(): String {
        val b = ByteArray(8).also { SecureRandom().nextBytes(it) }
        return b.joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val TAG = "MusicStore"
        val PARTIAL_EXTENSIONS = setOf("part", "ytdl", "tmp", "temp")

        fun Song.toJson() = JSONObject().put("id", id).put("title", title).put("artist", artist).put("dur", durationSec)

        fun JSONObject.toSong(): Song? =
            Song(optString("id"), optString("title"), optString("artist"), optInt("dur")).takeIf { Song.isValidId(it.id) }

        fun Playlist.toJson() = JSONObject().apply {
            put("id", id)
            put("name", name.value); put("nameT", name.stamp.time); put("nameN", name.stamp.node)
            put("del", deleted.value); put("delT", deleted.stamp.time); put("delN", deleted.stamp.node)
            put("shared", shared)
            put("entries", JSONArray().apply {
                entries.values.forEach { e ->
                    put(e.song.toJson().put("p", e.present).put("t", e.stamp.time).put("n", e.stamp.node))
                }
            })
        }

        fun JSONObject.toPlaylist(): Playlist? {
            val id = optString("id")
            if (!MusicWire.isValidPlaylistId(id)) return null
            val entries = HashMap<String, Entry>()
            optJSONArray("entries")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val song = o.toSong() ?: continue
                    entries[song.id] = Entry(song, o.optBoolean("p"), Stamp(o.optLong("t"), o.optInt("n")))
                }
            }
            return Playlist(
                id,
                Lww(optString("name"), Stamp(optLong("nameT"), optInt("nameN"))),
                Lww(optBoolean("del"), Stamp(optLong("delT"), optInt("delN"))),
                optBoolean("shared"),
                entries,
            )
        }
    }
}
