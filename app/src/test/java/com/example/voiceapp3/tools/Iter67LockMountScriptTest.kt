package com.example.voiceapp3.tools

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * iter67 recommendation: Android 9 /system/bin/sh is mksh. In mksh, an unquoted `|` in a
 * parameter-expansion pattern is parsed as pattern alternation and `${value%%|*}` does not split
 * the mountinfo record. For `#`, the wildcard must precede the quoted separator (`${'$'}{value#*\"|\"}`);
 * for `%%`, it follows it (`${'$'}{value%%\"|\"*}`). Keep both forms exact in production.
 */
class Iter67LockMountScriptTest {

    @Test
    fun bindScriptQuotesThePipeInEveryParameterExpansion() {
        assertQuotedPipeSplitter(LockMountScripts.bindScript("/data/local/tmp/carlock_stage.wav"))
    }

    @Test
    fun restoreScriptUsesTheSameQuotedPipeSplitter() {
        assertQuotedPipeSplitter(
            LockMountScripts.restoreScript(listOf(
                "/vendor/etc/carlock/LockChime_2.wav" to "/data/local/tmp/carlock_stage.wav"
            ))
        )
    }

    private fun assertQuotedPipeSplitter(script: String) {
        assertTrue("MID must split at the first literal pipe",
            script.contains("MID=${'$'}{1%%\"|\"*}"))
        assertTrue("rest must remove through the first literal pipe",
            script.contains("rest=${'$'}{1#*\"|\"}"))
        assertTrue("MMIN must split at the first literal pipe",
            script.contains("MMIN=${'$'}{rest%%\"|\"*}"))
        assertTrue("ROOT must preserve everything after the second pipe",
            script.contains("ROOT=${'$'}{rest#*\"|\"}"))
    }
}
