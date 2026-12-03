package com.meshcall.call

import android.content.Context
import android.os.SystemClock
import android.telecom.DisconnectCause
import android.util.Log
import com.meshcall.audio.AudioPipeline
import com.meshcall.audio.AudioRouter
import com.meshcall.audio.CallSounds
import com.meshcall.core.AudioMsg
import com.meshcall.core.Frame
import com.meshcall.core.FrameType
import com.meshcall.core.Identity
import com.meshcall.core.InviteMsg
import com.meshcall.core.LeaveMsg
import com.meshcall.core.MemberRef
import com.meshcall.core.PresenceMsg
import com.meshcall.core.Protocol
import com.meshcall.core.RadioMonitor
import com.meshcall.core.ReplyCode
import com.meshcall.core.ReplyMsg
import com.meshcall.core.WifiGroup
import com.meshcall.core.idToInt
import com.meshcall.core.toIdHex
import com.meshcall.mesh.MeshRouter
import com.meshcall.telecom.TelecomBridge
import com.meshcall.wifi.GroupResult
import com.meshcall.wifi.JoinResult
import com.meshcall.wifi.LinkState
import com.meshcall.wifi.WifiDirectLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Calls over the mesh. Nobody is in charge: every member floods a PRESENCE each second and its
 * audio to the whole mesh, and every phone (in the call or not) relays what it hears.
 *
 *  Caller                                       Callee (any number of hops away)
 *  INVITE ------------------ mesh -----------> rings
 *         <----------------- mesh ------------ REPLY ringing (every 2 s)
 *         <----------------- mesh ------------ REPLY accept
 *  PRESENCE + AUDIO <======= mesh ===========> PRESENCE + AUDIO   (everyone <-> everyone)
 *  LEAVE when hanging up; the call goes on for the rest.
 *
 * Weak signal: a member whose presence stops arriving for [Protocol.DROP_AFTER_MS] is shown as
 * "lost signal"; nobody else is affected. As soon as any path exists again (a BLE link to anyone,
 * relayed by anyone) their presence and audio flow again and they're back. If they had given up,
 * the member with the lowest id rings them back in once the mesh can reach them.
 *
 * Wi-Fi Direct is a fast lane: one member runs a group (elected, see [wifiTick]), members in range
 * join it and the router prefers those links. Bluetooth carries the call whenever Wi-Fi can't.
 *
 * All state changes run on one "control" thread.
 */
class CallManager(
    private val context: Context,
    private val identity: Identity,
    private val router: MeshRouter,
    private val wifi: WifiDirectLink,
    private val radios: RadioMonitor,
    private val audio: AudioRouter,
    private val telecom: TelecomBridge,
) {
    private val control = Executors.newSingleThreadExecutor { Thread(it, "MeshCall-control") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + control)
    private val sounds = CallSounds(context)
        private val busy = AtomicBoolean(false)

    private val _state = MutableStateFlow<CallState>(CallState.Idle)
    val state: StateFlow<CallState> = _state.asStateFlow()

    private val _stats = MutableStateFlow<CallStats?>(null)
    val stats: StateFlow<CallStats?> = _stats.asStateFlow()

    @Volatile private var session: Session? = null

    private val myId get() = router.myId
    private val myName get() = identity.name.value

    private class Member(val id: Int, @Volatile var name: String, status: Participant.Status) {
        @Volatile var status = status
        @Volatile var lastHeard = SystemClock.elapsedRealtime()
        var since = SystemClock.elapsedRealtime() // when status last changed
        var invitedByMe = false
        var lastInviteSent = 0L
        var everConnected = status == Participant.Status.CONNECTED
        var lastReinvite = 0L
    }

    private inner class Session(val callId: Int) {
        /** Everything this call launches; cancelled in one go by [end]. */
        val scope = CoroutineScope(SupervisorJob() + control)
        val members = ConcurrentHashMap<Int, Member>()
        @Volatile var pipeline: AudioPipeline? = null
        @Volatile var joined = false // we started or accepted it
        var ended = false
        var inviter = 0
        var lastRingingReply = 0L
        var muted = false
        var telecomMuted = false
        var activeSince = 0L
        var notice: String? = null
        var maxMembers = 0
        var ringback = false
        var cutOffSince = 0L
        var ticks = 0L

        // Wi-Fi Direct fast lane
        var bestGroup: WifiGroup? = null
        var inGroup: WifiGroup? = null
        var wifiBusy = false
        var wifiNextTry = 0L
        var wifiFailures = 0

        val active get() = activeSince > 0
    }

    init {
        router.addHandler(::onMeshMessage)
    }

    /** Headset buttons, car kits and the system talk to the call through Telecom. Main thread. */
    private val telecomListener = object : TelecomBridge.Listener {
        override fun onAnswer(callId: Int) = ifCall(callId) { accept() }
        override fun onReject(callId: Int) = ifCall(callId) { reject() }
        override fun onHangUp(callId: Int) = ifCall(callId) { hangUp() }

        override fun onSilenceRinger(callId: Int) = ifCall(callId) {
            scope.launch { if (_state.value is CallState.Incoming) sounds.stop() }
        }

        override fun onMuteChanged(callId: Int, muted: Boolean) = ifCall(callId) {
            scope.launch {
                val s = session?.takeIf { it.callId == callId } ?: return@launch
                if (muted == s.telecomMuted) return@launch
                s.telecomMuted = muted // muted from a car or headset
                s.muted = muted
                s.pipeline?.muted = muted
                publish(s)
            }
        }

        private fun ifCall(callId: Int, block: () -> Unit) {
            if (session?.callId == callId) block()
        }
    }

    init {
        telecom.listener = telecomListener
    }

    // ================================================================== public API (any thread)

    fun call(id: String) = callGroup(listOf(id))

    fun callGroup(ids: List<String>) {
        scope.launch { startCall(ids.mapNotNull { runCatching { it.idToInt() }.getOrNull() }) }
    }

    /** Anyone in the call can ring more people in. */
    fun addPeople(ids: List<String>) {
        scope.launch {
            val s = session ?: return@launch
            if (!s.joined) return@launch
            ids.mapNotNull { runCatching { it.idToInt() }.getOrNull() }.forEach { addInvitee(s, it) }
            publish(s)
        }
    }

    fun accept() {
        scope.launch {
            val s = session ?: return@launch
            if (s.joined || _state.value !is CallState.Incoming) return@launch
            s.joined = true
            audio.start(expectTelecom = telecom.isHandling(s.callId)) // a connected headset picks the call up
            telecom.setActive(s.callId)
            repeat(2) { reply(s.inviter, s.callId, ReplyCode.ACCEPT) }
            sendPresence(s)
            goActive(s)
        }
    }

    fun reject() {
        scope.launch {
            val s = session ?: return@launch
            if (s.joined) return@launch
            repeat(2) { reply(s.inviter, s.callId, ReplyCode.REJECT) }
            end(s, "Declined", DisconnectCause.REJECTED)
        }
    }

    fun hangUp() {
        scope.launch {
            val s = session ?: return@launch
            if (!s.joined) {
                repeat(2) { reply(s.inviter, s.callId, ReplyCode.REJECT) }
                return@launch end(s, "Declined", DisconnectCause.REJECTED)
            }
            val leave = LeaveMsg(s.callId).encode()
            router.broadcast(FrameType.LEAVE, leave)
            scope.launch {
                // A couple more after a pause, in case the mesh dropped one.
                repeat(2) {
                    delay(300)
                    router.broadcast(FrameType.LEAVE, leave)
                }
            }
            end(s, "Call ended", DisconnectCause.LOCAL)
        }
    }

    fun toggleMute() {
        scope.launch {
            val s = session ?: return@launch
            val p = s.pipeline ?: return@launch
            s.muted = !s.muted
            p.muted = s.muted
            if (!s.muted && s.telecomMuted) {
                s.telecomMuted = false
                audio.forceMicOn() // a car/headset mute is a system mic mute; undo it too
            }
            publish(s)
        }
    }

    /** Earpiece, speaker, wired/USB or Bluetooth headset: a key from [AudioRouter.routes]. */
    fun selectAudioRoute(key: String) = audio.select(key)

    // ================================================================== starting and joining

    private fun startCall(ids: List<Int>) {
        val invitees = ids.filter { it != myId }.distinct().take(Protocol.MAX_PARTICIPANTS - 1)
        if (invitees.isEmpty() || !busy.compareAndSet(false, true)) return
        val s = Session(Protocol.randomInt())
        s.joined = true
        session = s
        invitees.forEach { addInvitee(s, it) }
        publish(s)
        radios.refresh()
        if (!radios.state.value.ready) {
            return end(s, "Turn on Bluetooth (and Location on this Android version) to call", DisconnectCause.ERROR)
        }
        // Show up as a real call (headset buttons, car kit); ringback already plays on a connected headset.
        val viaTelecom = telecom.startOutgoing(s.callId, invitees.map(::nameOf).joinToString())
        audio.start(expectTelecom = viaTelecom)
        startTicking(s)
        // Open the Wi-Fi fast lane right away so the invites can already carry it.
        if (radios.state.value.wifiBoost) createGroup(s, epoch = 1)
    }

    private fun addInvitee(s: Session, id: Int) {
        if (id == myId || s.members.containsKey(id) || s.members.size >= Protocol.MAX_PARTICIPANTS - 1) return
        val m = Member(id, nameOf(id), Participant.Status.CALLING).apply { invitedByMe = true }
        s.members[id] = m
        s.maxMembers = maxOf(s.maxMembers, s.members.size)
        sendInvite(s, m, rejoin = false)
    }

    private fun sendInvite(s: Session, m: Member, rejoin: Boolean) {
        m.lastInviteSent = SystemClock.elapsedRealtime()
        val members = buildList {
            add(MemberRef(myId, myName))
            s.members.values
                .filter { it.id != m.id && it.status == Participant.Status.CONNECTED }
                .forEach { add(MemberRef(it.id, it.name)) }
        }
        router.send(m.id, FrameType.INVITE, InviteMsg(s.callId, myName, members, s.bestGroup, rejoin).encode())
    }

    private fun onInvite(from: Int, inv: InviteMsg) {
        val current = session
        if (current != null) {
            if (current.callId == inv.callId) {
                // Re-sent invite, or someone else added us again: we're already here.
                if (!current.joined) reply(from, current.callId, ReplyCode.RINGING) else sendPresence(current)
                inv.wifi?.let { mergeGroup(current, it) }
                return
            }
            reply(from, inv.callId, ReplyCode.BUSY)
            return
        }
        if (!busy.compareAndSet(false, true)) {
            reply(from, inv.callId, ReplyCode.BUSY)
            return
        }
        val s = Session(inv.callId)
        s.inviter = from
        session = s
        s.members[from] = Member(from, inv.fromName, Participant.Status.CONNECTED)
        inv.members.filter { it.id != myId && it.id != from }.forEach {
            s.members[it.id] = Member(it.id, it.name, Participant.Status.CONNECTED)
        }
        s.maxMembers = s.members.size
        s.bestGroup = inv.wifi
        _state.value = CallState.Incoming(
            PeerInfo(from.toIdHex(), inv.fromName),
            others = inv.members.filter { it.id != myId && it.id != from }.map { it.name },
            rejoin = inv.rejoin,
        )
        sounds.startRinging()
        telecom.startIncoming(s.callId, inv.fromName) // headset answer button, car kit display
        reply(from, s.callId, ReplyCode.RINGING)
        s.lastRingingReply = SystemClock.elapsedRealtime()
        s.scope.launch {
            delay(Protocol.RING_TIMEOUT_MS)
            if (session === s && !s.joined) end(s, "Missed call from ${inv.fromName}", DisconnectCause.MISSED)
        }
        startTicking(s)
    }

    private fun onReply(from: Int, r: ReplyMsg) {
        val s = session ?: return
        if (r.callId != s.callId) return
        val m = s.members[from] ?: return
        m.lastHeard = SystemClock.elapsedRealtime()
        when (r.code) {
            ReplyCode.RINGING -> if (m.status == Participant.Status.CALLING || m.status == Participant.Status.RECONNECTING) {
                setStatus(s, m, Participant.Status.RINGING)
            }
            ReplyCode.ACCEPT -> heard(s, m)
            ReplyCode.REJECT -> removeMember(s, m, "${m.name} declined")
            ReplyCode.BUSY -> removeMember(s, m, "${m.name} is on another call")
        }
    }

    private fun onPresence(from: Int, p: PresenceMsg) {
        val s = session ?: return
        if (p.callId != s.callId) return
        var m = s.members[from]
        if (m == null) {
            if (s.members.size >= Protocol.MAX_PARTICIPANTS * 2) return
            m = Member(from, p.name, Participant.Status.CONNECTED)
            s.members[from] = m
            s.maxMembers = maxOf(s.maxMembers, s.members.size)
            if (s.joined) notice(s, "${p.name} joined")
        }
        m.name = p.name
        heard(s, m)
        // People they hear but we don't (yet): show them as unreachable rather than not at all.
        for (ref in p.members) {
            if (ref.id == myId || s.members.containsKey(ref.id)) continue
            s.members[ref.id] = Member(ref.id, ref.name, Participant.Status.RECONNECTING).apply { lastHeard = 0L }
            s.maxMembers = maxOf(s.maxMembers, s.members.size)
        }
        p.wifi?.let { mergeGroup(s, it) }
        publish(s)
    }

    private fun onLeave(from: Int, l: LeaveMsg) {
        val s = session ?: return
        if (l.callId != s.callId) return
        val m = s.members[from] ?: return
        removeMember(s, m, if (s.maxMembers > 1) "${m.name} left" else "${m.name} hung up")
    }

    // ================================================================== mesh input (transport threads)

    private fun onMeshMessage(f: Frame) {
        val from = f.origin
        when (f.type) {
            FrameType.AUDIO -> {
                val s = session ?: return
                if (!s.joined) return
                val a = AudioMsg.decode(f) ?: return
                if (a.callId != s.callId) return
                val m = s.members[from] ?: return // their presence will introduce them
                m.lastHeard = SystemClock.elapsedRealtime()
                if (m.status == Participant.Status.CONNECTED) {
                    s.pipeline?.onAudioPacket(from.toIdHex(), a.seq, f.data, a.opusOffset, a.opusLength)
                } else {
                    s.scope.launch { heard(s, m) }
                }
            }
            FrameType.INVITE -> InviteMsg.decode(f)?.let { scope.launch { onInvite(from, it) } }
            FrameType.REPLY -> ReplyMsg.decode(f)?.let { scope.launch { onReply(from, it) } }
            FrameType.PRESENCE -> PresenceMsg.decode(f)?.let { scope.launch { onPresence(from, it) } }
            FrameType.LEAVE -> LeaveMsg.decode(f)?.let { scope.launch { onLeave(from, it) } }
            else -> Unit
        }
    }

    // ================================================================== the 1-second tick

    private fun startTicking(s: Session) {
        s.scope.launch {
            while (session === s) {
                tick(s)
                delay(Protocol.PRESENCE_INTERVAL_MS)
            }
        }
    }

    private fun tick(s: Session) {
        if (session !== s) return
        val now = SystemClock.elapsedRealtime()
        s.ticks++

        if (!s.joined) {
            // Ringing: keep telling the caller, and give up if the whole call went out of reach.
            if (now - s.lastRingingReply >= Protocol.INVITE_RETRY_MS) {
                reply(s.inviter, s.callId, ReplyCode.RINGING)
                s.lastRingingReply = now
            }
            if (s.members.values.none { now - it.lastHeard < Protocol.RINGING_SILENCE_TIMEOUT_MS }) {
                end(s, "Lost the connection to the call")
            }
            return
        }

        sendPresence(s)
        for (m in s.members.values.toList()) {
            if (session !== s) return
            when (m.status) {
                Participant.Status.CALLING -> when {
                    now - m.since > Protocol.RING_TIMEOUT_MS ->
                        removeMember(s, m, if (router.isReachable(m.id)) "${m.name} didn't answer" else "Couldn't reach ${m.name}")
                    m.invitedByMe && now - m.lastInviteSent >= Protocol.INVITE_RETRY_MS -> sendInvite(s, m, rejoin = m.everConnected)
                }
                Participant.Status.RINGING -> when {
                    now - m.since > Protocol.RING_TIMEOUT_MS -> removeMember(s, m, "${m.name} didn't answer")
                    now - m.lastHeard > Protocol.RINGING_SILENCE_TIMEOUT_MS -> removeMember(s, m, "Lost the connection to ${m.name}")
                }
                Participant.Status.CONNECTED -> if (now - m.lastHeard > Protocol.DROP_AFTER_MS) {
                    setStatus(s, m, Participant.Status.RECONNECTING)
                    notice(s, "${m.name} lost signal. They're back as soon as anyone is in range")
                }
                Participant.Status.RECONNECTING ->
                    if (now - m.since > Protocol.SEAT_HOLD_MS) {
                        removeMember(s, m, "${m.name} didn't come back")
                    } else {
                        maybeReinvite(s, m, now)
                    }
            }
        }
        if (session !== s) return
        if (s.active) updateCutOff(s, now)
        if (s.ticks % 2 == 0L) wifiTick(s)
        publish(s) // routes change as people move
    }

    /** Can we hear anybody at all? If not, hang on: we're back the moment the mesh has a path. */
    private fun updateCutOff(s: Session, now: Long) {
        val hearAnyone = s.members.values.any { it.status == Participant.Status.CONNECTED }
        val someoneDropped = s.members.values.any { it.status == Participant.Status.RECONNECTING }
        if (!hearAnyone && someoneDropped) {
            if (s.cutOffSince == 0L) s.cutOffSince = now
            if (now - s.cutOffSince > Protocol.REJOIN_WINDOW_MS) {
                end(s, "Out of range too long. Anyone in the call can ring you back in")
            }
        } else if (s.cutOffSince != 0L) {
            s.cutOffSince = 0L
            notice(s, "You're back in the call")
        }
    }

    /**
     * Reachable through the mesh but silent = their phone left the call (gave up while cut off).
     * Ring them back in. Only the lowest id among members who hear each other does it, so they get one ring.
     */
    private fun maybeReinvite(s: Session, m: Member, now: Long) {
        if (now - m.since < Protocol.DROP_AFTER_MS || now - m.lastReinvite < Protocol.REINVITE_INTERVAL_MS) return
        if (!router.isReachable(m.id)) return
        val electorate = s.members.values.filter { it.status == Participant.Status.CONNECTED }.map { it.id } + myId
        if (myId != electorate.min()) return
        m.lastReinvite = now
        Log.i(TAG, "${m.name} is reachable again, ringing them back in")
        sendInvite(s, m, rejoin = true)
    }

    // ================================================================== members

    private fun heard(s: Session, m: Member) {
        if (session !== s) return
        m.lastHeard = SystemClock.elapsedRealtime()
        if (m.status == Participant.Status.CONNECTED) return
        val back = m.status == Participant.Status.RECONNECTING && m.everConnected
        setStatus(s, m, Participant.Status.CONNECTED)
        if (back && s.joined) notice(s, "${m.name} is back")
    }

    private fun setStatus(s: Session, m: Member, status: Participant.Status) {
        if (session !== s || m.status == status) return
        m.status = status
        m.since = SystemClock.elapsedRealtime()
        if (status == Participant.Status.CONNECTED) {
            m.everConnected = true
            if (s.joined && !s.active) goActive(s)
        } else {
            s.pipeline?.removeStream(m.id.toIdHex())
        }
        publish(s)
    }

    private fun removeMember(s: Session, m: Member, reason: String) {
        if (session !== s || s.members.remove(m.id) == null) return
        Log.i(TAG, "Removed ${m.name}: $reason")
        s.pipeline?.removeStream(m.id.toIdHex())
        if (s.members.isEmpty()) {
            return end(
                s,
                when {
                    !s.joined -> "Call cancelled"
                    s.maxMembers > 1 && s.active -> "Everyone has left the call"
                    else -> reason
                },
            )
        }
        if (s.joined) notice(s, reason) else publish(s)
    }

    private fun sendPresence(s: Session) {
        val heard = s.members.values
            .filter { it.status == Participant.Status.CONNECTED }
            .map { MemberRef(it.id, it.name) }
        router.broadcast(FrameType.PRESENCE, PresenceMsg(s.callId, myName, heard, s.bestGroup).encode())
    }

    private fun reply(to: Int, callId: Int, code: ReplyCode) =
        router.send(to, FrameType.REPLY, ReplyMsg(callId, code).encode())

    private fun nameOf(id: Int): String = router.node(id)?.name ?: "Phone-${id.toIdHex().take(4).uppercase()}"

    // ================================================================== Wi-Fi Direct fast lane

    private fun mergeGroup(s: Session, g: WifiGroup) {
        if (g.beats(s.bestGroup)) s.bestGroup = g
    }

    /**
     * Keep this phone on the best Wi-Fi Direct group of the call. If the owner of the best group is
     * gone, the lowest id among the members we hear starts a new one with a higher epoch; anyone on
     * an older group moves over. Bluetooth carries everything in the meantime.
     */
    private fun wifiTick(s: Session) {
        if (s.wifiBusy || !s.joined || !radios.state.value.wifiBoost) return
        val now = SystemClock.elapsedRealtime()
        val connected = wifi.state.value is LinkState.Connected
        if (!connected) s.inGroup = null
        val best = s.bestGroup
        val ownerAlive = best != null &&
            (best.owner == myId || s.members[best.owner]?.status == Participant.Status.CONNECTED)

        if (best == null || !ownerAlive) {
            val hearing = s.members.values.filter { it.status == Participant.Status.CONNECTED }.map { it.id }
            if (hearing.isEmpty() || myId > hearing.min() || now < s.wifiNextTry) return
            createGroup(s, epoch = (best?.epoch ?: 0) + 1)
            return
        }
        if (best.owner == myId) {
            if ((s.inGroup != best || !connected) && now >= s.wifiNextTry) createGroup(s, best.epoch, reuse = best)
            return
        }
        if (s.inGroup == best && connected) return
        if (now >= s.wifiNextTry) joinGroup(s, best)
    }

    private fun createGroup(s: Session, epoch: Int, reuse: WifiGroup? = null) {
        s.wifiBusy = true
        s.scope.launch {
            val (ssid, pass) = reuse?.let { it.ssid to it.passphrase } ?: Protocol.newGroupCredentials()
            val r = wifi.lock.withLock { wifi.createGroup(ssid, pass) }
            s.wifiBusy = false
            if (session !== s) return@launch
            when (r) {
                is GroupResult.Created -> {
                    val g = WifiGroup(epoch, myId, r.ssid, r.passphrase)
                    if (g.beats(s.bestGroup) || s.bestGroup?.owner == myId) s.bestGroup = g
                    s.inGroup = g
                    s.wifiFailures = 0
                    Log.i(TAG, "Running the call's Wi-Fi group (epoch $epoch)")
                    sendPresence(s)
                    publish(s)
                }
                is GroupResult.Failed -> wifiFailed(s, "create: ${r.reason}")
            }
        }
    }

    private fun joinGroup(s: Session, g: WifiGroup) {
        s.wifiBusy = true
        s.scope.launch {
            val r = wifi.lock.withLock { wifi.joinGroup(g.ssid, g.passphrase, Protocol.WIFI_JOIN_TIMEOUT_MS) }
            s.wifiBusy = false
            if (session !== s) return@launch
            when (r) {
                is JoinResult.Joined -> {
                    s.inGroup = g
                    s.wifiFailures = 0
                    Log.i(TAG, "On the call's Wi-Fi group (epoch ${g.epoch})")
                    publish(s)
                }
                is JoinResult.Failed -> wifiFailed(s, "join: ${r.reason}")
            }
        }
    }

    private fun wifiFailed(s: Session, why: String) {
        s.wifiFailures++
        s.wifiNextTry = SystemClock.elapsedRealtime() + minOf(30_000L, 5_000L * s.wifiFailures)
        Log.i(TAG, "Wi-Fi fast lane $why (Bluetooth carries the call)")
    }

    // ================================================================== audio + UI state

    private fun goActive(s: Session) {
        if (session !== s || s.active) return
        sounds.stop()
        val pipeline = try {
            AudioPipeline { seq, data, len ->
                router.broadcast(FrameType.AUDIO, AudioMsg.encode(s.callId, seq, data, len), droppable = true)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Audio pipeline failed", t)
            return end(s, "Audio engine failed: ${t.message}", DisconnectCause.ERROR)
        }
        s.pipeline = pipeline
        pipeline.muted = s.muted
        pipeline.start()
        s.activeSince = SystemClock.elapsedRealtime()
        telecom.setActive(s.callId)
        publish(s)
        s.scope.launch {
            while (session === s) {
                delay(1_000)
                val e = pipeline.stats()
                _stats.value = CallStats(e.lossPercent, e.recoveredFec, e.buffered * Protocol.FRAME_MS, e.received)
            }
        }
    }

    private fun publish(s: Session) {
        if (session !== s || !s.joined) return // Incoming is set directly
        val parts = s.members.values
            .map { m ->
                val route = if (m.status == Participant.Status.CONNECTED) router.node(m.id)?.route else null
                Participant(m.id.toIdHex(), m.name, m.status, route)
            }
            .sortedBy { it.name.lowercase() }
        if (s.active) {
            _state.value = CallState.Active(
                parts, s.activeSince, s.muted,
                cutOff = s.cutOffSince != 0L,
                wifiBoost = s.inGroup != null && wifi.state.value is LinkState.Connected,
                notice = s.notice,
            )
            return
        }
        val ringing = parts.any { it.status == Participant.Status.RINGING }
        if (ringing && !s.ringback) {
            s.ringback = true
            sounds.startRingback()
        }
        _state.value = CallState.Outgoing(parts, if (ringing) CallState.Outgoing.Phase.RINGING else CallState.Outgoing.Phase.CALLING)
    }

    private fun notice(s: Session, text: String) {
        if (session !== s) return
        s.notice = text
        publish(s)
        s.scope.launch {
            delay(NOTICE_MS)
            if (s.notice === text) {
                s.notice = null
                publish(s)
            }
        }
    }

    /** [cause] is what Telecom (car kit, call log of the headset) is told; see [DisconnectCause]. */
    private fun end(s: Session, reason: String, cause: Int = DisconnectCause.REMOTE) {
        if (session !== s || s.ended) return
        Log.i(TAG, "Call ${s.callId} ended: $reason")
        val ended = CallState.Ended(endedPeer(), reason)
        s.ended = true
        session = null
        s.scope.cancel()
        sounds.stop()
        s.pipeline?.stop()
        s.pipeline = null
        audio.stop()
        telecom.end(s.callId, if (!s.joined && cause == DisconnectCause.REMOTE) DisconnectCause.CANCELED else cause)
        _stats.value = null
        _state.value = ended
        busy.set(false)
        scope.launch { wifi.lock.withLock { if (session == null) wifi.teardown() } }
        scope.launch {
            delay(2_500)
            if (_state.value === ended) _state.value = CallState.Idle
        }
    }

    private fun endedPeer(): PeerInfo? {
        val parts = when (val st = _state.value) {
            is CallState.Active -> st.participants
            is CallState.Outgoing -> st.participants
            is CallState.Incoming -> return st.from
            else -> emptyList()
        }
        return when {
            parts.size == 1 -> PeerInfo(parts[0].id, parts[0].name)
            parts.size > 1 -> PeerInfo("group", parts.callTitle())
            else -> null
        }
    }

    private companion object {
        const val TAG = "CallManager"
        const val NOTICE_MS = 4_000L
    }
}
