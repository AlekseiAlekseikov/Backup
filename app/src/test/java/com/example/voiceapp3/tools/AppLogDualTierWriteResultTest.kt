package com.example.voiceapp3.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLogDualTierWriteResultTest {
    @Test
    fun requiresLegacyMainDatedMainAndVerboseConfirmationForPersistedBoth() {
        val success = AppLog.DualTierWriteResult(
            main = LogFiles.Result(written = true, file = "/logs/voiceapp3-22.10.2026.log"),
            verbose = LogFiles.Result(written = true, file = "/logs/voiceapp3-verbose-22.10.2026.log"),
            legacyMainWritten = true,
        )
        assertTrue(success.persistedBoth)
        assertFalse(success.bufferedBeforeInit)

        val legacyMissing = success.copy(legacyMainWritten = false)
        assertFalse(legacyMissing.persistedBoth)

        val verboseMissing = success.copy(
            verbose = LogFiles.Result.fail("io:IOException"),
        )
        assertFalse(verboseMissing.persistedBoth)
    }

    @Test
    fun earlyBuffersAreReportedAsBufferedButNotPersisted() {
        val buffered = AppLog.DualTierWriteResult(
            main = LogFiles.Result.fail("buffered_before_init"),
            verbose = LogFiles.Result.fail("buffered_before_init"),
            legacyMainWritten = null,
        )
        assertTrue(buffered.bufferedBeforeInit)
        assertFalse(buffered.persistedBoth)
    }
}
