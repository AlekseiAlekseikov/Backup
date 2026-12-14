package com.example.voiceapp3.car

/**
 * A typed INT32 VHAL observation, kept separate from the time at which the app read it.
 * Status/area/error remain visible even when the raw value is not safe to use.
 */
data class VehicleIntReadback(
    val rawValue: Int?,
    val sampleTimestampNanos: Long?,
    val readTimestampNanos: Long?,
    val status: Int?,
    val areaId: Int?,
    val errorCode: String? = null,
    /** Runtime wrapper type returned by CarPropertyValue, if a value object existed. */
    val valueType: String? = null,
) {
    /** Diagnostic age only; callers decide policy, so stable ON_CHANGE snapshots are not rejected. */
    val ageMillis: Long?
        get() {
            val sample = sampleTimestampNanos ?: return null
            val read = readTimestampNanos ?: return null
            if (sample <= 0L || read < sample) return null
            return (read - sample) / NANOS_PER_MILLI
        }

    fun isUsableForArea(expectedAreaId: Int): Boolean =
        rawValue != null && errorCode == null && status != null && areaId == expectedAreaId &&
            sampleTimestampNanos?.let { it > 0L } == true && ageMillis != null

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
