package com.meshcall.call

data class PeerInfo(val id: String, val name: String)

/** Someone else in the call (never this phone). [route] = how the mesh reaches them, e.g. "2 hops via Sam". */
data class Participant(val id: String, val name: String, val status: Status, val route: String? = null) {
    enum class Status {
        CALLING,      // invite travelling through the mesh
        RINGING,      // their phone is ringing
        CONNECTED,
        RECONNECTING, // lost signal: no path to them right now; they're back as soon as one exists
    }
}

sealed interface CallState {
    data object Idle : CallState

    /** We started the call and nobody has answered yet. */
    data class Outgoing(val participants: List<Participant>, val phase: Phase) : CallState {
        enum class Phase {
            CALLING, // invites going out over the mesh
            RINGING, // at least one phone is ringing
        }
    }

    /** [others] = who else is already in the call. [rejoin] = we dropped out of this call earlier. */
    data class Incoming(val from: PeerInfo, val others: List<String>, val rejoin: Boolean = false) : CallState

    data class Active(
        val participants: List<Participant>,
        val startedAtElapsed: Long,
        val muted: Boolean,
        /** We can't reach anyone right now; we're back the moment the mesh finds a path. */
        val cutOff: Boolean = false,
        /** We're on the call's Wi-Fi Direct fast lane (else Bluetooth only). */
        val wifiBoost: Boolean = false,
        /** Short-lived "Sam lost signal" style message. */
        val notice: String? = null,
    ) : CallState

    data class Ended(val peer: PeerInfo?, val reason: String) : CallState
}

/** "Sam", "Sam & Alex", "Sam, Alex +2". */
fun List<Participant>.callTitle(): String = when (size) {
    0 -> "Group call"
    1 -> this[0].name
    2 -> "${this[0].name} & ${this[1].name}"
    else -> "${this[0].name}, ${this[1].name} +${size - 2}"
}

data class CallStats(
    val lossPercent: Float,
    val recoveredFec: Int,
    val bufferMs: Int,
    val packetsReceived: Int,
)
