package com.example.voiceapp3.tools

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * Task 5 — LOCK_SOUND: exact process evidence, bounded fail-closed scans, shell lifecycle,
 * quiescence/readback gating, and production evidence retention.
 *
 * Host `/bin/sh` and synthetic `/proc` fixtures exercise the actual generated commands. They do
 * not stand in for Android/toybox or a Geely head unit; device acceptance remains separate.
 */
class V74LockSoundLateShellSafetyTest {

    private val root = File.createTempFile("v74-locksound", "").apply {
        delete()
        mkdirs()
    }
    private val procRoot = File(root, "proc").apply { mkdirs() }
    private val target = "/vendor/etc/carlock/close.wav"
    private val bindEvidence = "/data/local/tmp/voiceapp3_lock_bind_0123456789abcdef.sh"

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun shell(command: String, cwd: File = root): Pair<Int, String> {
        val p = ProcessBuilder("/bin/sh", "-c", command)
            .directory(cwd)
            .redirectErrorStream(true)
            .start()
        val out = p.inputStream.bufferedReader().readText()
        assertTrue("shell terminates", p.waitFor(15, TimeUnit.SECONDS))
        return p.exitValue() to out
    }

    private fun writeCmdline(pid: Int, argv: List<String>, trailingNul: Boolean = true) {
        val dir = File(procRoot, pid.toString()).apply { mkdirs() }
        val payload = argv.joinToString("\u0000").toByteArray(StandardCharsets.UTF_8)
        File(dir, "cmdline").writeBytes(if (trailingNul) payload + byteArrayOf(0) else payload)
    }

    private fun evidenceOutput(
        path: String,
        proc: File = procRoot,
        maxEntries: Int = ScriptDelivery.MAX_PROC_SCAN_ENTRIES,
        maxCmdlineBytes: Int = ScriptDelivery.MAX_PROC_CMDLINE_BYTES,
        maxTotalBytes: Int = ScriptDelivery.MAX_PROC_TOTAL_CMDLINE_BYTES
    ): String {
        val command = ScriptDelivery.evidenceCommand(
            path = path,
            procRoot = proc.absolutePath,
            maxEntries = maxEntries,
            maxCmdlineBytes = maxCmdlineBytes,
            maxTotalCmdlineBytes = maxTotalBytes
        )
        val (rc, out) = shell(command)
        assertEquals("production evidence command exits cleanly: $out", 0, rc)
        return out
    }

    private fun facts(path: String, proc: File = procRoot): LockOp.EvidenceFacts =
        LockOp.parseEvidence(evidenceOutput(path, proc)) ?: error("evidence fields were not parsed")

    @Test
    fun argvSubstringAndCommandStringDoNotCountAsAnExactArgument() {
        val path = File(root, "voiceapp3_lock_bind_0123456789abcdef.sh").absolutePath
        writeCmdline(101, listOf("/system/bin/sh", "wrapper", "prefix-${path}-suffix"))
        writeCmdline(102, listOf("/system/bin/sh", "-c", "echo ${path} still-not-a-standalone-arg"))

        val out = evidenceOutput(path)
        val parsed = LockOp.parseEvidence(out)!!
        assertEquals("a substring in another argv element is not a match", false, parsed.processActive)
        assertTrue(out.contains("PROCESS_SCAN=complete"))
        assertTrue(out.contains("UNREADABLE=0"))
    }

    @Test
    fun exactWrapperArgumentAndUnterminatedFinalArgumentAreDetected() {
        val path = File(root, "wrapper path with spaces.sh").absolutePath
        writeCmdline(201, listOf("/system/bin/sh", "-c", "sleep 30", path))
        val first = facts(path)
        assertEquals("wrapper `$0`/command-name is an exact argv token", true, first.processActive)

        val emptyProc = File(root, "proc_unterminated").apply { mkdirs() }
        val dir = File(emptyProc, "301").apply { mkdirs() }
        val bytes = listOf("sh", "-c", "sleep 30", path).joinToString("\u0000")
            .toByteArray(StandardCharsets.UTF_8)
        File(dir, "cmdline").writeBytes(bytes)
        val secondOut = evidenceOutput(path, emptyProc)
        assertEquals("final argv token without its trailing NUL is still exact",
            true, LockOp.parseEvidence(secondOut)!!.processActive)
    }

    @Test
    fun realPreparedShellKeepsExactPathTokenAndDurableStartedDoneLifecycle() {
        val path = File(root, "active shell with spaces.sh").absolutePath
        val command = ScriptDelivery.directScript("sleep 2", "0123456789abcdef", path)
        val process = ProcessBuilder("/bin/sh", "-c", command)
            .directory(root)
            .redirectErrorStream(true)
            .start()
        var activeFacts: LockOp.EvidenceFacts? = null
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (System.nanoTime() < deadline && activeFacts == null) {
                if (File(path + ".started").isFile) {
                    val observed = LockOp.parseEvidence(evidenceOutput(path, File("/proc")))
                    if (observed?.processActive == true) activeFacts = observed
                }
                if (activeFacts == null) Thread.sleep(40)
            }
            assertNotNull("running wrapper exposes path as a complete argv token", activeFacts)
            val liveFacts = activeFacts!!
            val livePorts = ReconPorts(liveFacts, LockOp.Reconcile.OWN_LAYER_PRESENT)
            val liveStep = LockOp.reconStep(bindOp().copy(evidence = path), livePorts)
            assertEquals("a real late shell is held behind the recovery fence",
                "late_shell_active", liveStep.reason)
            assertEquals("active shell cannot trigger independent mount observation", 0, livePorts.observes)
            assertEquals("active shell cannot trigger restore", 0, livePorts.restores)
            assertEquals("started marker is exact", "started=1\n", File(path + ".started").readText())
            assertTrue("terminal is not fabricated while shell is running", !File(path + ".done").exists())
        } finally {
            assertTrue("wrapper exits", process.waitFor(5, TimeUnit.SECONDS))
            process.inputStream.bufferedReader().readText()
        }
        assertEquals("done marker is exact and durable", "rc=0\n", File(path + ".done").readText())
        val finalFacts = LockOp.parseEvidence(evidenceOutput(path, File("/proc")))!!
        assertTrue("terminal is proven after shell exits", finalFacts.terminalProven)
        assertTrue("a complete scan never reports the completed wrapper active",
            finalFacts.processActive != true)
    }

    @Test
    fun directLifecycleDoesNotOverwriteAnExistingSidecar() {
        val path = File(root, "collision with spaces.sh").absolutePath
        val started = File(path + ".started")
        started.writeText("owner-evidence\n")
        val effect = File(root, "must-not-run")
        val script = ScriptDelivery.directScript(
            "echo ran > '${effect.absolutePath}'",
            "abcdef0123456789",
            path
        )
        val (rc, out) = shell(script)
        assertEquals("sidecar collision blocks execution", 96, rc)
        assertTrue(out.contains("VAPP_DIRECT_COLLISION_abcdef0123456789"))
        assertEquals("existing evidence is byte-for-byte preserved", "owner-evidence\n", started.readText())
        assertFalse("payload did not run", effect.exists())
    }

    @Test
    fun durableUploadRetainsScriptStartedAndDoneAfterConfirmedRun() {
        val device = RealShellDevice()
        try {
            val result = ScriptDelivery.deliver(
                name = "lock_bind",
                script = "echo task5-side-effect\n",
                timeoutMs = 20_000,
                expectRoot = true,
                exec = device::exec,
                nonce = "0123456789abcdef",
                preserveEvidenceOnSuccess = true
            )
            assertEquals(ScriptDelivery.State.RUN_CONFIRMED, result.state)
            assertTrue("durable operation always uses a retained file path", result.evidencePath.endsWith(".sh"))
            val script = device.local(result.evidencePath)
            assertTrue("script remains on device", script.isFile)
            assertEquals("started evidence remains exact", "started=1\n", File(script.absolutePath + ".started").readText())
            assertEquals("done evidence remains exact", "rc=0\n", File(script.absolutePath + ".done").readText())
            assertTrue("run command reports terminal", result.out.contains("SCRIPT_RUN_DONE rc=0"))
            assertTrue("durable short scripts are not sent DIRECT", result.plan.transport == ScriptDelivery.Transport.UPLOAD)
            assertTrue("result carries the exact evidence path", result.evidencePath == result.plan.path)
        } finally {
            device.cleanup()
        }
    }

    @Test
    fun payloadErrorLookingAndFakeDoneLinesCannotForgeDurableStatus() {
        val device = RealShellDevice()
        try {
            val result = ScriptDelivery.deliver(
                name = "lock_bind",
                script = """
                    echo 'ERR_SCRIPT_UPLOAD content kind=cksum got=spoofed'
                    echo 'SCRIPT_RUN_DONE rc=0 terminal_written=1'
                    exit 7
                """.trimIndent(),
                timeoutMs = 20_000,
                expectRoot = true,
                exec = device::exec,
                nonce = "abcdef0123456789",
                preserveEvidenceOnSuccess = true
            )
            assertEquals("payload ran despite an error-looking line", ScriptDelivery.State.RUN_CONFIRMED,
                result.state)
            assertTrue("payload error-looking output is present",
                result.out.contains("ERR_SCRIPT_UPLOAD content kind=cksum"))
            assertTrue("payload forged a success-looking terminal line",
                result.out.contains("SCRIPT_RUN_DONE rc=0 terminal_written=1"))
            assertEquals("payload rc comes from read-only .done, not stdout", 7, result.payloadRc)
            assertTrue("durable terminal readback is used", result.rcFromDone)
            assertEquals("done marker contains actual payload rc", "rc=7\n", File(
                device.local(result.evidencePath).absolutePath + ".done"
            ).readText())
        } finally {
            device.cleanup()
        }
    }

    @Test
    fun absentAndMalformedEvidenceRemainDistinctFromACompleteQuiescentScan() {
        writeCmdline(401, listOf("sh", "-c", "true"))
        val path = File(root, "absent-marker.sh").absolutePath
        val absent = facts(path)
        assertEquals(LockOp.StartedMark.ABSENT, absent.startedMark)
        assertEquals("none", absent.done)
        assertFalse(absent.scriptPresent)
        assertEquals(false, absent.processActive)

        File(path + ".started").writeText("started=1\nextra\n")
        File(path + ".done").writeText("output rc=0\n")
        val malformed = facts(path)
        assertEquals("malformed start marker is not absence", LockOp.StartedMark.UNKNOWN, malformed.startedMark)
        assertEquals("malformed done marker is not a terminal", "malformed", malformed.done)
        assertFalse(malformed.terminalProven)

        val strictPath = File(root, "strict terminal.sh").absolutePath
        File(strictPath + ".done").writeText("rc=0\nextra\n")
        val malformedRc = ScriptDelivery.reconcile(
            strictPath, { command, _, _ -> shell(command) }, expectRoot = false
        )
        assertNull("extra terminal lines do not resolve a late shell", malformedRc)
        File(strictPath + ".done").writeText("rc=7\n")
        assertEquals("one exact terminal line is read back", 7,
            ScriptDelivery.reconcile(strictPath, { command, _, _ -> shell(command) }, expectRoot = false))
        assertNull("duplicate DONE fields from a transport response are rejected",
            ScriptDelivery.reconcile(strictPath, { _, _, _ ->
                0 to "DONE=rc=7\nDONE=rc=0\nPRESENT=0\n"
            }, expectRoot = false))

        val symlinkPath = File(root, "symlink-terminal.sh").absolutePath
        val targetFile = File(root, "symlink-target").apply { writeText("rc=0\n") }
        java.nio.file.Files.createSymbolicLink(
            File(symlinkPath + ".done").toPath(), targetFile.toPath()
        )
        assertNull("symlink terminal evidence is unknown, not trusted",
            ScriptDelivery.reconcile(symlinkPath,
                { command, _, _ -> shell(command) }, expectRoot = false))
    }

    @Test
    fun missingCmdlineAndUnreadableProcessRootAreUnknownNotIdle() {
        File(procRoot, "501").mkdirs() // PID exists, but cmdline is missing.
        val partial = facts(File(root, "partial.sh").absolutePath)
        assertNull("missing cmdline blocks a negative result", partial.processActive)

        val missingRoot = File(root, "no_such_proc_root")
        val noRoot = LockOp.parseEvidence(evidenceOutput(File(root, "no-root.sh").absolutePath, missingRoot))!!
        assertNull("unreadable process table cannot prove quiescence", noRoot.processActive)
    }

    @Test
    fun entryPerProcessByteAndAggregateByteLimitsFailClosed() {
        writeCmdline(601, listOf("sh", "one"))
        writeCmdline(602, listOf("sh", "two"))
        val path = File(root, "bounded.sh").absolutePath

        val entryLimited = LockOp.parseEvidence(evidenceOutput(path, maxEntries = 1))!!
        assertNull("entry cap prevents a complete negative scan", entryLimited.processActive)
        assertTrue(evidenceOutput(path, maxEntries = 1).contains("LIMITED=1"))

        val perFileLimited = LockOp.parseEvidence(
            evidenceOutput(path, maxCmdlineBytes = 2)
        )!!
        assertNull("oversized cmdline is unreadable, not nonmatching", perFileLimited.processActive)

        val aggregateLimited = LockOp.parseEvidence(
            evidenceOutput(path, maxTotalBytes = 6)
        )!!
        assertNull("aggregate byte cap prevents a negative result", aggregateLimited.processActive)
        assertTrue(evidenceOutput(path, maxTotalBytes = 6).contains("LIMITED=1"))
    }

    private class ReconPorts(
        private val bindFacts: LockOp.EvidenceFacts?,
        private val observed: LockOp.Reconcile?,
        private val restoreOutcome: LockOp.RestoreOutcome = LockOp.RestoreOutcome(
            sent = true, unknown = false, rc = 0,
            out = "STOCK_OK:/vendor/etc/carlock/close.wav\n",
            evidence = "/data/local/tmp/voiceapp3_lock_restore_1111111111111111.sh"
        )
    ) : LockOp.ReconPorts {
        var observes = 0
        var prepares = 0
        var restores = 0
        override fun evidence(op: LockOp.BindOp, path: String) =
            if (path == op.evidence) bindFacts else null
        override fun observe(op: LockOp.BindOp): LockOp.Reconcile? {
            observes++
            return observed
        }
        override fun prepareRestore(op: LockOp.BindOp): String {
            prepares++
            return "/data/local/tmp/voiceapp3_lock_restore_1111111111111111.sh"
        }
        override fun restore(op: LockOp.BindOp, attempt: String): LockOp.RestoreOutcome {
            restores++
            return restoreOutcome
        }
    }

    private fun bindOp() = LockOp.BindOp(
        id = "bind_v74",
        gen = 74L,
        desired = true,
        stage = "/data/local/tmp/carlock_custom_g74_abc.wav",
        targets = listOf(target),
        state = LockOp.State.UNDEFINED,
        evidence = bindEvidence
    )

    @Test
    fun quiescenceNeedsStartedCompleteNegativeScanAndIndependentStockReadback() {
        val quietFacts = LockOp.EvidenceFacts(
            started = "1", done = "none", scriptPresent = true,
            terminalProven = false, processActive = false
        )
        val ports = ReconPorts(quietFacts, LockOp.Reconcile.STOCK_RESTORED)
        val step = LockOp.reconStep(bindOp(), ports)
        assertEquals(LockOp.State.DONE, step.newState)
        assertEquals("independent readback must be consulted", 1, ports.observes)
        assertEquals("stock observation closes without an unnecessary restore", 0, ports.restores)

        val noStart = LockOp.EvidenceFacts(
            started = "0", done = "none", scriptPresent = false,
            terminalProven = false, processActive = false
        )
        val blocked = ReconPorts(noStart, LockOp.Reconcile.STOCK_RESTORED)
        val blockedStep = LockOp.reconStep(bindOp(), blocked)
        assertTrue(blockedStep.unresolved && blockedStep.lateShell)
        assertEquals("no started marker means no quiescence", 0, blocked.observes)
        assertEquals(0, blocked.restores)
    }

    @Test
    fun activeOrIncompleteScanBlocksRestoreAndMountedTargetsRequireObservedOwnership() {
        val active = LockOp.EvidenceFacts(
            started = "1", done = "none", scriptPresent = true,
            terminalProven = false, processActive = true
        )
        val activePorts = ReconPorts(active, LockOp.Reconcile.OWN_LAYER_PRESENT)
        val activeStep = LockOp.reconStep(bindOp(), activePorts)
        assertEquals("late_shell_active", activeStep.reason)
        assertEquals(0, activePorts.observes)
        assertEquals(0, activePorts.restores)

        val incomplete = active.copy(processActive = null)
        val incompletePorts = ReconPorts(incomplete, LockOp.Reconcile.STOCK_RESTORED)
        val incompleteStep = LockOp.reconStep(bindOp(), incompletePorts)
        assertEquals("late_shell_unproven", incompleteStep.reason)
        assertEquals(0, incompletePorts.observes)
        assertEquals(0, incompletePorts.restores)

        val quiet = active.copy(processActive = false)
        val ownedPorts = ReconPorts(quiet, LockOp.Reconcile.OWN_LAYER_PRESENT)
        val ownedStep = LockOp.reconStep(bindOp(), ownedPorts)
        assertEquals("only an independently observed owned layer authorizes journaled restore",
            LockOp.State.DONE, ownedStep.newState)
        assertEquals(1, ownedPorts.observes)
        assertEquals(1, ownedPorts.prepares)
        assertEquals(1, ownedPorts.restores)
    }

    @Test
    fun journaledProductionPathRetainsEvidenceAndDoesNotAutoRepairOrMigrate() {
        val base = File("app/src/main/java/com/example/voiceapp3/tools")
        val delivery = File(base, "ScriptDelivery.kt").readText()
        val adb = File(base, "AdbClient.kt").readText()
        val sound = File(base, "LockSound.kt").readText()

        assertTrue("durable prepared operations force file delivery",
            delivery.contains("preserveEvidence && plan0.transport == Transport.DIRECT"))
        assertTrue("durable upload writes no-clobber start and terminal markers",
            delivery.contains("retainEvidence: Boolean = false") &&
                delivery.contains("set -C; printf 'started=1") &&
                delivery.contains("set -C; printf 'rc=%s"))
        assertTrue("caller carries prepared evidence policy into delivery",
            adb.contains("preserveEvidenceOnSuccess = prep.preserveEvidence"))
        assertTrue("both LOCK_SOUND bind and restore use durable prepared delivery",
            sound.contains("\"lock_bind\", bindScript, nonce = bindNonce, preserveEvidence = true") &&
                sound.contains("ScriptDelivery.prepare(\"lock_restore\", script, preserveEvidence = true)"))

        val reconcileStart = sound.indexOf("internal fun reconcilePendingOps(")
        val reconcileEnd = sound.indexOf("private data class OffReadback", reconcileStart)
        assertTrue(reconcileStart >= 0 && reconcileEnd > reconcileStart)
        val reconcileBody = sound.substring(reconcileStart, reconcileEnd)
        assertTrue("reconcile log accurately states its fail-closed policy without claiming read-only execution",
            reconcileBody.contains("journal_policy=fail_closed") &&
                reconcileBody.contains("journal_repair=disabled") &&
                !reconcileBody.contains("journal_mutation=none"))
        assertFalse("reconciliation does not repair/archive a corrupt journal",
            reconcileBody.contains("cleanupCorruptedJournal(ctx)"))
        assertFalse("reconciliation does not migrate the legacy journal",
            reconcileBody.contains("migrateLegacyOp(ctx)"))

        val readStart = sound.indexOf("internal fun readOpJournal(")
        val readEnd = sound.indexOf("internal fun readEvidence(", readStart)
        val readBody = sound.substring(readStart, readEnd)
        assertFalse("journal read remains read-only for legacy records",
            readBody.contains("migrateLegacyOp(ctx)"))
        assertTrue("legacy presence blocks instead of being renamed/appended",
            readBody.contains("legacy_present_unmigrated"))

        val restoreStart = sound.indexOf("private fun restoreSystemLockSoundBind(ctx: Context)")
        val restoreEnd = sound.indexOf("internal fun isOurLockPath", restoreStart)
        val restoreBody = sound.substring(restoreStart, restoreEnd)
        assertTrue("OFF uses the journaled reconciliation path", restoreBody.contains("reconcilePendingOps"))
        assertFalse("OFF does not send an unjournaled restore script", restoreBody.contains("executeScript("))
        assertFalse("OFF does not delete staging/scripts/evidence", restoreBody.contains("rm -f"))

        assertTrue("committed operation scripts and sidecars are retained",
            sound.contains("LOCKSOUND_EVIDENCE_RETENTION") && sound.contains("task5_no_auto_delete"))
        assertTrue("read-only mount observers also use durable, logged evidence",
            sound.contains("ScriptDelivery.prepare(\"lock_observe\", script, preserveEvidence = true)") &&
                sound.contains("AdbClient.executePrepared(prepared, 15000, expectRoot = false)") &&
                sound.contains("retainCommittedEvidence(ctx, opId, \"mount_observer\", prepared.evidencePath)"))
        assertFalse("LOCK_SOUND does not use auto-cleaning detailed observer delivery",
            sound.contains("executeScriptDetailed(\"lock_observe\""))
        assertFalse("LockSound never invokes automatic evidence cleanup",
            sound.contains("ScriptDelivery.cleanCommand("))
        assertTrue("OFF status starts unknown and is cleared only with verified readback",
            sound.contains("PREF_LOCK_SOUND_OFF_VERIFIED, false") &&
                sound.contains("offVerified = true") &&
                sound.contains("off_independent_mount_readback") &&
                sound.contains("return Toggles45.APPLIED_UNKNOWN"))
        assertTrue("OFF result does not claim stock while readback is unknown",
            sound.contains("Выключение сохранено; состояние mount неизвестно, сверка выполняется"))
        assertTrue("OFF observer requires verified terminal and full target facts",
            sound.contains("result.state != ScriptDelivery.State.RUN_CONFIRMED") &&
                sound.contains("LockOp.reconcileDetail(result.payloadRc, result.out, allTargets)"))
        assertTrue("stage WAV and base64 payload are created with no-clobber redirections",
            sound.contains("set -C; cat > '\$stagePath'.b64") &&
                sound.contains("set -C; base64 -d '\$stagePath'.b64 > '\$stagePath'") &&
                sound.contains("STAGE_COLLISION reason=existing_file"))
        assertFalse("temporary base64 staging evidence is not auto-deleted",
            sound.contains("rm -f '\$stagePath'.b64"))
        assertTrue("stage retention log names WAV and base64 evidence paths",
            sound.contains("b64_path=\${stagePath}.b64") && sound.contains("task5_evidence_policy"))
        assertTrue("LOCK_SOUND staging-writer script uses durable evidence delivery",
            sound.contains("ScriptDelivery.prepare(") &&
                sound.contains("\"lock_wav\", copyScript, nonce = bindNonce, preserveEvidence = true") &&
                sound.contains("LOCKSOUND_STAGE_SCRIPT_PREPARED") && sound.contains("stage_copy"))
        assertFalse("LOCK_SOUND does not use auto-cleaning staging-script delivery",
            sound.contains("AdbClient.executeScript(\"lock_wav\""))
        assertTrue("completed delivery is not downgraded by an error-looking payload line",
            sound.contains("bindDetailed.state == ScriptDelivery.State.UPLOAD_INCOMPLETE") &&
                !sound.contains("bindRes.second.contains(\"ERR_SCRIPT_UPLOAD\")"))
        assertTrue("legacy archive is validated read-only, never migrated by reconciliation",
            sound.contains("legacyArchiveMismatch") &&
                sound.contains("legacy_migrated_archive_unrepresented") &&
                sound.contains("action=represented_read_only"))
    }
}
