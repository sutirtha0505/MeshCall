package com.meshcall.telecom

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.telecom.CallAudioState
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log
import com.meshcall.R
import com.meshcall.audio.AudioRouter
import java.util.concurrent.ConcurrentHashMap

/**
 * Registers MeshCall with Android's Telecom as a self-managed calling app (like WhatsApp) and
 * mirrors each mesh call as a Telecom [Connection]. That is what makes:
 *  - Bluetooth headset buttons answer / reject / hang up,
 *  - car kits show the call with answer and end buttons,
 *  - Telecom route call audio (see [AudioRouter.attachTelecom]),
 *  - an incoming cellular call offer "end and answer" instead of talking over us.
 *
 * The mesh call never depends on it: if Telecom isn't there or refuses a call, the call goes on
 * and [AudioRouter] routes audio itself.
 */
@SuppressLint("MissingPermission") // MANAGE_OWN_CALLS is a normal (install-time) permission
class TelecomBridge(private val context: Context, private val audio: AudioRouter) {

    /** What Telecom (headset, car, system) asked for. Called on the main thread. */
    interface Listener {
        fun onAnswer(callId: Int)
        fun onReject(callId: Int)
        fun onHangUp(callId: Int)
        fun onMuteChanged(callId: Int, muted: Boolean)
        fun onSilenceRinger(callId: Int)
    }

    @Volatile var listener: Listener? = null

    private val telecom = context.getSystemService(TelecomManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val handle = PhoneAccountHandle(ComponentName(context, MeshConnectionService::class.java), ACCOUNT_ID)
    private val pending = ConcurrentHashMap<Int, String>() // callId -> display name, until Telecom creates it
    private val connections = ConcurrentHashMap<Int, MeshConnection>()

    val available: Boolean = register()

    private fun register(): Boolean {
        val t = telecom ?: return false
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_CONNECTION_SERVICE)) return false
        return runCatching {
            t.registerPhoneAccount(
                PhoneAccount.builder(handle, "MeshCall")
                    .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
                    .addSupportedUriScheme(PhoneAccount.SCHEME_SIP)
                    .setIcon(Icon.createWithResource(context, R.drawable.ic_stat_call))
                    .setShortDescription("Offline mesh calls")
                    .build()
            )
            true
        }.getOrElse {
            Log.w(TAG, "Telecom registration failed; calls work without it", it)
            false
        }
    }

    /** True while Telecom has, or is creating, a connection for [callId]. */
    fun isHandling(callId: Int) = connections.containsKey(callId) || pending.containsKey(callId)

    /** Our outgoing call. Returns false if Telecom won't take it (then nothing else happens). */
    fun startOutgoing(callId: Int, title: String): Boolean {
        val t = telecom ?: return false
        if (!available || !runCatching { t.isOutgoingCallPermitted(handle) }.getOrDefault(false)) return false
        pending[callId] = title
        val callExtras = Bundle().apply {
            putInt(EXTRA_CALL_ID, callId)
            putString(EXTRA_NAME, title)
        }
        val extras = Bundle().apply {
            putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
            putBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS, callExtras)
        }
        return runCatching { t.placeCall(address(title), extras) }
            .onFailure {
                Log.w(TAG, "placeCall failed", it)
                pending.remove(callId)
            }
            .isSuccess
    }

    /** Someone is ringing us. Returns false if Telecom won't take it. */
    fun startIncoming(callId: Int, name: String): Boolean {
        val t = telecom ?: return false
        if (!available || !runCatching { t.isIncomingCallPermitted(handle) }.getOrDefault(false)) return false
        pending[callId] = name
        val extras = Bundle().apply {
            putParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS, address(name))
            putBundle(TelecomManager.EXTRA_INCOMING_CALL_EXTRAS, Bundle().apply {
                putInt(EXTRA_CALL_ID, callId)
                putString(EXTRA_NAME, name)
            })
        }
        return runCatching { t.addNewIncomingCall(handle, extras) }
            .onFailure {
                Log.w(TAG, "addNewIncomingCall failed", it)
                pending.remove(callId)
            }
            .isSuccess
    }

    /** Someone answered (outgoing) or we answered (incoming). */
    fun setActive(callId: Int) = main.post {
        connections[callId]?.takeIf { it.state != Connection.STATE_ACTIVE }?.setActive()
    }

    /** The mesh call is over. [cause] is a [DisconnectCause] code. */
    fun end(callId: Int, cause: Int) = main.post {
        pending.remove(callId)
        connections.remove(callId)?.let {
            it.setDisconnected(DisconnectCause(cause))
            it.destroy()
        }
    }

    // ================================================================== called by MeshConnectionService

    internal fun createConnection(request: ConnectionRequest?, incoming: Boolean): Connection {
        val callId = callIdOf(request)
        val name = pending.remove(callId)
            ?: return Connection.createFailedConnection(DisconnectCause(DisconnectCause.CANCELED)) // call already over
        val c = MeshConnection(callId, name)
        if (incoming) c.setRinging() else c.setDialing()
        connections[callId] = c
        audio.attachTelecom(c)
        Log.i(TAG, "Telecom connection for call $callId (${if (incoming) "incoming" else "outgoing"})")
        return c
    }

    internal fun creationFailed(request: ConnectionRequest?) {
        val callId = callIdOf(request)
        pending.remove(callId)
        Log.w(TAG, "Telecom refused call $callId; carrying on without it")
        audio.telecomUnavailable()
    }

    private fun callIdOf(request: ConnectionRequest?): Int {
        val ex = request?.extras ?: return 0
        ex.getInt(EXTRA_CALL_ID, 0).takeIf { it != 0 }?.let { return it }
        for (key in listOf(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS, TelecomManager.EXTRA_INCOMING_CALL_EXTRAS)) {
            ex.getBundle(key)?.getInt(EXTRA_CALL_ID, 0)?.takeIf { it != 0 }?.let { return it }
        }
        return 0
    }

    private fun address(name: String): Uri = Uri.fromParts(PhoneAccount.SCHEME_SIP, name, null)

    /** One mesh call as Telecom sees it. Telecom calls these on the main thread. */
    inner class MeshConnection(private val callId: Int, name: String) : Connection() {
        init {
            connectionProperties = PROPERTY_SELF_MANAGED
            connectionCapabilities = CAPABILITY_MUTE
            audioModeIsVoip = true
            setAddress(address(name), TelecomManager.PRESENTATION_ALLOWED)
            setCallerDisplayName(name, TelecomManager.PRESENTATION_ALLOWED)
        }

        override fun onAnswer() {
            listener?.onAnswer(callId)
        }

        override fun onAnswer(videoState: Int) = onAnswer()

        override fun onReject() {
            listener?.onReject(callId)
        }

        override fun onReject(rejectReason: Int) = onReject()

        override fun onReject(replyMessage: String?) = onReject()

        override fun onDisconnect() {
            listener?.onHangUp(callId)
        }

        override fun onAbort() {
            listener?.onHangUp(callId)
        }

        override fun onSilence() {
            listener?.onSilenceRinger(callId)
        }

        override fun onShowIncomingCallUi() {
            // MeshCallService already shows the full-screen incoming-call notification for every incoming call.
        }

        @Deprecated("Deprecated in Java")
        override fun onCallAudioStateChanged(state: CallAudioState) {
            audio.onTelecomAudioState(this, state)
            listener?.onMuteChanged(callId, state.isMuted)
        }
    }

    private companion object {
        const val TAG = "TelecomBridge"
        const val ACCOUNT_ID = "meshcall"
        const val EXTRA_CALL_ID = "com.meshcall.CALL_ID"
        const val EXTRA_NAME = "com.meshcall.NAME"
    }
}
