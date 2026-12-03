package com.meshcall.music

import android.app.PendingIntent
import android.content.Intent
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.meshcall.MainActivity
import com.meshcall.meshGraph

/** Media notification, lock-screen controls and headset buttons for [MusicPlayer]. */
class MusicService : MediaSessionService() {

    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_OPEN_MUSIC),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val s = MediaSession.Builder(this, meshGraph.music.player.exo)
            .setSessionActivity(open)
            .build()
        session = s
        addSession(s) // so the notification appears without waiting for a controller to connect
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = session?.player
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        // The player belongs to the app, not the service; only the session goes.
        session?.release()
        session = null
        super.onDestroy()
    }
}
