package com.meshcall.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.meshcall.MainActivity
import com.meshcall.R
import com.meshcall.call.CallState
import com.meshcall.call.Participant
import com.meshcall.call.callTitle
import com.meshcall.core.Permissions
import com.meshcall.meshGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * Keeps this phone in the mesh (BLE advertising, scanning and links) while the app is in the
 * background, so it can be called and relay other people's calls, and shows the call notifications.
 */
class MeshCallService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val graph by lazy { meshGraph }
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
        goForeground(statusNotification(CallState.Idle))

        scope.launch {
            graph.radios.state.collect { radios ->
                if (radios.bluetoothOn && Permissions.hasRequired(this@MeshCallService)) {
                    graph.bleLinks.start() // GATT server first so early connections find the service
                    graph.discovery.start()
                } else {
                    graph.discovery.stop()
                    graph.bleLinks.stop()
                }
            }
        }
        scope.launch {
            graph.identity.name.drop(1).collect { graph.discovery.restartAdvertising() }
        }
        scope.launch {
            combine(graph.calls.state, graph.identity.name) { state, _ -> state }.collect { render(it) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DECLINE -> graph.calls.reject()
            ACTION_HANGUP -> graph.calls.hangUp()
            ACTION_STOP -> {
                graph.calls.hangUp()
                stopSelf()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        graph.discovery.stop()
        graph.bleLinks.stop()
        notifications.cancel(INCOMING_ID)
        scope.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ notifications

    private fun goForeground(notification: Notification) {
        val withMic = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        try {
            ServiceCompat.startForeground(this, STATUS_ID, notification, withMic)
        } catch (e: Exception) {
            // Android 14+ refuses the microphone type when started from the background (e.g. sticky restart).
            Log.w(TAG, "Foreground with microphone type refused, falling back", e)
            ServiceCompat.startForeground(this, STATUS_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        }
    }

    private fun render(state: CallState) {
        notifications.notify(STATUS_ID, statusNotification(state))
        if (state is CallState.Incoming) {
            notifications.notify(INCOMING_ID, incomingNotification(state))
        } else {
            notifications.cancel(INCOMING_ID)
        }
    }

    private fun statusNotification(state: CallState): Notification {
        val b = NotificationCompat.Builder(this, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat_call)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp())
        when (state) {
            is CallState.Active -> b
                .setContentTitle("In call with ${state.participants.callTitle()}")
                .setContentText(
                    when {
                        state.cutOff -> "Nobody in range · reconnecting…"
                        state.muted -> "Muted"
                        else -> "${state.participants.count { it.status == Participant.Status.CONNECTED } + 1} on the call · " +
                            if (state.wifiBoost) "mesh + Wi-Fi" else "Bluetooth mesh"
                    }
                )
                .setUsesChronometer(true)
                .setWhen(System.currentTimeMillis() - (SystemClock.elapsedRealtime() - state.startedAtElapsed))
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .addAction(0, "Hang up", serviceAction(ACTION_HANGUP))
            is CallState.Outgoing -> b
                .setContentTitle("Calling ${state.participants.callTitle()}…")
                .addAction(0, "Cancel", serviceAction(ACTION_HANGUP))
            else -> b
                .setContentTitle("MeshCall is on")
                .setContentText("In the mesh as ${graph.identity.name.value} · relaying for others")
                .addAction(0, "Turn off", serviceAction(ACTION_STOP))
        }
        return b.build()
    }

    private fun incomingNotification(state: CallState.Incoming): Notification =
        NotificationCompat.Builder(this, CHANNEL_CALLS)
            .setSmallIcon(R.drawable.ic_stat_call)
            .setContentTitle(if (state.others.isEmpty()) "Incoming call" else "Incoming group call")
            .setContentText(
                when {
                    state.rejoin -> "${state.from.name} · calling you back in"
                    state.others.isNotEmpty() -> "${state.from.name} with ${state.others.joinToString()}"
                    else -> "${state.from.name} · offline via MeshCall"
                }
            )
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(openApp())
            .setFullScreenIntent(openApp(), true)
            .addAction(0, "Decline", serviceAction(ACTION_DECLINE))
            .addAction(0, "Answer", openApp(MainActivity.ACTION_ANSWER))
            .build()

    private fun openApp(action: String? = null): PendingIntent {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .setAction(action ?: Intent.ACTION_MAIN)
        return PendingIntent.getActivity(
            this, (action ?: "open").hashCode(), intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun serviceAction(action: String): PendingIntent = PendingIntent.getService(
        this, action.hashCode(),
        Intent(this, MeshCallService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun createChannels() {
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL_STATUS, "MeshCall status", NotificationManager.IMPORTANCE_LOW)
        )
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL_CALLS, "Incoming calls", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null) // CallSounds plays the ringtone itself
                enableVibration(false)
            }
        )
    }

    companion object {
        private const val TAG = "MeshCallService"
        private const val CHANNEL_STATUS = "status"
        private const val CHANNEL_CALLS = "calls"
        private const val STATUS_ID = 1
        private const val INCOMING_ID = 2
        private const val ACTION_DECLINE = "com.meshcall.DECLINE"
        private const val ACTION_HANGUP = "com.meshcall.HANGUP"
        private const val ACTION_STOP = "com.meshcall.STOP"

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, MeshCallService::class.java))
        }
    }
}
