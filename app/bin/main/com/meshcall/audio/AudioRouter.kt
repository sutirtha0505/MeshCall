package com.meshcall.audio

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telecom.CallAudioState
import android.telecom.Connection
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executor

/** Where call audio goes (and where the mic comes from, for headsets). */
data class AudioRoute(val key: String, val type: Type, val name: String) {
    enum class Type { EARPIECE, SPEAKER, WIRED, USB, BLUETOOTH, HEARING_AID }

    val isHeadset get() = type == Type.WIRED || type == Type.USB || type == Type.BLUETOOTH || type == Type.HEARING_AID
}

/**
 * Call audio routing, the way the phone's own dialer does it: earpiece, speaker, wired/USB
 * headsets and every Bluetooth device that can carry calls (classic HFP headsets and car kits,
 * LE Audio earbuds, hearing aids).
 *
 * Android 12+: picks from [AudioManager.getAvailableCommunicationDevices] with setCommunicationDevice,
 * which moves both speaker and mic. Android 10-11: speakerphone + Bluetooth SCO (the system's
 * active headset; it can't choose between two connected headsets).
 *
 * Like a normal call: a headset that's connected when the call starts gets the audio, one that
 * connects mid-call takes it over, and when it disconnects audio falls back to the earpiece.
 * Owns the call's audio mode and audio focus too, so music pauses and Bluetooth devices see a call.
 *
 * When the call is also a Telecom call ([attachTelecom]), Telecom owns mode, focus and routing
 * (and does the auto-switching); this class then only lists Telecom's routes and forwards picks.
 */
@SuppressLint("MissingPermission") // BLUETOOTH_CONNECT is a required permission (device names)
class AudioRouter(private val context: Context) {
    private val am = context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { main.post(it) }

    private val _routes = MutableStateFlow<List<AudioRoute>>(emptyList())
    /** Everything the call could use right now. Empty when no call is on. */
    val routes: StateFlow<List<AudioRoute>> = _routes.asStateFlow()

    private val _current = MutableStateFlow<AudioRoute?>(null)
    val current: StateFlow<AudioRoute?> = _current.asStateFlow()

    private var active = false
    private var startedAt = 0L
    private var previousMode = AudioManager.MODE_NORMAL
    private var focus: AudioFocusRequest? = null
    private val devices = HashMap<String, AudioDeviceInfo>() // route key -> device (Android 12+)

    // Telecom mode
    private var telecomConn: Connection? = null
    private var telecomState: CallAudioState? = null
    private var manualFallback: Runnable? = null

    // Android 10-11
    private var legacySelected: AudioRoute? = null
    private var scoRequestedAt = 0L
    private var scoConnected = false

    /**
     * Call is starting (outgoing ringback included). Any thread.
     * [expectTelecom]: Telecom is creating a connection for this call; route ourselves only if it
     * doesn't show up soon.
     */
    fun start(expectTelecom: Boolean = false) {
        main.post {
            if (telecomConn != null) return@post // Telecom routes this call
            if (expectTelecom) {
                manualFallback?.let(main::removeCallbacks)
                manualFallback = Runnable { manualFallback = null; doStart() }.also { main.postDelayed(it, TELECOM_WAIT_MS) }
            } else {
                doStart()
            }
        }
    }

    /** Call is over: give the audio back. Any thread. */
    fun stop() {
        main.post {
            manualFallback?.let(main::removeCallbacks)
            manualFallback = null
            doStop()
            telecomConn = null
            telecomState = null
            _routes.value = emptyList()
            _current.value = null
        }
    }

    /** The user picked [key] from [routes]. Any thread. */
    fun select(key: String) {
        main.post {
            if (telecomConn != null) return@post selectTelecom(key)
            val route = _routes.value.firstOrNull { it.key == key } ?: return@post
            apply(route)
        }
    }

    /** Unmute the mic at system level (Telecom's mute, e.g. from a car, is a system mic mute). */
    fun forceMicOn() {
        main.post { if (am.isMicrophoneMute) am.isMicrophoneMute = false }
    }

    // ================================================================== Telecom mode (main thread callbacks)

    /** The call is now a Telecom call: Telecom takes over mode, focus and routing. Any thread. */
    fun attachTelecom(conn: Connection) {
        main.post {
            manualFallback?.let(main::removeCallbacks)
            manualFallback = null
            if (active) doStop() // hand over cleanly if we'd already started routing
            telecomConn = conn
        }
    }

    /** Telecom couldn't take the call: route it ourselves if the call is waiting on that. Any thread. */
    fun telecomUnavailable() {
        main.post {
            val pending = manualFallback ?: return@post
            main.removeCallbacks(pending)
            manualFallback = null
            doStart()
        }
    }

    fun onTelecomAudioState(conn: Connection, state: CallAudioState) {
        main.post {
            if (conn !== telecomConn) return@post
            telecomState = state
            val list = mutableListOf<AudioRoute>()
            val mask = state.supportedRouteMask
            if (mask and CallAudioState.ROUTE_EARPIECE != 0) list += AudioRoute(T_EARPIECE, AudioRoute.Type.EARPIECE, "Phone")
            if (mask and CallAudioState.ROUTE_SPEAKER != 0) list += AudioRoute(T_SPEAKER, AudioRoute.Type.SPEAKER, "Speaker")
            if (mask and CallAudioState.ROUTE_WIRED_HEADSET != 0) list += AudioRoute(T_WIRED, AudioRoute.Type.WIRED, "Wired headset")
            if (mask and CallAudioState.ROUTE_BLUETOOTH != 0) {
                val devices = state.supportedBluetoothDevices
                if (devices.isEmpty()) list += AudioRoute(T_BLUETOOTH, AudioRoute.Type.BLUETOOTH, "Bluetooth")
                devices.forEach { list += it.toTelecomRoute() }
            }
            _routes.value = list.sortedBy { it.type.ordinal }
            _current.value = when (state.route) {
                CallAudioState.ROUTE_SPEAKER -> list.firstOrNull { it.key == T_SPEAKER }
                CallAudioState.ROUTE_WIRED_HEADSET -> list.firstOrNull { it.key == T_WIRED }
                CallAudioState.ROUTE_BLUETOOTH ->
                    state.activeBluetoothDevice?.let { d -> list.firstOrNull { it.key == T_BLUETOOTH + d.address } }
                        ?: list.firstOrNull { it.type == AudioRoute.Type.BLUETOOTH }
                else -> list.firstOrNull { it.key == T_EARPIECE }
            }
        }
    }

    @Suppress("DEPRECATION") // setAudioRoute/requestBluetoothAudio: deprecated in 34 for call endpoints, still work
    private fun selectTelecom(key: String) {
        val conn = telecomConn ?: return
        Log.i(TAG, "Call audio (Telecom) -> $key")
        when {
            key == T_EARPIECE -> conn.setAudioRoute(CallAudioState.ROUTE_EARPIECE)
            key == T_SPEAKER -> conn.setAudioRoute(CallAudioState.ROUTE_SPEAKER)
            key == T_WIRED -> conn.setAudioRoute(CallAudioState.ROUTE_WIRED_HEADSET)
            key == T_BLUETOOTH -> conn.setAudioRoute(CallAudioState.ROUTE_BLUETOOTH)
            key.startsWith(T_BLUETOOTH) -> {
                val address = key.removePrefix(T_BLUETOOTH)
                val device = telecomState?.supportedBluetoothDevices?.firstOrNull { it.address == address }
                if (device != null) conn.requestBluetoothAudio(device) else conn.setAudioRoute(CallAudioState.ROUTE_BLUETOOTH)
            }
        }
    }

    private fun BluetoothDevice.toTelecomRoute(): AudioRoute {
        val label = runCatching { name }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Bluetooth"
        return AudioRoute(T_BLUETOOTH + address, AudioRoute.Type.BLUETOOTH, label)
    }

    // ================================================================== lifecycle (main thread)

    private fun doStart() {
        if (active) return
        active = true
        startedAt = SystemClock.elapsedRealtime()
        requestFocus()
        previousMode = am.mode
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        am.registerAudioDeviceCallback(deviceCallback, main)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            am.addOnCommunicationDeviceChangedListener(mainExecutor, commListener)
        } else {
            ContextCompat.registerReceiver(
                context, scoReceiver,
                IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED),
                ContextCompat.RECEIVER_EXPORTED, // system broadcast
            )
        }
        refresh()
        bestRoute()?.let(::apply) // a connected headset gets the call, else the earpiece
    }

    private fun doStop() {
        if (!active) return
        active = false
        runCatching { am.unregisterAudioDeviceCallback(deviceCallback) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { am.removeOnCommunicationDeviceChangedListener(commListener) }
            runCatching { am.clearCommunicationDevice() }
        } else {
            runCatching { context.unregisterReceiver(scoReceiver) }
            stopSco()
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = false
        }
        am.mode = previousMode
        abandonFocus()
        devices.clear()
        legacySelected = null
    }

    // ================================================================== picking a route

    private fun apply(route: AudioRoute) {
        if (!active) return
        Log.i(TAG, "Call audio -> ${route.name} (${route.type})")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val device = devices[route.key] ?: return
            if (am.setCommunicationDevice(device)) {
                _current.value = route
            } else {
                Log.w(TAG, "setCommunicationDevice refused ${route.name}")
            }
            return
        }
        @Suppress("DEPRECATION")
        when (route.type) {
            AudioRoute.Type.BLUETOOTH -> {
                am.isSpeakerphoneOn = false
                scoRequestedAt = SystemClock.elapsedRealtime()
                am.startBluetoothSco()
                am.isBluetoothScoOn = true
            }
            AudioRoute.Type.SPEAKER -> {
                stopSco()
                am.isSpeakerphoneOn = true
            }
            else -> { // earpiece or wired: Android picks the wired headset over the earpiece by itself
                stopSco()
                am.isSpeakerphoneOn = false
            }
        }
        legacySelected = route
        _current.value = route
    }

    /** Bluetooth/hearing aid first, then wired/USB, then the earpiece. Speaker only when asked for. */
    private fun bestRoute(): AudioRoute? {
        val list = _routes.value
        return list.lastOrNull { it.type == AudioRoute.Type.BLUETOOTH || it.type == AudioRoute.Type.HEARING_AID }
            ?: list.firstOrNull { it.type == AudioRoute.Type.WIRED || it.type == AudioRoute.Type.USB }
            ?: list.firstOrNull { it.type == AudioRoute.Type.EARPIECE }
            ?: list.firstOrNull()
    }

    private fun onDevicesChanged(addedKeys: Set<String>) {
        if (!active) return
        val before = _routes.value.map { it.key }.toSet()
        refresh()
        val cur = _current.value
        // A headset that just connected takes over the call, like with a normal phone call.
        val arrived = _routes.value.lastOrNull { it.isHeadset && (it.key in addedKeys || it.key !in before) }
        when {
            arrived != null && SystemClock.elapsedRealtime() - startedAt > SETTLE_MS -> apply(arrived)
            cur == null || _routes.value.none { it.key == cur.key } -> bestRoute()?.let(::apply) // ours went away
        }
    }

    // ================================================================== listing devices

    private fun refresh() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) refreshModern() else refreshLegacy()
    }

    @SuppressLint("NewApi")
    private fun refreshModern() {
        devices.clear()
        val list = mutableListOf<AudioRoute>()
        for (d in am.availableCommunicationDevices) {
            val r = d.toRoute() ?: continue
            // LE Audio earbuds can show up once per earbud / role: one entry per product is enough.
            if (r.type == AudioRoute.Type.BLUETOOTH && list.any { it.type == r.type && it.name == r.name }) continue
            devices[r.key] = d
            list += r
        }
        _routes.value = list.sortedBy { it.type.ordinal }
        val cur = am.communicationDevice?.toRoute()
        _current.value = cur?.let { c -> list.firstOrNull { it.key == c.key } ?: list.firstOrNull { it.type == c.type && it.name == c.name } }
    }

    private fun refreshLegacy() {
        val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val list = mutableListOf<AudioRoute>()
        val wired = outs.firstNotNullOfOrNull { d -> d.toRoute()?.takeIf { it.type == AudioRoute.Type.WIRED || it.type == AudioRoute.Type.USB } }
        when {
            wired != null -> list += wired.copy(key = LEGACY_WIRED) // replaces the earpiece while plugged in
            outs.any { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE } -> list += AudioRoute(LEGACY_EARPIECE, AudioRoute.Type.EARPIECE, "Phone")
        }
        list += AudioRoute(LEGACY_SPEAKER, AudioRoute.Type.SPEAKER, "Speaker")
        outs.filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            .mapNotNull { it.toRoute() }
            .distinctBy { it.name }
            .forEach { list += it }
        _routes.value = list.sortedBy { it.type.ordinal }
        val sel = legacySelected
        _current.value = sel?.let { s -> list.firstOrNull { it.key == s.key } ?: list.firstOrNull { it.type == s.type } }
    }

    private fun AudioDeviceInfo.toRoute(): AudioRoute? {
        val t = when (type) {
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> AudioRoute.Type.EARPIECE
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> AudioRoute.Type.SPEAKER
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> AudioRoute.Type.WIRED
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> AudioRoute.Type.USB
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> AudioRoute.Type.BLUETOOTH
            AudioDeviceInfo.TYPE_HEARING_AID -> AudioRoute.Type.HEARING_AID
            else -> return null
        }
        val product = productName?.toString()?.trim().orEmpty()
        val name = when (t) {
            AudioRoute.Type.EARPIECE -> "Phone"
            AudioRoute.Type.SPEAKER -> "Speaker"
            AudioRoute.Type.WIRED -> if (type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES) "Wired headphones" else "Wired headset"
            AudioRoute.Type.USB -> product.ifEmpty { "USB headset" }
            AudioRoute.Type.BLUETOOTH -> product.ifEmpty { "Bluetooth" }
            AudioRoute.Type.HEARING_AID -> product.ifEmpty { "Hearing aid" }
        }
        return AudioRoute("${type}:${id}", t, name)
    }

    // ================================================================== callbacks (main thread)

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
            val keys = added.map { "${it.type}:${it.id}" }.toSet()
            // The Bluetooth call profile can lag the device by a moment before it's usable for calls.
            main.postDelayed({ onDevicesChanged(keys) }, PROFILE_DELAY_MS)
        }

        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            onDevicesChanged(emptySet())
        }
    }

    @SuppressLint("NewApi")
    private val commListener = AudioManager.OnCommunicationDeviceChangedListener { device ->
        if (!active) return@OnCommunicationDeviceChangedListener
        val r = device?.toRoute() ?: return@OnCommunicationDeviceChangedListener
        _current.value = _routes.value.firstOrNull { it.key == r.key }
            ?: _routes.value.firstOrNull { it.type == r.type && it.name == r.name }
            ?: r
    }

    /** Android 10-11: notice when the headset's audio link drops (headset switched off, out of range). */
    private val scoReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            when (intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, AudioManager.SCO_AUDIO_STATE_ERROR)) {
                AudioManager.SCO_AUDIO_STATE_CONNECTED -> scoConnected = true
                AudioManager.SCO_AUDIO_STATE_DISCONNECTED -> {
                    val wasUp = scoConnected
                    scoConnected = false
                    val justAsked = SystemClock.elapsedRealtime() - scoRequestedAt < SCO_GRACE_MS
                    if (active && wasUp && !justAsked && _current.value?.type == AudioRoute.Type.BLUETOOTH) {
                        refresh()
                        _routes.value.firstOrNull { it.type != AudioRoute.Type.BLUETOOTH && it.type != AudioRoute.Type.SPEAKER }
                            ?.let(::apply)
                    }
                }
            }
        }
    }

    private fun stopSco() {
        @Suppress("DEPRECATION")
        if (am.isBluetoothScoOn) {
            am.isBluetoothScoOn = false
            am.stopBluetoothSco()
        }
        scoConnected = false
    }

    // ================================================================== focus

    private fun requestFocus() {
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setOnAudioFocusChangeListener { } // a call keeps going whatever else wants to play
            .build()
        am.requestAudioFocus(req)
        focus = req
    }

    private fun abandonFocus() {
        focus?.let { am.abandonAudioFocusRequest(it) }
        focus = null
    }

    private companion object {
        const val TAG = "AudioRouter"
        const val LEGACY_EARPIECE = "earpiece"
        const val LEGACY_SPEAKER = "speaker"
        const val LEGACY_WIRED = "wired"
        /** Ignore the device burst Android reports right after we register. */
        const val SETTLE_MS = 1_500L
        const val PROFILE_DELAY_MS = 600L
        const val SCO_GRACE_MS = 3_000L
        /** How long to wait for Telecom's connection before routing the call ourselves. */
        const val TELECOM_WAIT_MS = 3_000L
        const val T_EARPIECE = "t:earpiece"
        const val T_SPEAKER = "t:speaker"
        const val T_WIRED = "t:wired"
        const val T_BLUETOOTH = "t:bt:"
    }
}
