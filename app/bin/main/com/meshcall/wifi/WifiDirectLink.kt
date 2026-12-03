package com.meshcall.wifi

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import kotlin.coroutines.resume

sealed interface LinkState {
    data object Idle : LinkState
    data class Connected(val groupOwner: InetAddress, val isGroupOwner: Boolean) : LinkState
}

sealed interface GroupResult {
    /** The group is up. These are the credentials to send to the callee (may differ from the ones we asked for). */
    data class Created(val ssid: String, val passphrase: String) : GroupResult
    data class Failed(val reason: String) : GroupResult
}

sealed interface JoinResult {
    data class Joined(val groupOwner: InetAddress) : JoinResult
    data class Failed(val reason: String) : JoinResult
}

/**
 * The voice link. The caller becomes Wi-Fi Direct group owner with a random SSID + passphrase
 * (sent to the callee over BLE). The callee joins with those credentials. Using
 * WifiP2pConfig.Builder (API 29+) means no "accept connection?" system dialog on either phone.
 */
@SuppressLint("MissingPermission") // NEARBY_WIFI_DEVICES / ACCESS_FINE_LOCATION checked before use
class WifiDirectLink(private val context: Context) {

    private val manager: WifiP2pManager? = context.getSystemService(WifiP2pManager::class.java)

    /** Re-created if the framework drops it (e.g. the Wi-Fi service restarts after airplane mode). */
    @Volatile private var channel: WifiP2pManager.Channel? = null

    private val _state = MutableStateFlow<LinkState>(LinkState.Idle)
    /** Held around create/join/teardown so calls and music transfers never fight over the one P2P group. */
    val lock = Mutex()
    val state: StateFlow<LinkState> = _state.asStateFlow()

    /** Wi-Fi Direct itself is up. Lags a second or two behind the Wi-Fi switch. */
    private val _p2pEnabled = MutableStateFlow(false)
    val p2pEnabled: StateFlow<Boolean> = _p2pEnabled.asStateFlow()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> refreshConnectionInfo()
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val st = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, WifiP2pManager.WIFI_P2P_STATE_DISABLED)
                    _p2pEnabled.value = st == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                    Log.i(TAG, "P2P enabled: ${_p2pEnabled.value}")
                }
            }
        }
    }

    init {
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION) // sticky: delivers the current state right away
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        channel()
    }

    val supported get() = manager != null

    private fun channel(): WifiP2pManager.Channel? {
        channel?.let { return it }
        val m = manager ?: return null
        return runCatching {
            m.initialize(context, Looper.getMainLooper()) {
                Log.w(TAG, "P2P channel disconnected, will re-initialize")
                channel = null
            }
        }.getOrNull().also { channel = it }
    }

    private fun refreshConnectionInfo() {
        val m = manager ?: return
        val ch = channel() ?: return
        m.requestConnectionInfo(ch) { info ->
            val owner = info?.groupOwnerAddress
            _state.value = if (info != null && info.groupFormed && owner != null) {
                LinkState.Connected(owner, info.isGroupOwner)
            } else {
                LinkState.Idle
            }
            Log.i(TAG, "Link state: ${_state.value}")
        }
    }

    /** Caller side: become group owner. */
    suspend fun createGroup(ssid: String, passphrase: String): GroupResult {
        val m = manager ?: return GroupResult.Failed("Wi-Fi Direct not supported")
        if (!awaitP2pEnabled()) return GroupResult.Failed(P2P_OFF)
        teardown()
        val config = WifiP2pConfig.Builder()
            .setNetworkName(ssid)
            .setPassphrase(passphrase)
            .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_AUTO)
            .build()
        var error = "not attempted"
        for (attempt in 1..CREATE_ATTEMPTS) {
            val ch = channel() ?: return GroupResult.Failed("Wi-Fi Direct not available")
            error = action { m.createGroup(ch, config, it) } ?: return GroupResult.Created(ssid, passphrase)
            Log.w(TAG, "createGroup(config) attempt $attempt: $error")
            teardown()
            delay(RETRY_BASE_DELAY_MS * attempt)
        }

        // Some Wi-Fi drivers refuse a group with app-chosen credentials. Let the framework pick them
        // and read them back; the callee joins with whatever we send in the invite.
        val ch = channel() ?: return GroupResult.Failed(error)
        val legacyError = action { m.createGroup(ch, it) }
        if (legacyError != null) {
            Log.e(TAG, "createGroup(legacy) failed: $legacyError")
            return GroupResult.Failed(error)
        }
        val group = withTimeoutOrNull(GROUP_INFO_TIMEOUT_MS) {
            var g = groupInfo(m, ch)
            while (g == null || g.networkName.isNullOrEmpty() || g.passphrase.isNullOrEmpty()) {
                delay(300)
                g = groupInfo(m, ch)
            }
            g
        }
        if (group == null) {
            teardown()
            return GroupResult.Failed("$error (fallback group had no credentials)")
        }
        Log.i(TAG, "Fallback group up: ${group.networkName}")
        return GroupResult.Created(group.networkName, group.passphrase)
    }

    /** Callee side: join the caller's group. */
    suspend fun joinGroup(ssid: String, passphrase: String, timeoutMs: Long): JoinResult {
        val m = manager ?: return JoinResult.Failed("Wi-Fi Direct not supported")
        if (!awaitP2pEnabled()) return JoinResult.Failed(P2P_OFF)
        teardown()
        val config = WifiP2pConfig.Builder()
            .setNetworkName(ssid)
            .setPassphrase(passphrase)
            .build()
        var attempt = 1
        while (true) {
            val ch = channel() ?: return JoinResult.Failed("Wi-Fi Direct not available")
            val error = action { m.connect(ch, config, it) } ?: break
            Log.w(TAG, "connect attempt $attempt: $error")
            if (attempt == JOIN_ATTEMPTS) return JoinResult.Failed(error)
            teardown()
            delay(RETRY_BASE_DELAY_MS * attempt)
            attempt++
        }
        val connected = withTimeoutOrNull(timeoutMs) {
            state.first { it is LinkState.Connected && !it.isGroupOwner } as LinkState.Connected
        }
        if (connected == null) {
            channel()?.let { ch -> action { m.cancelConnect(ch, it) } }
            return JoinResult.Failed("timed out - move the phones closer")
        }
        return JoinResult.Joined(connected.groupOwner)
    }

    /** Leave/destroy any group. Safe to call any time. */
    suspend fun teardown() {
        val m = manager ?: return
        val ch = channel() ?: return
        action { m.cancelConnect(ch, it) }
        action { m.removeGroup(ch, it) }
        _state.value = LinkState.Idle
        delay(250) // the framework needs a moment before the next create/connect
    }

    /** Right after Wi-Fi is switched on (e.g. in airplane mode) Wi-Fi Direct takes a moment to come up. */
    private suspend fun awaitP2pEnabled(): Boolean =
        withTimeoutOrNull(P2P_ENABLE_TIMEOUT_MS) { p2pEnabled.first { it } } ?: false

    private suspend fun groupInfo(m: WifiP2pManager, ch: WifiP2pManager.Channel): WifiP2pGroup? =
        suspendCancellableCoroutine { cont ->
            runCatching { m.requestGroupInfo(ch) { g -> if (cont.isActive) cont.resume(g) } }
                .onFailure { if (cont.isActive) cont.resume(null) }
        }

    /** Wraps an ActionListener-style call. Returns null on success, else a readable error. */
    private suspend fun action(block: (WifiP2pManager.ActionListener) -> Unit): String? =
        suspendCancellableCoroutine { cont ->
            val listener = object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (cont.isActive) cont.resume(null)
                }

                override fun onFailure(reason: Int) {
                    if (cont.isActive) cont.resume(reasonText(reason))
                }
            }
            runCatching { block(listener) }.onFailure { if (cont.isActive) cont.resume(it.message ?: "error") }
        }

    private fun reasonText(reason: Int) = when (reason) {
        WifiP2pManager.P2P_UNSUPPORTED -> "Wi-Fi Direct not supported"
        WifiP2pManager.BUSY -> "Wi-Fi Direct busy - try again"
        WifiP2pManager.NO_SERVICE_REQUESTS -> "no service requests"
        WifiP2pManager.ERROR ->
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                "refused by Android - turn Location on, then Wi-Fi off and on"
            } else {
                "refused by Android - turn Wi-Fi off and on"
            }
        else -> "Wi-Fi Direct error ($reason)"
    }

    private companion object {
        const val TAG = "WifiDirectLink"
        const val P2P_OFF = "Wi-Fi Direct is off - turn Wi-Fi on"
        const val CREATE_ATTEMPTS = 3
        const val JOIN_ATTEMPTS = 3
        const val RETRY_BASE_DELAY_MS = 500L
        const val P2P_ENABLE_TIMEOUT_MS = 6_000L
        const val GROUP_INFO_TIMEOUT_MS = 5_000L
    }
}
