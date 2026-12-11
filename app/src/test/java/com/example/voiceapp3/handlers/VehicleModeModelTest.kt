package com.example.voiceapp3.handlers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleModeModelTest {
    @Test
    fun driveAliasesNormalizeWithoutInventingDefaults() {
        assertEquals(VehicleModeModel.DRIVE_ECO, VehicleModeModel.normalizeDrive(" ЭКО "))
        assertEquals(VehicleModeModel.DRIVE_ECO, VehicleModeModel.normalizeDrive("eco"))
        assertEquals(VehicleModeModel.DRIVE_COMFORT, VehicleModeModel.normalizeDrive("КОМФОРТ"))
        assertEquals(VehicleModeModel.DRIVE_SPORT, VehicleModeModel.normalizeDrive("Спорт"))
        assertNull(VehicleModeModel.normalizeDrive("unknown"))
        assertNull(VehicleModeModel.normalizeDrive(null))
    }

    @Test
    fun recupAliasesNormalizeToTheThreeSupportedLevels() {
        assertEquals(VehicleModeModel.RECUP_WEAK, VehicleModeModel.normalizeRecup("Низкая"))
        assertEquals(VehicleModeModel.RECUP_WEAK, VehicleModeModel.normalizeRecup("weak"))
        assertEquals(VehicleModeModel.RECUP_MEDIUM, VehicleModeModel.normalizeRecup("Средняя"))
        assertEquals(VehicleModeModel.RECUP_STRONG, VehicleModeModel.normalizeRecup("Высокая"))
        assertNull(VehicleModeModel.normalizeRecup("unknown"))
    }

    @Test
    fun mapsModesToObservedVhalValues() {
        assertEquals(570_491_137, VehicleModeModel.driveValue("eco"))
        assertEquals(570_491_138, VehicleModeModel.driveValue("comfort"))
        assertEquals(570_491_139, VehicleModeModel.driveValue("sport"))
        assertEquals(537_003_265, VehicleModeModel.recupValue("weak"))
        assertEquals(537_003_266, VehicleModeModel.recupValue("medium"))
        assertEquals(537_003_267, VehicleModeModel.recupValue("strong"))
        assertEquals(VehicleModeModel.DRIVE_ECO, VehicleModeModel.driveModeForValue(570_491_137))
        assertEquals(VehicleModeModel.DRIVE_COMFORT, VehicleModeModel.driveModeForValue(570_491_138))
        assertEquals(VehicleModeModel.DRIVE_SPORT, VehicleModeModel.driveModeForValue(570_491_139))
        assertEquals(VehicleModeModel.RECUP_WEAK, VehicleModeModel.recupModeForValue(537_003_265))
        assertEquals(VehicleModeModel.RECUP_MEDIUM, VehicleModeModel.recupModeForValue(537_003_266))
        assertEquals(VehicleModeModel.RECUP_STRONG, VehicleModeModel.recupModeForValue(537_003_267))
        assertNull(VehicleModeModel.driveValue("bad"))
        assertNull(VehicleModeModel.recupValue("bad"))
        assertNull(VehicleModeModel.driveModeForValue(-1))
        assertNull(VehicleModeModel.recupModeForValue(-1))
    }

    @Test
    fun motionMarkerPrefersPositiveSpeedAndFallsBackToEx2Gear() {
        assertEquals(VehicleModeModel.MotionState.MOVING, VehicleModeModel.motionState(37.18f, 4))
        assertEquals(VehicleModeModel.MotionState.MOVING, VehicleModeModel.motionState(0f, 8))
        assertEquals(VehicleModeModel.MotionState.MOVING, VehicleModeModel.motionState(null, 8))
        assertEquals(VehicleModeModel.MotionState.STATIONARY, VehicleModeModel.motionState(0f, 4))
        assertEquals(VehicleModeModel.MotionState.STATIONARY, VehicleModeModel.motionState(0f, null))
        assertEquals(VehicleModeModel.MotionState.STATIONARY, VehicleModeModel.motionState(null, 4))
        assertEquals(VehicleModeModel.MotionState.UNKNOWN, VehicleModeModel.motionState(null, null))
        assertEquals(VehicleModeModel.MotionState.UNKNOWN, VehicleModeModel.motionState(-1f, null))
        assertEquals(VehicleModeModel.MotionState.UNKNOWN, VehicleModeModel.motionState(Float.NaN, null))
    }

    @Test
    fun restorePlanContainsOnlyValidatedSavedSelections() {
        assertTrue(VehicleModeModel.restorePlan(null, null).isEmpty)
        assertTrue(VehicleModeModel.restorePlan("bad", "bad").isEmpty)

        val plan = VehicleModeModel.restorePlan("Спорт", "Высокая")
        assertEquals(VehicleModeModel.DRIVE_SPORT, plan.drive)
        assertEquals(VehicleModeModel.RECUP_STRONG, plan.recup)
        assertFalse(plan.isEmpty)

        val partial = VehicleModeModel.restorePlan("bad", "Средняя")
        assertNull(partial.drive)
        assertEquals(VehicleModeModel.RECUP_MEDIUM, partial.recup)
    }

    @Test
    fun labelsMatchQuickPanelSelections() {
        assertEquals("Эко", VehicleModeModel.driveLabel("eco"))
        assertEquals("Комфорт", VehicleModeModel.driveLabel("comfort"))
        assertEquals("Спорт", VehicleModeModel.driveLabel("sport"))
        assertEquals("Низкая", VehicleModeModel.recupLabel("weak"))
        assertEquals("Средняя", VehicleModeModel.recupLabel("medium"))
        assertEquals("Высокая", VehicleModeModel.recupLabel("strong"))
    }
}
