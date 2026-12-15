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

    private fun mainActivitySource(): String =
        listOf(
            File("app/src/main/java/com/example/voiceapp3/MainActivity.kt"),
            File("src/main/java/com/example/voiceapp3/MainActivity.kt"),
        ).firstOrNull { it.isFile }?.readText()
            ?: error("MainActivity.kt not found from ${File(".").absolutePath}")

    private fun sourceAt(path: String): String =
        listOf(File("app/$path"), File(path)).firstOrNull { it.isFile }?.readText()
            ?: error("$path not found from ${File(".").absolutePath}")

    @Test
    fun hvacTilesUseReadbackSnapshotAndDoNotSeedLocalDefaults() {
        val source = quickPanelSource()

        assertTrue(source.contains("private val readHvacState: (HvacReadContext) -> HvacPanelState"))
        assertTrue(source.contains("val snapshot = try {\n            readHvacState(readContext)"))
        assertTrue(source.contains("hvacState = next"))
        assertTrue(source.contains("refreshHvacSnapshot(\"panel_open\")"))
        assertTrue(source.contains("refreshHvacSnapshot(\"post_action\")"))
        assertTrue(source.contains("refreshHvacSnapshot(\"poll\")"))
        assertTrue(source.contains("scheduleWithFixedDelay"))
        assertTrue(source.contains("panelSessionId = panelSessionId"))
        assertTrue(source.contains("pollSequence = hvacPollSequence.incrementAndGet()"))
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
        assertTrue(source.contains("val windshieldStateLabel = hvacState.windshieldHeatLabel()"))
        assertTrue(source.contains("val on = current == true"))
        assertTrue(source.contains("current == null -> palette.muted"))
        assertTrue(source.contains("bg = if (on) HOT else palette.card2"))
        assertFalse(source.contains("windshieldHeatIsStale"))
        assertFalse(source.contains("last confirmed VHAL fact as stale"))
    }

    @Test
    fun targetMappingsAndReferenceAliasRemainSeparate() {
        val ex2Source = sourceAt("src/main/java/com/example/voiceapp3/car/Ex2Vehicle.kt")
        val readerSource = sourceAt("src/main/java/com/example/voiceapp3/car/HvacPanelStateReader.kt")

        assertTrue(ex2Source.contains("const val WINDSHIELD_HEAT = 270535680"))
        assertTrue(ex2Source.contains("const val GLASS_HEAT_ENABLE = 557884934"))
        assertTrue(ex2Source.contains("const val GLASS_HEAT_SCENE = 557884933"))
        assertTrue(readerSource.contains("glassHeatEnable = Ex2Vehicle.GLASS_HEAT_ENABLE"))
        assertTrue(readerSource.contains("glassHeatScene = Ex2Vehicle.GLASS_HEAT_SCENE"))
        assertTrue(readerSource.contains("readBooleanReadback(Ex2Vehicle.WINDSHIELD_HEAT, Ex2Vehicle.HVAC_AREA)"))
        assertTrue(readerSource.contains("aliasCandidate = aliasRead.toAliasEvidence"))
        assertTrue(readerSource.contains("val state = when {\n            enabled != null"))
        assertFalse(readerSource.contains("val state = when {\n            aliasRead"))
    }

    @Test
    fun realQuickPanelReaderCarriesContextAndWritesDiagnosticsToAppLog() {
        val panelSource = quickPanelSource()
        val activitySource = mainActivitySource()

        assertTrue(panelSource.contains("readHvacState(readContext)"))
        assertTrue(activitySource.contains("HvacPanelStateReader(helper)"))
        assertTrue(activitySource.contains("AppLog.i(\"QuickPanelHvac\", diagnostic.toLogLine())"))
        assertTrue(activitySource.contains("readHvacState = { context -> quickPanelHvacStateReader.read(context) }"))
        assertFalse(activitySource.contains("            Log.i(\"QuickPanelHvac\","))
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
