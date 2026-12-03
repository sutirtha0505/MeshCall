package com.meshcall.music

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

/**
 * Plays downloaded songs. Main thread only. [MusicService] wraps the same player in a media session
 * for the notification, lock screen and headset buttons. Calls take audio focus, so music pauses
 * for a call and picks up again afterwards.
 */
class MusicPlayer(context: Context, private val store: MusicStore) {

    private val app = context.applicationContext

    data class NowPlaying(val song: Song, val playing: Boolean, val index: Int, val count: Int)

    private val _nowPlaying = MutableStateFlow<NowPlaying?>(null)
    val nowPlaying: StateFlow<NowPlaying?> = _nowPlaying.asStateFlow()

    val exo: ExoPlayer by lazy {
        ExoPlayer.Builder(app)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true) // headphones unplugged = pause
            .build()
            .also { it.addListener(listener) }
    }

    /** Set while listening along with someone: the user touching the controls means leaving. */
    @Volatile var onUserAction: (() -> Unit)? = null
    /** Any player change (play, pause, seek, next song). The listening-together host re-broadcasts. */
    @Volatile var onEvents: (() -> Unit)? = null

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            publish()
            onEvents?.invoke()
        }
    }

    /** Play the downloaded ones among [songs], starting at [start] (or the next downloaded one after it). */
    fun play(songs: List<Song>, start: Int = 0) {
        onUserAction?.invoke()
        val playable = songs.withIndex().mapNotNull { (i, s) -> store.fileFor(s.id)?.let { Triple(i, s, it) } }
        if (playable.isEmpty()) return
        val startAt = playable.indexOfFirst { it.first >= start }.takeIf { it >= 0 } ?: 0
        val items = playable.map { (_, song, file) -> item(song, file) }
        app.startService(Intent(app, MusicService::class.java))
        exo.setMediaItems(items, startAt, 0L)
        exo.prepare()
        exo.play()
    }

    private fun item(song: Song, file: java.io.File): MediaItem =
        MediaItem.Builder()
            .setMediaId(song.id)
            .setUri(Uri.fromFile(file))
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(song.title)
                    .setArtist(song.artist)
                    .setArtworkUri(store.thumbFor(song.id)?.let { Uri.fromFile(it) })
                    .build(),
            )
            .build()

    fun toggle() {
        onUserAction?.invoke()
        if (exo.isPlaying) exo.pause() else {
            if (exo.playbackState == Player.STATE_ENDED) exo.seekTo(0, 0L)
            exo.play()
        }
    }

    fun next() {
        onUserAction?.invoke()
        exo.seekToNextMediaItem()
    }

    fun previous() {
        onUserAction?.invoke()
        exo.seekToPrevious()
    }

    fun seekTo(ms: Long) {
        onUserAction?.invoke()
        exo.seekTo(ms)
    }

    // ------------------------------------------------------------ listening together

    val currentSongId: String? get() = exo.currentMediaItem?.mediaId
    val isPlaying: Boolean get() = exo.isPlaying
    val playWhenReady: Boolean get() = exo.playWhenReady

    fun currentSong(): Song? {
        val item = exo.currentMediaItem ?: return null
        return store.song(item.mediaId)
            ?: Song(item.mediaId, item.mediaMetadata.title?.toString() ?: item.mediaId, item.mediaMetadata.artist?.toString().orEmpty(), (durationMs / 1000).toInt())
    }

    fun upcoming(n: Int): List<Song> {
        val from = exo.currentMediaItemIndex + 1
        return (from until minOf(exo.mediaItemCount, from + n)).mapNotNull { i ->
            val item = exo.getMediaItemAt(i)
            store.song(item.mediaId) ?: Song(item.mediaId, item.mediaMetadata.title?.toString() ?: item.mediaId, item.mediaMetadata.artist?.toString().orEmpty(), 0)
        }
    }

    /** The host's song, at the host's position. */
    fun playForParty(song: Song, positionMs: Long, play: Boolean) {
        val file = store.fileFor(song.id) ?: return
        app.startService(Intent(app, MusicService::class.java))
        exo.setMediaItem(item(song, file), positionMs.coerceAtLeast(0))
        exo.prepare()
        exo.playWhenReady = play
    }

    fun pauseForParty() = exo.pause()

    fun resumeForParty() = exo.play()

    fun seekForParty(ms: Long) = exo.seekTo(ms.coerceAtLeast(0))

    /** Pitch is kept; small changes are inaudible. */
    fun setSpeed(speed: Float) {
        if (abs(exo.playbackParameters.speed - speed) > 0.005f) exo.setPlaybackSpeed(speed)
    }

    fun stop() {
        exo.stop()
        exo.clearMediaItems()
    }

    /** The file is going away: don't keep playing it. */
    fun forget(songId: String) {
        for (i in exo.mediaItemCount - 1 downTo 0) {
            if (exo.getMediaItemAt(i).mediaId == songId) exo.removeMediaItem(i)
        }
    }

    val positionMs: Long get() = exo.currentPosition
    val durationMs: Long get() = exo.duration.takeIf { it != C.TIME_UNSET } ?: 0L

    private fun publish() {
        val item = exo.currentMediaItem
        _nowPlaying.value = item?.let {
            val md = it.mediaMetadata
            NowPlaying(
                Song(it.mediaId, md.title?.toString() ?: it.mediaId, md.artist?.toString().orEmpty(), (durationMs / 1000).toInt()),
                playing = exo.isPlaying || (exo.playWhenReady && exo.playbackState == Player.STATE_BUFFERING),
                index = exo.currentMediaItemIndex,
                count = exo.mediaItemCount,
            )
        }
    }
}
