package com.example.voiceapp3.handlers

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Source-level wiring regressions for the Android/VHAL persistence path. */
class VehicleModePersistenceContractTest {
    private fun source(relative: String): String =
        listOf(File(relative), File("app/$relative")).firstOrNull { it.isFile }?.readText()
            ?: error("Source not found: $relative (cwd=${File(".").absolutePath})")

    @Test
    fun appSelectionsKeepCanonicalKeysAndLegacyMigrationOnlyUsesUnknownKeys() {
        val prefs = source("src/main/java/com/example/voiceapp3/handlers/VehicleModePreferences.kt")
        assertTrue(prefs.contains("const val DRIVE_KEY = \"vehicle_mode\""))
        assertTrue(prefs.contains("const val RECUP_KEY = \"recuperation_mode\""))
        assertTrue(prefs.contains("LEGACY_DRIVE_KEY = \"vehicle_drive_mode_selected\""))
        assertTrue(prefs.contains("LEGACY_RECUP_KEY = \"vehicle_recup_mode_selected\""))
        assertTrue(prefs.contains("Toggles45.Resolved.Deleted, Toggles45.Resolved.Conflict -> null"))
        assertTrue(prefs.contains("Toggles45.Resolved.Unknown ->"))
        assertTrue(prefs.contains("saveMode(context, DRIVE_KEY, legacy, \"drive_migration\")"))
        assertTrue(prefs.contains("saveMode(context, RECUP_KEY, legacy, \"recup_migration\")"))

        val selectDriveStart = prefs.indexOf("fun selectDrive(")
        val selectRecupStart = prefs.indexOf("fun selectRecup(", selectDriveStart)
        val selectDrive = prefs.substring(selectDriveStart, selectRecupStart)
        assertTrue("app selection is durable before its VHAL command",
            selectDrive.indexOf("saveMode(context, DRIVE_KEY") in 0 until selectDrive.indexOf("Ex2Vehicle.setInt"))
        assertTrue(selectDrive.contains("syncTracker.recordAppIntent"))
        assertTrue(selectDrive.contains("completeAppWrite"))
        assertTrue(prefs.contains("fun syncAppModeReadback("))

        val selectRecupEnd = prefs.indexOf("fun syncLiveModesFromVhal(", selectRecupStart)
        val selectRecup = prefs.substring(selectRecupStart, selectRecupEnd)
        assertTrue("recup selection is durable before its VHAL command",
            selectRecup.indexOf("saveMode(context, RECUP_KEY") in 0 until selectRecup.indexOf("Ex2Vehicle.setInt"))
        assertTrue(selectRecup.contains("syncTracker.recordAppIntent"))
        val driveHandler = source("src/main/java/com/example/voiceapp3/handlers/DriveModeHandler.kt")
        val recupHandler = source("src/main/java/com/example/voiceapp3/handlers/RecupModeHandler.kt")
        assertTrue(driveHandler.contains("VehicleModePreferences.syncAppModeReadback"))
        assertTrue(recupHandler.contains("VehicleModePreferences.syncAppModeReadback"))
    }

    @Test
    fun reverseSyncIsIndependentOfMotionAndNeverWritesPrefsBackIntoVhal() {
        val prefs = source("src/main/java/com/example/voiceapp3/handlers/VehicleModePreferences.kt")
        val syncStart = prefs.indexOf("fun syncLiveModesFromVhal(")
        val syncEnd = prefs.indexOf("fun syncModeEventFromVhal(", syncStart)
        assertTrue("reverse sync entry point exists", syncStart >= 0 && syncEnd > syncStart)
        val sync = prefs.substring(syncStart, syncEnd)
        assertTrue(sync.contains("Ex2Vehicle.DRIVE_MODE") || sync.contains("readback = live.drive"))
        assertTrue(sync.contains("readback = live.recup"))
        assertTrue(sync.contains("source = \"vhal_poll\""))
        assertTrue(sync.contains("motion = live.motion"))
        assertFalse("motion is never an allow/deny guard", sync.contains("if (live.motion"))
        assertFalse("fresh VHAL sync does not issue a write to the car", sync.contains("Ex2Vehicle.setInt"))
        assertFalse("fresh VHAL sync does not construct a prefs-to-VHAL restore plan",
            sync.contains("restorePlan"))

        val observationStart = prefs.indexOf("private fun syncModeObservation(")
        val observationEnd = prefs.indexOf("private fun logModeSkip(", observationStart)
        val observation = prefs.substring(observationStart, observationEnd)
        assertTrue(observation.contains("syncTracker.observe"))
        assertTrue(observation.contains("saveMode("))
        assertTrue(observation.contains("SKIP_INVALID"))
        assertTrue(observation.contains("SKIP_APP_WRITE_PENDING"))
    }

    @Test
    fun callbackAndShortPollFallbackAreWiredForBothGlobalModeProperties() {
        val observer = source("src/main/java/com/example/voiceapp3/handlers/VehicleModeVhalObserver.kt")
        assertTrue(observer.contains("Ex2Vehicle.DRIVE_MODE, Ex2Vehicle.RECUP_MODE"))
        assertTrue(observer.contains("CarPropertyManager.SENSOR_RATE_ONCHANGE"))
        assertTrue(observer.contains("pm.registerCallback(callback, propertyId, CarPropertyManager.SENSOR_RATE_ONCHANGE)"))
        assertTrue(observer.contains(".getOrDefault(false)"))
        assertTrue(observer.contains("vhalStatusIsAvailable(value.status)"))
        assertTrue(observer.contains("value.areaId != 0"))
        assertTrue(observer.contains("value.value !is Int"))
        assertTrue(observer.contains("unregisterCallback(callback, propertyId)"))
        val prefs = source("src/main/java/com/example/voiceapp3/handlers/VehicleModePreferences.kt")
        assertTrue(prefs.contains("helper.getVehicleIntPropertyReadback(event.propertyId, 0)"))
        assertTrue(prefs.contains("candidateTimestampNanos = readback.sampleTimestampNanos"))
        assertTrue(prefs.contains("eventTimestampNanos = event.timestampNanos"))
        assertTrue(prefs.contains("event_age_ms=${'$'}{callbackAgeMs ?: \"not_applicable\"}"))

        val service = source("src/main/java/com/example/voiceapp3/VoiceAssistantService.kt")
        assertTrue(service.contains("VehicleModeVhalObserver("))
        assertTrue(service.contains("VehicleModePreferences.syncModeEventFromVhal"))
        assertTrue(service.contains("vehicleModeLiveSyncIntervalMs = 2_000L"))
        assertTrue(service.contains("VehicleModePreferences.syncLiveModesFromVhal"))
        assertTrue(service.contains("polling_fallback_ms=" + '$' + "vehicleModeLiveSyncIntervalMs"))
        assertTrue(service.contains("syncVehicleModesNow(\n                            if (intent.action == Intent.ACTION_SCREEN_ON)"))
        val wakeReceiverStart = service.indexOf("private fun registerScreenWakeReceiver()")
        val screenOffStart = service.indexOf("Intent.ACTION_SCREEN_OFF ->", wakeReceiverStart)
        val wifiActionStart = service.indexOf("\"com.example.voiceapp3.ACTION_APPLY_STATUS_WIFI\" ->", screenOffStart)
        assertTrue(wakeReceiverStart >= 0 && screenOffStart > wakeReceiverStart && wifiActionStart > screenOffStart)
        val screenOffBranch = service.substring(screenOffStart, wifiActionStart)
        assertFalse("screen-off does not cancel the independent mode watcher",
            screenOffBranch.contains("vehicleModeLiveSyncGeneration") ||
                screenOffBranch.contains("vehicleModeVhalObserver"))
        assertFalse("service no longer replays stale saved modes at start/wake",
            service.contains("requestVehicleModeRestore") ||
                service.contains("scheduleSettledVehicleModesRestore") ||
                service.contains("restoreModesAfterWake"))
    }

    @Test
    fun invalidFactsAreSkippedAndLogsCarrySourceRawTimeMotionAndResult() {
        val prefs = source("src/main/java/com/example/voiceapp3/handlers/VehicleModePreferences.kt")
        assertTrue(prefs.contains("unrecognized_vhal_raw"))
        assertTrue(prefs.contains("readback.errorCode ?: decision.reason"))
        assertTrue(prefs.contains("SKIP_STALE_SAMPLE"))
        val tracker = source("src/main/java/com/example/voiceapp3/handlers/VehicleModeSyncTracker.kt")
        assertTrue(tracker.contains("vhal_read_unavailable"))
        assertTrue(tracker.contains("vhal_sample_timestamp_unavailable"))
        assertFalse("app read time must never masquerade as VHAL sample time",
            tracker.contains("candidateTimestampNanos ?: eventTimestampNanos ?: observedAtNanos"))
        assertTrue(prefs.contains("property_id=" + '$' + "{propertyHex(propertyId)}"))
        assertTrue(prefs.contains("raw=" + '$' + "{readback.rawValue ?: \"unavailable\"}"))
        assertTrue(prefs.contains("decoded=" + '$' + "{mode ?: \"unrecognized\"}"))
        assertTrue(prefs.contains("sample_ts_ns=" + '$' + "sampleTimestamp"))
        assertTrue(prefs.contains("age_ms=" + '$' + "ageMs"))
        assertTrue(prefs.contains("motion=" + '$' + "{motion.state.name.lowercase()}"))
        assertTrue(prefs.contains("origin=" + '$' + "{decision.origin}"))
        assertTrue(prefs.contains("result=" + '$' + "result reason=" + '$' + "reason"))
        assertTrue(prefs.contains("mode_write source=app"))
    }

    @Test
    fun quickPanelRefreshesConfirmedPrefsWithoutShowingInventedDefaults() {
        val panel = source("src/main/java/com/example/voiceapp3/ui/QuickPanel.kt")
        assertTrue(panel.contains("VehicleModePreferences.savedDrive(activity)"))
        assertTrue(panel.contains("VehicleModePreferences.savedRecup(activity)"))
        assertTrue(panel.contains("if (drive != modeSel || recup != recupSel)"))
        assertTrue(panel.contains("private var modeSel: String? = null"))
        assertTrue(panel.contains("private var recupSel: String? = null"))
        assertFalse(panel.contains("?: \"Комфорт\""))
        assertFalse(panel.contains("?: \"Средняя\""))
    }

    @Test
    fun modePropertyIdsAndReadbackHelperKeepUnavailableDistinctFromAValidZero() {
        val ex2 = source("src/main/java/com/example/voiceapp3/car/Ex2Vehicle.kt")
        assertTrue(ex2.contains("DRIVE_MODE = 557850837"))
        assertTrue(ex2.contains("RECUP_MODE = 557885171"))
        assertTrue(ex2.contains("PERF_VEHICLE_SPEED = 0x11600207"))
        assertTrue(ex2.contains("CURRENT_GEAR = 0x11400401"))
        assertTrue(ex2.contains("GEAR_PARK = 0x4") && ex2.contains("GEAR_DRIVE = 0x8"))
        val helper = source("src/main/java/com/example/voiceapp3/car/VehiclePropertyHelper.kt")
        assertTrue(helper.contains("fun getIntPropertyOrNull(propertyId: Int, areaId: Int): Int?"))
        assertTrue(helper.contains("fun getVehicleIntPropertyReadback(propertyId: Int, areaId: Int): VehicleIntReadback"))
        assertTrue(helper.contains("!vhalStatusIsAvailable(value.status)"))
        assertTrue(helper.contains("status = value.status"))
        assertTrue(helper.contains("sampleTimestampNanos = value.timestamp"))
        assertTrue(helper.contains("areaId = value.areaId"))
        assertTrue(helper.contains("errorCode = errorCode"))
        assertTrue(helper.contains("fun getFloatPropertyOrNull(propertyId: Int, areaId: Int): Float?"))
    }

    @Test
    fun driveAndRecupModesRemainInTheExistingExternalPreferencesBackup() {
        val prefs = source("src/main/java/com/example/voiceapp3/tools/Prefs2.kt")
        assertTrue(prefs.contains("EXTERNAL_BACKUP_PATH = \"\$EXTERNAL_BACKUP_DIRECTORY/prefs_backup.json\""))
        assertTrue(prefs.contains("\"vehicle_mode\", \"recuperation_mode\", \"lock_car_audio_path\""))
        assertTrue(prefs.contains("\"vehicle_mode\" -> value in setOf(\"eco\", \"comfort\", \"sport\")"))
        assertTrue(prefs.contains("\"recuperation_mode\" -> value in setOf(\"weak\", \"medium\", \"strong\")"))
    }

    private fun propertyHex(propertyId: Int): String = "0x${propertyId.toString(16).uppercase()}"
}
