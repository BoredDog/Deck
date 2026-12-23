package com.nav.deck

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NearTests {
    private val k = ByteArray(32) { it.toByte() }
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test fun tokenVectorsFromDocs() {
        assertEquals("cb390ed310f0dc465ae175f7b4fbaaf9eef38cc17ec51098abebf608931bc9ab", hex(Near.key(k)))
        assertEquals("202facd78d3743c0", hex(Near.token(k, 2_944_000)))
        assertEquals("05c1c204e6a2d080", hex(Near.token(k, 2_944_001)))
        assertEquals(2_944_000L, Near.window(2_944_000L * 600_000 + 599_999))
    }

    private val ALL = 1
    private val PRIORITY = 2
    private val ALARMS = 4

    @Test fun dndOnlyUndoesWhatDeckDid() {
        // Focus starts with DND off: Deck turns it on and owns it; focus ends: back off.
        assertEquals(PRIORITY to "on", Quiet.step(true, ALL, null))
        assertEquals(null to "on", Quiet.step(true, PRIORITY, "on"))
        assertEquals(ALL to null, Quiet.step(false, PRIORITY, "on"))
        // DND already on (yours): left alone, and not turned off when focus ends.
        assertEquals(null to "left", Quiet.step(true, PRIORITY, null))
        assertEquals(null to null, Quiet.step(false, PRIORITY, "left"))
        // You turned Deck's DND off mid-focus: it stays off for the rest of the session.
        assertEquals(null to "left", Quiet.step(true, ALL, "on"))
        assertEquals(null to "left", Quiet.step(true, ALL, "left"))
        // You switched to another mode: yours now, kept when focus ends.
        assertEquals(null to null, Quiet.step(false, ALARMS, "on"))
        assertEquals(null to null, Quiet.step(false, ALL, null))
    }

    @Test fun macQuietButtonOnlyTurnsOffDeckDnd() {
        assertEquals(PRIORITY to "manual", Quiet.remoteStep(true, ALL, null))
        assertEquals(null to "manual", Quiet.remoteStep(true, PRIORITY, "on"))   // focus's DND now outlasts focus
        assertEquals(null, Quiet.remoteStep(true, PRIORITY, null))               // already on (yours): nothing
        assertEquals(ALL to "left", Quiet.remoteStep(false, PRIORITY, "manual"))
        assertEquals(ALL to "left", Quiet.remoteStep(false, PRIORITY, "on"))
        assertEquals(null, Quiet.remoteStep(false, PRIORITY, null))              // yours: left on
        assertEquals(null, Quiet.remoteStep(false, ALARMS, "manual"))            // you changed it: yours
        // The focus sync keeps a manual DND through and after focus, and lets go once you change it.
        assertEquals(null to "manual", Quiet.step(true, PRIORITY, "manual"))
        assertEquals(null to "manual", Quiet.step(false, PRIORITY, "manual"))
        assertEquals(null to "left", Quiet.step(true, ALL, "manual"))
        assertEquals(null to null, Quiet.step(false, ALL, "manual"))
        assertEquals(null to null, Quiet.step(false, ALL, "left"))
    }

    @Test fun focusingNeedsARunningFocusPhase() {
        val f = Focus(running = true, paused = false, phase = "focus", remaining = 600, todayMinutes = 0, streak = 0, gotAt = 1_000)
        assertTrue(Quiet.focusing(f, 2_000))
        assertFalse(Quiet.focusing(f, 1_000 + 601_000)) // ran out with no snapshot since
        assertFalse(Quiet.focusing(f.copy(paused = true), 2_000))
        assertFalse(Quiet.focusing(f.copy(phase = "rest"), 2_000))
        assertFalse(Quiet.focusing(f.copy(running = false), 2_000))
        assertFalse(Quiet.focusing(null, 2_000))
    }

    @Test fun snapshotCarriesNear() {
        assertTrue(Snapshot.parse("""{"at":1,"near":true}""").near)
        assertFalse(Snapshot.parse("""{"at":1}""").near)
    }

    @Test fun lockAndLookFromAnywhere() {
        assertTrue(Snapshot.parse("""{"at":1,"locked":true}""").locked)
        assertFalse(Snapshot.parse("""{"at":1}""").locked)
        val lock = Sync.macLock(); val look = Sync.macLook()
        assertEquals("mac.lock", lock.getString("type")); assertEquals("mac.look", look.getString("type"))
        val now = lock.getLong("at")
        assertFalse(Sync.stale(lock, now + 60_000))
        assertTrue("a lock that couldn't go out for 10 minutes is dropped", Sync.stale(look, now + 601_000))
    }
}
