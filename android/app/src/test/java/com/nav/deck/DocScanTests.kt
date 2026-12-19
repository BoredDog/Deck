package com.nav.deck

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.io.path.createTempDirectory

class DocScanTests {
    private val page = floatArrayOf(100f, 80f, 540f, 60f, 560f, 420f, 80f, 400f) // TL TR BR BL in a 640×480 frame
    private fun det(q: FloatArray, score: Float = 0.9f, vis: Float = 1f) = Detection(score, q, FloatArray(4) { vis })

    @Test fun letterbox() {
        val l = DocGeom.letterbox(640, 480)
        assertEquals(0.5f, l.scale, 1e-6f); assertEquals(0, l.padLeft); assertEquals(40, l.padTop)
        val p = DocGeom.letterbox(480, 640)
        assertEquals(40, p.padLeft); assertEquals(0, p.padTop)
        // 1000×333: new height 107 (rounded), pad (320 − 107) / 2 − 0.1 = 106.4 → 106.
        assertEquals(106, DocGeom.letterbox(1000, 333).padTop)
    }

    @Test fun decodeTakesBestRowUnmapsAndOrders() {
        val out = FloatArray(10 * 18)
        for (r in 0 until 10) out[r * 18 + 4] = 0.1f
        val o = 2 * 18
        out[o + 4] = 0.9f
        // Corners in input pixels (x / 2, y / 2 + 40), given TR, BR, BL, TL; BL's visibility is low.
        val given = listOf(270f to 70f, 280f to 250f, 40f to 240f, 50f to 80f)
        val vis = listOf(0.9f, 0.8f, 0.2f, 0.7f)
        given.forEachIndexed { i, (x, y) -> out[o + 6 + i * 3] = x; out[o + 7 + i * 3] = y; out[o + 8 + i * 3] = vis[i] }
        val d = DocGeom.decode(out, DocGeom.letterbox(640, 480))!!
        assertEquals(0.9f, d.score)
        assertArrayEquals(page, d.quad, 1e-3f)
        assertArrayEquals(floatArrayOf(0.7f, 0.9f, 0.8f, 0.2f), d.vis, 1e-6f)
    }

    @Test fun cornerOrder() {
        val shuffled = floatArrayOf(560f, 420f, 100f, 80f, 80f, 400f, 540f, 60f)
        assertArrayEquals(page, DocGeom.ordered(shuffled), 0f)
        // A diamond: left and top tie on x + y; the first clockwise from the top wins, as in the training code.
        assertArrayEquals(floatArrayOf(50f, 0f, 100f, 50f, 50f, 100f, 0f, 50f), DocGeom.ordered(floatArrayOf(50f, 100f, 100f, 50f, 50f, 0f, 0f, 50f)), 0f)
    }

    @Test fun quadValidity() {
        assertTrue(DocGeom.valid(page, 640, 480))
        assertFalse("tiny", DocGeom.valid(floatArrayOf(0f, 0f, 100f, 0f, 100f, 100f, 0f, 100f), 640, 480))
        assertFalse("bow tie", DocGeom.valid(floatArrayOf(0f, 0f, 600f, 400f, 600f, 0f, 0f, 400f), 640, 480))
        assertFalse("concave", DocGeom.valid(floatArrayOf(0f, 0f, 600f, 0f, 300f, 100f, 0f, 400f), 640, 480))
    }

    private fun shift(q: FloatArray, dx: Float, dy: Float = 0f) = FloatArray(8) { q[it] + if (it % 2 == 0) dx else dy }

    @Test fun steadyAfterHalfASecond() {
        val t = CornerTracker()
        assertEquals(Seen.NONE, t.update(det(page, score = 0.25f), 640, 480, 0))
        assertEquals(Seen.MOVING, t.update(det(page), 640, 480, 0))
        for (ms in 100L..400L step 100) assertEquals(Seen.MOVING, t.update(det(page), 640, 480, ms))
        assertEquals(0.8f, t.progress, 1e-6f)
        assertEquals(Seen.STEADY, t.update(det(page), 640, 480, 500))
        assertEquals(1f, t.progress, 0f)
        // The same page with its corners named from TR: matched, not spun.
        val named = FloatArray(8) { page[(it + 2) % 8] }
        assertEquals(Seen.STEADY, t.update(det(named), 640, 480, 600))
        assertArrayEquals(page, t.quad, 1e-3f)
        // 5 px of jitter (0.6% of the diagonal) is smoothed away and stays steady.
        assertEquals(Seen.STEADY, t.update(det(shift(page, 5f)), 640, 480, 700))
    }

    @Test fun jumpsSnapAndSmallMovesAreSmoothed() {
        val t = CornerTracker()
        t.update(det(page), 640, 480, 0)
        t.update(det(shift(page, 20f)), 640, 480, 100) // 2.5% of the diagonal: smoothed (alpha 0.35)
        assertEquals(page[0] + 7f, t.quad!![0], 1e-3f)
        val far = shift(page, 60f) // 7.5%: a new position, followed at once, and the wait starts over
        assertEquals(Seen.MOVING, t.update(det(far), 640, 480, 200))
        assertArrayEquals(far, t.quad, 1e-3f)
        assertEquals(0f, t.progress, 0.21f)
    }

    @Test fun twoDroppedFramesAreForgiven() {
        val t = CornerTracker()
        for (ms in 0L..500L step 100) t.update(det(page), 640, 480, ms)
        assertEquals(Seen.STEADY, t.update(null, 640, 480, 600))
        assertEquals(Seen.STEADY, t.update(null, 640, 480, 700))
        assertEquals(Seen.STEADY, t.update(det(page), 640, 480, 800))
        // Three in a row: the wait starts over, the outline stays for now.
        t.update(null, 640, 480, 900); t.update(null, 640, 480, 1000)
        assertEquals(Seen.MOVING, t.update(null, 640, 480, 1100))
        assertEquals(0f, t.progress, 0f)
        assertEquals(Seen.MOVING, t.update(det(page), 640, 480, 1200))
    }

    @Test fun cutOffMeansACornerAtTheEdge() {
        val t = CornerTracker()
        // The model's visibility output is ignored: a page well inside the frame is never "cut off".
        assertEquals(Seen.MOVING, t.update(det(page, vis = 0.1f), 640, 480, 0))
        val edge = floatArrayOf(5f, 80f, 540f, 60f, 560f, 420f, 80f, 400f) // 5 px from the left edge, 2% of 640 is 12.8
        assertEquals(Seen.CUT_OFF, CornerTracker().update(det(edge), 640, 480, 0))
        assertEquals(Seen.MOVING, CornerTracker().update(det(floatArrayOf(14f, 80f, 540f, 60f, 560f, 420f, 80f, 400f)), 640, 480, 0))
    }

    @Test fun capturedOnceUntilThePageMovesOrLeaves() {
        val t = CornerTracker()
        assertTrue("armed from the start", t.armed)
        for (ms in 0L..500L step 100) t.update(det(page), 640, 480, ms)
        t.captured()
        assertFalse(t.armed)
        // The same page again after the adjust screen, a 5% shift: still not armed.
        t.update(det(page), 640, 480, 5000)
        t.update(det(shift(page, 40f)), 640, 480, 5100)
        assertFalse(t.armed)
        // Moved more than 15% of the diagonal (120 px) from where it was taken: armed again.
        t.update(det(shift(page, 130f)), 640, 480, 5200)
        assertTrue(t.armed)
        t.captured()
        // Gone for 500 ms: armed again, outline cleared.
        for (ms in listOf(6000L, 6100L, 6200L)) t.update(null, 640, 480, ms)
        assertFalse(t.armed)
        assertEquals(Seen.NONE, t.update(null, 640, 480, 6500))
        assertTrue(t.armed)
        assertEquals(null, t.quad)
    }

    @Test fun targetSize() {
        assertEquals(2000 to 1000, DocGeom.targetSize(floatArrayOf(0f, 0f, 2000f, 0f, 2000f, 1000f, 0f, 1000f)))
        // Trapezoid: the longer of each pair of opposite edges.
        assertEquals(1000 to 510, DocGeom.targetSize(floatArrayOf(0f, 0f, 1000f, 0f, 900f, 500f, 100f, 500f)))
        assertEquals(3000 to 1500, DocGeom.targetSize(floatArrayOf(0f, 0f, 6000f, 0f, 6000f, 3000f, 0f, 3000f)))
    }

    @Test fun documentFilter() {
        val white = 0xFFFFFFFF.toInt(); val black = 0xFF000000.toInt()
        fun grey(v: Int) = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        // In shadow (paper 100) and in light (paper 200), paper goes white and ink black.
        val bg = IntArray(4) { grey(if (it % 2 == 0) 100 else 200) }
        val px = intArrayOf(grey(100), grey(200), grey(20), grey(40))
        val bw = px.copyOf().also { DocFilter.apply(it, 2, 2, bg, 2, 2, true) }
        assertArrayEquals(intArrayOf(white, white, black, black), bw)
        DocFilter.apply(px, 2, 2, bg, 2, 2, false)
        assertArrayEquals(intArrayOf(white, white, black, black), px)
        // The background drops a dot of ink.
        val small = IntArray(25) { if (it == 12) grey(10) else grey(200) }
        assertTrue(DocFilter.background(small, 5, 5).all { it == grey(200) })
    }

    @Test fun pdfEmbedsJpegsOnA4() {
        val dir = createTempDirectory().toFile()
        val a = File(dir, "a.jpg").apply { writeBytes(byteArrayOf(-1, -40, 1, 2, 3, -1, -39)) }
        val b = File(dir, "b.jpg").apply { writeBytes(byteArrayOf(-1, -40, 9, -1, -39)) }
        val out = ByteArrayOutputStream()
        JpegPdf.write(out, listOf(a, b)) { if (it == a) 1000 to 1400 else 2000 to 1000 }
        val bytes = out.toByteArray()
        val pdf = String(bytes, Charsets.ISO_8859_1)
        assertTrue(pdf.startsWith("%PDF-1.4"))
        assertTrue(pdf.contains("/Count 2"))
        assertTrue(pdf.contains("/MediaBox [0 0 595 842]") && pdf.contains("/MediaBox [0 0 842 595]"))
        assertTrue(pdf.contains("/Filter /DCTDecode /Length 7"))
        // Portrait page: 1000×1400 fits by width (0.595), centred vertically.
        assertTrue(pdf.contains("q 595.00 0 0 833.00 0.00 4.50 cm /Im Do Q"))
        // Every xref offset points at its object, and startxref at the table.
        val xref = pdf.substringAfterLast("startxref\n").substringBefore("\n").toInt()
        assertTrue(pdf.startsWith("xref", xref))
        val offsets = pdf.substring(xref).lines().drop(3).takeWhile { it.endsWith(" n ") }.map { it.take(10).toInt() }
        assertEquals(2 + 2 * 3, offsets.size)
        offsets.forEachIndexed { i, o -> assertTrue(pdf.startsWith("${i + 1} 0 obj", o)) }
        dir.deleteRecursively()
    }

    @Test fun trainingLabel() {
        val q = floatArrayOf(100f, 50f, 300f, 50f, 300f, 250f, 100f, 250f)
        assertEquals(
            "0 0.500000 0.300000 0.500000 0.400000 0.250000 0.100000 2 0.750000 0.100000 2 0.750000 0.500000 2 0.250000 0.500000 2",
            TrainPlan.label(q, 400, 500),
        )
        // Corners outside the picture are clipped to it.
        assertTrue(TrainPlan.label(floatArrayOf(-10f, 0f, 500f, 0f, 400f, 500f, 0f, 500f), 400, 500).startsWith("0 0.500000 0.500000 1.000000 1.000000 0.000000"))
        // 1% of a 400×500 diagonal is 6.4 px.
        assertFalse(TrainPlan.corrected(q, q.copyOf().also { it[0] += 5f }, 400, 500))
        assertTrue(TrainPlan.corrected(q, q.copyOf().also { it[5] += 10f }, 400, 500))
        assertEquals(listOf(2L, 1L), TrainPlan.prune(listOf(1L, 5L, 2L, 4L, 3L), keep = 3))
    }
}
