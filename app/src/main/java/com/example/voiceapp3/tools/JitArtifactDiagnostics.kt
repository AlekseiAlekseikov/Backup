package com.example.voiceapp3.tools

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.util.Locale

/** Bounded, read-only summaries of ART/JIT evidence; these observations never prove global JIT state. */
internal object JitArtifactDiagnostics {

    const val MAX_MAP_BYTES = 256 * 1024
    const val MAX_OAT_DIRECTORY_ENTRIES = 256
    const val MAX_MAP_SAMPLES = 4

    data class MapsRead(
        val content: String?,
        /** `readable`, `truncated`, `partial_error`, or `unreadable`. */
        val status: String,
        val reason: String,
        val bytesRead: Int,
        val truncated: Boolean = false,
    )

    data class MapsEvidence(
        val status: String,
        val dalvikCacheMappings: Int?,
        val oatArm64Mappings: Int?,
        val ashmemMappings: Int?,
        val jitCacheMappings: Int?,
        /** Count observed in this bounded sample, not a process-global count. */
        val jitCacheExecutableMappings: Int?,
        val jitCacheAshmemMappings: Int?,
        val jitCacheMemfdMappings: Int?,
        /** `false` means no executable named JIT mapping in a complete sample, not global JIT OFF. */
        val jitCacheExecutable: Boolean?,
        val reason: String = "none",
        val bytesRead: Int? = null,
        val truncated: Boolean = false,
        /** Sanitized permission/name samples; map addresses and unrelated full paths are omitted. */
        val jitCacheMapSamples: List<String> = emptyList(),
    )

    data class OatEvidence(
        val status: String,
        val odexFiles: Int?,
        val vdexFiles: Int?,
        val oatFiles: Int?,
        val artFiles: Int?,
        val totalBytes: Long?,
        val reason: String = "none",
        val entriesScanned: Int? = null,
        val truncated: Boolean = false,
    )

    data class ProcessEvidence(
        val pid: Int,
        val timestampMs: Long,
        val elapsedMs: Long,
        val maps: MapsEvidence,
        val oat: OatEvidence,
    ) {
        val activity: String get() = runtimeActivity(maps)
    }

    /**
     * Read at most [MAX_MAP_BYTES] from `/proc/<pid>/maps`, plus one byte solely to detect truncation.
     * The overload taking an opener makes permission/I/O failures deterministic in JVM tests.
     */
    fun readMaps(file: File): MapsRead = readMaps { FileInputStream(file) }

    internal fun readMaps(openStream: () -> InputStream): MapsRead {
        val bytes = ByteArrayOutputStream(minOf(MAX_MAP_BYTES, 16 * 1024))
        try {
            openStream().use { input ->
                val buffer = ByteArray(8 * 1024)
                while (bytes.size() < MAX_MAP_BYTES) {
                    val remaining = MAX_MAP_BYTES - bytes.size()
                    val read = input.read(buffer, 0, minOf(buffer.size, remaining))
                    if (read < 0) return mapsRead(bytes, "readable", "none")
                    if (read == 0) continue
                    bytes.write(buffer, 0, read)
                }
                return if (input.read() >= 0) {
                    mapsRead(bytes, "truncated", "byte_limit", truncated = true)
                } else {
                    mapsRead(bytes, "readable", "none")
                }
            }
        } catch (t: SecurityException) {
            return mapsRead(
                bytes,
                if (bytes.size() > 0) "partial_error" else "unreadable",
                "permission_denied",
            )
        } catch (t: IOException) {
            return mapsRead(
                bytes,
                if (bytes.size() > 0) "partial_error" else "unreadable",
                "io_error",
            )
        } catch (t: RuntimeException) {
            return mapsRead(
                bytes,
                if (bytes.size() > 0) "partial_error" else "unreadable",
                "read_error",
            )
        }
    }

    private fun mapsRead(
        bytes: ByteArrayOutputStream,
        status: String,
        reason: String,
        truncated: Boolean = false,
    ) = MapsRead(
        content = String(bytes.toByteArray(), Charsets.UTF_8).takeIf { bytes.size() > 0 },
        status = status,
        reason = reason,
        bytesRead = bytes.size(),
        truncated = truncated,
    )

    fun inspectMaps(read: MapsRead): MapsEvidence = inspectMaps(
        rawMaps = read.content,
        readStatus = read.status,
        readReason = read.reason,
        bytesRead = read.bytesRead,
        truncated = read.truncated,
    )

    /**
     * Summarize a bounded maps excerpt without logging addresses or unrelated paths. Missing or
     * partial reads cannot support negative conclusions; positive observations remain local to the
     * sampled process and instant.
     */
    fun inspectMaps(
        rawMaps: String?,
        readStatus: String? = null,
        readReason: String? = null,
        bytesRead: Int? = null,
        truncated: Boolean = false,
    ): MapsEvidence {
        val status = readStatus ?: if (rawMaps == null) "unreadable" else "readable"
        val isTruncated = truncated || status == "truncated"
        if (rawMaps == null) return MapsEvidence(
            status = status,
            dalvikCacheMappings = null,
            oatArm64Mappings = null,
            ashmemMappings = null,
            jitCacheMappings = null,
            jitCacheExecutableMappings = null,
            jitCacheAshmemMappings = null,
            jitCacheMemfdMappings = null,
            jitCacheExecutable = null,
            reason = readReason ?: when (status) {
                "unreadable" -> "read_failed"
                "unavailable" -> "read_unavailable"
                else -> "no_content"
            },
            bytesRead = bytesRead,
            truncated = isTruncated,
        )

        val lines = rawMaps.lineSequence()
            .filter { it.isNotBlank() }
            .map { it to it.lowercase(Locale.ROOT) }
            .toList()
        val jitLines = lines.filter { (_, lower) ->
            lower.contains("jit-cache") || lower.contains("dalvik-jit-code-cache")
        }
        val executableJitLines = jitLines.count { (line, _) -> EXECUTABLE_MAP_RX.containsMatchIn(line) }
        val complete = status == "readable" && !isTruncated

        return MapsEvidence(
            status = status,
            dalvikCacheMappings = lines.count { (_, lower) -> lower.contains("/data/dalvik-cache/") },
            oatArm64Mappings = lines.count { (_, lower) -> lower.contains("/oat/arm64/") },
            ashmemMappings = lines.count { (_, lower) -> lower.contains("ashmem") },
            jitCacheMappings = jitLines.size,
            jitCacheExecutableMappings = executableJitLines,
            jitCacheAshmemMappings = jitLines.count { (_, lower) -> lower.contains("ashmem") },
            jitCacheMemfdMappings = jitLines.count { (_, lower) -> lower.contains("memfd") },
            jitCacheExecutable = when {
                executableJitLines > 0 -> true
                complete && jitLines.isNotEmpty() -> false
                else -> null
            },
            reason = readReason ?: when {
                status == "truncated" || isTruncated -> "byte_limit"
                status == "partial_error" -> "partial_read_error"
                status == "readable" -> "none"
                else -> "read_unavailable"
            },
            bytesRead = bytesRead,
            truncated = isTruncated,
            jitCacheMapSamples = jitLines.take(MAX_MAP_SAMPLES).map { (line, _) -> mapSample(line) },
        )
    }

    /** Process-local sample wording; a missing executable map is never called global `runtime=false`. */
    fun runtimeActivity(maps: MapsEvidence): String = when {
        (maps.jitCacheExecutableMappings ?: 0) > 0 -> "executable_jit_mapping_observed_in_process"
        maps.status != "readable" || maps.truncated || maps.jitCacheMappings == null -> "insufficient_evidence"
        (maps.jitCacheMappings ?: 0) > 0 -> "no_executable_jit_mapping_observed_at_sample"
        else -> "no_jit_cache_mapping_observed_at_sample"
    }

    private fun mapSample(line: String): String {
        val fields = line.trim().split(WHITESPACE_RX, limit = 6)
        val permissions = fields.getOrNull(1).orEmpty().take(4).ifEmpty { "unknown" }
        val rawName = fields.getOrNull(5).orEmpty().trim().substringBefore(" (deleted)")
        val name = when {
            rawName.startsWith("/dev/ashmem/") -> "/dev/ashmem/${rawName.substringAfterLast('/')}"
            rawName.startsWith("/memfd:") -> "/memfd:${rawName.substringAfter(":").substringBefore(' ')}"
            rawName.startsWith("/") -> rawName.substringAfterLast('/').ifEmpty { "/" }
            rawName.startsWith("[") -> rawName.take(80)
            rawName.isEmpty() -> "anonymous"
            else -> rawName.take(80)
        }.replace('|', '_').replace(';', '_').replace('=', '_').replace('"', '_')
            .replace(' ', '_').replace('\n', '_').replace('\r', '_')
        return "$permissions:$name"
    }

    /** Resolve the app's own `oat/arm64` directory from its installed base APK path. */
    fun oatArm64Directory(sourceApkPath: String?): File? {
        val path = sourceApkPath?.takeIf { it.isNotBlank() } ?: return null
        val installDirectory = File(path).parentFile ?: return null
        return File(installDirectory, "oat/arm64")
    }

    /** Count only compiled ART artifacts; examine at most [MAX_OAT_DIRECTORY_ENTRIES] entries. */
    fun inspectOatArm64(directory: File?): OatEvidence {
        if (directory == null) return unknownOat("unknown", "path_unavailable")

        return try {
            when {
                !directory.exists() -> unknownOat("not_visible", "not_visible")
                !directory.isDirectory -> unknownOat("not_directory", "not_directory")
                !directory.canRead() -> unknownOat("unreadable", "permission_denied")
                else -> {
                    var scanned = 0
                    var truncated = false
                    val counts = intArrayOf(0, 0, 0, 0) // odex, vdex, oat, art
                    var totalBytes = 0L
                    var sizeUnknown = false
                    Files.newDirectoryStream(directory.toPath()).use { entries ->
                        for (entry in entries) {
                            if (scanned >= MAX_OAT_DIRECTORY_ENTRIES) {
                                truncated = true
                                break
                            }
                            scanned++
                            val file = entry.toFile()
                            if (!file.isFile) continue
                            val artifactIndex = when (file.extension.lowercase(Locale.ROOT)) {
                                "odex" -> 0
                                "vdex" -> 1
                                "oat" -> 2
                                "art" -> 3
                                else -> continue
                            }
                            counts[artifactIndex]++
                            val size = runCatching { Files.size(entry) }.getOrNull()
                            if (size == null) sizeUnknown = true else totalBytes += size
                        }
                    }
                    OatEvidence(
                        status = if (truncated) "truncated" else "readable",
                        odexFiles = counts[0],
                        vdexFiles = counts[1],
                        oatFiles = counts[2],
                        artFiles = counts[3],
                        totalBytes = if (truncated || sizeUnknown) null else totalBytes,
                        reason = when {
                            truncated -> "entry_limit"
                            sizeUnknown -> "artifact_size_unreadable"
                            else -> "none"
                        },
                        entriesScanned = scanned,
                        truncated = truncated,
                    )
                }
            }
        } catch (_: SecurityException) {
            unknownOat("unreadable", "permission_denied")
        } catch (_: AccessDeniedException) {
            unknownOat("unreadable", "permission_denied")
        } catch (_: IOException) {
            unknownOat("unreadable", "io_error")
        } catch (_: RuntimeException) {
            unknownOat("error", "runtime_error")
        }
    }

    private fun unknownOat(status: String, reason: String) = OatEvidence(
        status = status,
        odexFiles = null,
        vdexFiles = null,
        oatFiles = null,
        artFiles = null,
        totalBytes = null,
        reason = reason,
    )

    private val EXECUTABLE_MAP_RX = Regex("\\br[-w]x[ps]\\b")
    private val WHITESPACE_RX = Regex("\\s+")
}

/** Non-blocking single-flight gate for JIT evidence and explicit click writes; records the active source phase. */
internal object JitEvidenceGate {
    private val activeOwner = java.util.concurrent.atomic.AtomicReference<String?>(null)

    fun tryAcquire(owner: String): Boolean = activeOwner.compareAndSet(null, owner)
    fun currentOwner(): String? = activeOwner.get()
    fun release(owner: String): Boolean = activeOwner.compareAndSet(owner, null)
    fun isBusy(): Boolean = activeOwner.get() != null

    internal fun resetForTest() { activeOwner.set(null) }
}
