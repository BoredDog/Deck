package com.nav.deck

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** Deck Drop (docs/sync.md "Deck Drop"). The Mac's DropTests.swift checks the same vector. */
class DropTests {
    private val k = ByteArray(32) { it.toByte() }
    private val tid = "0123456789abcdef0123456789abcdef"
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test fun vectorFromDocs() {
        val key = DropCrypto.key(k)
        assertEquals("72946d21a35abc9c867c0ee4e90a527bd8f14cdb6f5f193e531ba16cdf95bc28", hex(key))
        val blob = DropCrypto.seal("Deck Drop".toByteArray(), 1, tid, key, nonce = ByteArray(12) { 7 })
        assertEquals("BwcHBwcHBwcHBwcHSVbcCeK5CwbTZFEZZax6giSS3wmgpwX9HA==", Base64.getEncoder().encodeToString(blob))
        assertArrayEquals("Deck Drop".toByteArray(), DropCrypto.open(blob, 1, tid, key))
    }

    @Test fun openRejects() {
        val key = DropCrypto.key(k)
        val blob = DropCrypto.seal("abcdef".toByteArray(), 2, tid, key, len = 3)
        assertArrayEquals("only the first len bytes", "abc".toByteArray(), DropCrypto.open(blob, 2, tid, key))
        assertNull("reordered", DropCrypto.open(blob, 3, tid, key))
        assertNull("another transfer", DropCrypto.open(blob, 2, tid.reversed(), key))
        assertNull("the mailbox key isn't the drop key", DropCrypto.open(blob, 2, tid, Mailbox.enc(k)))
        assertNull(DropCrypto.open(blob.copyOf().also { it[13] = (it[13].toInt() xor 1).toByte() }, 2, tid, key))
    }

    @Test fun sizes() {
        val p = DropCrypto.PIECE.toLong()
        assertEquals(1, DropCrypto.pieces(0))
        assertEquals(28, DropCrypto.sealedSize(0))
        // The server's MAX_TRANSFER counts the sealed size: just under 16 GiB of file fits, 16 GiB doesn't.
        assertTrue(DropCrypto.relayable((16L shl 30) - (1L shl 20)))
        assertFalse(DropCrypto.relayable(16L shl 30))
        assertEquals(p + 28, DropCrypto.sealedSize(p))
        assertEquals(p + 1 + 56, DropCrypto.sealedSize(p + 1))
        assertEquals(5, DropCrypto.plainLength(1, p + 5))
        assertEquals(2 * (p + 28), DropCrypto.sealedOffset(2))
        assertTrue("one piece fits the server's 8 MiB body", DropCrypto.sealedSize(p) < 8 shl 20)
    }

    @Test fun ids() {
        assertTrue(DropCrypto.validTransfer(tid))
        for (bad in listOf("", tid.uppercase(), tid + "0", tid.dropLast(1), "../" + tid.drop(3), tid.dropLast(1) + "/")) assertFalse(bad, DropCrypto.validTransfer(bad))
        assertTrue(DropCrypto.validOffer("6f1c2d3e-4a5b-4c6d-8e9f-0a1b2c3d4e5f"))
        assertFalse(DropCrypto.validOffer("../../x"))
        assertFalse(DropCrypto.validOffer("6F1C2D3E-4A5B-4C6D-8E9F-0A1B2C3D4E5F"))
    }

    @Test fun chunkFitsADirectFrame() {
        val s = DirectSession(k, ByteArray(32) { 1 })
        val frame = s.send(JSONObject().put("type", "chunk").put("data", Base64.getEncoder().encodeToString(ByteArray(DropCrypto.CHUNK) { -1 })))
        assertTrue(frame.size - 4 <= Direct.MAX_FRAME)
    }

    @Test fun incomingNames() {
        assertEquals("evil.plist", BackupPlan.segment(".evil.plist"))
        assertFalse(BackupPlan.segment("../../.evil.plist").let { it.contains('/') || it.startsWith(".") })
        assertFalse(BackupPlan.segment("a/b\\c.pdf").contains('/'))
        assertFalse(BackupPlan.segment("a/b\\c.pdf").contains('\\'))
        assertFalse(BackupPlan.segment("..").startsWith("."))
    }
}
