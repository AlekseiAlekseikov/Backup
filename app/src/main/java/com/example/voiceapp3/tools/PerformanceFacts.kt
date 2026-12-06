package com.example.voiceapp3.tools

/** Runtime evidence is separate from the saved preference/request. */
internal data class RuntimeFact(val state: String, val reason: String)

internal data class KeepAliveFact(
    val state: String,
    val reason: String,
    val whitelisted: Boolean?,
    val oom: String,
)

internal data class KeepAliveSnapshot(
    val selected: Set<String>,
    val facts: Map<String, KeepAliveFact>,
)

/** Pure parsing/aggregation for read-only Performance evidence. */
internal object PerformanceFacts {
    private val packageName = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+")
    private val oomLine = Regex("([0-9]+):(-?[0-9]+)")
    private val readErrorMarkers = listOf("ERR_ADB_IO", "ERR_ROOT_CHANNEL_UNAVAILABLE", "CHANNEL_LOST")

    fun videoApplied(rc: Int, output: String, targetPath: String): RuntimeFact {
        if (readFailed(rc, output)) return RuntimeFact("unknown", "shell_rc=$rc")
        if (tag(output, "PROC_MOUNTS_READABLE") != "1") {
            return RuntimeFact("unknown", "proc_mounts_unreadable")
        }
        val queryRc = tag(output, "MOUNT_QUERY_RC")
            ?: return RuntimeFact("unknown", "mount_query_rc_missing")
        if (queryRc != "0") return RuntimeFact("unknown", "mount_query_rc=$queryRc")
        val mountLine = tag(output, "MOUNT_LINE")
            ?: return RuntimeFact("unknown", "mount_line_missing")
        if (mountLine.isBlank()) return RuntimeFact("off", "target_mount_absent")
        val mountPoint = mountLine.trim().split(Regex("\\s+" )).getOrNull(1)
        if (mountPoint != targetPath) return RuntimeFact("unknown", "mount_line_mismatch")
        val source = tag(output, "SRC_INODE")?.takeIf { it.isNotBlank() }
            ?: return RuntimeFact("unknown", "source_inode_unreadable")
        val target = tag(output, "TGT_INODE")?.takeIf { it.isNotBlank() }
            ?: return RuntimeFact("unknown", "target_inode_unreadable")
        if (source == "0" || target == "0") return RuntimeFact("unknown", "zero_inode")
        return if (source == target) RuntimeFact("on", "mount_and_inode_match")
        else RuntimeFact("off", "target_inode_differs")
    }

    fun keepAlive(
        pkg: String,
        whitelistRc: Int,
        whitelistOutput: String,
        oomRc: Int,
        oomOutput: String,
    ): KeepAliveFact {
        if (!isSafePackageName(pkg)) return KeepAliveFact("unknown", "invalid_package", null, "")
        if (readFailed(whitelistRc, whitelistOutput)) {
            return KeepAliveFact("unknown", "whitelist_read_failed", null, "")
        }
        val whitelisted = whitelistContains(whitelistOutput, pkg)
        if (readFailed(oomRc, oomOutput)) {
            return KeepAliveFact("unknown", "oom_read_failed", whitelisted, "")
        }
        val lines = oomOutput.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val oom = lines.joinToString(" ").take(120).ifEmpty { "no_running_process" }
        if (!whitelisted) return KeepAliveFact("off", "not_in_deviceidle_whitelist", false, oom)
        if (lines.isEmpty()) return KeepAliveFact("on", "whitelisted_no_running_process", true, oom)
        val scores = lines.map { line ->
            oomLine.matchEntire(line)?.groupValues?.getOrNull(2)
                ?: return KeepAliveFact("unknown", "oom_read_malformed", true, oom)
        }
        return if (scores.all { it == "-900" }) {
            KeepAliveFact("on", "whitelist_and_oom_confirmed", true, oom)
        } else {
            KeepAliveFact("off", "oom_score_adj_not_confirmed", true, oom)
        }
    }

    fun isSafePackageName(pkg: String): Boolean = packageName.matches(pkg)

    fun whitelistContains(output: String, pkg: String): Boolean {
        if (!isSafePackageName(pkg)) return false
        val token = Regex("(?<![A-Za-z0-9_.])${Regex.escape(pkg)}(?![A-Za-z0-9_.])")
        return token.containsMatchIn(output)
    }

    fun keepAliveSummary(selected: Set<String>, facts: Map<String, KeepAliveFact>): String {
        if (selected.isEmpty()) return "Нет выбранных приложений."
        val applied = selected.count { facts[it]?.state == "on" }
        val off = selected.count { facts[it]?.state == "off" }
        val unknown = selected.size - applied - off
        return "Подтверждено $applied/${selected.size}; не применено $off; неизвестно $unknown."
    }

    private fun readFailed(rc: Int, output: String): Boolean =
        rc != 0 || readErrorMarkers.any { output.contains(it, ignoreCase = true) }

    private fun tag(output: String, name: String): String? {
        val prefix = "$name="
        return output.lineSequence()
            .map { it.trimEnd('\r') }
            .firstOrNull { it.startsWith(prefix) }
            ?.substring(prefix.length)
    }
}
