package com.example.voiceapp3.tools

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * iter65/67 — механизм JIT по reference flow ([JitMech]), с явным profile-property readback gate.
 * Текущий chain исполняется настоящим `/bin/sh` с заглушками, включая отказ restart на mismatch.
 */
class Iter65JitMechTest {

    // ─────────── фейки ───────────

    private class MemPrefs : JitMech.Prefs {
        val m = LinkedHashMap<String, Any>()
        var failWrites = false
        var failWriteKey: String? = null
        override fun putBool(key: String, value: Boolean): Boolean {
            if (failWrites || failWriteKey == key) return false
            m[key] = value
            return true
        }
        override fun getBool(key: String): Boolean? = m[key] as? Boolean
        override fun putString(key: String, value: String): Boolean {
            if (failWrites || failWriteKey == key) return false
            m[key] = value
            return true
        }
        override fun getString(key: String): String? = m[key] as? String
        override fun remove(key: String): Boolean { m.remove(key); return true }
        override fun contains(key: String): Boolean = m.containsKey(key)
    }

    private class FakeWifi(var on: Boolean?) : JitMech.Wifi {
        val sets = mutableListOf<Boolean>()
        override fun isEnabled(): Boolean? = on
        override fun setEnabled(on: Boolean): Boolean? { sets += on; this.on = on; return true }
    }

    private class FakeShell(val reply: (String) -> Pair<Int, String>) : JitMech.Shell {
        val calls = mutableListOf<Pair<String, Int>>()
        override fun exec(command: String, timeoutMs: Int): Pair<Int, String> {
            synchronized(calls) { calls += command to timeoutMs }
            return reply(command)
        }
    }

    private class FakeScheduler : JitMech.Scheduler {
        val tasks = mutableListOf<Pair<Long, () -> Unit>>()
        override fun postDelayed(delayMs: Long, task: () -> Unit) { tasks += delayMs to task }
    }

    private val lines = java.util.Collections.synchronizedList(mutableListOf<String>())
    private fun log(s: String) { lines += s }

    @Before fun setUp() { JitMech.resetForTest(); lines.clear() }
    @After fun tearDown() { JitMech.resetForTest() }

    // ─────────── 1. явная цепочка с покомандным readback ───────────

    @Test
    fun chainSetsAndReadsBothRuntimePropertiesBeforeOneGatedRestart() {
        for ((want, expected) in listOf(true to "true", false to "false")) {
            val script = JitMech.chainScript(want)
            assertEquals("svc wifi disable", script.lines().first())
            val drain = script.indexOf("ip rule show")
            val umount = script.indexOf("umount -l")
            val usejitSet = script.indexOf("setprop dalvik.vm.usejit $expected")
            val usejitRead = script.indexOf("getprop dalvik.vm.usejit")
            val profilesSet = script.indexOf("setprop dalvik.vm.usejitprofiles $expected")
            val profilesRead = script.indexOf("getprop dalvik.vm.usejitprofiles")
            val restartRequest = script.indexOf("JIT_RESTART_REQUEST target=zygote status=sent")
            val restart = script.indexOf("setprop ctl.restart zygote")
            assertTrue(drain >= 0 && drain < umount && umount < usejitSet)
            assertTrue(usejitSet < usejitRead && usejitRead < profilesSet && profilesSet < profilesRead)
            assertTrue(profilesRead < restartRequest && restartRequest < restart)
            assertEquals(1, Regex("setprop ctl\\.restart zygote").findAll(script).count())
            assertTrue(script.contains("JIT_RESTART_REQUEST target=zygote status=skipped"))
            assertTrue(script.contains("while [ \$_n -lt 20 ]"))
            assertTrue(script.contains("grep ' /data/app/' /proc/mounts"))
            assertFalse(script.contains("persist."))
        }
    }

    @Test
    fun chainOnlyChangesTheTwoExplicitRuntimeValues() {
        val normalizedOn = JitMech.chainScript(true)
            .replace("setprop dalvik.vm.usejit true", "setprop dalvik.vm.usejit false")
            .replace("setprop dalvik.vm.usejitprofiles true", "setprop dalvik.vm.usejitprofiles false")
            .replace("= \"true\"", "= \"false\"")
        assertEquals(normalizedOn, JitMech.chainScript(false))
        assertTrue(AdbClient.inlinePayloadBytes(JitMech.chainScript(false)) <= 3_500)
    }

    @Test
    fun chainHasNoForbiddenCommands() {
        for (want in listOf(true, false)) {
            val script = JitMech.chainScript(want)
            for (bad in listOf("persist.", "rule del", "flush", "ndc", "settings",
                    "setenforce", "kill", "pkill", "route add", "iptables", "startSoftAp", "ap0")) {
                assertFalse("в цепочке «$bad»", script.contains(bad))
            }
            assertFalse("automatic JIT click does not force-stop packages", script.contains("am force-stop"))
            assertFalse("automatic JIT click does not force compile", script.contains(" -f "))
            assertEquals(1, Regex("setprop ctl\\.restart zygote").findAll(script).count())
        }
    }

    // ─────────── 1b. цепочка под настоящим /bin/sh ───────────

    private data class ChainRun(val calls: List<String>, val output: String, val rc: Int)

    private fun runChain(
        rules: Int,
        mounts: List<String>,
        want: Boolean = true,
        readbackUseJit: String? = null,
        readbackProfiles: String? = null,
        failSetpropName: String? = null,
    ): ChainRun {
        val dir = File.createTempFile("jit65", "").let { it.delete(); it.mkdirs(); it }
        try {
            val calls = File(dir, "calls.log")
            val realGrep = listOf("/bin/grep", "/usr/bin/grep").first { File(it).exists() }
            val fakeMounts = File(dir, "mounts").apply { writeText(mounts.joinToString("\n", postfix = "\n")) }
            fun stub(name: String, body: String) = File(dir, name).apply {
                writeText("#!/bin/sh\necho \"$name \$*\" >> '${calls.path}'\n$body\n"); setExecutable(true)
            }
            stub("svc", "")
            stub("sleep", "")
            stub("setprop", "[ \"\$FAIL_SETPROP_NAME\" = \"\$1\" ] && exit 3; exit 0")
            stub("getprop", "if [ \"\$1\" = dalvik.vm.usejit ]; then echo \"\$FAKE_USEJIT\"; else echo \"\$FAKE_PROFILES\"; fi")
            stub("umount", "")
            stub("ip", "i=0; while [ \$i -lt $rules ]; do echo \"\$i: from all oif wlan0 lookup wlan0\"; i=\$((i+1)); done")
            File(dir, "grep").apply {
                writeText("#!/bin/sh\ncase \"\$*\" in *'/proc/mounts'*) exec $realGrep ' /data/app/' '${fakeMounts.path}';; esac\n" +
                    "exec $realGrep \"\$@\"\n")
                setExecutable(true)
            }
            val script = File(dir, "chain.sh").apply { writeText(JitMech.chainScript(want)) }
            val pb = ProcessBuilder("/bin/sh", script.path).redirectErrorStream(true)
            pb.environment()["PATH"] = dir.path + ":" + (System.getenv("PATH") ?: "/usr/bin:/bin")
            pb.environment()["FAKE_USEJIT"] = readbackUseJit ?: if (want) "true" else "false"
            pb.environment()["FAKE_PROFILES"] = readbackProfiles ?: if (want) "true" else "false"
            pb.environment()["FAIL_SETPROP_NAME"] = failSetpropName ?: ""
            val p = pb.start()
            val output = p.inputStream.bufferedReader().readText()
            assertTrue("chain shell timed out", p.waitFor(30, TimeUnit.SECONDS))
            return ChainRun(if (calls.exists()) calls.readLines() else emptyList(), output, p.exitValue())
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun drainStopsAtOnceWhenNoRulesAndReadbacksAllowOneRestart() {
        val run = runChain(rules = 0, mounts = emptyList())
        val c = run.calls
        assertEquals(0, run.rc)
        assertEquals("svc wifi disable", c.first())
        assertEquals(1, c.count { it == "ip rule show" })
        assertEquals(0, c.count { it.startsWith("sleep") })
        assertEquals(listOf(
            "setprop dalvik.vm.usejit true", "getprop dalvik.vm.usejit",
            "setprop dalvik.vm.usejitprofiles true", "getprop dalvik.vm.usejitprofiles",
            "setprop ctl.restart zygote",
        ), c.filter { it.startsWith("setprop") || it.startsWith("getprop") })
        assertTrue(run.output.contains("JIT_RESTART_REQUEST target=zygote status=sent"))
    }

    @Test
    fun drainGivesUpAfterTwentyIterationsAndCanApplyOffAfterReadback() {
        val run = runChain(rules = 99, mounts = emptyList(), want = false)
        val c = run.calls
        assertEquals(20, c.count { it == "ip rule show" })
        assertEquals(20, c.count { it == "sleep 1" })
        assertEquals(1, c.count { it == "setprop ctl.restart zygote" })
        assertTrue(c.indexOf("setprop dalvik.vm.usejit false") < c.indexOf("getprop dalvik.vm.usejit"))
        assertTrue(c.indexOf("setprop dalvik.vm.usejitprofiles false") < c.indexOf("getprop dalvik.vm.usejitprofiles"))
        assertEquals("setprop ctl.restart zygote", c.last())
    }

    @Test
    fun restartIsSkippedWhenEitherPropertyReadbackDoesNotMatch() {
        val usejitMismatch = runChain(0, emptyList(), want = true, readbackUseJit = "false")
        assertFalse(usejitMismatch.calls.any { it == "setprop ctl.restart zygote" })
        assertTrue(usejitMismatch.output.contains("JIT_RESTART_REQUEST target=zygote status=skipped"))
        assertTrue(usejitMismatch.output.contains("JIT_STEP name=usejit setprop_rc=0 readback_rc=0 readback=false"))

        val profilesMismatch = runChain(0, emptyList(), want = true, readbackProfiles = "false")
        assertFalse(profilesMismatch.calls.any { it == "setprop ctl.restart zygote" })
        assertTrue(profilesMismatch.output.contains("JIT_RESTART_REQUEST target=zygote status=skipped"))
        assertTrue(profilesMismatch.output.contains("JIT_STEP name=usejitprofiles setprop_rc=0 readback_rc=0 readback=false"))
    }

    @Test
    fun restartIsSkippedWhenSetpropFailsEvenIfReadbackMatches() {
        val run = runChain(0, emptyList(), want = true, failSetpropName = "dalvik.vm.usejitprofiles")
        assertFalse(run.calls.any { it == "setprop ctl.restart zygote" })
        assertTrue(run.output.contains("JIT_STEP name=usejitprofiles setprop_rc=3"))
        assertTrue(run.output.contains("JIT_RESTART_REQUEST target=zygote status=skipped"))
    }

    @Test
    fun umountOnlyDataAppMountsAndBeforeSetprop() {
        val c = runChain(rules = 0, mounts = listOf(
            "/dev/block/dm-2 /data/app/com.a-1==/base.apk ext4 ro 0 0",
            "/dev/block/dm-2 /data/data/com.b ext4 rw 0 0",
            "tmpfs /data/app/com.c-2==/lib tmpfs rw 0 0",
            "/dev/block/dm-0 /system ext4 ro 0 0")).calls
        val um = c.filter { it.startsWith("umount") }
        assertEquals(listOf("umount -l /data/app/com.a-1==/base.apk", "umount -l /data/app/com.c-2==/lib"), um)
        assertTrue(c.indexOfLast { it.startsWith("umount") } < c.indexOf("setprop dalvik.vm.usejit true"))
    }

    // ─────────── 3. maps / формула ───────────

    @Test
    fun mapsNeedsExecutableRights() {
        val x = "7f00-7f10 r-xp 00000000 00:05 123 /data/dalvik-cache/arm64/jit-cache"
        val rw = "7f00-7f10 rw-p 00000000 00:05 123 /dev/ashmem/dalvik-jit-code-cache (deleted)"
        assertEquals(true, JitMech.cacheExecutable("$rw\n$x\n"))
        assertEquals(true, JitMech.cacheExecutable("7f00-7f10 rwxp 0 0:0 1 [anon:dalvik-jit-code-cache]"))
        assertEquals(true, JitMech.cacheExecutable("7f00-7f10 r-xs 0 0:0 1 /dev/ashmem/dalvik-jit-code-cache"))
        assertEquals(false, JitMech.cacheExecutable(rw))
        assertNull("нет строк кэша — неизвестно, не false",
            JitMech.cacheExecutable("7f00-7f10 r-xp 0 0:0 1 /system/lib64/libc.so"))
        assertNull(JitMech.cacheExecutable(null))
    }

    @Test
    fun verdictTable() {
        // Only a direct property match decides the explicit click request.
        val t = listOf(
            (true to true) to true,
            (true to false) to false,
            (false to false) to true,
            (false to true) to false,
        )
        for ((requestAndProperty, expected) in t) {
            assertEquals("$requestAndProperty", expected,
                JitMech.verdictOk(requestAndProperty.first, requestAndProperty.second))
        }
    }

    @Test
    fun restaurarFormat() {
        assertEquals("wifi=1", JitMech.restaurarValue(true))
        assertEquals("wifi=0", JitMech.restaurarValue(false))
        assertEquals(JitMech.Restaurar(true), JitMech.parseRestaurar("wifi=1"))
        assertEquals(JitMech.Restaurar(false), JitMech.parseRestaurar("wifi=0"))
        assertEquals("ap игнорируется", JitMech.Restaurar(true), JitMech.parseRestaurar("wifi=1,ap=1"))
        for (bad in listOf(null, "", "wifi=2", " wifi=1", "wifi=1 ", "wifi=1,ap=2", "undefined", "ap=1"))
            assertNull("«$bad»", JitMech.parseRestaurar(bad))
    }

    // ─────────── 1. клик ───────────

    @Test
    fun clickWritesPrefsAndSchedulesFirstRound() {
        val prefs = MemPrefs(); val wifi = FakeWifi(true)
        val shell = FakeShell { 0 to "" }
        val before = System.currentTimeMillis()
        val r = JitMech.click(prefs, wifi, shell, want = true, log = ::log)
        assertEquals(true, prefs.m["jit_pedido"])
        assertEquals(true, prefs.m["perf_auto_otimizar"])
        assertEquals("wifi=1", prefs.m["jit_restaurar"])
        assertEquals(7, prefs.m.size)
        assertEquals("unknown", prefs.m[JitMech.KEY_GENERATION])
        assertEquals("unknown", prefs.m[JitMech.KEY_UI_CLICK_ID])
        val due = prefs.m[JitLearningPolicy.NEXT_ROUND_PREF]?.toString()?.toLongOrNull()
        assertTrue("first speed-profile round is due after about two hours",
            due != null && due - before in JitLearningPolicy.FIRST_ROUND_DELAY_MS..(JitLearningPolicy.FIRST_ROUND_DELAY_MS + 1_000L))
        assertTrue(lines.any { it.startsWith("JIT_INTENT ") && it.contains("want=on") })
        assertEquals(listOf(JitMech.chainScript(true) to 40_000), shell.calls)
        assertTrue(r.sent && r.prefsOk)
        assertFalse("флаг снят после возврата", JitMech.busy())
    }

    @Test
    fun requiredRestorePreferenceFailureBlocksTheRuntimeChain() {
        val prefs = MemPrefs().apply { failWriteKey = JitMech.KEY_RESTAURAR }
        val shell = FakeShell { 0 to "" }
        val result = JitMech.click(prefs, FakeWifi(true), shell, want = true, log = ::log)
        assertFalse(result.sent)
        assertEquals("prefs_write_or_readback_failed", result.refused)
        assertFalse(result.prefsOk)
        assertTrue("no runtime command when restore evidence is not saved", shell.calls.isEmpty())
        assertTrue(lines.any { it.contains("phase=prefs") && it.contains("transport=not_sent") })
    }

    @Test
    fun clickOffWithWifiUnreadablePreservesRoundDueEvidence() {
        val prefs = MemPrefs().apply { m[JitLearningPolicy.NEXT_ROUND_PREF] = "123" }
        JitMech.click(prefs, FakeWifi(null), FakeShell { 0 to "" }, want = false, log = ::log)
        assertEquals("wifi=0", prefs.m["jit_restaurar"])
        assertEquals(false, prefs.m["jit_pedido"])
        assertEquals(false, prefs.m["perf_auto_otimizar"])
        assertTrue(prefs.contains(JitLearningPolicy.NEXT_ROUND_PREF))
        assertEquals("123", prefs.m[JitLearningPolicy.NEXT_ROUND_PREF])
        assertTrue(lines.any { it.startsWith("JIT_INTENT ") && it.contains("want=off") && it.contains("round_due_policy=preserve") })
    }

    /** 1.0.66: транспорт, который умеет доказать доставку (adbd ответил OKAY на OPEN). */
    private class SentShell(val opened: Boolean, val rc: Int = 0) : JitMech.Shell {
        val calls = mutableListOf<String>()
        override fun exec(command: String, timeoutMs: Int): Pair<Int, String> { calls += command; return rc to "" }
        override fun execNotify(command: String, timeoutMs: Int, onSent: () -> Unit): Pair<Int, String> {
            calls += command
            if (opened) onSent()
            return rc to (if (opened) "" else "ERR_ADB_IO")
        }
    }

    @Test
    fun chainSentIsLoggedWhenTransportConfirmsDeliveryBeforeAnyReply() {
        val shell = SentShell(opened = true)
        val r = JitMech.click(MemPrefs(), FakeWifi(true), shell, want = true, log = ::log)
        assertEquals("одна команда — литерал", listOf(JitMech.chainScript(true)), shell.calls)
        val sent = lines.filter { it.startsWith("JIT_CHAIN_SENT ") }
        assertEquals(1, sent.size)
        assertTrue(sent[0], sent[0].startsWith("JIT_CHAIN_SENT op_id="))
        assertTrue(sent[0], sent[0].contains("want=true") && sent[0].contains("meaning=remote_shell_started_not_success"))
        val iIntent = lines.indexOfFirst { it.startsWith("JIT_INTENT ") && it.contains("want=on") }
        val iSent = lines.indexOf(sent[0])
        val iRet = lines.indexOfFirst { it.startsWith("JIT_CHAIN_RETURNED ") }
        assertTrue("порядок: intent → SENT → RETURNED", iIntent in 0 until iSent && iSent < iRet)
        assertTrue(r.delivered)
        assertTrue(lines[iRet], lines[iRet].contains("delivered=true"))
    }

    @Test
    fun noChainSentWhenTransportNeverOpenedTheShell() {
        val r = JitMech.click(MemPrefs(), FakeWifi(true), SentShell(opened = false, rc = 1), want = false, log = ::log)
        assertTrue(lines.none { it.startsWith("JIT_CHAIN_SENT") })
        assertFalse(r.delivered)
        assertTrue(lines.single { it.startsWith("JIT_CHAIN_RETURNED ") }.contains("delivered=false"))
    }

    @Test
    fun secondClickWhileFirstInFlightIsRefused() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val shell = FakeShell { entered.countDown(); release.await(5, TimeUnit.SECONDS); 0 to "" }
        val t = Thread { JitMech.click(MemPrefs(), FakeWifi(true), shell, true, ::log) }.apply { start() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val second = JitMech.click(MemPrefs(), FakeWifi(true), shell, false, ::log)
        release.countDown(); t.join(5_000)
        assertEquals("busy", second.refused)
        assertEquals(1, shell.calls.size)
    }

    // ─────────── 2. watchdog ───────────

    @Test
    fun watchdogRestoresWifiAfter15sAndRemovesKey() {
        val prefs = MemPrefs().apply { m["jit_restaurar"] = "wifi=1" }
        val wifi = FakeWifi(false); val sch = FakeScheduler()
        val r = JitMech.watchdogStart(prefs, wifi, sch, alive = { true }, log = ::log)
        assertEquals(JitMech.Restaurar(true), r)
        assertFalse("one-shot", prefs.contains("jit_restaurar"))
        assertEquals(listOf(15_000L), sch.tasks.map { it.first })
        assertTrue("до 15 с сеть не трогаем", wifi.sets.isEmpty())
        sch.tasks.single().second()
        assertEquals(listOf(true), wifi.sets)
        assertTrue(lines.any { it == "JIT: restaurado após o restart (wifi=true); wifi agora=true" })
    }

    @Test
    fun watchdogDoesNotTouchWifiWhenItWasOffOrAlreadyOn() {
        for ((snap, now) in listOf("wifi=0" to false, "wifi=1" to true)) {
            val prefs = MemPrefs().apply { m["jit_restaurar"] = snap }
            val wifi = FakeWifi(now); val sch = FakeScheduler()
            JitMech.watchdogStart(prefs, wifi, sch, { true }, ::log)
            sch.tasks.single().second()
            assertTrue("$snap/$now", wifi.sets.isEmpty())
        }
    }

    @Test
    fun watchdogIgnoresBadFormatAndDeadService() {
        val bad = MemPrefs().apply { m["jit_restaurar"] = "undefined" }
        val sch = FakeScheduler()
        assertNull(JitMech.watchdogStart(bad, FakeWifi(false), sch, { true }, ::log))
        assertTrue("ключ не трогается, как в DEX", bad.contains("jit_restaurar"))
        assertTrue(sch.tasks.isEmpty())
        assertNull(JitMech.watchdogStart(MemPrefs(), FakeWifi(false), sch, { true }, ::log))
        val prefs = MemPrefs().apply { m["jit_restaurar"] = "wifi=1" }
        val wifi = FakeWifi(false); val sch2 = FakeScheduler()
        JitMech.watchdogStart(prefs, wifi, sch2, alive = { false }, log = ::log)
        sch2.tasks.single().second()
        assertTrue(wifi.sets.isEmpty())
    }

    // ─────────── 3. сверка ───────────

    private val execMaps = "1-2 r-xp 0 0:0 1 /dev/ashmem/dalvik-jit-code-cache"
    private val rwMaps = "1-2 rw-p 0 0:0 1 /dev/ashmem/dalvik-jit-code-cache"

    @Test
    fun verifyOkRemovesPedido() {
        val prefs = MemPrefs().apply { m["jit_pedido"] = true }
        val v = JitMech.verify(prefs, FakeShell { 0 to "true\n" }, ::log)
        assertEquals(true, v.ok); assertFalse(v.notApplied)
        assertFalse(prefs.contains("jit_pedido"))
        assertTrue(lines.any {
            it.contains("JIT_VERIFY ") && it.contains("pedido=true property=dalvik.vm.usejit:true")
        })
    }

    @Test
    fun matchingPropertyConfirmsRequestWithoutMapEvidence() {
        val prefs = MemPrefs().apply { m["jit_pedido"] = true }
        val v = JitMech.verify(prefs, FakeShell { 0 to "true" }, ::log)
        assertEquals(true, v.ok); assertFalse(v.notApplied)
        assertFalse("the property match clears the click request", prefs.contains("jit_pedido"))
        assertEquals("true", v.propertyFact?.raw)
    }

    @Test
    fun verifyDoesNotClearANewerRequestThatRacesThePropertyRead() {
        val prefs = MemPrefs().apply {
            m[JitMech.KEY_PEDIDO] = true
            m[JitMech.KEY_OPERATION_ID] = "old-op"
            m[JitMech.KEY_GENERATION] = "1"
            m[JitMech.KEY_UI_CLICK_ID] = "10"
        }
        val shell = FakeShell {
            prefs.m[JitMech.KEY_PEDIDO] = false
            prefs.m[JitMech.KEY_OPERATION_ID] = "new-op"
            prefs.m[JitMech.KEY_GENERATION] = "2"
            prefs.m[JitMech.KEY_UI_CLICK_ID] = "11"
            0 to "true"
        }
        val result = JitMech.verify(prefs, shell, ::log)
        assertEquals("stale_request", result.skipped)
        assertNull(result.ok)
        assertEquals(false, prefs.getBool(JitMech.KEY_PEDIDO))
        assertEquals("new-op", prefs.getString(JitMech.KEY_OPERATION_ID))
        assertTrue(lines.any { it.contains("reason=stale_request") && it.contains("pending_preserved=true") })
    }

    @Test
    fun verifyPropNotSetIsNotApplied_offRequestHasNoToast() {
        val on = MemPrefs().apply { m["jit_pedido"] = true }
        assertTrue(JitMech.verify(on, FakeShell { 0 to "false" }, ::log).notApplied)
        val off = MemPrefs().apply { m["jit_pedido"] = false }
        val v = JitMech.verify(off, FakeShell { 0 to "true" }, ::log)
        assertEquals(false, v.ok); assertFalse("тост только для pedido=true", v.notApplied)
    }

    @Test
    fun verifyKeepsPedidoWhenGetpropUnreadOrClickInFlight() {
        val prefs = MemPrefs().apply { m["jit_pedido"] = true }
        val v = JitMech.verify(prefs, FakeShell { 1 to "ERR_ADB_TIMEOUT" }, ::log)
        assertEquals("getprop_unread", v.skipped); assertTrue(prefs.contains("jit_pedido"))

        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val slow = FakeShell { entered.countDown(); release.await(5, TimeUnit.SECONDS); 0 to "" }
        val t = Thread { JitMech.click(MemPrefs(), FakeWifi(true), slow, true, ::log) }.apply { start() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val v2 = JitMech.verify(prefs, FakeShell { 0 to "false" }, ::log)
        release.countDown(); t.join(5_000)
        assertEquals("click_in_flight", v2.skipped); assertTrue(prefs.contains("jit_pedido"))
    }

    @Test
    fun noPedidoSkipsPropertyCommandAndMapRead() {
        val prefs = MemPrefs()
        val shell = FakeShell { 0 to "true" }
        val v = JitMech.verify(prefs, shell, ::log)
        assertNull(v.getprop)
        assertEquals("no_pedido", v.skipped)
        assertTrue("no property command is sent without a click request", shell.calls.isEmpty())
        assertTrue(lines.any {
            it.contains("JIT_VERIFY ") && it.contains("skipped reason=no_pedido")
        })
    }
}
