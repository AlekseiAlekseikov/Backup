package com.example.voiceapp3.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Regression guard: QuickPanel must not keep a local HVAC selection as displayed truth. */
class QuickPanelHvacContractTest {
    private fun quickPanelSource(): String =
        listOf(
            File("app/src/main/java/com/example/voiceapp3/ui/QuickPanel.kt"),
            File("src/main/java/com/example/voiceapp3/ui/QuickPanel.kt"),
        ).firstOrNull { it.isFile }?.readText()
            ?: error("QuickPanel.kt not found from ${File(".").absolutePath}")

    @Test
    fun hvacTilesUseReadbackSnapshotAndDoNotSeedLocalDefaults() {
        val source = quickPanelSource()

        assertTrue(source.contains("private val readHvacState: () -> HvacPanelState"))
        assertTrue(source.contains("val snapshot = try {\n            readHvacState()"))
        assertTrue(source.contains("hvacState = next"))
        assertTrue(source.contains("scheduleWithFixedDelay"))
        assertTrue(source.contains("Текущее состояние:"))

        assertFalse(source.contains("private var airSel"))
        assertFalse(source.contains("private var recircOn"))
        assertFalse(source.contains("private val heatOn"))
        assertFalse(source.contains("private val seatLevel"))
    }

    @Test
    fun windshieldUnknownIsNotRetainedAcrossHideOrFailedRead() {
        val source = quickPanelSource()
        assertTrue(source.contains("hvacState = HvacPanelState()"))
        assertTrue(source.contains("val next = snapshot ?: HvacPanelState()"))
        assertTrue(source.contains("HvacPanelState.onOffLabel(hvacState.windshieldHeatOn)"))
        assertFalse(source.contains("windshieldHeatIsStale"))
        assertFalse(source.contains("last confirmed VHAL fact as stale"))
    }

    @Test
    fun clicksDoNotOptimisticallyAssignHvacState() {
        val source = quickPanelSource()
        assertTrue(source.contains("val requested = current != true"))
        assertTrue(source.contains("val requested = hvacState.recirculationOn != true"))
        assertTrue(source.contains("val next = if (level == null) 1 else (level + 1) % 4"))
        assertFalse(source.contains("airSel = value"))
        assertFalse(source.contains("heatOn[name] = now"))
        assertFalse(source.contains("seatLevel[name] = next"))
    }
}
