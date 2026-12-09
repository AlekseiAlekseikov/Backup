package com.example.voiceapp3.tools

import java.io.File
import java.util.Locale

/** Read-only summaries of ART/JIT evidence; these observations do not prove compilation by themselves. */
internal object JitArtifactDiagnostics {

    data class MapsEvidence(
        val status: String,
        val dalvikCacheMappings: Int?,
        val oatArm64Mappings: Int?,
        val ashmemMappings: Int?,
        val jitCacheMappings: Int?,
        val jitCacheExecutableMappings: Int?,
        val jitCacheAshmemMappings: Int?,
        val jitCacheMemfdMappings: Int?,
        val jitCacheExecutable: Boolean?,
    )

    data class OatEvidence(
        val status: String,
        val odexFiles: Int?,
        val vdexFiles: Int?,
        val oatFiles: Int?,
        val artFiles: Int?,
        val totalBytes: Long?,
    )

    /** Summarize mappings without logging addresses or full paths. A missing map is unknown, not false. */
    fun inspectMaps(rawMaps: String?): MapsEvidence {
        if (rawMaps == null) return MapsEvidence(
            status = "unreadable",
            dalvikCacheMappings = null,
            oatArm64Mappings = null,
            ashmemMappings = null,
            jitCacheMappings = null,
            jitCacheExecutableMappings = null,
            jitCacheAshmemMappings = null,
            jitCacheMemfdMappings = null,
            jitCacheExecutable = null,
        )

        val lines = rawMaps.lineSequence()
            .filter { it.isNotBlank() }
            .map { it to it.lowercase(Locale.ROOT) }
            .toList()
        val jitLines = lines.filter { (_, lower) ->
            lower.contains("jit-cache") || lower.contains("dalvik-jit-code-cache")
        }
        val executableJitLines = jitLines.count { (line, _) -> EXECUTABLE_MAP_RX.containsMatchIn(line) }

        return MapsEvidence(
            status = "readable",
            dalvikCacheMappings = lines.count { (_, lower) -> lower.contains("/data/dalvik-cache/") },
            oatArm64Mappings = lines.count { (_, lower) -> lower.contains("/oat/arm64/") },
            ashmemMappings = lines.count { (_, lower) -> lower.contains("ashmem") },
            jitCacheMappings = jitLines.size,
            jitCacheExecutableMappings = executableJitLines,
            jitCacheAshmemMappings = jitLines.count { (_, lower) -> lower.contains("ashmem") },
            jitCacheMemfdMappings = jitLines.count { (_, lower) -> lower.contains("memfd") },
            jitCacheExecutable = when {
                jitLines.isEmpty() -> null
                executableJitLines > 0 -> true
                else -> false
            },
        )
    }

    /** Resolve the app's own `oat/arm64` directory from its installed base APK path. */
    fun oatArm64Directory(sourceApkPath: String?): File? {
        val path = sourceApkPath?.takeIf { it.isNotBlank() } ?: return null
        val installDirectory = File(path).parentFile ?: return null
        return File(installDirectory, "oat/arm64")
    }

    /** Count only compiled ART artifacts; do not read or modify their contents. */
    fun inspectOatArm64(directory: File?): OatEvidence {
        if (directory == null) return unknownOat("unknown")

        return try {
            when {
                !directory.exists() -> unknownOat("not_visible")
                !directory.isDirectory -> unknownOat("not_directory")
                !directory.canRead() -> unknownOat("unreadable")
                else -> {
                    val entries = directory.listFiles() ?: return unknownOat("unreadable")
                    val artifacts = entries.filter { file ->
                        file.isFile && file.extension.lowercase(Locale.ROOT) in ARTIFACT_EXTENSIONS
                    }
                    val sizes = artifacts.map { file -> runCatching { file.length() }.getOrNull() }
                    val totalBytes = if (sizes.any { it == null }) null else sizes.filterNotNull().sum()
                    OatEvidence(
                        status = "readable",
                        odexFiles = artifacts.count { it.extension.equals("odex", ignoreCase = true) },
                        vdexFiles = artifacts.count { it.extension.equals("vdex", ignoreCase = true) },
                        oatFiles = artifacts.count { it.extension.equals("oat", ignoreCase = true) },
                        artFiles = artifacts.count { it.extension.equals("art", ignoreCase = true) },
                        totalBytes = totalBytes,
                    )
                }
            }
        } catch (_: SecurityException) {
            unknownOat("unreadable")
        } catch (_: RuntimeException) {
            unknownOat("error")
        }
    }

    private fun unknownOat(status: String) = OatEvidence(
        status = status,
        odexFiles = null,
        vdexFiles = null,
        oatFiles = null,
        artFiles = null,
        totalBytes = null,
    )

    private val EXECUTABLE_MAP_RX = Regex("\\br[-w]x[ps]\\b")
    private val ARTIFACT_EXTENSIONS = setOf("odex", "vdex", "oat", "art")
}
