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
            assertEquals("archive_then_remove_malformed_rows", firstCleanup.repairPath)
            assertTrue(firstCleanup.diagnostics.any { it.contains("stage=cleanup result=verified") })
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
            assertEquals("legacy_append_boundary", repaired.repairPath)
            assertEquals(0, repaired.removedLines)
            assertTrue(repaired.diagnostics.any { it.contains("stage=archive_identity result=mismatch") })
            assertTrue("verified boundary telemetry carries format, byte offset, sizes, backup and path",
                repaired.diagnostics.any {
                    it.contains("stage=boundary_repair result=verified") &&
                        it.contains("format=timestamp_pipe_semicolon_kv") &&
                        it.contains("boundary_offset_bytes=") && it.contains("expected_prefix_bytes=") &&
                        it.contains("found_active_bytes=") && it.contains("backup=") &&
                        it.contains("repair_path=insert_lf_after_verified_archive_prefix")
                })
            assertTrue(repaired.diagnostics.any { it.contains("stage=repair_readback result=verified") })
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
    fun refusesBoundaryRepairWhenActivePrefixDoesNotMatchVerifiedArchive() {
        val dir = tempDir()
        try {
            val journalFile = File(dir, "locksound_ops.log")
            val old = op(
                id = "bind_old",
                gen = 1,
                state = LockOp.State.UNDEFINED,
                evidence = "/data/local/tmp/voiceapp3_lock_bind_aaaaaaaa.sh",
            )
            journalFile.writeText(LockOp.journalLine(old, 1) + "\ncorrupt-final-row")
            val initial = LockOp.cleanupCorruptedJournal(journalFile)
            assertTrue("initial cleanup failed: ${initial.failure}", initial.success)
            val marker = initial.marker ?: error("corruption marker missing")
            val verifiedPrefix = journalFile.readBytes()
            assertFalse(verifiedPrefix.last() == '\n'.code.toByte())

            val recovery = op(
                id = "bind_recovery",
                gen = 2,
                state = LockOp.State.PLANNED,
                evidence = "/data/local/tmp/voiceapp3_lock_bind_bbbbbbbb.sh",
                reason = "journal_corrupt_recovery:${marker.originalSha256}",
            )
            val changedPrefix = "2".toByteArray() + verifiedPrefix.copyOfRange(1, verifiedPrefix.size)
            val suffix = (LockOp.journalLine(recovery, 2) + "\n").toByteArray()
            val unprovenActive = changedPrefix + suffix
            journalFile.writeBytes(unprovenActive)
            assertEquals(0, LockOp.parseJournal(journalFile.readText()).broken)

            val rejected = LockOp.cleanupCorruptedJournal(journalFile)
            assertFalse("a non-archive prefix must not be repaired", rejected.success)
            assertEquals("pending_archive_identity_unproven", rejected.failure)
            assertEquals("none", rejected.repairPath)
            assertTrue("failed proof must leave journal byte-identical", unprovenActive.contentEquals(journalFile.readBytes()))
            assertTrue(rejected.diagnostics.any {
                it.contains("expected_marker={") && it.contains("found_marker={") &&
                    it.contains("reason=active_prefix_mismatch") && it.contains("repair_path=none")
            })

            val gate = LockOp.recoveryGate(
                unresolved = listOf(old.id),
                conflict = "journal_cleanup_failed:${rejected.failure}",
                lateShell = emptyList(),
                readOnlyPass = false,
            ) as? LockOp.SoundRecovery.Conflict ?: error("expected blocked cleanup conflict")
            assertFalse("unproven archive identity must keep bind blocked", gate.mayBind)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun mismatchedMarkerHashFailsClosedAndLogsExpectedAndFoundMarker() {
        val dir = tempDir()
        try {
            val journalFile = File(dir, "locksound_ops.log")
            val old = op(
                id = "bind_old",
                gen = 1,
                state = LockOp.State.UNDEFINED,
                evidence = "/data/local/tmp/voiceapp3_lock_bind_aaaaaaaa.sh",
            )
            journalFile.writeText(LockOp.journalLine(old, 1) + "\ncorrupt-final-row")
            val initial = LockOp.cleanupCorruptedJournal(journalFile)
            assertTrue("initial cleanup failed: ${initial.failure}", initial.success)
            val activeBefore = journalFile.readBytes()
            val markerFile = LockOp.corruptJournalMarkerFile(journalFile)
            val raw = markerFile.readText()
            val cleanedLine = raw.lineSequence().single { it.startsWith("cleaned_sha256=") }
            val hash = cleanedLine.substringAfter('=')
            val changedHash = (if (hash.first() == '0') '1' else '0') + hash.drop(1)
            markerFile.writeText(raw.replace(cleanedLine, "cleaned_sha256=$changedHash"))

            val rejected = LockOp.cleanupCorruptedJournal(journalFile)
            assertFalse(rejected.success)
            assertEquals("marker_archive_identity_mismatch", rejected.failure)
            assertTrue(activeBefore.contentEquals(journalFile.readBytes()))
            assertEquals("none", rejected.repairPath)
            assertTrue(rejected.diagnostics.any {
                it.contains("stage=marker_compare") &&
                    it.contains("expected_marker={") && it.contains("found_marker={") &&
                    it.contains("cleaned_sha256=$changedHash")
            })
            assertTrue(rejected.diagnostics.any { it.contains("repair_path=none") })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun repairTelemetryIsEmittedByProductionCleanupWrapper() {
        val source = File("app/src/main/java/com/example/voiceapp3/tools/LockSound.kt").readText()
        assertTrue(source.contains("LOCKSOUND_JOURNAL_CLEANED removed="))
        assertTrue(source.contains("result.repairKind"))
        assertTrue(source.contains("result.diagnostics.forEachIndexed"))
        assertTrue(source.contains("LOCKSOUND_JOURNAL_DIAG"))
        assertTrue(source.contains("LOCKSOUND_JOURNAL_CLEANUP action=recovery_linked"))
        val opSource = File("app/src/main/java/com/example/voiceapp3/tools/LockOp.kt").readText()
        assertFalse(opSource.contains("pending_marker_identity_mismatch"))
        assertTrue(opSource.contains("pending_archive_identity_unproven"))
        assertTrue(opSource.contains("archiveIdentityMismatches"))
        assertTrue(opSource.contains("insert_lf_after_verified_archive_prefix"))
        val gradle = File("app/build.gradle.kts").readText()
        assertTrue(gradle.contains("versionCode = 73"))
        assertTrue(gradle.contains("versionName = \"1.0.73\""))
    }

    private fun tempDir(): File = File.createTempFile("v71-legacy-lock-journal", "").let { file ->
        file.delete()
        check(file.mkdirs())
        file
    }
}
