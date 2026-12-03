package com.meshcall.music

import android.content.Context
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * YouTube through yt-dlp (bundled with its own Python by youtubedl-android). Needs internet; the
 * mesh doesn't. yt-dlp's built-in "ytsearch" means no API key.
 *
 * The yt-dlp shipped inside the library ages quickly: YouTube changes how streams are served and
 * old versions get "HTTP 403" on downloads while search still works. So before the first download
 * of the day it updates itself, and a failed download updates and retries once.
 */
class YouTube(context: Context) {

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("youtube", Context.MODE_PRIVATE)
    private val initLock = Mutex()
    private val updateLock = Mutex()
    @Volatile private var initialized = false

    sealed interface Status {
        data object NotStarted : Status
        data object Preparing : Status
        data object Updating : Status
        data class Ready(val version: String) : Status
        data class Failed(val reason: String) : Status
    }

    private val _status = MutableStateFlow<Status>(Status.NotStarted)
    val status: StateFlow<Status> = _status.asStateFlow()

    /** Unpacks Python + yt-dlp on first use (a few seconds, once per install). */
    suspend fun prepare(): Boolean = withContext(Dispatchers.IO) {
        initLock.withLock {
            if (initialized) return@withLock true
            _status.value = Status.Preparing
            try {
                YoutubeDL.getInstance().init(app)
                initialized = true
                _status.value = Status.Ready(versionText())
                true
            } catch (t: Throwable) {
                Log.e(TAG, "yt-dlp init failed", t)
                _status.value = Status.Failed(t.message ?: t.javaClass.simpleName)
                false
            }
        }
    }

    data class Result(val song: Song, val thumbnail: String?)

    suspend fun search(query: String, count: Int = 20): List<Result> = withContext(Dispatchers.IO) {
        if (!prepare()) throw IllegalStateException("The downloader couldn't start")
        val req = YoutubeDLRequest("ytsearch$count:$query").apply {
            addOption("--flat-playlist")
            addOption("--dump-single-json")
            addOption("--no-warnings")
        }
        val out = YoutubeDL.getInstance().execute(req).out
        val entries = JSONObject(out).optJSONArray("entries") ?: return@withContext emptyList()
        (0 until entries.length()).mapNotNull { i ->
            val e = entries.optJSONObject(i) ?: return@mapNotNull null
            val id = e.optString("id")
            if (!Song.isValidId(id)) return@mapNotNull null
            // Search results include channels and playlists too; tracks have a duration.
            if (e.optString("ie_key", "Youtube") != "Youtube" && !e.has("duration")) return@mapNotNull null
            val artist = e.optString("channel").ifEmpty { e.optString("uploader") }
            Result(
                Song(id, e.optString("title").ifEmpty { id }, artist, e.optDouble("duration", 0.0).toInt()),
                thumbnailUrl(id),
            )
        }
    }

    /**
     * Best audio-only stream, saved as `<id>.<ext>` in [dir] without re-encoding (m4a or webm/opus,
     * both of which the player handles). [onStage] reports what's happening, [onProgress] 0..1.
     */
    suspend fun download(songId: String, dir: File, onStage: (String) -> Unit, onProgress: (Float) -> Unit): File =
        withContext(Dispatchers.IO) {
            require(Song.isValidId(songId))
            if (!prepare()) throw IllegalStateException("The downloader couldn't start")
            if (updateDue()) {
                onStage("Updating the downloader…")
                runCatching { update() }.onFailure { Log.w(TAG, "auto-update failed", it) }
            }

            // Ways to ask YouTube, best first. The one that worked last time goes to the front.
            val last = prefs.getInt(KEY_LAST_CLIENT, 0).coerceIn(CLIENTS.indices)
            val order = listOf(last) + CLIENTS.indices.filter { it != last }
            var lastError: Exception? = null
            var botCheck = false
            var updated = false
            for ((n, i) in order.withIndex()) {
                onStage(if (n == 0) "Downloading from YouTube…" else "YouTube refused. Trying another way (${n + 1}/${order.size})…")
                onProgress(0f)
                try {
                    val file = runDownload(songId, dir, CLIENTS[i], remoteScripts = updated, onProgress)
                    prefs.edit().putInt(KEY_LAST_CLIENT, i).apply()
                    _needsSignIn.value = false
                    return@withContext file
                } catch (e: Exception) {
                    if (e is YoutubeDL.CanceledException) throw e
                    lastError = e
                    val bot = isBotCheck(e)
                    botCheck = botCheck || bot
                    Log.w(TAG, "download via ${CLIENTS[i] ?: "default"} failed: ${errorLine(e)}")
                    if (!bot && !updated) {
                        // Not a bot check: most likely yt-dlp is behind YouTube. Update once, then carry on.
                        onStage("Updating the downloader and trying again…")
                        runCatching { update(force = true) }
                        updated = true
                    }
                }
            }
            if (botCheck) {
                _needsSignIn.value = !signedIn
                throw IllegalStateException(
                    if (signedIn) "YouTube still wants a bot check, even signed in. Try again later or on another network"
                    else "YouTube wants to confirm you're not a bot. Sign in to YouTube once (⋮ menu) and retry",
                )
            }
            throw IllegalStateException(errorText(lastError!!), lastError)
        }

    private fun runDownload(songId: String, dir: File, client: String?, remoteScripts: Boolean, onProgress: (Float) -> Unit): File {
        dir.listFiles()?.filter { it.name.startsWith("$songId.") }?.forEach { it.delete() } // leftovers of a failed try
        val req = YoutubeDLRequest("https://www.youtube.com/watch?v=$songId").apply {
            addOption("-f", "bestaudio[ext=m4a]/bestaudio/best")
            addOption("-o", File(dir, "%(id)s.%(ext)s").absolutePath)
            addOption("--no-playlist")
            addOption("--no-mtime")
            addOption("--no-warnings")
            if (client != null) addOption("--extractor-args", "youtube:player_client=$client")
            if (signedIn) addOption("--cookies", cookiesFile.absolutePath)
            // Fetch YouTube's current challenge-solver scripts instead of relying on the bundled ones.
            if (remoteScripts) addOption("--remote-components", "ejs:github")
        }
        YoutubeDL.getInstance().execute(req, processId(songId)) { progress, _, _ ->
            if (progress >= 0) onProgress((progress / 100f).coerceIn(0f, 1f))
        }
        return dir.listFiles()?.firstOrNull { it.name.startsWith("$songId.") && it.extension != "part" && it.extension != "ytdl" }
            ?: throw IllegalStateException("yt-dlp finished but no file appeared")
    }

    // ------------------------------------------------------------ YouTube sign-in (cookies)

    /** Netscape cookies.txt written by [YouTubeLoginActivity]; passed to yt-dlp when present. */
    val cookiesFile = File(app.filesDir, "music/youtube-cookies.txt")

    val signedIn: Boolean get() = cookiesFile.isFile && cookiesFile.length() > 0

    private val _needsSignIn = MutableStateFlow(false)
    /** The last download hit YouTube's bot check and signing in would help. */
    val needsSignIn: StateFlow<Boolean> = _needsSignIn.asStateFlow()

    private val _signedInState = MutableStateFlow(signedIn)
    val signedInState: StateFlow<Boolean> = _signedInState.asStateFlow()

    fun signInChanged() {
        _signedInState.value = signedIn
        if (signedIn) _needsSignIn.value = false
    }

    fun signOut() {
        cookiesFile.delete()
        android.webkit.CookieManager.getInstance().removeAllCookies(null)
        signInChanged()
    }

    private fun isBotCheck(e: Throwable): Boolean {
        val m = e.message.orEmpty()
        return m.contains("Sign in to confirm", true) || m.contains("not a bot", true) || m.contains("--cookies", true)
    }

    /** The cover image. Video ids map straight to YouTube's thumbnail URLs, so no extra lookup is needed. */
    fun thumbnailUrl(songId: String) = "https://i.ytimg.com/vi/$songId/mqdefault.jpg"

    /** Save the cover next to the songs so phones without internet see it too. Best effort. */
    fun downloadThumbnail(songId: String, to: File) {
        runCatching {
            val conn = URL(thumbnailUrl(songId)).openConnection() as HttpURLConnection
            conn.connectTimeout = 8_000
            conn.readTimeout = 8_000
            try {
                if (conn.responseCode != 200) return
                val tmp = File(to.parentFile, to.name + ".tmp")
                conn.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
                tmp.renameTo(to)
            } finally {
                conn.disconnect()
            }
        }.onFailure { Log.w(TAG, "thumbnail for $songId failed: ${it.message}") }
    }

    fun cancel(songId: String) {
        runCatching { YoutubeDL.getInstance().destroyProcessById(processId(songId)) }
    }

    private fun updateDue(): Boolean =
        System.currentTimeMillis() - prefs.getLong(KEY_LAST_UPDATE, 0L) > UPDATE_EVERY_MS

    /** YouTube changes often and old yt-dlp versions stop working; this fetches the latest without an app update. */
    suspend fun update(force: Boolean = true): String = withContext(Dispatchers.IO) {
        if (!prepare()) throw IllegalStateException("The downloader couldn't start")
        updateLock.withLock {
            if (!force && !updateDue()) return@withLock "Up to date (${versionText()})"
            _status.value = Status.Updating
            try {
                val status = YoutubeDL.getInstance().updateYoutubeDL(app, YoutubeDL.UpdateChannel.STABLE)
                prefs.edit().putLong(KEY_LAST_UPDATE, System.currentTimeMillis()).apply()
                val version = versionText()
                Log.i(TAG, "yt-dlp: $status, now $version")
                if (status == YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE) "Already up to date ($version)" else "Updated to $version"
            } finally {
                _status.value = Status.Ready(versionText())
            }
        }
    }

    private fun versionText(): String =
        runCatching { YoutubeDL.getInstance().versionName(app) ?: YoutubeDL.getInstance().version(app) }.getOrNull() ?: "bundled"

    private fun processId(songId: String) = "dl-$songId"

    private fun errorLine(e: Throwable): String {
        val msg = e.message.orEmpty()
        return msg.lineSequence().lastOrNull { it.contains("ERROR") }?.substringAfter("ERROR:")?.trim()
            ?: msg.lineSequence().lastOrNull { it.isNotBlank() }?.trim()
            ?: e.javaClass.simpleName
    }

    /** yt-dlp's own last ERROR line, which says what actually went wrong. */
    private fun errorText(e: Throwable): String {
        val line = errorLine(e)
        return when {
            line.contains("HTTP Error 403", true) -> "YouTube blocked the download (HTTP 403) even after updating yt-dlp"
            line.contains("Failed to resolve", true) || line.contains("Temporary failure in name resolution", true) ||
                line.contains("Network is unreachable", true) -> "No internet connection"
            line.contains("Video unavailable", true) || line.contains("Private video", true) -> "This video isn't available. Try another result"
            else -> line.take(160)
        }
    }

    private companion object {
        const val TAG = "YouTube"
        const val KEY_LAST_UPDATE = "lastUpdate"
        const val UPDATE_EVERY_MS = 24 * 3600_000L
        const val KEY_LAST_CLIENT = "lastClient"

        /**
         * yt-dlp's YouTube clients to try, in order (null = yt-dlp's own default choice). When YouTube
         * puts a bot check on one (common on mobile-data IPs), another often still works.
         */
        val CLIENTS: List<String?> = listOf(
            null,
            "tv,web_safari",
            "android_vr,tv_simply",
            "mweb,web_embedded",
        )
    }
}
