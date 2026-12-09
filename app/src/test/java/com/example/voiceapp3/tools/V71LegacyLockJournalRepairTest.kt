package com.example.voiceapp3.tools

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V71LegacyLockJournalRepairTest {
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
    fun repairsLegacyConcatenatedAppendFromVerifiedArchiveAndLinksSeparateBind() {
        val dir = tempDir()
        try {
            val journalFile = File(dir, "locksound_ops.log")
            val old = op(
                id = "bind_old",
                gen = 1,
                state = LockOp.State.UNDEFINED,
                evidence = "/data/local/tmp/voiceapp3_lock_bind_aaaaaaaa.sh",
            )
            // Old cleanup preserved the source's missing terminal LF. The archived malformed row
            // makes this a realistic v70 journal, while a pre-fix app could append right onto it.
            journalFile.writeText(LockOp.journalLine(old, 1) + "\ncorrupt-final-row")
            val firstCleanup = LockOp.cleanupCorruptedJournal(journalFile)
            assertTrue("initial cleanup failed: ${firstCleanup.failure}", firstCleanup.success)
            val marker = firstCleanup.marker ?: error("corruption marker missing")
            val cleanedPrefix = journalFile.readBytes()
            assertFalse(cleanedPrefix.last() == '\n'.code.toByte())

            val recovery = op(
                id = "bind_recovery",
                gen = 2,
                state = LockOp.State.PLANNED,
                evidence = "/data/local/tmp/voiceapp3_lock_bind_bbbbbbbb.sh",
                reason = "journal_corrupt_recovery:${marker.originalSha256}",
            )
            // Deliberately emulate the legacy append implementation that produced
            // pending_marker_identity_mismatch on devices upgraded from an older v70 APK.
            journalFile.appendText(LockOp.journalLine(recovery, 2) + "\n")
            val merged = LockOp.parseJournal(journalFile.readText())
            assertEquals(0, merged.broken)
            assertTrue(merged.ops[old.id]?.evidence != old.evidence)

            val repaired = LockOp.cleanupCorruptedJournal(journalFile)
            assertTrue("legacy boundary repair failed: ${repaired.failure}", repaired.success)
            assertTrue(repaired.changed)
            assertEquals("legacy_append_boundary", repaired.repairKind)
            assertEquals(0, repaired.removedLines)
            val active = LockOp.parseJournal(journalFile.readText())
            assertEquals(0, active.broken)
            assertEquals(old, active.ops[old.id])
            assertEquals(recovery, active.ops[recovery.id])
            assertEquals(listOf(old, recovery), active.unresolved().sortedBy { it.gen })
            assertEquals(recovery.id, repaired.marker?.recoveryBindOpId)
            assertNotNull(LockOp.readCorruptJournalMarker(journalFile))

            val repeated = LockOp.cleanupCorruptedJournal(journalFile)
            assertTrue("repaired journal should remain idempotent: ${repeated.failure}", repeated.success)
            assertFalse(repeated.changed)
            assertEquals(recovery.id, repeated.marker?.recoveryBindOpId)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun repairTelemetryIsEmittedByProductionCleanupWrapper() {
        val source = File("app/src/main/java/com/example/voiceapp3/tools/LockSound.kt").readText()
        assertTrue(source.contains("LOCKSOUND_JOURNAL_CLEANED removed="))
        assertTrue(source.contains("result.repairKind"))
        assertTrue(source.contains("LOCKSOUND_JOURNAL_CLEANUP action=recovery_linked"))
        val opSource = File("app/src/main/java/com/example/voiceapp3/tools/LockOp.kt").readText()
        assertFalse(opSource.contains("pending_marker_identity_mismatch"))
        assertTrue(opSource.contains("pending_archive_identity_unproven"))
    }

    private fun tempDir(): File = File.createTempFile("v71-legacy-lock-journal", "").let { file ->
        file.delete()
        check(file.mkdirs())
        file
    }
}
