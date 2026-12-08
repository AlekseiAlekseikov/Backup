package com.example.voiceapp3.tools

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V70JournalAppendBoundaryTest {
    private fun op(
        id: String,
        gen: Long,
        state: LockOp.State,
        evidence: String,
        reason: String = "",
    ) = LockOp.BindOp(
        id = id,
        gen = gen,
        desired = true,
        stage = "/data/local/tmp/carlock_custom_${id}.wav",
        targets = listOf("/vendor/etc/carlock/close.wav"),
        state = state,
        reason = reason,
        evidence = evidence,
    )

    @Test
    fun appendAfterCleanupWithoutFinalNewlineKeepsSeparateRowsAndCanLinkRecovery() {
        val dir = tempDir()
        try {
            val journalFile = File(dir, "locksound_ops.log")
            val old = op(
                id = "bind_old",
                gen = 1,
                state = LockOp.State.UNDEFINED,
                evidence = "/data/local/tmp/voiceapp3_lock_bind_aaaaaaaa.sh",
            )
            // The malformed final row has no terminal LF. Cleanup leaves the valid row without LF.
            journalFile.writeText(LockOp.journalLine(old, 1) + "\ncorrupt-row")

            val initial = LockOp.cleanupCorruptedJournal(journalFile)
            assertTrue("initial cleanup failed: ${initial.failure}", initial.success)
            assertEquals(1, initial.removedLines)
            assertEquals(0, LockOp.parseJournal(journalFile.readText()).broken)
            assertFalse(journalFile.readText().endsWith("\n"))
            val marker = initial.marker ?: error("corruption marker missing")

            val recovery = op(
                id = "bind_recovery",
                gen = 2,
                state = LockOp.State.PLANNED,
                evidence = "/data/local/tmp/voiceapp3_lock_bind_bbbbbbbb.sh",
                reason = "journal_corrupt_recovery:${marker.originalSha256}",
            )
            assertTrue(
                "append must insert an LF before the new row",
                LockOp.appendJournalLine(journalFile, LockOp.journalLine(recovery, 2)),
            )

            val active = LockOp.parseJournal(journalFile.readText())
            assertEquals(0, active.broken)
            assertEquals(setOf(old.id, recovery.id), active.ops.keys)
            assertEquals(old.evidence, active.ops[old.id]?.evidence)
            assertEquals(recovery, active.ops[recovery.id])

            // The next cleanup/reconcile must preserve the archived operation and link the
            // separate PLANNED operation instead of failing with pending_marker_identity_mismatch.
            val restarted = LockOp.cleanupCorruptedJournal(journalFile)
            assertTrue("restart cleanup failed: ${restarted.failure}", restarted.success)
            assertEquals(recovery.id, restarted.marker?.recoveryBindOpId)
            assertEquals(0, LockOp.parseJournal(journalFile.readText()).broken)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun productionAppendUsesTheBoundaryAwareWriterUnderTheJournalGate() {
        val source = File("app/src/main/java/com/example/voiceapp3/tools/LockSound.kt").readText()
        val start = source.indexOf("internal fun appendOp(")
        val end = source.indexOf("/** Обновить состояние операции", start)
        assertTrue(start >= 0 && end > start)
        val body = source.substring(start, end)
        assertTrue(body.contains("ioGate.lock()"))
        assertTrue(body.contains("LockOp.appendJournalLine(file, line)"))
        assertTrue(body.contains("ioGate.unlock()"))
    }

    private fun tempDir(): File = File.createTempFile("v70-journal-boundary", "").let { file ->
        file.delete()
        check(file.mkdirs())
        file
    }
}
