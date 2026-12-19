package com.nav.deck

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset

class BackupTests {
    private fun item(id: Long, added: Long, taken: Long = 0, name: String = "IMG_$id.jpg", size: Long = 10) =
        MediaItem(id, false, added, taken, added, size, name)

    // The server's segment rules (docs/sync.md): 1–200 chars, no / \ NUL, not . or .., not starting with a dot.
    private fun legal(s: String) = s.length in 1..200 && s.none { it == '/' || it == '\\' || it == '\u0000' } && !s.startsWith(".") &&
        !s.endsWith(".part") && (s + ".part").toByteArray().size <= 255

    @Test fun segments() {
        assertEquals("report.pdf", BackupPlan.segment("report.pdf"))
        assertEquals("a_b_c.txt", BackupPlan.segment("a/b\\c.txt"))
        assertEquals("x_y", BackupPlan.segment("x\u0000y"))
        assertEquals("hidden", BackupPlan.segment(".hidden"))
        assertEquals("file", BackupPlan.segment(".."))
        assertEquals("file", BackupPlan.segment("  "))
        assertEquals("movie_part", BackupPlan.segment("movie.part"))
        // 250 UTF-8 bytes, cut in the stem: the extension stays and no character is split.
        val wide = BackupPlan.segment("日本".repeat(90) + ".pdf")
        assertTrue(wide.endsWith(".pdf"))
        assertTrue(wide.toByteArray().size <= 250)
        assertEquals(wide, String(wide.toByteArray(), Charsets.UTF_8))
        val long = BackupPlan.segment("a".repeat(300) + ".jpeg")
        assertEquals(200, long.length)
        assertTrue(long.endsWith(".jpeg"))
        for (s in listOf("..", ".", "/", "a/../b", "\u0000", ".", "x".repeat(500), "😀".repeat(150) + ".png", "日本".repeat(90) + ".jpg", "movie.part")) assertTrue(s, legal(BackupPlan.segment(s)))
    }

    @Test fun deviceNames() {
        assertEquals("Nord 4", BackupPlan.device("Nord 4"))
        assertEquals("Navs Nord 4", BackupPlan.device("Nav's Nord 4"))
        assertEquals("Zoes Pixel", BackupPlan.device("Zoë’s Pixel"))
        assertEquals("Phone", BackupPlan.device("..."))
        assertEquals(40, BackupPlan.device("x".repeat(60)).length)
        assertFalse(BackupPlan.device(".hidden").startsWith("."))
    }

    @Test fun datedFolders() {
        val ms = 1_797_588_900_000L // 2026-12-18 10:15 UTC
        assertEquals("Photos/2026/12/IMG_1.jpg", BackupPlan.photoPath(item(1, 0, taken = ms), ZoneOffset.UTC))
        // No DATE_TAKEN: DATE_ADDED (seconds) decides the folder.
        assertEquals("Photos/2025/01/IMG_2.jpg", BackupPlan.photoPath(item(2, 1_736_000_000), ZoneOffset.UTC))
        assertEquals("Shared/2026-12-18/notes.zip", BackupPlan.sharedPath("notes.zip", LocalDate.of(2026, 12, 18)))
        assertEquals("Shared/2026-12-18/a_b", BackupPlan.sharedPath("a/b", LocalDate.of(2026, 12, 18)))
    }

    @Test fun numbering() {
        assertEquals("Shared/d/report.pdf", BackupPlan.numbered("Shared/d/report.pdf", 1))
        assertEquals("Shared/d/report (2).pdf", BackupPlan.numbered("Shared/d/report.pdf", 2))
        assertEquals("Shared/d/report (3).pdf", BackupPlan.numbered("Shared/d/report.pdf", 3))
        assertEquals("Shared/d/Makefile (2)", BackupPlan.numbered("Shared/d/Makefile", 2))
        assertEquals("Shared/d/archive.tar (2).gz", BackupPlan.numbered("Shared/d/archive.tar.gz", 2))
        val n = BackupPlan.numbered("Shared/d/" + "a".repeat(196) + ".jpg", 12).substringAfterLast('/')
        assertEquals(200, n.length)
        assertTrue(n.endsWith(" (12).jpg"))
    }

    @Test fun resumeOffsets() {
        val total = 100L
        assertEquals(Reply.At(0), BackupPlan.status(200, """{"state":"none","size":0}""", total))
        assertEquals(Reply.At(40), BackupPlan.status(200, """{"state":"partial","size":40}""", total))
        assertEquals(Reply.Exists, BackupPlan.status(200, """{"state":"partial","size":150}""", total))
        assertEquals(Reply.At(0), BackupPlan.status(200, """{"state":"done","size":100}""", total))
        assertEquals(Reply.Exists, BackupPlan.status(200, """{"state":"done","size":99}""", total))
        assertEquals(Reply.Relink, BackupPlan.status(401, "", total))
        assertEquals(Reply.At(64), BackupPlan.reply(200, """{"state":"partial","size":64}"""))
        assertEquals(Reply.Done, BackupPlan.reply(200, """{"state":"done","size":100}"""))
        assertEquals(Reply.Done, BackupPlan.reply(200, """{"state":"done"}""")) // dedupe
        assertEquals(Reply.At(32), BackupPlan.reply(409, """{"size":32}"""))
        assertEquals(Reply.Exists, BackupPlan.reply(409, """{"exists":true}"""))
        assertEquals(Reply.Full, BackupPlan.reply(507, ""))
        assertEquals(Reply.Relink, BackupPlan.reply(401, ""))
        assertEquals(Reply.NotSetUp, BackupPlan.reply(503, "backups not set up\n"))
        assertEquals(Reply.Bad, BackupPlan.reply(400, ""))
        assertEquals(Reply.Retry, BackupPlan.reply(502, "<html>"))
    }

    @Test fun checkpointOrder() {
        // Same DATE_ADDED: _ID breaks the tie. Images and videos interleave by date.
        val items = listOf(item(5, 200), item(3, 100), MediaItem(9, true, 100, 0, 100, 7, "v.mp4"), item(1, 300), item(4, 100))
        val ordered = BackupPlan.order(items)
        assertEquals(listOf(3L, 4L, 9L, 5L, 1L), ordered.map { it.id })
        var cp = Checkpoint()
        assertTrue(ordered.none(cp::covers))
        for ((i, m) in ordered.withIndex()) {
            cp = Checkpoint(m.added, m.video, m.id)
            // Everything up to here is done, nothing after it.
            assertEquals(ordered.take(i + 1), ordered.filter(cp::covers))
        }
        val t = BackupPlan.tally(items, Checkpoint(100, false, 4)::covers)
        assertEquals(Tally(2, 5, 27), t)
        // A photo added later with an older id still comes after the checkpoint.
        assertFalse(Checkpoint(200, false, 5).covers(item(2, 250)))
    }

    @Test fun imagesAndVideosAddedTheSameSecond() {
        // Images and videos have separate _ID sequences, so a video's id can be lower than an image's from the same second.
        val img = item(50, 100)
        val vid = MediaItem(7, true, 100, 0, 100, 10, "v.mp4")
        val img2 = item(51, 100)
        val ordered = BackupPlan.order(listOf(vid, img2, img))
        assertEquals(listOf(img, img2, vid), ordered)
        // After the images, the video is still to do; after the video, all three are done.
        assertFalse(Checkpoint(100, false, 51).covers(vid))
        assertTrue(Checkpoint(100, true, 7).let { cp -> ordered.all(cp::covers) })
        // A checkpoint between two images of that second leaves the second one to do.
        assertFalse(Checkpoint(100, false, 50).covers(img2))
    }

    @Test fun sizes() {
        assertEquals("340 MB", BackupPlan.bytes(340_500_000))
        assertEquals("12.3 GB", BackupPlan.bytes(12_340_000_000))
        assertEquals("1 KB", BackupPlan.bytes(10))
    }

    /** A round trip against a local server, when DECK_TEST_SERVER (e.g. http://127.0.0.1:7420) and DECK_TEST_TOKEN are set. */
    @Test fun roundTrip() {
        val base = System.getenv("DECK_TEST_SERVER")
        val token = System.getenv("DECK_TEST_TOKEN")
        assumeTrue(base != null && token != null)
        val up = Uploader(base!!, token!!, "Test phone")
        val data = ByteArray(20 * 1024 * 1024) { (it * 31).toByte() }
        val path = "Shared/2026-12-18/round ${System.nanoTime()}.bin"
        // Stops after the first chunk, then resumes from the server's offset.
        var chunks = 0
        assertEquals(Reply.Retry, up.upload(path, data.size.toLong(), 0, { ByteArrayInputStream(data) }, { chunks > 0 }) { chunks++ })
        assertEquals(Reply.Done, up.upload(path, data.size.toLong(), 0, { ByteArrayInputStream(data) }))
        // Same size again: dedupe. A different file: saved as " (2)".
        assertEquals(Reply.Done, up.upload(path, data.size.toLong(), 0, { ByteArrayInputStream(data) }))
        assertEquals(Reply.Done, up.upload(path, 5, 0, { ByteArrayInputStream(byteArrayOf(1, 2, 3, 4, 5)) }))
        System.getenv("DECK_BACKUP")?.let { dir ->
            assertTrue(File(dir, "Test phone/$path").readBytes().contentEquals(data))
            assertEquals(5L, File(dir, "Test phone/" + BackupPlan.numbered(path, 2)).length())
        }
    }
}
