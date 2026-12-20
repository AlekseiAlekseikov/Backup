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
        assertTrue(source.contains("hvacState = snapshot"))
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
        assertTrue(source.contains("val stateChanged = snapshot != hvacState"))
        assertTrue(source.contains("val windshieldStateLabel = hvacState.windshieldHeatDisplayLabel("))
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
        assertTrue(readerSource.contains("sample_age_policy=diagnostic_only"))
        assertTrue(readerSource.contains("ageMillis != null"))
        assertFalse(readerSource.contains("MAX_SAMPLE_AGE"))
        assertFalse(readerSource.contains("stale_sample_age"))
        assertFalse(readerSource.contains("PERF_VEHICLE_SPEED"))
        assertFalse(readerSource.contains("val state = when {\n            aliasRead"))
    }

    @Test
    fun realQuickPanelReaderCarriesContextAndWritesDiagnosticsToAppLog() {
        val panelSource = quickPanelSource()
        val activitySource = mainActivitySource()

        assertTrue(panelSource.contains("readHvacState(readContext)"))
        assertTrue(activitySource.contains("HvacPanelStateReader(helper)"))
        assertTrue(activitySource.contains("AppLog.iAndVerbose(\"QuickPanelHvac\", diagnostic.toLogLine())"))
        assertTrue(activitySource.contains("readHvacState = { context -> quickPanelHvacStateReader.read(context) }"))
        assertFalse(activitySource.contains("            Log.i(\"QuickPanelHvac\","))

        val appLogSource = sourceAt("src/main/java/com/example/voiceapp3/tools/AppLog.kt")
        assertTrue(appLogSource.contains("fun iAndVerbose(tag: String, m: String)"))
        assertTrue(appLogSource.contains("enqueueOrWriteLine(\"INFO\", tag, m, null)"))
        assertTrue(appLogSource.contains("enqueueOrWriteVerboseLine(\"INFO\", tag, m)"))
        assertTrue(appLogSource.contains("writeLegacy(c, line, th)"))
        assertTrue(appLogSource.contains("LogFiles.append(c, line)"))
        assertTrue(appLogSource.contains("LogFiles.appendVerbose(c, line)"))
        assertTrue(appLogSource.contains("flushEarlyVerbose(appCtx)"))
    }

    @Test
    fun clicksKeepWindshieldIntentPendingUntilReadbackAndNeverMutateConfirmedState() {
        val source = quickPanelSource()
        assertTrue(source.contains("val requested = current != true"))
        assertTrue(source.contains("requestWindshieldHeat(requested)"))
        assertTrue(source.contains("pendingWindshieldHeatRequest = request"))
        assertTrue(source.contains("resolveWindshieldPendingFromReadback(snapshot)"))
        assertTrue(source.contains("windshieldHeatDisplayLabel("))
        assertTrue(source.contains("pending -> PENDING"))
        assertTrue(source.contains("result=readback_matches_request"))
        assertTrue(source.contains("result=readback_not_confirmed"))
        assertTrue(source.contains("note=not_vhal_confirmation"))
        assertTrue(source.contains("val requested = hvacState.recirculationOn != true"))
        assertTrue(source.contains("val next = if (level == null) 1 else (level + 1) % 4"))
        assertFalse(source.contains("hvacState.windshieldHeatOn = requested"))
        assertFalse(source.contains("airSel = value"))
        assertFalse(source.contains("heatOn[name] = now"))
        assertFalse(source.contains("seatLevel[name] = next"))
    }
}
