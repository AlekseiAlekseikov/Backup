package com.example.voiceapp3.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PerformanceFactsTest {
    private val staging = "/data/local/tmp/vcodec642.so"
    private val target = "/vendor/lib/libvcodecdrv.so"

    @Test
    fun videoReadbackDistinguishesOnOffAndUnknown() {
        val on = videoOutput(
            mount = "/dev/block/vcodec $target ext4 rw 0 0",
            src = "42", dst = "42", queryRc = 0,
        )
        assertEquals(RuntimeFact("on", "mount_and_inode_match"), PerformanceFacts.videoApplied(0, on, target))

        val off = videoOutput(mount = "", src = "", dst = "", queryRc = 1)
        assertEquals(RuntimeFact("off", "target_mount_absent"), PerformanceFacts.videoApplied(0, off, target))

        val mismatch = videoOutput(
            mount = "/dev/block/vcodec $target ext4 rw 0 0",
            src = "42", dst = "43", queryRc = 0,
        )
        assertEquals(RuntimeFact("off", "target_inode_differs"), PerformanceFacts.videoApplied(0, mismatch, target))

        val noInode = videoOutput(
            mount = "/dev/block/vcodec $target ext4 rw 0 0",
            src = "", dst = "43", queryRc = 0,
        )
        assertEquals("unknown", PerformanceFacts.videoApplied(0, noInode, target).state)
        assertEquals("unknown", PerformanceFacts.videoApplied(1, "", target).state)
    }

    @Test
    fun videoReadbackRejectsUncertainMountQueryAndUnreadableProc() {
        val lineDespiteNoMatchRc = videoOutput(
            mount = "/dev/block/vcodec $target ext4 rw 0 0", src = "42", dst = "42", queryRc = 1,
        )
        assertEquals("unknown", PerformanceFacts.videoApplied(0, lineDespiteNoMatchRc, target).state)

        val blankDespiteMatchRc = videoOutput(mount = "", src = "42", dst = "42", queryRc = 0)
        assertEquals("unknown", PerformanceFacts.videoApplied(0, blankDespiteMatchRc, target).state)

        val wrongMount = videoOutput(
            mount = "/dev/block/other /vendor/lib-other.so ext4 rw 0 0",
            src = "42", dst = "42", queryRc = 0,
        )
        assertEquals("unknown", PerformanceFacts.videoApplied(0, wrongMount, target).state)

        val unreadable = videoOutput(mount = "", src = "", dst = "", queryRc = 1)
            .replace("PROC_MOUNTS_READABLE=1", "PROC_MOUNTS_READABLE=0")
        assertEquals("unknown", PerformanceFacts.videoApplied(0, unreadable, target).state)
    }

    @Test
    fun generatedVideoProbeIsReadOnlyAndUsesExactPaths() {
        val command = PerformanceFacts.videoReadCommand(staging, target)
        assertTrue(command.contains("/proc/mounts"))
        assertTrue(command.contains("stat -c '%i' $staging"))
        assertTrue(command.contains("grep -F"))
        assertTrue(command.contains(" $target "))
        assertFalse(command.contains("mount --bind"))
        assertFalse(command.contains("umount"))
        assertFalse(command.contains("setprop"))
        assertFalse(command.contains("sleep"))

        val failed = runCatching {
            PerformanceFacts.videoReadCommand("/data/local/tmp/codec;reboot", target)
        }.isFailure
        assertTrue(failed)
    }

    @Test
    fun keepAliveRequiresExactWhitelistAndVerifiedProcessValues() {
        val pkg = "com.example.player"
        val on = PerformanceFacts.keepAlive(pkg, 0, "User whitelist: $pkg", 0, "123:-900\n456:-900\n")
        assertEquals("on", on.state)
        assertEquals("whitelist_and_oom_confirmed", on.reason)

        val notWhitelisted = PerformanceFacts.keepAlive(pkg, 0, "com.example.player.extra", 0, "NO_RUNNING_PROCESS=1")
        assertEquals("off", notWhitelisted.state)
        assertEquals("not_in_deviceidle_whitelist", notWhitelisted.reason)

        val badOom = PerformanceFacts.keepAlive(pkg, 0, pkg, 0, "123:0\n")
        assertEquals("off", badOom.state)
        assertEquals("oom_score_adj_not_confirmed", badOom.reason)

        val malformedOom = PerformanceFacts.keepAlive(pkg, 0, pkg, 0, "123:\n")
        assertEquals("unknown", malformedOom.state)
        assertEquals("unknown", PerformanceFacts.keepAlive(pkg, 0, pkg, 0, "").state)

        val noProcess = PerformanceFacts.keepAlive(pkg, 0, pkg, 0, "NO_RUNNING_PROCESS=1\n")
        assertEquals("on", noProcess.state)
        assertEquals("whitelisted_no_running_process", noProcess.reason)
    }

    @Test
    fun keepAliveReadFailuresRemainUnknownRatherThanOff() {
        assertEquals(
            "unknown",
            PerformanceFacts.keepAlive("com.example.player", 1, "ERR_ADB_IO", 0, "").state,
        )
        assertEquals(
            "unknown",
            PerformanceFacts.keepAlive("com.example.player", 0, "permission denied", 0, "").state,
        )
        assertEquals(
            "unknown",
            PerformanceFacts.keepAlive("com.example.player", 0, "com.example.player", 1, "ERR_ROOT_CHANNEL_UNAVAILABLE").state,
        )
    }

    @Test
    fun keepAlivePackageValidationAndCommandAreBoundarySafe() {
        val pkg = "com.example_2.player"
        assertTrue(PerformanceFacts.isSafePackageName(pkg))
        assertFalse(PerformanceFacts.isSafePackageName("com.example;id"))
        assertFalse(PerformanceFacts.isSafePackageName("com.example.player; reboot"))
        assertTrue(PerformanceFacts.whitelistContains("Whitelist: com.example.player, system", "com.example.player"))
        assertFalse(PerformanceFacts.whitelistContains("com.example.player.extra", "com.example.player"))

        val command = PerformanceFacts.keepAliveOomReadCommand(pkg)
        assertTrue(command!!.contains("pidof \"$pkg\""))
        assertTrue(command.contains("/proc/${'$'}p/oom_score_adj"))
        assertTrue(command.contains("NO_RUNNING_PROCESS=1"))
        assertNull(PerformanceFacts.keepAliveOomReadCommand("com.example.player; reboot"))
    }

    @Test
    fun keepAliveSummaryCountsUnknownSeparately() {
        val summary = PerformanceFacts.keepAliveSummary(
            setOf("on.pkg", "off.pkg", "unknown.pkg"),
            mapOf(
                "on.pkg" to KeepAliveFact("on", "confirmed", true, "-900"),
                "off.pkg" to KeepAliveFact("off", "not_whitelisted", false, ""),
            ),
        )
        assertEquals("Подтверждено 1/3; не применено 1; неизвестно 1.", summary)
        assertEquals("Нет выбранных приложений.", PerformanceFacts.keepAliveSummary(emptySet(), emptyMap()))
    }

    private fun videoOutput(mount: String, src: String, dst: String, queryRc: Int) =
        "PROC_MOUNTS_READABLE=1\nMOUNT_QUERY_RC=$queryRc\nMOUNT_LINE=$mount\nSRC_INODE=$src\nTGT_INODE=$dst\n"
}
