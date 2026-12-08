package com.example.voiceapp3.tools

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V69CorruptJournalCleanupTest {
    private fun tempDir(): File = File.createTempFile("v69-lock-journal", "").let { marker ->
        marker.delete()
        check(marker.mkdirs())
        marker
    }

    private fun op(id: String, gen: Long, state: LockOp.State, evidence: String,
                   restoreEv: String = "", reason: String = "") = LockOp.BindOp(
        id = id, gen = gen, desired = true,
        stage = "/data/local/tmp/voiceapp3_stage.wav",
        targets = listOf("/vendor/etc/carlock/close.wav"),
        state = state, reason = reason, evidence = evidence, restoreEv = restoreEv
    )

    @Test
    fun corruptRowsAreArchivedAndValidRecordsAndEvidenceSurvive() {
        val dir = tempDir()
        try {
            val file = File(dir, "locksound_ops.log")
            val planned = op("bind_a", 10, LockOp.State.PLANNED, "/data/local/tmp/bind-a.sh")
            val unresolved = planned.copy(state = LockOp.State.UNDEFINED,
                reason = "previous_restore_unknown", restoreEv = "/data/local/tmp/restore-a.sh")
            val done = op("bind_b", 11, LockOp.State.DONE, "/data/local/tmp/bind-b.sh",
                "/data/local/tmp/restore-b.sh", "verified")
            val good = listOf(LockOp.journalLine(planned, 1), LockOp.journalLine(unresolved, 2),
                LockOp.journalLine(done, 3))
            val raw = listOf(good[0], "broken physical row", good[1],
                "4|id=bad;gen=nope;desired=1;state=planned", good[2]).joinToString("\n", postfix = "\n")
            val bytes = raw.toByteArray(Charsets.UTF_8)
            file.writeBytes(bytes)
            val before = LockOp.parseJournal(raw)

            val result = LockOp.cleanupCorruptedJournal(file)
            assertTrue("cleanup succeeds: ${result.failure}", result.success)
            assertTrue(result.changed)
            assertEquals(2, result.removedLines)
            assertEquals(3, result.remainingLines)
            val marker = result.marker ?: error("archive marker missing")
            assertEquals(listOf("bind_a"), marker.unresolvedIds)
            val archive = File(dir, marker.archiveName)
            assertTrue(archive.isFile)
            assertArrayEquals("archive is byte-exact", bytes, archive.readBytes())
            val cleaned = file.readBytes()
            val after = LockOp.parseJournal(String(cleaned, Charsets.UTF_8))
            assertEquals(0, after.broken)
            assertEquals(before.ops, after.ops)
            assertEquals("/data/local/tmp/bind-a.sh", after.ops["bind_a"]?.evidence)
            assertEquals("/data/local/tmp/restore-a.sh", after.ops["bind_a"]?.restoreEv)
            assertEquals(LockOp.State.DONE, after.ops["bind_b"]?.state)
            assertEquals(good, String(cleaned, Charsets.UTF_8).lineSequence()
                .filter { it.isNotEmpty() }.toList())
            assertEquals(marker, LockOp.CorruptJournalMarker.decode(
                LockOp.corruptJournalMarkerFile(file).readText()))

            val repeated = LockOp.cleanupCorruptedJournal(file)
            assertTrue("idempotent pass succeeds: ${repeated.failure}", repeated.success)
            assertFalse(repeated.changed)
            assertEquals(marker, repeated.marker)
            assertArrayEquals(cleaned, file.readBytes())
            assertArrayEquals(bytes, archive.readBytes())
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun cleanJournalIsAnExactNoOp() {
        val dir = tempDir()
        try {
            val file = File(dir, "locksound_ops.log")
            val bytes = (LockOp.journalLine(op("clean", 20, LockOp.State.PLANNED,
                "/data/local/tmp/clean.sh"), 4) + "\n").toByteArray(Charsets.UTF_8)
            file.writeBytes(bytes)
            val result = LockOp.cleanupCorruptedJournal(file)
            assertTrue(result.success)
            assertEquals(0, result.removedLines)
            assertNull(result.marker)
            assertArrayEquals(bytes, file.readBytes())
            assertFalse(LockOp.corruptJournalMarkerFile(file).exists())
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun nonRegularJournalFailsClosed() {
        val dir = tempDir()
        try {
            val journal = File(dir, "locksound_ops.log")
            assertTrue(journal.mkdir())
            val result = LockOp.cleanupCorruptedJournal(journal)
            assertFalse(result.success)
            assertNotNull(result.failure)
            assertTrue(journal.isDirectory)
            assertFalse(LockOp.corruptJournalMarkerFile(journal).exists())
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun reconciliationCleansUnderGateAndStopsForUnresolvedCorruption() {
        val src = File("app/src/main/java/com/example/voiceapp3/tools/LockSound.kt").readText()
        val start = src.indexOf("internal fun reconcilePendingOps(")
        val end = src.indexOf("/** Тело сверки", start)
        assertTrue(start >= 0 && end > start)
        val body = src.substring(start, end)
        val gate = body.indexOf("gateEnter(\"reconcile\")")
        val cleanup = body.indexOf("cleanupCorruptedJournal(ctx)")
        val marker = body.indexOf("cleanup.marker")
        val reconcile = body.indexOf("reconcileLocked(ctx")
        assertTrue("cleanup runs while serialized", gate >= 0 && cleanup > gate)
        assertTrue("marker blocks before ordinary reconcile", cleanup < marker && marker < reconcile)
        assertTrue("cleanup errors fail closed", body.contains("!cleanup.success"))
        assertTrue(src.contains("LOCKSOUND_JOURNAL_CLEANED removed="))
    }
}
