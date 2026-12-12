package com.example.voiceapp3.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class JitArtifactDiagnosticsTest {

    @Test
    fun mapsSummarySeparatesOatDalvikAshmemAndExecutableJitCache() {
        val maps = """
            1000-2000 r-xp 00000000 fd:01 1 /data/dalvik-cache/arm64/system@framework@boot.oat
            2000-3000 r-xp 00000000 00:00 0 /data/app/~~token/com.example.voiceapp3-abc/oat/arm64/base.odex
            3000-4000 r-xp 00000000 00:00 0 /dev/ashmem/dalvik-jit-code-cache (deleted)
            4000-5000 rw-p 00000000 00:00 0 /memfd:jit-cache (deleted)
            5000-6000 r-xp 00000000 00:00 0 /dev/ashmem/graphics-buffer
        """.trimIndent()

        val evidence = JitArtifactDiagnostics.inspectMaps(maps)
        assertEquals("readable", evidence.status)
        assertEquals(1, evidence.dalvikCacheMappings)
        assertEquals(1, evidence.oatArm64Mappings)
        assertEquals(2, evidence.ashmemMappings)
        assertEquals(2, evidence.jitCacheMappings)
        assertEquals(1, evidence.jitCacheExecutableMappings)
        assertEquals(1, evidence.jitCacheAshmemMappings)
        assertEquals(1, evidence.jitCacheMemfdMappings)
        assertEquals(true, evidence.jitCacheExecutable)
    }

    @Test
    fun genericAshmemAndOatMappingsDoNotCountAsJitCache() {
        val evidence = JitArtifactDiagnostics.inspectMaps(
            "1000-2000 r-xp 0 0:0 1 /dev/ashmem/graphics-buffer\n" +
                "2000-3000 r-xp 0 0:0 1 /data/app/pkg/oat/arm64/base.odex",
        )
        assertEquals(1, evidence.ashmemMappings)
        assertEquals(0, evidence.jitCacheMappings)
        assertNull("no named JIT mapping is unknown, not false", evidence.jitCacheExecutable)
    }

    @Test
    fun jitMapSamplesKeepPermissionsAndNameButDropAddressesAndParentPaths() {
        val evidence = JitArtifactDiagnostics.inspectMaps(
            "7f123400-7f124000 r-xp 00000000 fd:01 42 " +
                "/data/app/private-install-token/oat/arm64/dalvik-jit-code-cache",
        )
        val sample = evidence.jitCacheMapSamples.single()
        assertTrue(sample.contains("r-xp:dalvik-jit-code-cache"))
        assertFalse(sample.contains("7f123400"))
        assertFalse(sample.contains("private-install-token"))
        assertFalse(sample.contains("/data/app/"))
    }

    @Test
    fun unreadableOrEmptyMapsRemainUnknown() {
        val evidence = JitArtifactDiagnostics.inspectMaps(null)
        assertEquals("unreadable", evidence.status)
        assertNull(evidence.ashmemMappings)
        assertNull(evidence.jitCacheExecutable)
        assertEquals("insufficient_evidence", JitArtifactDiagnostics.runtimeActivity(evidence))

        val emptyRead = JitArtifactDiagnostics.readMaps { java.io.ByteArrayInputStream(byteArrayOf()) }
        val empty = JitArtifactDiagnostics.inspectMaps(emptyRead)
        assertEquals("readable", empty.status)
        assertNull(empty.jitCacheMappings)
        assertEquals("insufficient_evidence", JitArtifactDiagnostics.runtimeActivity(empty))
    }

    @Test
    fun namedButNonExecutableMapOnlyDescribesThisCompleteSample() {
        val evidence = JitArtifactDiagnostics.inspectMaps(
            "1000-2000 rw-p 0 0:0 1 /dev/ashmem/dalvik-jit-code-cache",
        )
        assertEquals(1, evidence.jitCacheMappings)
        assertEquals(0, evidence.jitCacheExecutableMappings)
        assertEquals(false, evidence.jitCacheExecutable)
        assertEquals("no_executable_jit_mapping_observed_at_sample", JitArtifactDiagnostics.runtimeActivity(evidence))
    }

    @Test
    fun mapsReadIsBoundedAndTruncatedAbsenceIsInsufficientEvidence() {
        val file = Files.createTempFile("jit-maps-bound", ".txt").toFile()
        try {
            val first = "1000-2000 rw-p 0 0:0 1 /dev/ashmem/dalvik-jit-code-cache\n"
            val afterLimit = "2000-3000 r-xp 0 0:0 1 /memfd:jit-cache\n"
            file.writeText(first + "x".repeat(JitArtifactDiagnostics.MAX_MAP_BYTES) + afterLimit)

            val read = JitArtifactDiagnostics.readMaps(file)
            val evidence = JitArtifactDiagnostics.inspectMaps(read)

            assertEquals("truncated", read.status)
            assertTrue(read.bytesRead <= JitArtifactDiagnostics.MAX_MAP_BYTES)
            assertEquals("truncated", evidence.status)
            assertNull("the executable mapping may be beyond the sampled prefix", evidence.jitCacheExecutable)
            assertEquals("insufficient_evidence", JitArtifactDiagnostics.runtimeActivity(evidence))
        } finally {
            file.delete()
        }
    }

    @Test
    fun permissionFailureAndPartialIoDoNotBecomeNegativeRuntimeEvidence() {
        val deniedRead = JitArtifactDiagnostics.readMaps { throw SecurityException("private path") }
        val denied = JitArtifactDiagnostics.inspectMaps(deniedRead)
        assertEquals("unreadable", denied.status)
        assertEquals("permission_denied", denied.reason)
        assertNull(denied.jitCacheExecutable)
        assertEquals("insufficient_evidence", JitArtifactDiagnostics.runtimeActivity(denied))

        val partialRead = JitArtifactDiagnostics.readMaps {
            object : java.io.InputStream() {
                private var done = false
                override fun read(): Int {
                    if (done) throw java.io.IOException("read failed")
                    done = true
                    return '1'.code
                }
            }
        }
        val partial = JitArtifactDiagnostics.inspectMaps(partialRead)
        assertEquals("partial_error", partial.status)
        assertEquals("insufficient_evidence", JitArtifactDiagnostics.runtimeActivity(partial))
        assertNull(partial.jitCacheExecutable)
    }

    @Test
    fun oatScanStopsAtEntryLimitAndDoesNotClaimCompleteCounts() {
        val dir = Files.createTempDirectory("jit-oat-bound").toFile()
        try {
            repeat(JitArtifactDiagnostics.MAX_OAT_DIRECTORY_ENTRIES + 1) { i ->
                File(dir, "entry-$i.odex").writeText("x")
            }
            val evidence = JitArtifactDiagnostics.inspectOatArm64(dir)
            assertEquals("truncated", evidence.status)
            assertEquals(JitArtifactDiagnostics.MAX_OAT_DIRECTORY_ENTRIES, evidence.entriesScanned)
            assertTrue(evidence.truncated)
            assertNull("truncated scan does not publish a complete byte total", evidence.totalBytes)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun oatDirectoryIsDerivedFromInstalledApkWithoutResolvingOrWritingIt() {
        assertEquals(
            File("/data/app/~~token/com.example.voiceapp3-abc/oat/arm64"),
            JitArtifactDiagnostics.oatArm64Directory(
                "/data/app/~~token/com.example.voiceapp3-abc/base.apk",
            ),
        )
        assertEquals(null, JitArtifactDiagnostics.oatArm64Directory(null))
        assertEquals(null, JitArtifactDiagnostics.oatArm64Directory(""))
    }

    @Test
    fun oatScanCountsCompiledArtifactsOnlyAndDoesNotModifyDirectory() {
        val dir = Files.createTempDirectory("jit-oat-diag").toFile()
        try {
            File(dir, "base.odex").writeText("odex")
            File(dir, "base.vdex").writeText("vdex")
            File(dir, "base.art").writeText("art")
            File(dir, "base.oat").writeText("oat")
            File(dir, "classes.dex").writeText("not an oat artifact")
            File(dir, "nested").mkdir()
            File(dir, "nested/hidden.odex").writeText("not scanned recursively")
            val before = dir.walkTopDown().filter { it.isFile }.map { it.relativeTo(dir).path }.toSet()

            val evidence = JitArtifactDiagnostics.inspectOatArm64(dir)

            assertEquals("readable", evidence.status)
            assertEquals(1, evidence.odexFiles)
            assertEquals(1, evidence.vdexFiles)
            assertEquals(1, evidence.oatFiles)
            assertEquals(1, evidence.artFiles)
            assertEquals(14L, evidence.totalBytes)
            val after = dir.walkTopDown().filter { it.isFile }.map { it.relativeTo(dir).path }.toSet()
            assertEquals(before, after)
            assertTrue("the scan leaves the artifact directory intact", dir.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun invisibleOatDirectoryIsNotReportedAsNoJit() {
        val root = Files.createTempDirectory("jit-oat-missing").toFile()
        try {
            val evidence = JitArtifactDiagnostics.inspectOatArm64(File(root, "not-visible"))
            assertEquals("not_visible", evidence.status)
            assertNull(evidence.odexFiles)
        } finally {
            root.deleteRecursively()
        }
    }
}
