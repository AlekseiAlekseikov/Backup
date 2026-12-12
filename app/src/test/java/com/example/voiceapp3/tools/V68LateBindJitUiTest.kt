package com.example.voiceapp3.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Method

/** Regression coverage for the v68 late-shell bind exception and runtime-only JIT UI state. */
class V68LateBindJitUiTest {

    private fun source(relative: String): String {
        val candidates = listOf(File(relative), File("app/$relative"), File("../app/$relative"))
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("Source not found: $relative (cwd=${File(".").absolutePath})")
    }

    private fun reflectedMethod(target: Any, name: String, parameterCount: Int): Method? =
        target.javaClass.methods.firstOrNull { it.name == name && it.parameterCount == parameterCount }

    @Test
    fun unresolvedConflictsNeverAuthorizeACompetingBind() {
        val cases = listOf(
            LockOp.recoveryGate(
                unresolved = listOf("bind_old"), conflict = "late_shell_possible:bind_old",
                lateShell = listOf("bind_old"), readOnlyPass = false
            ),
            LockOp.recoveryGate(
                unresolved = listOf("bind_old", "bind_other"), conflict = "late_shell_possible:bind_old",
                lateShell = listOf("bind_old"), readOnlyPass = false
            ),
            LockOp.recoveryGate(
                unresolved = listOf("bind_old"), conflict = "foreign_above:bind_old",
                lateShell = listOf("bind_old"), readOnlyPass = false
            ),
            LockOp.recoveryGate(
                unresolved = listOf("bind_old"), conflict = "late_shell_possible:bind_old",
                lateShell = listOf("bind_old"), readOnlyPass = true
            )
        )
        for (state in cases) {
            assertTrue("unresolved/foreign history remains a conflict", state is LockOp.SoundRecovery.Conflict)
            assertFalse("conflict never permits a side effect", state!!.mayBind)
        }
        val pending = LockOp.recoveryGate(listOf("bind_old"), null, emptyList(), readOnlyPass = false)!!
        assertTrue(pending is LockOp.SoundRecovery.Pending)
        assertFalse("ordinary pending also blocks", pending.mayBind)
    }

    @Test
    fun completingTheNewOperationDoesNotOverwriteOldUnknownEvidence() {
        val oldEvidence = "/data/local/tmp/voiceapp3_lock_bind_old.sh"
        val newEvidence = "/data/local/tmp/voiceapp3_lock_bind_new.sh"
        val old = LockOp.BindOp(
            id = "bind_2_old", gen = 2L, desired = true, stage = "/data/local/tmp/old.wav",
            targets = listOf("/vendor/etc/carlock/close.wav"), state = LockOp.State.UNDEFINED,
            reason = "late_shell_unproven", evidence = oldEvidence
        )
        val fresh = LockOp.BindOp(
            id = "bind_3_new", gen = 3L, desired = true, stage = "/data/local/tmp/new.wav",
            targets = old.targets, state = LockOp.State.PLANNED, evidence = newEvidence
        )
        val journal = LockOp.parseJournal(
            LockOp.journalLine(old, 1L) + "\n" +
                LockOp.journalLine(fresh, 2L) + "\n" +
                LockOp.journalLine(fresh.copy(state = LockOp.State.DONE), 3L)
        )
        assertEquals("the old operation stays unresolved", LockOp.State.UNDEFINED, journal.ops[old.id]?.state)
        assertEquals("the old delivery evidence is not replaced", oldEvidence, journal.ops[old.id]?.evidence)
        assertEquals("only the new operation receives its own DONE", LockOp.State.DONE, journal.ops[fresh.id]?.state)
        assertEquals(listOf(old.id), journal.unresolved().map { it.id })
    }

    @Test
    fun lockSoundBlocksConflictsBeforeCreatingACompetingBind() {
        val lockSound = source("src/main/java/com/example/voiceapp3/tools/LockSound.kt")
        assertTrue("conflict handling returns without sending",
            lockSound.contains("is LockOp.SoundRecovery.Conflict ->") &&
                lockSound.contains("action=no_send") && lockSound.contains("return@post"))
        assertFalse("no separate bind exception remains", lockSound.contains("mayStartDistinctBind"))
        assertFalse("no old late-shell operation is stacked under a new bind",
            lockSound.contains("action=send_separate") || lockSound.contains("lateShellStages"))
        assertTrue("normal bind does not pass unresolved stages",
            lockSound.contains("LockMountScripts.bindScript(stagePath)"))
        assertTrue("each attempt has a fresh nonce in its stage identity",
            lockSound.contains("val bindNonce = ScriptDelivery.newNonce()") &&
                lockSound.contains("carlock_custom_g${'$'}{gen}_${'$'}{contentHash}_${'$'}bindNonce.wav"))
        assertTrue("journal operation ID is tied to the new attempt nonce",
            lockSound.contains("val opId = \"bind_${'$'}{gen}_${'$'}bindNonce\""))
        assertTrue("delivery evidence uses that same nonce",
            lockSound.contains("ScriptDelivery.prepare(\"lock_bind\", bindScript, nonce = bindNonce)"))
        assertTrue("the bind still gates applied on complete mount evidence and its own durable DONE",
            lockSound.contains("val appliedConfirmed = complete && journalConfirmed"))
        assertFalse("no raw mount command bypasses the prepared delivery path",
            lockSound.contains("su 0 mount -o bind"))
    }

    @Test
    fun generationChangeLeavesTheOldAttemptUnresolvedAndNeverAppliedAsCurrent() {
        val lockSound = source("src/main/java/com/example/voiceapp3/tools/LockSound.kt")
        val generationCheck = lockSound.indexOf("val genChanged = bindGen != gen")
        assertTrue("bind compares the captured generation to the current owner generation",
            generationCheck >= 0)
        val staleStart = lockSound.indexOf("if (genChanged || desiredOff)", generationCheck)
        val nextBranch = lockSound.indexOf("\n                if (ok) {", staleStart)
        assertTrue("stale-generation branch is bounded before the normal success branch",
            staleStart > generationCheck && nextBranch > staleStart)
        val stale = lockSound.substring(staleStart, nextBranch)
        assertTrue("stale attempt is durably left unresolved with its original identity",
            stale.contains("finishOpJournal(appCtx, op, LockOp.State.UNDEFINED,"))
        assertTrue("current intent is reconciled after stale completion",
            stale.contains("convergeAfterBind(appCtx, desiredOff)"))
        assertTrue("stale intent is not marked applied", stale.contains("markApplied(appCtx, false"))
        assertFalse("old evidence is not cleaned before durable resolution",
            stale.contains("cleanupCommittedBindEvidence"))
    }

    private fun runtimeJitPosition(state: String): Boolean? {
        val method = reflectedMethod(JitRef, "switchPositionOrNull", 1)
        assertNotNull("JIT runtime position must be three-valued", method)
        return method!!.invoke(JitRef, state) as Boolean?
    }

    @Test
    fun jitRuntimePositionHasAnExplicitNeutralUnknownValue() {
        assertEquals(true, runtimeJitPosition("on"))
        assertEquals(false, runtimeJitPosition("off"))
        assertNull("unknown must not become a preference/default position", runtimeJitPosition("unknown"))
        assertNull(runtimeJitPosition("unexpected"))
    }

    @Test
    fun jitUiUsesSavedIntentAndPublishesPropertyAndActivitySeparately() {
        val panel = source("src/main/java/com/example/voiceapp3/ui/ToolsPanel.kt")
        val start = panel.indexOf("private fun addToggle(")
        val end = panel.indexOf("private fun addAppliedNote(", start)
        assertTrue("addToggle body found", start >= 0 && end > start)
        val toggle = panel.substring(start, end)
        assertTrue("the saved intent is the JIT switch source",
            toggle.contains("strState(\"perfJitPreferenceState\")"))
        assertTrue("unknown intent is a nullable position",
            toggle.contains("JitRef.intentPositionOrNull"))
        assertFalse("runtime property is not used to reposition the intent toggle",
            toggle.contains("strState(\"perfJitState\")") || toggle.contains("switchPositionOrNull"))
        assertTrue("unknown intent is neutral and disabled unless a user click is pending",
            toggle.contains("jitPosition ?: false") && toggle.contains("jitPosition != null || pend != null"))

        val lineStart = panel.indexOf("private fun addJitRuntimeLine(")
        val lineEnd = panel.indexOf("private fun addText(", lineStart)
        assertTrue("runtime diagnostics body found", lineStart >= 0 && lineEnd > lineStart)
        val line = panel.substring(lineStart, lineEnd)
        assertTrue("the line reports process-local activity", line.contains("runtime activity:"))
        assertFalse("the readback path does not change Switch.isChecked", line.contains("isChecked"))

        val backend = source("src/main/java/com/example/voiceapp3/tools/ToolsBackend.kt")
        assertTrue("compatibility runtime property state remains available",
            backend.contains("addProperty(\"perfJitState\", JitRef.confirmedState(jitFact))"))
        assertTrue("the saved intent state remains separate",
            backend.contains("perfJitPreferenceState") && backend.contains("perfJitIntentState"))
        assertTrue("process runtime evidence is a separate snapshot field",
            backend.contains("perfJitRuntimeActivity"))
    }
}
