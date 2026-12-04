package com.example.voiceapp3.tools

/** Pure policy/parsers for automatic, profile-guided JIT rounds (kept JVM-testable). */
object JitLearningPolicy {
    const val FIRST_ROUND_DELAY_MS = 2L * 60L * 60L * 1_000L
    const val DAILY_INTERVAL_MS = 24L * 60L * 60L * 1_000L
    const val DEFER_RETRY_DELAY_MS = 15L * 60L * 1_000L
    const val MIN_MEM_AVAILABLE_KB = 350L * 1_024L
    const val NEXT_ROUND_PREF = "perf_rodada_elapsed"

    data class RuntimeState(val useJit: Boolean?, val useJitProfiles: Boolean?)
    data class ProfileSizes(val referenceBytes: Long, val currentBytes: Long)

    private val packageNameRx = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
    private val memAvailableRx = Regex("^MemAvailable:\\s*(\\d+)\\s+kB\\s*$")

    fun isValidPackage(packageName: String): Boolean = packageNameRx.matches(packageName)

    fun parseRuntimeState(output: String): RuntimeState? {
        val values = output.lineSequence().mapNotNull { line ->
            val i = line.indexOf('=')
            if (i <= 0) null else line.substring(0, i).trim() to line.substring(i + 1).trim()
        }.toMap()
        fun bool(name: String): Boolean? = when (values[name]?.lowercase()) {
            "true" -> true
            "false" -> false
            else -> null
        }
        val jit = bool("JIT")
        val profiles = bool("PROFILES")
        return if (jit == null && profiles == null) null else RuntimeState(jit, profiles)
    }

    fun parseMemAvailableKb(memInfo: String): Long? {
        for (raw in memInfo.lineSequence()) {
            val line = raw.trim()
            if (!line.startsWith("MemAvailable:")) continue
            return memAvailableRx.matchEntire(line)?.groupValues?.get(1)?.toLongOrNull()
        }
        return null
    }

    fun canRunAutoRound(
        autoOptimizeEnabled: Boolean,
        runtime: RuntimeState?,
        memAvailableKb: Long?
    ): Boolean = autoOptimizeEnabled &&
        runtime?.useJit == true && runtime.useJitProfiles == true &&
        memAvailableKb != null && memAvailableKb >= MIN_MEM_AVAILABLE_KB

    /** Build a read-only query for both ART profile locations; only validated package names enter it. */
    fun profileQueryCommand(packages: List<String>): String? {
        val safePackages = packages.distinct().filter(::isValidPackage)
        if (safePackages.isEmpty()) return null
        return """
            for p in ${safePackages.joinToString(" ")}; do
              ref=${'$'}(stat -c %s "/data/misc/profiles/ref/${'$'}p/primary.prof" 2>/dev/null)
              cur=${'$'}(stat -c %s "/data/misc/profiles/cur/0/${'$'}p/primary.prof" 2>/dev/null)
              case "${'$'}ref" in ''|*[!0-9]*) ref=0 ;; esac
              case "${'$'}cur" in ''|*[!0-9]*) cur=0 ;; esac
              printf '%s|%s|%s\n' "${'$'}p" "${'$'}ref" "${'$'}cur"
            done
        """.trimIndent()
    }

    fun parseProfileSizes(output: String): Map<String, ProfileSizes> {
        val result = linkedMapOf<String, ProfileSizes>()
        for (line in output.lineSequence()) {
            val fields = line.trim().split('|')
            if (fields.size != 3 || !isValidPackage(fields[0])) continue
            val ref = fields[1].toLongOrNull()?.takeIf { it >= 0 } ?: continue
            val cur = fields[2].toLongOrNull()?.takeIf { it >= 0 } ?: continue
            result[fields[0]] = ProfileSizes(ref, cur)
        }
        return result
    }

    fun packagesWithProfiles(packages: List<String>, profileOutput: String): List<String> {
        val sizes = parseProfileSizes(profileOutput)
        return packages.distinct().filter { packageName ->
            if (!isValidPackage(packageName)) return@filter false
            val p = sizes[packageName] ?: return@filter false
            p.referenceBytes > 0L || p.currentBytes > 0L
        }
    }

    /** Per-package speed-profile command; deliberately excludes force-stop and force-recompile flags. */
    fun compileCommand(packageName: String, mode: String): String? {
        if (!isValidPackage(packageName) || mode !in setOf("speed-profile", "speed")) return null
        return "cmd package compile -m $mode $packageName"
    }

    fun firstDueAt(nowMs: Long, storedDueMs: Long?): Long =
        storedDueMs?.takeIf { it > 0L } ?: (nowMs + FIRST_ROUND_DELAY_MS)

    fun dailyDueAt(nowMs: Long): Long = nowMs + DAILY_INTERVAL_MS

    fun delayUntil(nowMs: Long, dueAtMs: Long): Long =
        if (dueAtMs <= nowMs) 0L else dueAtMs - nowMs
}
