package com.meshcall.mesh

import com.meshcall.core.Frame
import com.meshcall.core.FrameType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Simulated phones wired together with in-memory links; frames are delivered in send order. */
class MeshRouterTest {

    private class Net {
        val queue = ArrayDeque<Pair<FakeLink, ByteArray>>()
        val routers = mutableListOf<MeshRouter>()
        /** (receiver, origin, seq) -> how many times it was delivered to the app. */
        val delivered = HashMap<Triple<Int, Int, Int>, Int>()
        var sends = 0

        inner class FakeLink(val owner: MeshRouter) : MeshLink(LinkKind.BLE) {
            lateinit var other: FakeLink
            override fun send(frame: ByteArray, droppable: Boolean) {
                if (closed || other.closed) return
                sends++
                queue.addLast(other to frame)
            }
            override fun close() {
                closed = true
            }
        }

        fun phone(id: Int): MeshRouter = MeshRouter(id, { "P$id" }, autoTick = false).also { r ->
            r.addHandler { f -> delivered.merge(Triple(r.myId, f.origin, f.seq), 1, Int::plus) }
            routers += r
        }

        fun connect(a: MeshRouter, b: MeshRouter): Pair<FakeLink, FakeLink> {
            val la = FakeLink(a)
            val lb = FakeLink(b)
            la.other = lb
            lb.other = la
            a.linkUp(la)
            b.linkUp(lb)
            pump()
            return la to lb
        }

        fun cut(link: Pair<FakeLink, FakeLink>) {
            link.first.close()
            link.second.close()
            link.first.owner.linkDown(link.first)
            link.second.owner.linkDown(link.second)
        }

        fun pump() {
            while (queue.isNotEmpty()) {
                val (to, frame) = queue.removeFirst()
                if (!to.closed) to.owner.receive(to, frame, 0, frame.size)
            }
        }

        /** A few rounds of hellos + announcements so everyone knows their neighbours' neighbours. */
        fun settle(rounds: Int = 5) = repeat(rounds) {
            routers.forEach { it.tick() }
            pump()
        }

        fun deliveriesOf(origin: Int): Map<Int, Int> =
            delivered.filterKeys { it.second == origin }.entries.groupBy({ it.key.first }, { it.value }).mapValues { it.value.sum() }
    }

    private val payload = byteArrayOf(1, 2, 3)

    @Test
    fun lineRelaysToTheFarEndExactlyOnce() {
        val net = Net()
        val p = (1..6).map { net.phone(it) }
        p.zipWithNext().forEach { (a, b) -> net.connect(a, b) }
        net.settle()

        p[0].broadcast(FrameType.PRESENCE, payload)
        net.pump()

        assertEquals((2..6).associateWith { 1 }, net.deliveriesOf(1))
    }

    @Test
    fun fullMeshNeedsNoRelaying() {
        val net = Net()
        val p = (1..6).map { net.phone(it) }
        for (i in p.indices) for (j in i + 1 until p.size) net.connect(p[i], p[j])
        net.settle()

        net.sends = 0
        p[0].broadcast(FrameType.AUDIO, payload, droppable = true)
        net.pump()

        assertEquals((2..6).associateWith { 1 }, net.deliveriesOf(1))
        assertEquals("origin reaches everyone directly; neighbour coverage stops all relays", 5, net.sends)
    }

    @Test
    fun randomMeshesDeliverEverythingExactlyOnce() {
        val rnd = Random(42)
        repeat(200) { trial ->
            val net = Net()
            val n = rnd.nextInt(3, 10)
            val p = (1..n).map { net.phone(it) }
            // Random spanning tree (connected) plus random extra links.
            for (i in 1 until n) net.connect(p[i], p[rnd.nextInt(i)])
            repeat(rnd.nextInt(0, n * 2)) {
                val a = rnd.nextInt(n)
                val b = rnd.nextInt(n)
                if (a != b) net.connect(p[a], p[b])
            }
            net.settle()

            val src = p[rnd.nextInt(n)]
            src.broadcast(FrameType.PRESENCE, payload)
            net.pump()

            val expected = p.filter { it !== src }.associate { it.myId to 1 }
            assertEquals("trial $trial (n=$n)", expected, net.deliveriesOf(src.myId))
        }
    }

    @Test
    fun unicastCrossesHopsAndOnlyTheTargetActsOnIt() {
        val net = Net()
        val p = (1..5).map { net.phone(it) }
        p.zipWithNext().forEach { (a, b) -> net.connect(a, b) }
        net.settle()

        p[0].send(5, FrameType.INVITE, payload)
        net.pump()

        assertEquals(mapOf(5 to 1), net.deliveriesOf(1))
    }

    @Test
    fun trafficFlowsAroundABrokenLink() {
        val net = Net()
        val p = (1..6).map { net.phone(it) }
        val ring = p.indices.map { i -> net.connect(p[i], p[(i + 1) % p.size]) }
        net.settle()

        net.cut(ring[0]) // phone 1 <-> phone 2 walks out of range
        net.settle()
        p[0].broadcast(FrameType.PRESENCE, payload)
        net.pump()

        assertEquals("phone 2 is now reached the long way round", (2..6).associateWith { 1 }, net.deliveriesOf(1))
    }

    @Test
    fun droppedPhoneIsBackAsSoonAsAnyLinkReturns() {
        val net = Net()
        val p = (1..4).map { net.phone(it) }
        net.connect(p[0], p[1])
        net.connect(p[1], p[2])
        val lost = net.connect(p[2], p[3])
        net.settle()

        net.cut(lost) // phone 4 out of range of everyone
        net.settle()
        p[3].broadcast(FrameType.PRESENCE, payload)
        net.pump()
        assertTrue(net.deliveriesOf(4).isEmpty())

        net.connect(p[3], p[0]) // ...and wanders back, next to a different phone
        net.settle()
        p[3].broadcast(FrameType.PRESENCE, payload)
        net.pump()
        assertEquals((1..3).associateWith { 1 }, net.deliveriesOf(4))
    }

    @Test
    fun knowsHopCountsAndRoutes() {
        val net = Net()
        val p = (1..4).map { net.phone(it) }
        p.zipWithNext().forEach { (a, b) -> net.connect(a, b) }
        net.settle()

        val far = p[0].nodes.value.firstOrNull { it.id == 4 }
        assertNotNull("phone 4 is reachable from phone 1", far)
        assertEquals(3, far!!.hops)
        assertEquals(2, far.via)
        assertEquals("3 hops via P2", far.route)
        assertEquals(1, p[0].nodes.value.first { it.id == 2 }.hops)
    }

    @Test
    fun hopLimitStopsRunawayFrames() {
        val net = Net()
        val p = (1..12).map { net.phone(it) }
        p.zipWithNext().forEach { (a, b) -> net.connect(a, b) }
        net.settle()

        p[0].broadcast(FrameType.PRESENCE, payload)
        net.pump()

        // TTL 8: the origin's frame is relayed 7 times, so phones 2..9 get it and 10..12 don't.
        assertEquals((2..9).associateWith { 1 }, net.deliveriesOf(1))
        assertEquals(Frame.HEADER_SIZE + payload.size, Frame.encode(FrameType.PRESENCE, 8, 1, 1, 0, payload).size)
    }
}
