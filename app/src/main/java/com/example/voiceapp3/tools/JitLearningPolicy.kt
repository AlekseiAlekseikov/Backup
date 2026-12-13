package com.example.voiceapp3.tools

/** Pure policy/parsers for automatic, profile-guided JIT rounds (kept JVM-testable). */
object JitLearningPolicy {
    const val FIRST_ROUND_DELAY_MS = 2L * 60L * 60L * 1_000L
    const val DAILY_INTERVAL_MS = 24L * 60L * 60L * 1_000L
    const val DEFER_RETRY_DELAY_MS = 15L * 60L * 1_000L
    const val INTER_PACKAGE_DELAY_MS = 90L * 1_000L
    const val MIN_MEM_AVAILABLE_KB = 819_200L
    const val MIN_DATA_FREE_BYTES = 1_000_000_000L
    const val MAX_PACKAGES_PER_ROUND = 2
    const val NEXT_ROUND_PREF = "perf_rodada_elapsed"

    enum class Gate { READY, DEFER, CANCEL }
    enum class ProfileFileState { READABLE, MISSING, UNKNOWN }
    enum class ProfileReadiness { READY, EMPTY, UNKNOWN }
    enum class ProcessState { IDLE, RUNNING, UNKNOWN }
    enum class CandidateState { READY, EMPTY_PROFILE, ALREADY_PROFILE_COMPILED, RUNNING, UNKNOWN }

    data class RuntimeState(
        val useJit: Boolean?,
        val useJitProfiles: Boolean?,
        val installDexoptMode: String? = null,
        val bgDexoptMode: String? = null,
    )

    data class ProfileFile(val state: ProfileFileState, val bytes: Long?)
    data class ProfileSizes(val reference: ProfileFile, val current: ProfileFile) {
        fun readiness(): ProfileReadiness {
            if ((reference.state == ProfileFileState.READABLE && (reference.bytes ?: 0L) > 0L) ||
                (current.state == ProfileFileState.READABLE && (current.bytes ?: 0L) > 0L)) {
                return ProfileReadiness.READY
            }
            val refKnown = reference.state != ProfileFileState.UNKNOWN && reference.bytes != null
            val curKnown = current.state != ProfileFileState.UNKNOWN && current.bytes != null
            return if (refKnown && curKnown) ProfileReadiness.EMPTY else ProfileReadiness.UNKNOWN
        }
    }

    data class PackageEvidence(
        val packageName: String,
        val profiles: ProfileSizes,
        val compilerStatus: String?,
        val processState: ProcessState,
    )

    private val packageNameRx = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
    private val memAvailableRx = Regex("^MemAvailable:\\s*(\\d+)\\s+kB\\s*$")
    private val compilerStatusRx = Regex("status=([A-Za-z0-9-]+)")
    private val knownCompilerFilters = setOf(
        "assume-verified", "extract", "everything", "everything-profile", "quicken",
        "run-from-apk", "run-from-vdex-fallback", "speed", "speed-profile", "space",
        "space-profile", "verify",
    )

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
        val install = values["INSTALL"]?.trim()?.takeIf { it.isNotEmpty() }
        val bg = values["BG_DEXOPT"]?.trim()?.takeIf { it.isNotEmpty() }
        return if (jit == null && profiles == null && install == null && bg == null) null
        else RuntimeState(jit, profiles, install, bg)
    }

    /** Only confirmed opt-in, both runtime properties, and both observed dexopt modes permit work. */
    fun runtimeGate(autoOptimizeEnabled: Boolean?, runtime: RuntimeState?): Gate {
        if (autoOptimizeEnabled == false) return Gate.CANCEL
        if (autoOptimizeEnabled != true || runtime == null) return Gate.DEFER
        if (runtime.useJit == false) return Gate.CANCEL
        if (runtime.useJit != true || runtime.useJitProfiles != true) return Gate.DEFER
        if (!runtime.installDexoptMode.equals("speed-profile", ignoreCase = true) ||
            !runtime.bgDexoptMode.equals("speed-profile", ignoreCase = true)) return Gate.DEFER
        return Gate.READY
    }

    fun canRunAutoRound(
        autoOptimizeEnabled: Boolean?,
        runtime: RuntimeState?,
        memAvailableKb: Long?,
        dataFreeBytes: Long?,
    ): Boolean = runtimeGate(autoOptimizeEnabled, runtime) == Gate.READY &&
        memAvailableKb != null && memAvailableKb >= MIN_MEM_AVAILABLE_KB &&
        dataFreeBytes != null && dataFreeBytes >= MIN_DATA_FREE_BYTES

    fun parseMemAvailableKb(memInfo: String): Long? {
        for (raw in memInfo.lineSequence()) {
            val line = raw.trim()
            if (!line.startsWith("MemAvailable:")) continue
            return memAvailableRx.matchEntire(line)?.groupValues?.get(1)?.toLongOrNull()
        }
        return null
    }

    /** Parse POSIX `df -Pk /data`; available blocks are in 1024-byte units. */
    fun parseDataFreeBytes(dfOutput: String): Long? {
        val row = dfOutput.lineSequence().map { it.trim() }.lastOrNull { line ->
            val fields = line.split(Regex("\\s+")).filter { it.isNotEmpty() }
            fields.size >= 5 && fields.last() == "/data"
        } ?: return null
        val fields = row.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val availableKb = fields.getOrNull(3)?.toLongOrNull()?.takeIf { it >= 0L } ?: return null
        return runCatching { Math.multiplyExact(availableKb, 1_024L) }.getOrNull()
    }

    /** Read-only per-package evidence query. Only validated package names can enter shell text. */
    fun profileQueryCommand(packages: List<String>): String? {
        val safePackages = packages.distinct().filter(::isValidPackage)
        if (safePackages.isEmpty()) return null
        return packageEvidenceScript(safePackages.joinToString(" "))
    }

    fun packageEvidenceCommand(packageName: String): String? =
        if (isValidPackage(packageName)) packageEvidenceScript(packageName) else null

    private fun packageEvidenceScript(packageList: String): String = """
        profile_probe() {
          raw=${'$'}(stat -c %s "${'$'}1" 2>&1)
          rc=${'$'}?
          if [ "${'$'}rc" -eq 0 ]; then
            case "${'$'}raw" in
              ''|*[!0-9]*) printf 'unknown:0' ;;
              *) printf 'read:%s' "${'$'}raw" ;;
            esac
          else
            case "${'$'}raw" in
              *"No such file or directory"*|*"not found"*) printf 'missing:0' ;;
              *) printf 'unknown:0' ;;
            esac
          fi
        }
        for p in $packageList; do
          ref=${'$'}(profile_probe "/data/misc/profiles/ref/${'$'}p/primary.prof")
          cur=${'$'}(profile_probe "/data/misc/profiles/cur/0/${'$'}p/primary.prof")
          ref_state=${'$'}{ref%%:*}; ref_size=${'$'}{ref#*:}
          cur_state=${'$'}{cur%%:*}; cur_size=${'$'}{cur#*:}
          status_line=${'$'}(dumpsys package "${'$'}p" 2>/dev/null | sed -n 's/.*\(status=[A-Za-z0-9-]*\).*/\1/p' | head -1)
          status=${'$'}{status_line#status=}
          [ -n "${'$'}status" ] || status=unknown
          pid=${'$'}(pidof "${'$'}p" 2>/dev/null); pid_rc=${'$'}?
          if [ -n "${'$'}pid" ]; then process=running
          elif [ "${'$'}pid_rc" -eq 1 ]; then process=idle
          else process=unknown
          fi
          printf '%s|%s|%s|%s|%s|%s|%s\n' "${'$'}p" "${'$'}ref_state" "${'$'}ref_size" "${'$'}cur_state" "${'$'}cur_size" "${'$'}status" "${'$'}process"
        done
    """.trimIndent()

    fun parsePackageEvidence(output: String): Map<String, PackageEvidence> {
        val result = linkedMapOf<String, PackageEvidence>()
        for (line in output.lineSequence()) {
            val fields = line.trim().split('|')
            if (fields.size != 7 || !isValidPackage(fields[0])) continue
            val ref = parseProfileFile(fields[1], fields[2])
            val cur = parseProfileFile(fields[3], fields[4])
            val status = fields[5].trim().takeIf {
                it.isNotEmpty() && it != "unknown" && compilerStatusRx.matches("status=$it")
            }
            val process = when (fields[6].trim().lowercase()) {
                "idle" -> ProcessState.IDLE
                "running" -> ProcessState.RUNNING
                else -> ProcessState.UNKNOWN
            }
            result[fields[0]] = PackageEvidence(fields[0], ProfileSizes(ref, cur), status, process)
        }
        return result
    }

    private fun parseProfileFile(state: String, size: String): ProfileFile = when (state.trim().lowercase()) {
        "read" -> size.toLongOrNull()?.takeIf { it >= 0L }
            ?.let { ProfileFile(ProfileFileState.READABLE, it) }
            ?: ProfileFile(ProfileFileState.UNKNOWN, null)
        "missing" -> if (size.toLongOrNull() == 0L)
            ProfileFile(ProfileFileState.MISSING, 0L)
        else ProfileFile(ProfileFileState.UNKNOWN, null)
        else -> ProfileFile(ProfileFileState.UNKNOWN, null)
    }

    fun packagesWithProfiles(packages: List<String>, profileOutput: String): List<String> {
        val evidence = parsePackageEvidence(profileOutput)
        return packages.distinct().filter { packageName ->
            isValidPackage(packageName) &&
                evidence[packageName]?.profiles?.readiness() == ProfileReadiness.READY
        }
    }

    fun parseCompilerStatus(output: String): String? =
        compilerStatusRx.find(output)?.groupValues?.getOrNull(1)

    /** null means unknown; false means already at speed-profile; true means work is needed. */
    fun needsSpeedProfileCompile(status: String?): Boolean? {
        val normalized = status?.trim()?.lowercase() ?: return null
        if (normalized !in knownCompilerFilters) return null
        return normalized != "speed-profile" && normalized != "everything-profile"
    }

    fun candidateState(evidence: PackageEvidence?): CandidateState {
        evidence ?: return CandidateState.UNKNOWN
        return when (evidence.profiles.readiness()) {
            ProfileReadiness.EMPTY -> CandidateState.EMPTY_PROFILE
            ProfileReadiness.UNKNOWN -> CandidateState.UNKNOWN
            ProfileReadiness.READY -> when (needsSpeedProfileCompile(evidence.compilerStatus)) {
                null -> CandidateState.UNKNOWN
                false -> CandidateState.ALREADY_PROFILE_COMPILED
                true -> when (evidence.processState) {
                    ProcessState.IDLE -> CandidateState.READY
                    ProcessState.RUNNING -> CandidateState.RUNNING
                    ProcessState.UNKNOWN -> CandidateState.UNKNOWN
                }
            }
        }
    }

    /** Per-package command; never force-recompiles and never stops the target app. */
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
