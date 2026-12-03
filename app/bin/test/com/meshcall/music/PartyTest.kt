package com.meshcall.music

import com.meshcall.core.Frame
import com.meshcall.core.FrameType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class PartyTest {

    private fun frame(type: FrameType, payload: ByteArray): Frame {
        val raw = Frame.encode(type, 8, 1, 1, 0, payload)
        return Frame.decode(raw, 0, raw.size)!!
    }

    @Test
    fun clockOffsetFromSymmetricTrips() {
        val c = ClockSync()
        assertNull(c.offset)
        // Host clock is 10_000 ms ahead; 40 ms each way.
        c.add(t0 = 1_000, hostTime = 11_040, t1 = 1_080)
        assertEquals(10_000L, c.offset)
    }

    /** Mesh delays are uneven (BLE hops, retries). The fastest round trip bounds the error to ±rtt/2. */
    @Test
    fun clockOffsetPicksTheFastestRoundTrip() {
        val rnd = Random(7)
        val trueOffset = -123_456L
        val c = ClockSync()
        var t = 50_000L
        repeat(12) {
            val up = rnd.nextLong(5, 300)
            val down = rnd.nextLong(5, 300)
            val t0 = t
            val host = t0 + up + trueOffset
            val t1 = t0 + up + down
            c.add(t0, host, t1)
            t += 1_000
        }
        val err = abs(c.offset!! - trueOffset)
        assertTrue("error $err should be within half the best rtt ${c.bestRtt}", err <= c.bestRtt!! / 2 + 1)
    }

    @Test
    fun clockIgnoresNonsense() {
        val c = ClockSync()
        c.add(t0 = 2_000, hostTime = 5, t1 = 1_000) // negative rtt
        c.add(t0 = 0, hostTime = 5, t1 = 60_000) // a minute-long trip
        assertNull(c.offset)
    }

    @Test
    fun stateRoundTrips() {
        val st = PartyWire.State(
            partyId = 42,
            hostName = "Tirth's phone",
            playing = true,
            positionMs = 93_250,
            sampledAt = 123_456_789_012L,
            song = Song("dQw4w9WgXcQ", "500 Miles – Peter, Paul and Mary", "PPM", 168),
            upcoming = listOf(Song("abcdefghijk", "Next", "Someone", 200), Song("bad/../id", "x", "y", 1)),
        )
        val back = PartyWire.decodeState(frame(FrameType.PARTY_STATE, PartyWire.encodeState(st)))!!
        assertEquals(st.copy(upcoming = st.upcoming.take(1)), back) // invalid ids dropped
        assertEquals(42 to 77L, PartyWire.decodePing(frame(FrameType.PARTY_PING, PartyWire.encodePing(42, 77))))
        assertEquals(1L to 2L, PartyWire.decodePong(frame(FrameType.PARTY_PONG, PartyWire.encodePong(1, 2))))
    }
}
