package com.example.mobiledigger.file.drives

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class PendingRejectsTest {
    private class FakeDrive(val files: MutableMap<String, Long>, val stubborn: Set<String> = emptySet(), val refuse: Set<String> = emptySet()) : DriveClient {
        var deletes = 0
        override fun list(path: String) = files.filterKeys { it.substringBeforeLast('/', "") == path }
            .map { (p, s) -> RemoteEntry(p.substringAfterLast('/'), p, false, s) }
        override fun open(path: String, offset: Long) = throw UnsupportedOperationException()
        override fun delete(path: String) {
            deletes++
            if (path in refuse) throw DriveException("Access denied")
            if (path !in stubborn) files.remove(path)
        }
        override fun mkdirs(path: String) {}
        override fun write(path: String, input: java.io.InputStream, length: Long) {}
    }
    private fun p(path: String, size: Long) = PendingReject("d", path, path.substringAfterLast('/'), size, 1)

    @Test fun marksSurviveRestartAndCanBeTakenOff() {
        val dir = createTempDir()
        PendingRejects.init(dir)
        assertTrue(PendingRejects.add(p("A/Höhe [x].flac", 5)))
        assertTrue(PendingRejects.add(p("A/b.mp3", 6)))
        PendingRejects.init(createTempDir())
        assertTrue(PendingRejects.all().isEmpty())
        PendingRejects.init(dir)
        assertEquals(2, PendingRejects.all().size)
        assertTrue(PendingRejects.contains("d", "/A/Höhe [x].flac"))
        assertFalse(PendingRejects.contains("other", "A/b.mp3"))
        PendingRejects.remove("d", "A/b.mp3")
        PendingRejects.forgetDrive("d")
        assertTrue(PendingRejects.all().isEmpty())
        dir.deleteRecursively()
    }

    @Test fun deletesOnlyTheMarkedFilesAndChecks() {
        val d = FakeDrive(
            mutableMapOf("A/1.flac" to 10L, "A/2.flac" to 20L, "A/keep.flac" to 30L, "B/changed.flac" to 99L, "B/stuck.flac" to 1L, "B/no.flac" to 2L),
            stubborn = setOf("B/stuck.flac"), refuse = setOf("B/no.flac")
        )
        var seen = 0
        val r = RejectDeleter.run(d, listOf(p("A/1.flac", 10), p("A/2.flac", 20), p("A/gone.flac", 1),
            p("B/changed.flac", 50), p("B/stuck.flac", 1), p("B/no.flac", 2)), recheckMs = 1) { seen++ }
        assertEquals(listOf("A/1.flac", "A/2.flac"), r.deleted.map { it.path })
        assertEquals(listOf("A/gone.flac"), r.alreadyGone.map { it.path })
        assertEquals(setOf("B/changed.flac", "B/stuck.flac", "B/no.flac"), r.failed.map { it.first.path }.toSet())
        assertEquals(setOf("A/keep.flac", "B/changed.flac", "B/stuck.flac", "B/no.flac"), d.files.keys)
        assertEquals(6, seen)
    }

    @Test fun openFileGoesAwayAfterItIsReleased() {
        // Like Samba: a deleted file is listed until its last reader closes it.
        val fake = FakeDrive(mutableMapOf("A/x.aiff" to 5L), stubborn = setOf("A/x.aiff"))
        var lists = 0
        val d = object : DriveClient by fake {
            override fun list(path: String): List<RemoteEntry> { if (++lists == 4) fake.files.clear(); return fake.list(path) }
        }
        var released = 0
        val r = RejectDeleter.run(d, listOf(p("A/x.aiff", 5)), release = { assertEquals(0, fake.deletes); released++ }, recheckMs = 1)
        assertEquals(1, r.deleted.size)
        assertEquals(1, released)
    }

    @Test fun unreachableDriveKeepsEverything() {
        val d = object : DriveClient by FakeDrive(mutableMapOf()) {
            var lists = 0
            override fun list(path: String): List<RemoteEntry> { lists++; throw DriveUnreachableException("off") }
        }
        val r = RejectDeleter.run(d, listOf(p("A/1", 1), p("B/2", 1), p("C/3", 1)))
        assertEquals(3, r.failed.size)
        assertEquals(1, d.lists)
    }
}
