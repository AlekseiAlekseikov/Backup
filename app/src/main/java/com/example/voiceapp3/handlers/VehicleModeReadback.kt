package com.example.voiceapp3.handlers

import com.example.voiceapp3.car.VehicleIntReadback

/**
 * A mode observation separates the HAL's reported raw value from the value eligible for policy.
 * A recognized raw is still unusable when status, area, or sample/read timing is invalid. Age is
 * diagnostic only: a successful getProperty snapshot has no hard age cutoff for ON_CHANGE values.
 */
internal data class VehicleModeReadback(
    val rawValue: Int?,
    val value: Int?,
    val sampleTimestampNanos: Long?,
    val readTimestampNanos: Long?,
    val status: Int?,
    val areaId: Int?,
    val errorCode: String?,
    val ageMillis: Long?,
) {
    val usable: Boolean
        get() = value != null && errorCode == null

    companion object {
        fun from(readback: VehicleIntReadback, expectedAreaId: Int): VehicleModeReadback {
            val error = readback.errorCode ?: when {
                readback.status == null -> "status_unavailable"
                readback.areaId != expectedAreaId -> "unexpected_area"
                readback.rawValue == null -> "value_unavailable"
                readback.sampleTimestampNanos == null || readback.sampleTimestampNanos <= 0L ->
                    "invalid_sample_timestamp"
                readback.readTimestampNanos == null || readback.readTimestampNanos <= 0L ->
                    "invalid_read_timestamp"
                readback.readTimestampNanos < readback.sampleTimestampNanos ->
                    "sample_after_read"
                else -> null
            }
            return VehicleModeReadback(
                rawValue = readback.rawValue,
                value = readback.rawValue.takeIf { error == null },
                sampleTimestampNanos = readback.sampleTimestampNanos,
                readTimestampNanos = readback.readTimestampNanos,
                status = readback.status,
                areaId = readback.areaId,
                errorCode = error,
                ageMillis = readback.ageMillis,
            )
        }
    }
}
