package com.nav.deck

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime

class ScanTests {
    @Test fun defaultName() {
        assertEquals("Scan 18 Dec 18:42", ScanPlan.defaultName(LocalDateTime.of(2026, 12, 18, 18, 42)))
        assertEquals("Scan 3 Jan 09:05", ScanPlan.defaultName(LocalDateTime.of(2027, 1, 3, 9, 5)))
    }

    @Test fun orderNewestFirstSkippingOthers() {
        // Numeric sort, not text: "999" is older than "1000". Crash leftovers and stray files are skipped.
        assertEquals(listOf("1000", "999", "5"), ScanPlan.order(listOf("5", ".new-1001", "1000", "notes.txt", "999")))
    }

    @Test fun prunesToFifty() {
        val names = (1L..53L).map { "$it" }.shuffled()
        assertEquals(listOf("3", "2", "1"), ScanPlan.prune(names))
        assertEquals(emptyList<String>(), ScanPlan.prune((1L..50L).map { "$it" }))
        assertEquals(emptyList<String>(), ScanPlan.prune(listOf(".new-1", "x")))
    }

    @Test fun sendToMacSizeCheck() {
        assertNull(ScanPlan.sendProblem(6_000_000))
        assertNull(ScanPlan.sendProblem(1))
        assertEquals(ScanPlan.TOO_BIG, ScanPlan.sendProblem(6_000_001))
    }

    @Test fun backupPathAndText() {
        assertEquals("Scans/2026-12-18/Scan 18 Dec 18:42.pdf", ScanPlan.backupPath("Scan 18 Dec 18:42", LocalDate.of(2026, 12, 18), ".pdf"))
        assertEquals("Scans/2026-12-18/Tax_2026.txt", ScanPlan.backupPath("Tax/2026", LocalDate.of(2026, 12, 18), ".txt"))
        assertEquals("one\n\ntwo", ScanPlan.join(listOf(" one \n", "", "two")))
        assertEquals("1 page", ScanPlan.pages(1))
        assertEquals("12 pages", ScanPlan.pages(12))
    }
}
