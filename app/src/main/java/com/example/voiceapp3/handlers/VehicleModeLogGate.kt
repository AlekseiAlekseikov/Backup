package com.example.voiceapp3.handlers

/**
 * Change-based, bounded diagnostic gate for repeated vehicle-mode observations.
 *
 * The first observation and every state transition are emitted immediately. Identical polling
 * facts are coalesced into at most one summary per interval; a forced terminal fact is emitted
 * immediately and carries the number of repeats suppressed since the previous log line.
 */
internal class VehicleModeLogGate(
    private val repeatSummaryIntervalNanos: Long = DEFAULT_REPEAT_SUMMARY_INTERVAL_NANOS,
    private val maxTrackedProperties: Int = DEFAULT_MAX_TRACKED_PROPERTIES,
) {
    enum class Kind { INITIAL, CHANGE, REPEAT_SUMMARY, FORCED }

    data class Decision(
        val shouldLog: Boolean,
        val kind: Kind,
        val suppressedCount: Long,
    )

    private data class Entry(
        var fingerprint: String,
        var lastLoggedAtNanos: Long,
        var suppressedCount: Long = 0L,
    )

    private val entries = LinkedHashMap<Int, Entry>()

    @Synchronized
    fun observe(
        propertyId: Int,
        fingerprint: String,
        nowNanos: Long,
        force: Boolean = false,
    ): Decision {
        val current = entries[propertyId]
        if (current == null) {
            while (entries.size >= maxTrackedProperties.coerceAtLeast(1)) {
                val oldestKey = entries.keys.firstOrNull() ?: break
                entries.remove(oldestKey)
            }
            entries[propertyId] = Entry(fingerprint, nowNanos)
            return Decision(true, Kind.INITIAL, 0L)
        }

        if (current.fingerprint != fingerprint) {
            val suppressed = current.suppressedCount
            current.fingerprint = fingerprint
            current.lastLoggedAtNanos = nowNanos
            current.suppressedCount = 0L
            return Decision(true, Kind.CHANGE, suppressed)
        }

        if (force) {
            val suppressed = current.suppressedCount
            current.lastLoggedAtNanos = nowNanos
            current.suppressedCount = 0L
            return Decision(true, Kind.FORCED, suppressed)
        }

        if (current.suppressedCount < Long.MAX_VALUE) current.suppressedCount++
        val elapsed = if (nowNanos >= current.lastLoggedAtNanos) {
            nowNanos - current.lastLoggedAtNanos
        } else {
            0L
        }
        if (elapsed >= repeatSummaryIntervalNanos.coerceAtLeast(1L)) {
            val suppressed = current.suppressedCount
            current.lastLoggedAtNanos = nowNanos
            current.suppressedCount = 0L
            return Decision(true, Kind.REPEAT_SUMMARY, suppressed)
        }
        return Decision(false, Kind.REPEAT_SUMMARY, current.suppressedCount)
    }

    @Synchronized
    internal fun trackedPropertyCount(): Int = entries.size

    companion object {
        const val DEFAULT_REPEAT_SUMMARY_INTERVAL_NANOS = 60_000_000_000L
        const val DEFAULT_MAX_TRACKED_PROPERTIES = 2
    }
}
