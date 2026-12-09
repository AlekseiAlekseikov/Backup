package com.example.voiceapp3.tools

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V70CorruptJournalSeparateBindTest {
    private fun op(
        id: String,
        gen: Long,
        state: LockOp.State,
        evidence: String,
        reason: String = "",
        restoreEv: String = "",
    ) = LockOp.BindOp(
        id = id,
        gen = gen,
        desired = true,
        stage = "/data/local/tmp/carlock_custom_${id}.wav",
        targets = listOf("/vendor/etc/carlock/close.wav"),
        state = state,
        reason = reason,
        evidence = evidence,
        restoreEv = restoreEv,
    )

    @Test
    fun separateBindCompletesWithoutRewritingArchivedUnresolvedOperation() {
        val dir = tempDir()
        try {
            val journalFile = File(dir, "locksound_ops.log")
            val old = op(
                id = "bind_old",
                gen = 1,
                state = LockOp.State.UNDEFINED,
                evidence = "/data/local/tmp/voiceapp3_lock_bind_aaaaaaaa.sh",
                reason = "prior_restore_unknown",
            )
            journalFile.writeText(LockOp.journalLine(old, 1) + "\ncorrupt-final-row")

            val cleanup = LockOp.cleanupCorruptedJournal(journalFile)
            assertTrue("cleanup failed: ${cleanup.failure}", cleanup.success)
            val marker = cleanup.marker ?: error("corruption marker missing")
            val gate = LockOp.recoveryGate(
                unresolved = marker.unresolvedIds,
                conflict = "journal_corrupt:broken=${marker.removedLines}",
                lateShell = emptyList(),
                readOnlyPass = false,
            ) as? LockOp.SoundRecovery.Conflict ?: error("expected corruption conflict")
            assertEquals(listOf(old.id), gate.lateShellOps)
            assertTrue(gate.mayStartDistinctBind)

            val planned = op(
                id = "bind_recovery",
                gen = 2,
                state = LockOp.State.PLANNED,
                evidence = "/data/local/tmp/voiceapp3_lock_bind_bbbbbbbb.sh",
                reason = "journal_corrupt_recovery:${marker.originalSha256}",
            )
            assertTrue(LockOp.appendJournalLine(journalFile, LockOp.journalLine(planned, 2)))
            assertTrue(LockOp.linkCorruptJournalRecovery(journalFile, marker, planned.id))

            val done = planned.copy(state = LockOp.State.DONE, reason = "verified")
            assertTrue(LockOp.appendJournalLine(journalFile, LockOp.journalLine(done, 3)))
            val after = LockOp.cleanupCorruptedJournal(journalFile)
            assertTrue("linked recovery rejected: ${after.failure}", after.success)
            assertEquals(planned.id, after.marker?.recoveryBindOpId)

            val active = LockOp.parseJournal(journalFile.readText())
            assertEquals(0, active.broken)
            assertEquals(old, active.ops[old.id])
            assertEquals(LockOp.State.UNDEFINED, active.ops[old.id]?.state)
            assertEquals(old.evidence, active.ops[old.id]?.evidence)
            assertEquals(done, active.ops[planned.id])

            // The journal truth remains visible: the archived row is still unresolved, while the
            // newly linked operation is terminal. The runtime summary reports zero for that bind
            // operation and separately reports the preserved journal-level count.
            assertEquals(listOf(old), active.unresolved())
            assertEquals(1, active.unresolved().size)
            assertTrue(active.unresolved().none { it.id == planned.id })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun archiveRejectsMutationOfTheOldBindEvidenceIdentity() {
        val dir = tempDir()
        try {
            val journalFile = File(dir, "locksound_ops.log")
            val old = op(
                id = "bind_old",
                gen = 1,
                state = LockOp.State.UNDEFINED,
                evidence = "/data/local/tmp/voiceapp3_lock_bind_cccccccc.sh",
                reason = "prior_restore_unknown",
                restoreEv = "/data/local/tmp/voiceapp3_lock_restore_dddddddd.sh",
            )
            journalFile.writeText(LockOp.journalLine(old, 1) + "\ncorrupt-row")
            val cleanup = LockOp.cleanupCorruptedJournal(journalFile)
            assertTrue(cleanup.success)
            val marker = cleanup.marker ?: error("corruption marker missing")

            val planned = op(
                id = "bind_recovery",
                gen = 2,
                state = LockOp.State.PLANNED,
                evidence = "/data/local/tmp/voiceapp3_lock_bind_eeeeeeee.sh",
                reason = "journal_corrupt_recovery:${marker.originalSha256}",
            )
            assertTrue(LockOp.appendJournalLine(journalFile, LockOp.journalLine(planned, 2)))
            assertTrue(LockOp.linkCorruptJournalRecovery(journalFile, marker, planned.id))

            // Simulate accidentally replacing the archived bind-evidence path. Cleanup must fail
            // closed rather than accepting a different original evidence identity.
            val changed = old.copy(evidence = "/data/local/tmp/voiceapp3_lock_bind_ffffffff.sh")
            assertTrue(LockOp.appendJournalLine(journalFile, LockOp.journalLine(changed, 3)))
            val rejected = LockOp.cleanupCorruptedJournal(journalFile)
            assertFalse(rejected.success)
            assertEquals("pending_archive_identity_unproven", rejected.failure)
            assertEquals(changed, LockOp.parseJournal(journalFile.readText()).ops[old.id])
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun productionKeepsSeparateBindDistinctAndReportsTruthfulOutcome() {
        val source = File("app/src/main/java/com/example/voiceapp3/tools/LockSound.kt").readText()
        val reconcileStart = source.indexOf("internal fun reconcilePendingOps(")
        val reconcileEnd = source.indexOf("/** Тело сверки", reconcileStart)
        assertTrue(reconcileStart >= 0 && reconcileEnd > reconcileStart)
        val reconcile = source.substring(reconcileStart, reconcileEnd)
        assertTrue(reconcile.contains("cleanupCorruptedJournal(ctx)"))
        assertTrue(reconcile.contains("marker.unresolvedIds"))
        assertTrue(reconcile.contains("LockOp.recoveryGate("))
        assertTrue(reconcile.contains("readOnlyPass = !allowRestore"))

        val bindStart = source.indexOf("private fun applySystemLockSoundBind(")
        val bindEnd = source.indexOf("lateShellStages = oldOps.map { it.stage }", bindStart)
        assertTrue(bindStart >= 0 && bindEnd > bindStart)
        val bindGate = source.substring(bindStart, bindEnd)
        assertTrue(bindGate.contains("recovery.reason.startsWith(\"journal_corrupt:\")"))
        assertTrue(bindGate.contains("journal.broken == 0"))
        assertTrue(bindGate.contains("old.evidence.isNotBlank()"))
        assertTrue(bindGate.contains("old.state == LockOp.State.UNDEFINED ||"))
        assertTrue(source.contains("LockOp.linkCorruptJournalRecovery(opFile(appCtx), marker, op.id)"))
        assertTrue(source.contains("action=send_separate"))

        assertTrue(source.contains("LOCKSOUND_BIND sent=ok reason=none"))
        assertTrue(source.contains("bind_sent=yes off_applied=no unresolved=0"))
        assertTrue(source.contains("unresolved_scope=bind_op:"))
        assertTrue(source.contains("journal_unresolved=\$journalUnresolved"))
        assertTrue(source.contains("preserved_old_unresolved=\$archivedUnresolved"))

        // Closing playback remains the OEM framework's job: normal app preference changes write
        // its path/enable settings and invoke the same production bind, not a manual adb workflow.
        val enableStart = source.indexOf("fun setEnabled(ctx: Context, enabled: Boolean)")
        val enableEnd = source.indexOf("fun isUnlockSoundEnabled", enableStart)
        assertTrue(enableStart >= 0 && enableEnd > enableStart)
        val enableBody = source.substring(enableStart, enableEnd)
        assertTrue(enableBody.contains("Settings.System.putString(ctx.contentResolver, SETTINGS_LOCK_CAR_AUDIO_PATH, customPath)"))
        assertTrue(enableBody.contains("Settings.System.putString(ctx.contentResolver, SETTINGS_LOCK_CAR_AUDIO_ENABLE, oemSysVal)"))
        assertTrue(enableBody.contains("applySystemLockSoundBind(ctx, File(sp))"))
        assertTrue(source.contains("Звук ЗАКРЫТИЯ играется самим фреймворком Geely"))
    }

    private fun tempDir(): File = File.createTempFile("v70-separate-bind", "").let { file ->
        file.delete()
        check(file.mkdirs())
        file
    }
}
