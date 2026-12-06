package com.example.voiceapp3.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PerformanceFactsTest {
    private val target = "/vendor/lib/libvcodecdrv.so"

    @Test
    fun videoReadbackDistinguishesOnOffAndUnknown() {
        val on = videoOutput(mount = "/dev/block/vcodec $target ext4 rw 0 0", src = "42", dst = "42")
        assertEquals(RuntimeFact("on", "mount_and_inode_match"), PerformanceFacts.videoApplied(0, on, target))

        val off = videoOutput(mount = "", src = "42", dst = "42")
        assertEquals(RuntimeFact("off", "target_mount_absent"), PerformanceFacts.videoApplied(0, off, target))

        val mismatch = videoOutput(mount = "/dev/block/vcodec $target ext4 rw 0 0", src = "42", dst = "43")
        assertEquals(RuntimeFact("off", "target_inode_differs"), PerformanceFacts.videoApplied(0, mismatch, target))

        val noRead = videoOutput(mount = "/dev/block/vcodec $target ext4 rw 0 0", src = "", dst = "43")
        assertEquals("unknown", PerformanceFacts.videoApplied(0, noRead, target).state)
        assertEquals("unknown", PerformanceFacts.videoApplied(1, "", target).state)
    }

    @Test
    fun videoReadbackRejectsWrongMountpointAndUnreadableProc() {
        val wrongMount = videoOutput(mount = "/dev/block/other /vendor/lib-other.so ext4 rw 0 0", src = "42", dst = "42")
        assertEquals("unknown", PerformanceFacts.videoApplied(0, wrongMount, target).state)

        val unreadable = videoOutput(mount = "", src = "", dst = "").replace("PROC_MOUNTS_READABLE=1", "PROC_MOUNTS_READABLE=0")
        assertEquals("unknown", PerformanceFacts.videoApplied(0, unreadable, target).state)
    }

    @Test
    fun keepAliveRequiresTokenExactWhitelistAndVerifiedProcessValues() {
        val pkg = "com.example.player"
        val on = PerformanceFacts.keepAlive(pkg, 0, "User whitelist: $pkg", 0, "123:-900\n456:-900\n")
        assertEquals("on", on.state)
        assertEquals("whitelist_and_oom_confirmed", on.reason)

        val notWhitelisted = PerformanceFacts.keepAlive(pkg, 0, "com.example.player.extra", 0, "")
        assertEquals("off", notWhitelisted.state)
        assertEquals("not_in_deviceidle_whitelist", notWhitelisted.reason)

        val badOom = PerformanceFacts.keepAlive(pkg, 0, pkg, 0, "123:0\n")
        assertEquals("off", badOom.state)
        assertEquals("oom_score_adj_not_confirmed", badOom.reason)

        val malformedOom = PerformanceFacts.keepAlive(pkg, 0, pkg, 0, "123:\n")
        assertEquals("unknown", malformedOom.state)
    }

    @Test
    fun keepAliveUnknownIsNotCollapsedIntoOffAndSummaryCountsIt() {
        assertEquals(
            "unknown",
            PerformanceFacts.keepAlive("com.example.player", 1, "ERR_ADB_IO", 0, "").state,
        )
        assertEquals(
            "on",
            PerformanceFacts.keepAlive("com.example.player", 0, "com.example.player", 0, "").state,
        )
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

    @Test
    fun packageValidationAndWhitelistMatchingAreBoundarySafe() {
        assertTrue(PerformanceFacts.isSafePackageName("com.example_2.player"))
        assertFalse(PerformanceFacts.isSafePackageName("com.example;id"))
        assertFalse(PerformanceFacts.isSafePackageName("com.example.player; reboot"))
        assertTrue(PerformanceFacts.whitelistContains("Whitelist: com.example.player, system", "com.example.player"))
        assertFalse(PerformanceFacts.whitelistContains("com.example.player.extra", "com.example.player"))
    }

    private fun videoOutput(mount: String, src: String, dst: String) =
        "PROC_MOUNTS_READABLE=1\nMOUNT_QUERY_RC=0\nMOUNT_LINE=$mount\nSRC_INODE=$src\nTGT_INODE=$dst\n"
}
