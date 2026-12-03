package com.meshcall.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {

    private fun frame(type: FrameType, payload: ByteArray, origin: Int = 0x12345678): Frame {
        val bytes = Frame.encode(type, Protocol.DEFAULT_TTL, origin, 42, Frame.BROADCAST, payload)
        // Decode from the middle of a bigger buffer, the way transports hand frames over.
        val buf = ByteArray(bytes.size + 7)
        System.arraycopy(bytes, 0, buf, 5, bytes.size)
        return Frame.decode(buf, 5, bytes.size)!!
    }

    @Test
    fun frameHeaderRoundTrips() {
        val f = frame(FrameType.AUDIO, byteArrayOf(9, 8, 7), origin = -5)
        assertEquals(FrameType.AUDIO, f.type)
        assertEquals(Protocol.DEFAULT_TTL, f.ttl)
        assertEquals(-5, f.origin)
        assertEquals(42, f.seq)
        assertEquals(3, f.payloadLength)
        assertEquals(-5, Frame.originOf(Frame.encode(FrameType.HELLO, 1, -5, 1, 0, ByteArray(0)), 0, Frame.HEADER_SIZE))
        assertNull(Frame.decode(ByteArray(10), 0, 10))
    }

    @Test
    fun inviteRoundTripsWithWifiGroup() {
        val g = WifiGroup(3, 77, "DIRECT-mc-abcdefgh", "passphrase123456")
        val inv = InviteMsg(99, "Sam", listOf(MemberRef(1, "Alex"), MemberRef(2, "Kim")), g, rejoin = true)
        assertEquals(inv, InviteMsg.decode(frame(FrameType.INVITE, inv.encode())))
        val noWifi = inv.copy(wifi = null, rejoin = false)
        assertEquals(noWifi, InviteMsg.decode(frame(FrameType.INVITE, noWifi.encode())))
    }

    @Test
    fun presenceReplyLeaveNodeInfoRoundTrip() {
        val p = PresenceMsg(5, "Ana", listOf(MemberRef(-1, "Bo")), null)
        assertEquals(p, PresenceMsg.decode(frame(FrameType.PRESENCE, p.encode())))
        val r = ReplyMsg(5, ReplyCode.BUSY)
        assertEquals(r, ReplyMsg.decode(frame(FrameType.REPLY, r.encode())))
        assertEquals(LeaveMsg(5), LeaveMsg.decode(frame(FrameType.LEAVE, LeaveMsg(5).encode())))
        val n = NodeInfo("Phone-ÄB", listOf(1, 2, -3))
        assertEquals(n, NodeInfo.decode(frame(FrameType.HELLO, n.encode())))
    }

    @Test
    fun audioDecodesInPlace() {
        val opus = ByteArray(80) { it.toByte() }
        val f = frame(FrameType.AUDIO, AudioMsg.encode(7, 0xFFFF, opus, 60))
        val a = AudioMsg.decode(f)!!
        assertEquals(7, a.callId)
        assertEquals(0xFFFF, a.seq)
        assertEquals(60, a.opusLength)
        assertArrayEquals(opus.copyOf(60), f.data.copyOfRange(a.opusOffset, a.opusOffset + a.opusLength))
    }

    @Test
    fun truncatedPayloadsAreRejected() {
        val bytes = InviteMsg(1, "Sam", emptyList(), null, false).encode()
        assertNull(InviteMsg.decode(frame(FrameType.INVITE, bytes.copyOf(bytes.size - 1))))
    }

    @Test
    fun newerWifiGroupWins() {
        val a = WifiGroup(1, 10, "DIRECT-a", "12345678")
        val b = WifiGroup(2, 99, "DIRECT-b", "12345678")
        val c = WifiGroup(2, 50, "DIRECT-c", "12345678")
        assertTrue(b.beats(a))
        assertTrue(c.beats(b)) // same epoch: lower owner id wins
        assertFalse(a.beats(c))
        assertTrue(a.beats(null))
    }

    @Test
    fun longNamesAreCutOnCharacterBoundaries() {
        val n = NodeInfo("ÄÄÄÄÄÄÄÄÄÄÄÄÄÄÄÄÄÄÄÄ", emptyList()) // 40 bytes in UTF-8
        assertEquals("ÄÄÄÄÄÄÄÄÄÄÄÄ", NodeInfo.decode(frame(FrameType.HELLO, n.encode()))!!.name) // 24 bytes
    }
}
