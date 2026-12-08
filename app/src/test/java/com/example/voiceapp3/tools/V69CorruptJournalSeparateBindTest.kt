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
    fun journalCorruptionAllowsSeparateBindForKnownUnresolvedIdsOnlyOnWritablePass() {
        val recovery = LockOp.recoveryGate(
            unresolved = listOf("bind_a", "bind_b"),
            conflict = "journal_corrupt:broken=1",
            lateShell = emptyList(),
            readOnlyPass = false
        ) as LockOp.SoundRecovery.Conflict
        assertEquals(listOf("bind_a", "bind_b"), recovery.lateShellOps)
        assertTrue(recovery.mayStartDistinctBind)
        assertFalse(recovery.mayBind)
    }

    @Test
    fun corruptionOrOtherConflictsRemainBlockedWhenEvidenceIsInsufficient() {
        val readOnly = LockOp.recoveryGate(
            unresolved = listOf("bind_a"), conflict = "journal_corrupt:broken=1",
            lateShell = emptyList(), readOnlyPass = true
        ) as LockOp.SoundRecovery.Conflict
        assertTrue(readOnly.lateShellOps.isEmpty())
        assertFalse(readOnly.mayStartDistinctBind)

        val noKnownOps = LockOp.recoveryGate(
            unresolved = emptyList(), conflict = "journal_corrupt:broken=1",
            lateShell = emptyList(), readOnlyPass = false
        ) as LockOp.SoundRecovery.Conflict
        assertTrue(noKnownOps.lateShellOps.isEmpty())
        assertFalse(noKnownOps.mayStartDistinctBind)

        val unrelated = LockOp.recoveryGate(
            unresolved = listOf("bind_a"), conflict = "journal_unknown:io",
            lateShell = emptyList(), readOnlyPass = false
        ) as LockOp.SoundRecovery.Conflict
        assertTrue(unrelated.lateShellOps.isEmpty())
        assertFalse(unrelated.mayStartDistinctBind)
    }

    @Test
    fun lateShellExceptionStillRequiresAnExactSetMatch() {
        val exact = LockOp.recoveryGate(
            unresolved = listOf("bind_a"), conflict = "late_shell_possible:bind_a",
            lateShell = listOf("bind_a"), readOnlyPass = false
        ) as LockOp.SoundRecovery.Conflict
        assertEquals(listOf("bind_a"), exact.lateShellOps)

        val mismatch = LockOp.recoveryGate(
            unresolved = listOf("bind_a", "bind_b"), conflict = "late_shell_possible:bind_a",
            lateShell = listOf("bind_a"), readOnlyPass = false
        ) as LockOp.SoundRecovery.Conflict
        assertTrue(mismatch.lateShellOps.isEmpty())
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
    fun productionUsesCorruptionMarkerToSendDistinctBindAndLeavesOldOpsUntouched() {
        val sound = File("app/src/main/java/com/example/voiceapp3/tools/LockSound.kt").readText()
        val cleanupStart = sound.indexOf("internal fun reconcilePendingOps(")
        val cleanupEnd = sound.indexOf("/** Тело сверки", cleanupStart)
        val reconcileBody = sound.substring(cleanupStart, cleanupEnd)
        assertTrue(reconcileBody.contains("LockOp.recoveryGate("))
        assertTrue(reconcileBody.contains("marker.unresolvedIds"))
        assertTrue(reconcileBody.contains("readOnlyPass = !allowRestore"))

        val gateStart = sound.indexOf("private fun applySystemLockSoundBind(")
        val gateEnd = sound.indexOf("lateShellStages = oldOps.map { it.stage }", gateStart)
        assertTrue(gateStart >= 0 && gateEnd > gateStart)
        val bindGate = sound.substring(gateStart, gateEnd)
        assertTrue(bindGate.contains("recovery.reason.startsWith(\"journal_corrupt:\")"))
        assertTrue(sound.contains("LockOp.linkCorruptJournalRecovery(opFile(appCtx), marker, op.id)"))
        assertTrue(bindGate.contains("old.state == LockOp.State.UNDEFINED ||"))
        assertTrue(bindGate.contains("old.evidence.isNotBlank()"))
        assertTrue(bindGate.contains("journal.broken == 0"))
        assertTrue(sound.contains("action=send_separate"))

        val op = File("app/src/main/java/com/example/voiceapp3/tools/LockOp.kt").readText()
        assertTrue(op.contains("onlyJournalCorrupt -> unresolvedIds"))
        assertTrue(op.contains("recoveryBindOpId"))
    }

    private fun tempDir(): File = File.createTempFile("v69-separate-bind", "").let { file ->
        file.delete()
        check(file.mkdirs())
        file
    }
}
