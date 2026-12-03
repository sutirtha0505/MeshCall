package com.meshcall.mesh

import android.os.SystemClock
import android.util.Log
import com.meshcall.core.Frame
import com.meshcall.core.FrameType
import com.meshcall.core.NodeInfo
import com.meshcall.core.Protocol
import com.meshcall.core.toIdHex
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

enum class LinkKind(val label: String) { WIFI("Wi-Fi"), BLE("Bluetooth") }

/** One direct radio link to a neighbour. Transports (BLE, Wi-Fi) subclass this. */
abstract class MeshLink(val kind: LinkKind) {
    /** Learned from the neighbour's first HELLO. 0 = not yet. */
    @Volatile var peerId: Int = 0
    @Volatile var lastHeard: Long = SystemClock.elapsedRealtime()
    @Volatile var closed = false

    /** Queue one whole frame. [droppable] frames (audio) may be dropped when the link is congested. */
    abstract fun send(frame: ByteArray, droppable: Boolean)

    /** Tear the link down. The transport then calls [MeshRouter.linkDown]. */
    abstract fun close()
}

/** A phone somewhere in the mesh. [via] = the neighbour we reach it through ([id] itself when [hops] == 1). */
data class MeshNode(val id: Int, val name: String, val hops: Int, val via: Int, val viaName: String, val link: LinkKind?) {
    val idHex: String get() = id.toIdHex()

    val route: String
        get() = if (hops <= 1) "Direct · ${link?.label ?: "mesh"}" else "$hops hops via $viaName"
}

/**
 * Flooding mesh router. Every phone relays every frame it hasn't seen before to its other
 * neighbours, so a frame reaches everyone within [Protocol.DEFAULT_TTL] hops along every path that exists.
 *
 * Duplicates are dropped by (origin, seq). To keep the radio quiet, a relay skips neighbours the
 * sender already reached: every phone that handles a frame passes it to all of its own neighbours
 * (minus the ones *its* sender covered), so anyone in the sender's neighbour list gets it anyway.
 * Neighbour lists come from the HELLO every link carries each second.
 *
 * Between two neighbours the freshest Wi-Fi link is used, else Bluetooth.
 */
class MeshRouter(val myId: Int, private val myName: () -> String, autoTick: Boolean = true) {

    private val seq = AtomicInteger(Protocol.randomInt())
    private val links = CopyOnWriteArraySet<MeshLink>()
    private val neighbors = ConcurrentHashMap<Int, Neighbor>()
    private val topology = ConcurrentHashMap<Int, TopoEntry>()
    private val dedup = Dedup()
    private val ticker = Executors.newSingleThreadScheduledExecutor { Thread(it, "MeshRouter") }
    private var ticks = 0L

    private class Neighbor(val id: Int) {
        @Volatile var name = ""
        @Volatile var theirNeighbors: Set<Int> = emptySet()
        @Volatile var lastHello = 0L
        val links = CopyOnWriteArrayList<MeshLink>()
    }

    private class TopoEntry(val name: String, val neighbors: Set<Int>, val seen: Long)

    private val _nodes = MutableStateFlow<List<MeshNode>>(emptyList())
    /** Every phone currently reachable through the mesh, nearest first. */
    val nodes: StateFlow<List<MeshNode>> = _nodes.asStateFlow()

    private val handlers = CopyOnWriteArrayList<(Frame) -> Unit>()

    init {
        if (autoTick) {
            ticker.scheduleWithFixedDelay(::tick, Protocol.HELLO_INTERVAL_MS, Protocol.HELLO_INTERVAL_MS, TimeUnit.MILLISECONDS)
        }
    }

    // ================================================================== transports call these

    fun linkUp(link: MeshLink) {
        if (link.closed) return
        links += link
        link.send(helloFrame(), droppable = false)
    }

    fun linkDown(link: MeshLink) {
        link.closed = true
        if (!links.remove(link)) return
        val id = link.peerId
        val n = neighbors[id] ?: return
        n.links.remove(link)
        if (n.links.isEmpty()) {
            neighbors.remove(id)
            Log.i(TAG, "Neighbour ${n.name} (${id.toIdHex()}) gone")
        }
        recompute()
    }

    /** A whole frame arrived on [link]. Any thread. */
    fun receive(link: MeshLink, buf: ByteArray, off: Int, len: Int) {
        val f = Frame.decode(buf, off, len) ?: return
        if (f.origin == myId) return // our own broadcast came back
        when (f.type) {
            FrameType.BEACON -> {
                // Wi-Fi discovery only. Liveness needs unicast HELLOs, so a one-way link never counts.
                if (link.peerId == 0) link.send(helloFrame(), droppable = false)
                return
            }
            FrameType.HELLO -> {
                link.lastHeard = SystemClock.elapsedRealtime()
                onHello(link, f)
                return
            }
            else -> Unit
        }
        link.lastHeard = SystemClock.elapsedRealtime()
        if (link.peerId == 0) return // must say hello first
        if (!dedup.firstTime(f.origin, f.seq)) return

        if (f.type == FrameType.ANNOUNCE) {
            onAnnounce(f)
        } else if (f.dst == Frame.BROADCAST || f.dst == myId) {
            for (h in handlers) runCatching { h(f) }.onFailure { Log.e(TAG, "handler failed", it) }
        }
        if (f.dst != myId && f.ttl > 1) relay(f, buf, off, len, from = link.peerId)
    }

    /** Delivered frames (for us or broadcast) other than mesh housekeeping. Called on transport threads; consume synchronously. */
    fun addHandler(handler: (Frame) -> Unit) {
        handlers += handler
    }

    /** The frame Wi-Fi broadcasts so others find us. */
    fun beaconFrame(): ByteArray =
        Frame.encode(FrameType.BEACON, 1, myId, seq.incrementAndGet(), Frame.BROADCAST, ByteArray(0))

    // ================================================================== sending (any thread)

    fun broadcast(type: FrameType, payload: ByteArray, droppable: Boolean = false) {
        val frame = Frame.encode(type, Protocol.DEFAULT_TTL, myId, seq.incrementAndGet(), Frame.BROADCAST, payload)
        for (n in neighbors.values) bestLink(n)?.send(frame, droppable)
    }

    /** To one phone anywhere in the mesh. Direct if it's a neighbour, else flooded towards it. */
    fun send(dst: Int, type: FrameType, payload: ByteArray) {
        val frame = Frame.encode(type, Protocol.DEFAULT_TTL, myId, seq.incrementAndGet(), dst, payload)
        val direct = neighbors[dst]?.let { bestLink(it) }
        if (direct != null) {
            direct.send(frame, droppable = false)
        } else {
            for (n in neighbors.values) bestLink(n)?.send(frame, droppable = false)
        }
    }

    fun node(id: Int): MeshNode? = _nodes.value.firstOrNull { it.id == id }

    fun isReachable(id: Int): Boolean = node(id) != null

    // ================================================================== internals

    private fun relay(f: Frame, buf: ByteArray, off: Int, len: Int, from: Int) {
        val out = buf.copyOfRange(off, off + len)
        out[Frame.TTL_OFFSET] = (f.ttl - 1).toByte()
        val droppable = f.type == FrameType.AUDIO

        if (f.dst != Frame.BROADCAST) {
            val direct = neighbors[f.dst]?.let { bestLink(it) }
            if (direct != null) {
                direct.send(out, droppable)
                return
            }
        }

        val now = SystemClock.elapsedRealtime()
        val covered = HashSet<Int>()
        neighbors[from]?.takeIf { now - it.lastHello < Protocol.LINK_FRESH_MS + 500 }?.let { covered += it.theirNeighbors }
        neighbors[f.origin]?.takeIf { now - it.lastHello < Protocol.LINK_FRESH_MS + 500 }?.let { covered += it.theirNeighbors }
        for (n in neighbors.values) {
            if (n.id == from || n.id == f.origin || n.id in covered) continue
            bestLink(n)?.send(out, droppable)
        }
    }

    private fun onHello(link: MeshLink, f: Frame) {
        val info = NodeInfo.decode(f) ?: return
        if (link.peerId != f.origin) link.peerId = f.origin
        val n = neighbors.getOrPut(f.origin) { Neighbor(f.origin) }
        val isNew = n.links.isEmpty()
        if (link !in n.links) n.links += link
        n.name = info.name
        n.theirNeighbors = info.neighbors.toSet()
        n.lastHello = SystemClock.elapsedRealtime()
        if (isNew) {
            Log.i(TAG, "Neighbour ${info.name} (${f.origin.toIdHex()}) via ${link.kind}")
            recompute()
            announce() // tell the mesh right away instead of on the next tick
        }
    }

    private fun onAnnounce(f: Frame) {
        val info = NodeInfo.decode(f) ?: return
        val isNew = topology[f.origin] == null
        topology[f.origin] = TopoEntry(info.name, info.neighbors.toSet(), SystemClock.elapsedRealtime())
        if (isNew) recompute()
    }

    private fun helloFrame(): ByteArray = Frame.encode(
        FrameType.HELLO, 1, myId, seq.incrementAndGet(), Frame.BROADCAST,
        NodeInfo(myName(), neighbors.keys.toList()).encode(),
    )

    private fun announce() =
        broadcast(FrameType.ANNOUNCE, NodeInfo(myName(), neighbors.keys.toList()).encode())

    private fun bestLink(n: Neighbor): MeshLink? {
        val now = SystemClock.elapsedRealtime()
        val alive = n.links.filter { !it.closed }
        return alive.filter { now - it.lastHeard < Protocol.LINK_FRESH_MS }.minByOrNull { it.kind.ordinal }
            ?: alive.maxByOrNull { it.lastHeard }
    }

    /** Hellos, link timeouts, announcements. Runs every second (tests call it by hand). */
    internal fun tick() {
        try {
            val now = SystemClock.elapsedRealtime()
            ticks++
            for (link in links) {
                if (now - link.lastHeard > Protocol.LINK_TIMEOUT_MS) {
                    Log.i(TAG, "${link.kind} link to ${link.peerId.toIdHex()} timed out")
                    link.close()
                    linkDown(link)
                } else {
                    link.send(helloFrame(), droppable = false)
                }
            }
            if (ticks % (Protocol.ANNOUNCE_INTERVAL_MS / Protocol.HELLO_INTERVAL_MS) == 0L) announce()
            topology.entries.removeIf { now - it.value.seen > Protocol.NODE_TIMEOUT_MS }
            recompute()
        } catch (t: Throwable) {
            Log.e(TAG, "tick failed", t)
        }
    }

    /** Breadth-first search over neighbour lists: who's reachable, how many hops, through whom. */
    @Synchronized
    private fun recompute() {
        val me = myId
        val dist = HashMap<Int, Int>()
        val firstHop = HashMap<Int, Int>()
        val queue = ArrayDeque<Int>()
        for (id in neighbors.keys) {
            dist[id] = 1
            firstHop[id] = id
            queue += id
        }
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            val next = neighbors[cur]?.theirNeighbors?.takeIf { it.isNotEmpty() } ?: topology[cur]?.neighbors ?: continue
            for (nb in next) {
                if (nb == me || nb in dist) continue
                dist[nb] = dist.getValue(cur) + 1
                firstHop[nb] = firstHop.getValue(cur)
                queue += nb
            }
        }
        fun nameOf(id: Int) = neighbors[id]?.name?.takeIf { it.isNotEmpty() } ?: topology[id]?.name
        _nodes.value = dist.mapNotNull { (id, hops) ->
            val name = nameOf(id) ?: return@mapNotNull null // not announced yet
            val via = firstHop.getValue(id)
            MeshNode(id, name, hops, via, nameOf(via) ?: via.toIdHex(), neighbors[id]?.let { bestLink(it)?.kind })
        }.sortedWith(compareBy<MeshNode> { it.hops }.thenBy { it.name.lowercase() })
    }

    /** Remembers recently seen (origin, seq) pairs. ~8k frames is many seconds of a busy call. */
    private class Dedup {
        private val seen = object : LinkedHashMap<Long, Unit>(4096, 0.75f, false) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Unit>?) = size > 8192
        }

        @Synchronized
        fun firstTime(origin: Int, seq: Int): Boolean {
            val key = (origin.toLong() shl 32) or (seq.toLong() and 0xFFFFFFFFL)
            if (seen.containsKey(key)) return false
            seen[key] = Unit
            return true
        }
    }

    private companion object {
        const val TAG = "MeshRouter"
    }
}
