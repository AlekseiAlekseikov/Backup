package com.example.voiceapp3.tools

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V69CorruptJournalSeparateBindTest {
    private fun op(id: String, gen: Long, state: LockOp.State, evidence: String,
                   reason: String = "", stage: String = "/data/local/tmp/carlock_custom_stage.wav") =
        LockOp.BindOp(id = id, gen = gen, desired = true, stage = stage,
            targets = listOf("/vendor/etc/carlock/close.wav"), state = state,
            evidence = evidence, reason = reason)

    @Test
    fun journalCorruptionBlocksCompetingBindEvenOnWritablePass() {
        val recovery = LockOp.recoveryGate(
            unresolved = listOf("bind_a", "bind_b"),
            conflict = "journal_corrupt:broken=1",
            lateShell = emptyList(),
            readOnlyPass = false
        ) as LockOp.SoundRecovery.Conflict
        assertFalse("corrupt archive never authorizes a competing bind", recovery.mayBind)
    }

    @Test
    fun corruptionOrOtherConflictsRemainBlockedWhenEvidenceIsInsufficient() {
        val readOnly = LockOp.recoveryGate(
            unresolved = listOf("bind_a"), conflict = "journal_corrupt:broken=1",
            lateShell = emptyList(), readOnlyPass = true
        ) as LockOp.SoundRecovery.Conflict
        assertFalse(readOnly.mayBind)

        val noKnownOps = LockOp.recoveryGate(
            unresolved = emptyList(), conflict = "journal_corrupt:broken=1",
            lateShell = emptyList(), readOnlyPass = false
        ) as LockOp.SoundRecovery.Conflict
        assertFalse(noKnownOps.mayBind)

        val unrelated = LockOp.recoveryGate(
            unresolved = listOf("bind_a"), conflict = "journal_unknown:io",
            lateShell = emptyList(), readOnlyPass = false
        ) as LockOp.SoundRecovery.Conflict
        assertFalse(unrelated.mayBind)
    }

    @Test
    fun lateShellConflictBlocksCompetingBindRegardlessOfSetMatch() {
        val exact = LockOp.recoveryGate(
            unresolved = listOf("bind_a"), conflict = "late_shell_possible:bind_a",
            lateShell = listOf("bind_a"), readOnlyPass = false
        ) as LockOp.SoundRecovery.Conflict
        assertFalse("even an exact late-shell identity remains blocked", exact.mayBind)

        val mismatch = LockOp.recoveryGate(
            unresolved = listOf("bind_a", "bind_b"), conflict = "late_shell_possible:bind_a",
            lateShell = listOf("bind_a"), readOnlyPass = false
        ) as LockOp.SoundRecovery.Conflict
        assertFalse("a mismatch also remains blocked", mismatch.mayBind)
    }

    @Test
    fun linkedRecoveryMarkerAllowsJournalToAdvanceWithoutReplacingOldEvidence() {
        val dir = tempDir()
        try {
            val file = File(dir, "locksound_ops.log")
            val old = op("bind_old", 1, LockOp.State.UNDEFINED,
                "/data/local/tmp/voiceapp3_lock_bind_aaaaaaaa.sh", "previous_restore_unknown")
            val raw = LockOp.journalLine(old, 1) + "\nnot-a-valid-row\n"
            file.writeText(raw)
            val cleanup = LockOp.cleanupCorruptedJournal(file)
            assertTrue("initial cleanup: ${cleanup.failure}", cleanup.success)
            val marker = cleanup.marker ?: error("marker missing")
            assertEquals(listOf(old.id), marker.unresolvedIds)

            val newOp = op("bind_new", 2, LockOp.State.PLANNED,
                "/data/local/tmp/voiceapp3_lock_bind_bbbbbbbb.sh",
                "journal_corrupt_recovery:${marker.originalSha256}")
            file.appendText(LockOp.journalLine(newOp, 2) + "\n")
            assertTrue("durable new op can be linked",
                LockOp.linkCorruptJournalRecovery(file, marker, newOp.id))

            val afterLink = LockOp.cleanupCorruptedJournal(file)
            assertTrue("linked marker accepted: ${afterLink.failure}", afterLink.success)
            assertEquals(newOp.id, afterLink.marker?.recoveryBindOpId)
            assertEquals("verified_no_rewrite", afterLink.repairPath)
            assertTrue("clean active/archive equality is explicitly evidenced",
                afterLink.diagnostics.any {
                    it.contains("stage=archive_identity result=verified") &&
                        it.contains("format=timestamp_pipe_semicolon_kv") &&
                        it.contains("expected_marker=") && it.contains("found_marker=") &&
                        it.contains("backup=") && it.contains("archive_bytes=") &&
                        it.contains("active_bytes=") && it.contains("offset=not_applicable") &&
                        it.contains("repair_path=verified_no_rewrite")
                })
            assertEquals(LockOp.State.UNDEFINED, LockOp.parseJournal(file.readText()).ops[old.id]?.state)
            assertEquals(old.evidence, LockOp.parseJournal(file.readText()).ops[old.id]?.evidence)

            val done = newOp.copy(state = LockOp.State.DONE, reason = "verified")
            file.appendText(LockOp.journalLine(done, 3) + "\n")
            val afterFinish = LockOp.cleanupCorruptedJournal(file)
            assertTrue("later journal append/update remains accepted: ${afterFinish.failure}", afterFinish.success)
            assertEquals(newOp.id, afterFinish.marker?.recoveryBindOpId)
            val active = LockOp.parseJournal(file.readText())
            assertEquals(LockOp.State.UNDEFINED, active.ops[old.id]?.state)
            assertEquals(old.evidence, active.ops[old.id]?.evidence)
            assertEquals(LockOp.State.DONE, active.ops[newOp.id]?.state)
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun unlinkedRecoveryIsRecoveredFromTheDurablePlannedJournalRecord() {
        val dir = tempDir()
        try {
            val file = File(dir, "locksound_ops.log")
            val old = op("bind_old", 1, LockOp.State.UNDEFINED,
                "/data/local/tmp/voiceapp3_lock_bind_cccccccc.sh", "previous_restore_unknown")
            file.writeText(LockOp.journalLine(old, 1) + "\ncorrupt row\n")
            val initial = LockOp.cleanupCorruptedJournal(file)
            assertTrue(initial.success)
            val marker = initial.marker ?: error("marker missing")
            val recovery = op("bind_recovery", 2, LockOp.State.PLANNED,
                "/data/local/tmp/voiceapp3_lock_bind_dddddddd.sh",
                "journal_corrupt_recovery:${marker.originalSha256}")
            file.appendText(LockOp.journalLine(recovery, 2) + "\n")

            // Simulate process death after the new PLANNED row is durable but before marker rename.
            val restarted = LockOp.cleanupCorruptedJournal(file)
            assertTrue("restart recovers the link: ${restarted.failure}", restarted.success)
            assertEquals(recovery.id, restarted.marker?.recoveryBindOpId)
            val active = LockOp.parseJournal(file.readText())
            assertEquals(LockOp.State.UNDEFINED, active.ops[old.id]?.state)
            assertEquals(old.evidence, active.ops[old.id]?.evidence)
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun productionBlocksACompetingBindOnCorruptOrUnresolvedHistory() {
        val sound = File("app/src/main/java/com/example/voiceapp3/tools/LockSound.kt").readText()
        val cleanupStart = sound.indexOf("internal fun reconcilePendingOps(")
        val cleanupEnd = sound.indexOf("/** Тело сверки", cleanupStart)
        val reconcileBody = sound.substring(cleanupStart, cleanupEnd)
        assertTrue(reconcileBody.contains("LockOp.recoveryGate("))
        assertTrue(reconcileBody.contains("marker.unresolvedIds"))
        assertTrue(reconcileBody.contains("readOnlyPass = !allowRestore"))

        val bindStart = sound.indexOf("private fun applySystemLockSoundBind(")
        val bindEnd = sound.indexOf("// §5.2 iter47", bindStart)
        assertTrue(bindStart >= 0 && bindEnd > bindStart)
        val bindGate = sound.substring(bindStart, bindEnd)
        assertTrue(bindGate.contains("is LockOp.SoundRecovery.Conflict ->"))
        assertTrue(bindGate.contains("action=no_send"))
        assertFalse(bindGate.contains("mayStartDistinctBind"))
        assertFalse(bindGate.contains("action=send_separate"))
        assertFalse(sound.contains("LockOp.linkCorruptJournalRecovery(opFile(appCtx), marker, op.id)"))
        assertTrue(sound.contains("LockMountScripts.bindScript(stagePath)"))
        assertTrue(sound.contains("val appliedConfirmed = complete && journalConfirmed"))
    }

    private fun tempDir(): File = File.createTempFile("v69-separate-bind", "").let { file ->
        file.delete()
        check(file.mkdirs())
        file
    }
}
