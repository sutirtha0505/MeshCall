package com.meshcall.mesh

import android.os.SystemClock
import android.util.Log
import com.meshcall.core.Frame
import com.meshcall.core.Protocol
import com.meshcall.wifi.LinkState
import com.meshcall.wifi.WifiDirectLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * Mesh links over a Wi-Fi Direct group: the fast lane. Whenever this phone is in a group (as owner
 * or client) it broadcasts a BEACON each second on the group subnet; every phone that hears one
 * answers with a unicast HELLO, and from then on the two are Wi-Fi neighbours.
 *
 * If a group owner doesn't forward traffic between its clients, clients simply never become each
 * other's neighbours and the owner relays for them like any other mesh node.
 */
class WifiLinks(private val router: MeshRouter, private val wifi: WifiDirectLink) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val links = ConcurrentHashMap<InetSocketAddress, WifiLink>()
    @Volatile private var socket: DatagramSocket? = null
    private var session: Job? = null

    init {
        scope.launch {
            wifi.state.collect { st ->
                if (st is LinkState.Connected) open(st) else closeAll()
            }
        }
    }

    /** Where [peerId] is on the Wi-Fi Direct group subnet, if we've heard from it there lately. */
    fun addressOf(peerId: Int): InetAddress? {
        val now = SystemClock.elapsedRealtime()
        return links.values.firstOrNull { !it.closed && it.peerId == peerId && now - it.lastHeard < Protocol.LINK_TIMEOUT_MS }
            ?.address?.address
    }

    /** Which phone is at [addr] on the group subnet, if we know. */
    fun peerAt(addr: InetAddress?): Int? =
        links.values.firstOrNull { !it.closed && it.address.address == addr && it.peerId != 0 }?.peerId

    inner class WifiLink(val address: InetSocketAddress) : MeshLink(LinkKind.WIFI) {
        override fun send(frame: ByteArray, droppable: Boolean) {
            val s = socket ?: return
            try {
                s.send(DatagramPacket(frame, frame.size, address))
            } catch (_: IOException) {
                // transient; the router times the link out if it's really gone
            }
        }

        override fun close() {
            closed = true
            links.remove(address, this)
        }
    }

    private fun open(st: LinkState.Connected) {
        if (socket != null) return
        val sock = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(Protocol.UDP_PORT))
            }
        } catch (e: IOException) {
            Log.e(TAG, "Wi-Fi mesh socket failed", e)
            return
        }
        socket = sock
        Log.i(TAG, "Wi-Fi Direct group up (owner=${st.isGroupOwner}), meshing over it")
        session = scope.launch {
            launch { receiveLoop(sock) }
            val targets = buildList {
                add(InetSocketAddress(InetAddress.getByName(GROUP_BROADCAST), Protocol.UDP_PORT))
                if (!st.isGroupOwner) add(InetSocketAddress(st.groupOwner, Protocol.UDP_PORT))
            }
            while (isActive) {
                val beacon = router.beaconFrame()
                for (t in targets) runCatching { sock.send(DatagramPacket(beacon, beacon.size, t)) }
                delay(Protocol.HELLO_INTERVAL_MS)
            }
        }
    }

    private fun receiveLoop(sock: DatagramSocket) {
        val buf = ByteArray(4096)
        val dp = DatagramPacket(buf, buf.size)
        while (!sock.isClosed) {
            try {
                dp.length = buf.size
                sock.receive(dp)
            } catch (e: IOException) {
                break // closed
            }
            if (Frame.originOf(buf, 0, dp.length) == router.myId) continue // our own broadcast
            val from = dp.socketAddress as? InetSocketAddress ?: continue
            val link = links[from] ?: WifiLink(from).also {
                links[from] = it
                router.linkUp(it)
            }
            router.receive(link, buf, 0, dp.length)
        }
    }

    private fun closeAll() {
        session?.cancel()
        session = null
        runCatching { socket?.close() }
        socket = null
        links.values.toList().forEach {
            it.close()
            router.linkDown(it)
        }
    }

    private companion object {
        const val TAG = "WifiLinks"
        /** Android always puts Wi-Fi Direct groups on 192.168.49.0/24. */
        const val GROUP_BROADCAST = "192.168.49.255"
    }
}
