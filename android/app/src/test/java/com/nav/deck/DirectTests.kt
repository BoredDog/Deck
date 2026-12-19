package com.nav.deck

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Base64

/** The direct same-Wi-Fi link (docs/sync.md "Direct link"). The Mac's DirectTests.swift checks the same vectors. */
class DirectTests {
    private val k = ByteArray(32) { it.toByte() }
    private val challenge = ByteArray(32) { 1 }
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test fun testVectorsFromDocs() {
        assertEquals("76c6190475f9f21da2371715be66bcb2dea1d05faf983dad93e3c43b271e5399", hex(Direct.key(k)))
        assertEquals("Deck c15571d3", Direct.serviceName(k))
        val s = Direct.session(k, challenge)
        assertEquals("3ab085d220f49e8e1045b5d53e95c09bd95157d3bbadce8e12f780f6eec28659", hex(s))
        val hello = Direct.seal("""{"type":"hello"}""".toByteArray(), 0, s, "p2m", nonce = ByteArray(12) { 7 })
        assertEquals("BwcHBwcHBwcHBwcHsdgiKmSCLbDIA/AKnIsCWMV9cqhaMVmRxhrRc7QynONoRQbuojQ69A==", Base64.getEncoder().encodeToString(hello))
        val ok = Base64.getDecoder().decode("CQkJCQkJCQkJCQkJru2Us541wuqpP9j4zEyzsrErVlc4IQc754QcIgrmEEf7/jerPA==")
        assertArrayEquals("""{"type":"ok"}""".toByteArray(), Direct.open(ok, 0, s, "m2p"))
    }

    @Test fun openRejects() {
        val s = Direct.session(k, challenge)
        val blob = Direct.seal("{}".toByteArray(), 3, s, "m2p")
        assertArrayEquals("{}".toByteArray(), Direct.open(blob, 3, s, "m2p"))
        assertNull("replayed or skipped", Direct.open(blob, 4, s, "m2p"))
        assertNull("reflected", Direct.open(blob, 3, s, "p2m"))
        assertNull("another connection", Direct.open(blob, 3, Direct.session(k, ByteArray(32) { 2 }), "m2p"))
        val tampered = blob.copyOf().also { it[15] = (it[15].toInt() xor 1).toByte() }
        assertNull(Direct.open(tampered, 3, s, "m2p"))
        assertNull(Direct.open(blob.copyOf(10), 3, s, "m2p"))
        assertArrayEquals(byteArrayOf(0, 0, 0, 3, 1, 2, 3), Direct.frame(byteArrayOf(1, 2, 3)))
    }

    @Test fun sessionCountsBothWays() {
        val phone = DirectSession(k, challenge)
        val s = Direct.session(k, challenge)
        val first = phone.send(JSONObject().put("type", "hello"))
        val second = phone.send(JSONObject().put("type", "ping"))
        assertEquals(first.size - 4, java.nio.ByteBuffer.wrap(first).int)
        assertNotNull(Direct.open(first.copyOfRange(4, first.size), 0, s, "p2m"))
        assertNotNull(Direct.open(second.copyOfRange(4, second.size), 1, s, "p2m"))
        // From the Mac: in order only.
        val m0 = Direct.seal("""{"type":"ok"}""".toByteArray(), 0, s, "m2p")
        val m1 = Direct.seal("""{"type":"state","access":false}""".toByteArray(), 1, s, "m2p")
        assertNull(phone.receive(m1))
        assertEquals("ok", phone.receive(m0)!!.getString("type"))
        assertNull("the same frame again", phone.receive(m0))
        assertEquals(false, phone.receive(m1)!!.getBoolean("access"))
    }

    @Test fun padTapsMovesAndScrolls() {
        val out = mutableListOf<JSONObject>()
        val pad = Pad(slop = 10f, density = 2f) { out += it }
        pad.down(0); pad.move(1, 2f, 0f); pad.up(100)
        assertEquals(listOf("move", "click"), out.map { it.getString("type") })
        assertEquals("left", out.last().getString("button"))
        out.clear()

        pad.down(0); pad.move(2, 1f, 1f); pad.up(150)
        assertEquals("right", out.single { it.getString("type") == "click" }.getString("button"))
        out.clear()

        // Two fingers dragging: scroll in whole pixels, the pointer stays put, no click.
        pad.down(0)
        repeat(10) { pad.move(2, 0f, -4f) }
        pad.move(1, 0f, -4f)   // one finger lifted first: still not a move
        pad.up(500)
        assertEquals(setOf("scroll"), out.map { it.getString("type") }.toSet())
        assertEquals(-30, out.sumOf { it.getInt("dy") })

        out.clear()
        pad.down(0); pad.move(1, 40f, 0f); pad.up(100)
        assertEquals(listOf("move"), out.map { it.getString("type") })
        assert(out[0].getDouble("dx") > 20.0) { "a quick move goes further" }
        out.clear()
        pad.down(0); pad.up(900)
        assertEquals("a long press isn't a click", 0, out.size)
    }

    @Test fun typing() {
        assertEquals(0 to "h", typeDiff("", "h"))
        assertEquals(0 to "lo", typeDiff("hel", "hello"))
        assertEquals(1 to "", typeDiff("hello", "hell"))
        assertEquals(2 to "he ", typeDiff("teh", "the "))
        assertEquals(1 to "", typeDiff("hi 👍", "hi "))
        assertEquals(1 to "👎", typeDiff("hi 👍", "hi 👎"))
    }

    @Test fun slidesOpsAreStaleAfterTenMinutes() {
        val o = Sync.slides("next")
        assertEquals("slides.next", o.getString("type"))
        assert(!Sync.stale(o, o.getLong("at") + 60_000))
        assert(Sync.stale(o, o.getLong("at") + 601_000))
    }
}
