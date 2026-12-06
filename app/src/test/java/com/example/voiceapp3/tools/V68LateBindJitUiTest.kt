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

    private fun lateBindPermission(recovery: LockOp.SoundRecovery): Boolean {
        val getter = reflectedMethod(recovery, "getMayStartDistinctBind", 0)
        assertNotNull("SoundRecovery must expose the narrowly scoped separate-bind decision", getter)
        return getter!!.invoke(recovery) as Boolean
    }

    @Test
    fun lateShellAllowsOnlyANewDistinctBindAndOnlyWhenItIsTheWholeConflict() {
        val allowed = LockOp.recoveryGate(
            unresolved = listOf("bind_old"),
            conflict = "late_shell_possible:bind_old",
            lateShell = listOf("bind_old"),
            readOnlyPass = false
        )!!
        assertTrue(allowed is LockOp.SoundRecovery.Conflict)
        assertTrue("permission is for a separate new operation, not a DONE claim", lateBindPermission(allowed))

        val mixed = LockOp.recoveryGate(
            unresolved = listOf("bind_old", "bind_other"),
            conflict = "late_shell_possible:bind_old",
            lateShell = listOf("bind_old"),
            readOnlyPass = false
        )!!
        assertFalse("another unresolved operation still blocks the exception", lateBindPermission(mixed))

        val foreignConflict = LockOp.recoveryGate(
            unresolved = listOf("bind_old"),
            conflict = "foreign_above:bind_old",
            lateShell = listOf("bind_old"),
            readOnlyPass = false
        )!!
        assertFalse("a foreign-layer conflict is not bypassed", lateBindPermission(foreignConflict))

        val readOnly = LockOp.recoveryGate(
            unresolved = listOf("bind_old"),
            conflict = "late_shell_possible:bind_old",
            lateShell = listOf("bind_old"),
            readOnlyPass = true
        )!!
        assertFalse("a read-only reconciliation pass never authorizes a bind", lateBindPermission(readOnly))

        val pending = LockOp.recoveryGate(listOf("bind_old"), null, emptyList(), readOnlyPass = false)!!
        assertFalse("ordinary pending remains blocked", lateBindPermission(pending))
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
    fun lockSoundUsesSeparateIdentityAndAllowsStackingOnlyAboveKnownLateShellStages() {
        val lockSound = source("src/main/java/com/example/voiceapp3/tools/LockSound.kt")
        assertTrue("only the explicit late-shell policy can continue after recovery",
            lockSound.contains("recovery.mayStartDistinctBind"))
        assertTrue("the exception is logged as a separate send, not as old-op completion",
            lockSound.contains("action=send_separate") && lockSound.contains("old_terminal=unknown"))
        assertTrue("previous unresolved stages are read from their own journal entries",
            lockSound.contains("lateShellStages"))
        assertTrue("the new bind passes only those known stages to the mount script",
            lockSound.contains("LockMountScripts.bindScript(stagePath, lateShellStages)"))
        assertTrue("each attempt has a fresh nonce in its stage identity",
            lockSound.contains("val bindNonce = ScriptDelivery.newNonce()") &&
                lockSound.contains("carlock_custom_g\${'$'}{gen}_\${'$'}{contentHash}_\${'$'}bindNonce.wav"))
        assertTrue("journal operation ID is tied to the new attempt nonce",
            lockSound.contains("val opId = \"bind_\${'$'}{gen}_\${'$'}bindNonce\""))
        assertTrue("delivery evidence uses that same nonce",
            lockSound.contains("ScriptDelivery.prepare(\"lock_bind\", bindScript, nonce = bindNonce)"))
        assertTrue("the new operation still gates applied on complete mount evidence and its own durable DONE",
            lockSound.contains("val appliedConfirmed = complete && journalConfirmed"))
        assertFalse("the exception does not bypass the prepared delivery path with a raw mount command",
            lockSound.contains("su 0 mount -o bind"))

        val stackMethod = reflectedMethod(LockMountScripts, "bindScript", 2)
        assertNotNull("bindScript must accept explicit prior late-shell stages only", stackMethod)
        val newStage = "/data/local/tmp/carlock_custom_g3_abcdef12_0123456789abcdef.wav"
        val oldStage = "/data/local/tmp/carlock_custom_g2_12345678.wav"
        val script = stackMethod!!.invoke(
            LockMountScripts,
            newStage,
            listOf(oldStage)
        ) as String
        assertTrue(script.contains("is_known_previous_root"))
        assertTrue(script.contains("action=stack_without_removal"))
        assertTrue("only the journaled prior staging path is allowlisted",
            script.contains("expected_root_for '$oldStage'"))

        val normalMethod = reflectedMethod(LockMountScripts, "bindScript", 1)
        assertNotNull("ordinary bind overload remains available", normalMethod)
        val ordinary = normalMethod!!.invoke(LockMountScripts, newStage) as String
        assertFalse("ordinary binds do not gain permission to stack over arbitrary layers",
            ordinary.contains("action=stack_without_removal"))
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
    fun jitUiUsesRuntimeStateAndPublishesItWithoutPreferenceFallback() {
        val panel = source("src/main/java/com/example/voiceapp3/ui/ToolsPanel.kt")
        val start = panel.indexOf("private fun addToggle(")
        val end = panel.indexOf("private fun addAppliedNote(", start)
        assertTrue("addToggle body found", start >= 0 && end > start)
        val toggle = panel.substring(start, end)
        assertTrue("the JIT fact is read from the runtime state key",
            toggle.contains("strState(\"perfJitState\")"))
        assertTrue("unknown is represented by a nullable runtime position",
            toggle.contains("JitRef.switchPositionOrNull"))
        assertFalse("JIT never falls back to prefs/last-known/default",
            toggle.contains("lastKnown ?: raw ?: def") || toggle.contains("jitConfirmed ?: \"unknown\", lastKnown"))
        assertTrue("unknown position is visually neutral and disabled unless a user click is pending",
            toggle.contains("jitPosition ?: false") && toggle.contains("jitPosition != null || pend != null"))

        val applyStart = panel.indexOf("private fun applyJitFact(")
        val applyEnd = panel.indexOf("private fun jitRuntimeLineText(", applyStart)
        assertTrue("applyJitFact body found", applyStart >= 0 && applyEnd > applyStart)
        val apply = panel.substring(applyStart, applyEnd)
        assertTrue("async unknown also renders neutral and disabled",
            apply.contains("sw.isEnabled = position != null") && apply.contains("position ?: false"))

        val backend = source("src/main/java/com/example/voiceapp3/tools/ToolsBackend.kt")
        assertTrue("state exposes runtime getprop fact as perfJitState",
            backend.contains("addProperty(\"perfJitState\", AppPerformance.jitConfirmedState(appContext))"))
    }
}
