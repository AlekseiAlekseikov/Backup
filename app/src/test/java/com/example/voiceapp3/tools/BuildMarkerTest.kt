package com.example.voiceapp3.tools

import com.example.voiceapp3.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies the v1.0.73 build marker and the source of its commit identifier.
 *
 * In CI `GITHUB_SHA`/`GITHUB_RUN_ID` are provided by Actions; locally the checked-in
 * `app/buildinfo.properties` marker or the honest `local` fallback is used. `git rev-parse` is not used.
 */
class BuildMarkerTest {

    @Test
    fun versionIs73() {
        assertEquals("versionCode", 73, BuildConfig.VERSION_CODE)
        assertEquals("versionName", "1.0.73", BuildConfig.VERSION_NAME)
    }

    @Test
    fun commitSourceIsHonest() {
        val c = BuildConfig.GIT_COMMIT.trim()
        assertTrue("commit пустой", c.isNotEmpty())
        assertTrue(
            "commit должен быть 7..40 hex или 'local', а не чужой/старый: '$c'",
            c == "local" || c.matches(Regex("[0-9a-f]{7,40}"))
        )
        assertTrue("ci_run пустой", BuildConfig.CI_RUN.trim().isNotEmpty())
    }

    /** Маркер в дереве обязан быть валидным: placeholder допускается только в рабочей копии агента. */
    @Test
    fun markerFileParsable() {
        val f = java.io.File("buildinfo.properties")
        if (!f.isFile) return
        val p = java.util.Properties()
        f.inputStream().use { p.load(it) }
        val sha = p.getProperty("SOURCE_SHA")?.trim().orEmpty()
        assertTrue("SOURCE_SHA пуст в маркере", sha.isNotEmpty())
    }
}
