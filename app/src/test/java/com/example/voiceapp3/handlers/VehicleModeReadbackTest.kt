package com.example.voiceapp3.handlers

import com.example.voiceapp3.car.VehicleIntReadback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleModeReadbackTest {
    @Test
    fun successfulCurrentSnapshotKeepsRealSampleTimeWithoutHardAgeCutoff() {
        val sample = VehicleIntReadback(
            rawValue = 570_491_138,
            sampleTimestampNanos = 1_000_000_000L,
            readTimestampNanos = 91_000_000_000L,
            status = 3,
            areaId = 0,
        )

        val readback = VehicleModeReadback.from(sample, expectedAreaId = 0)

        assertTrue(readback.usable)
        assertEquals(570_491_138, readback.value)
        assertEquals(1_000_000_000L, readback.sampleTimestampNanos)
        assertEquals(91_000_000_000L, readback.readTimestampNanos)
        assertEquals(90_000L, readback.ageMillis)
        assertNull(readback.errorCode)
    }

    @Test
    fun unavailableErrorWrongAreaAndInvalidTimesAreNotUsable() {
        val valid = VehicleIntReadback(
            rawValue = 570_491_139,
            sampleTimestampNanos = 10_000L,
            readTimestampNanos = 20_000L,
            status = 0,
            areaId = 0,
        )
        val invalid = listOf(
            valid.copy(errorCode = "vhal_status_1"),
            valid.copy(status = null),
            valid.copy(areaId = 1),
            valid.copy(sampleTimestampNanos = null),
            valid.copy(sampleTimestampNanos = 0L),
            valid.copy(readTimestampNanos = null),
            valid.copy(readTimestampNanos = 9_999L),
            valid.copy(rawValue = null),
        )

        invalid.forEach { candidate ->
            assertFalse("must reject $candidate", VehicleModeReadback.from(candidate, 0).usable)
        }
    }

    @Test
    fun recognizedStatusDoesNotMakeAnUnknownModeValuePersistable() {
        val readback = VehicleModeReadback.from(
            VehicleIntReadback(
                rawValue = 999_999_999,
                sampleTimestampNanos = 100L,
                readTimestampNanos = 200L,
                status = 0,
                areaId = 0,
            ),
            expectedAreaId = 0,
        )

        assertTrue(readback.usable)
        assertNull(VehicleModeModel.driveModeForValue(readback.value))
    }
}
