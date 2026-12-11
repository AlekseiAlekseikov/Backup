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
    fun driveSelectionUsesVehicleModeAndMigratesOnlyAnUnknownNewKey() {
        val prefs = source("src/main/java/com/example/voiceapp3/handlers/VehicleModePreferences.kt")
        assertTrue(prefs.contains("const val DRIVE_KEY = \"vehicle_mode\""))
        assertTrue(prefs.contains("LEGACY_DRIVE_KEY = \"vehicle_drive_mode_selected\""))
        assertTrue(prefs.contains("saveMode(context, DRIVE_KEY, mode, \"drive\")"))

        val readStart = prefs.indexOf("private fun readDriveMode(")
        val readEnd = prefs.indexOf("private fun readRecupMode(", readStart)
        assertTrue("drive migration reader exists", readStart >= 0 && readEnd > readStart)
        val readDrive = prefs.substring(readStart, readEnd)
        assertTrue("a deleted or conflicted new key is never revived from the old key",
            readDrive.contains("Toggles45.Resolved.Deleted, Toggles45.Resolved.Conflict -> null"))
        assertTrue("legacy value is considered only when the new key is unknown",
            readDrive.contains("Toggles45.Resolved.Unknown ->"))
        assertTrue("the legacy value is copied to the canonical key during background restore",
            readDrive.contains("if (legacy != null && migrateLegacy)") &&
                readDrive.contains("saveMode(context, DRIVE_KEY, legacy, \"drive_migration\")"))
        assertTrue("restore opts into one-time legacy migration",
            prefs.contains("readDriveMode(context, migrateLegacy = true)"))

        val selectStart = prefs.indexOf("fun selectDrive(")
        val selectEnd = prefs.indexOf("fun selectRecup(", selectStart)
        val selectDrive = prefs.substring(selectStart, selectEnd)
        assertTrue("selection is persisted before the VHAL write",
            selectDrive.indexOf("saveMode(context, DRIVE_KEY") in 0 until selectDrive.indexOf("Ex2Vehicle.setInt"))
    }

    @Test
    fun recupSelectionUsesRecuperationModeAndMigratesOnlyAnUnknownNewKey() {
        val prefs = source("src/main/java/com/example/voiceapp3/handlers/VehicleModePreferences.kt")
        assertTrue(prefs.contains("const val RECUP_KEY = \"recuperation_mode\""))
        assertTrue(prefs.contains("LEGACY_RECUP_KEY = \"vehicle_recup_mode_selected\""))
        assertTrue(prefs.contains("saveMode(context, RECUP_KEY, mode, \"recup\")"))

        val readStart = prefs.indexOf("private fun readRecupMode(")
        val readEnd = prefs.indexOf("private fun readMode(", readStart)
        assertTrue("recup migration reader exists", readStart >= 0 && readEnd > readStart)
        val readRecup = prefs.substring(readStart, readEnd)
        assertTrue("deleted or conflicted recup key is not revived from the old key",
            readRecup.contains("Toggles45.Resolved.Deleted, Toggles45.Resolved.Conflict -> null"))
        assertTrue("legacy recup is consulted only when the canonical key is unknown",
            readRecup.contains("Toggles45.Resolved.Unknown ->"))
        assertTrue("legacy recup is migrated to the canonical key during restore",
            readRecup.contains("if (legacy != null && migrateLegacy)") &&
                readRecup.contains("saveMode(context, RECUP_KEY, legacy, \"recup_migration\")"))
        assertTrue("restore opts into recup migration",
            prefs.contains("readRecupMode(context, migrateLegacy = true)"))

        val selectStart = prefs.indexOf("fun selectRecup(")
        val selectEnd = prefs.indexOf("fun restoreSaved(", selectStart)
        val selectRecup = prefs.substring(selectStart, selectEnd)
        assertTrue("recup selection is persisted before the VHAL write",
            selectRecup.indexOf("saveMode(context, RECUP_KEY") in 0 until selectRecup.indexOf("Ex2Vehicle.setInt"))
    }

    @Test
    fun savedModesAreReconciledAtServiceStartAndScreenWake() {
        val service = source("src/main/java/com/example/voiceapp3/VoiceAssistantService.kt")
        assertTrue(service.contains("requestVehicleModeRestore(\"service_start\")"))
        assertTrue(service.contains("requestVehicleModeRestore(\"screen_on\")"))
        assertTrue(service.contains("BgWorker.post(\"VehicleMode.restore.\$trigger\")"))

        val prefs = source("src/main/java/com/example/voiceapp3/handlers/VehicleModePreferences.kt")
        val restoreStart = prefs.indexOf("fun restoreSaved(")
        val restoreEnd = prefs.indexOf("fun retryFailed(", restoreStart)
        val restore = prefs.substring(restoreStart, restoreEnd)
        assertTrue(restore.contains("reconcileModes(context, helper, trigger, verifyAtWake = false)"))
        assertTrue(restore.contains("readDriveMode(context, migrateLegacy = true)"))
        assertTrue(restore.contains("readRecupMode(context, migrateLegacy = true)"))
    }

    @Test
    fun vhalModesSyncBackOnlyWithMotionEvidenceAndUnchangedPrefsAreNotRewritten() {
        val prefs = source("src/main/java/com/example/voiceapp3/handlers/VehicleModePreferences.kt")
        val readerStart = prefs.indexOf("private fun readLiveModes(")
        val readerEnd = prefs.indexOf("private fun readCurrentGear(", readerStart)
        assertTrue("live VHAL reader exists", readerStart >= 0 && readerEnd > readerStart)
        val reader = prefs.substring(readerStart, readerEnd)
        assertTrue(reader.contains("Ex2Vehicle.DRIVE_MODE"))
        assertTrue(reader.contains("Ex2Vehicle.RECUP_MODE"))
        assertTrue(reader.contains("Ex2Vehicle.PERF_VEHICLE_SPEED"))
        assertTrue(reader.contains("VehicleModeModel.driveModeForValue(driveValue)"))
        assertTrue(reader.contains("VehicleModeModel.recupModeForValue(recupValue)"))
        assertTrue(reader.contains("live_state=" + '$' + "{live.summary}"))

        val reconcileStart = prefs.indexOf("private fun reconcileModes(")
        val reconcileEnd = prefs.indexOf("private fun syncModesFromVhal(", reconcileStart)
        val reconcile = prefs.substring(reconcileStart, reconcileEnd)
        assertTrue(reconcile.contains("MotionState.MOVING"))
        assertTrue(reconcile.contains("syncModesFromVhal(context, live, trigger)"))
        assertTrue(reconcile.contains("MotionState.STATIONARY"))
        assertTrue(reconcile.contains("parked VHAL value may be a controller reset"))
        assertTrue(reconcile.contains("MotionState.UNKNOWN"))
        assertTrue(reconcile.contains("readDriveMode(context, migrateLegacy = true)"))
        assertTrue(reconcile.contains("readRecupMode(context, migrateLegacy = true)"))

        val syncStart = prefs.indexOf("private fun syncModeFromVhal(")
        val syncEnd = prefs.indexOf("private fun readLiveModes(", syncStart)
        val sync = prefs.substring(syncStart, syncEnd)
        assertTrue("identical stored selections do not create a needless preference revision",
            sync.contains("stored == liveMode"))
        assertTrue("reverse sync persists the new VHAL mode without deleting legacy keys",
            sync.contains("saveMode(context, key, liveMode, \"vhal_" + '$' + "label\")") &&
                !sync.contains("remove(") && !sync.contains("removeEx("))

        assertTrue("mode readback no longer leaves live state unverified",
            !prefs.contains("live_state=unverified") && prefs.contains("live_state=" + '$' + "{live.summary}"))
        assertTrue("restore requests use VHAL readback to report confirmation",
            prefs.contains("val live = readLiveModes(helper)") &&
                prefs.contains("restoreStatus(driveWritten, driveConfirmed)"))

        val service = source("src/main/java/com/example/voiceapp3/VoiceAssistantService.kt")
        assertTrue("ongoing background polling captures later in-system changes",
            service.contains("startVehicleModeLiveSync()") &&
                service.contains("vehicleModeLiveSyncIntervalMs = 15_000L") &&
                service.contains("VehicleModePreferences.syncLiveModesFromVhal"))
        assertTrue("current gear is tried in global and area-zero forms",
            prefs.contains("Ex2Vehicle.CURRENT_GEAR, -1") && prefs.contains("Ex2Vehicle.CURRENT_GEAR, 0"))
        val ex2 = source("src/main/java/com/example/voiceapp3/car/Ex2Vehicle.kt")
        assertTrue(ex2.contains("PERF_VEHICLE_SPEED = 0x11600207"))
        assertTrue(ex2.contains("CURRENT_GEAR = 0x11400401"))
        assertTrue(ex2.contains("GEAR_PARK = 0x4") && ex2.contains("GEAR_DRIVE = 0x8"))
        val helper = source("src/main/java/com/example/voiceapp3/car/VehiclePropertyHelper.kt")
        assertTrue("failed float reads stay distinct from a real speed of zero",
            helper.contains("fun getFloatPropertyOrNull(propertyId: Int, areaId: Int): Float?"))
    }

    @Test
    fun settledReadbacksDoNotGetCancelledByScreenCycleChanges() {
        val service = source("src/main/java/com/example/voiceapp3/VoiceAssistantService.kt")
        assertTrue("service start schedules settled checks when awake",
            service.contains("scheduleSettledVehicleModesRestore(\"service_start\")"))
        assertTrue("SCREEN_ON schedules settled checkpoints",
            service.contains("scheduleSettledVehicleModesRestore(\"screen_on\")"))
        assertTrue("USER_PRESENT starts another set of checkpoints",
            service.contains("scheduleSettledVehicleModesRestore(\"user_present\")"))
        assertTrue("checkpoints extend through the vehicle wake window",
            service.contains("longArrayOf(2_000L, 8_000L, 25_000L, 60_000L)"))
        assertTrue("final mismatch gets delayed VHAL readback checks",
            service.contains("vehicleModeFinalReadbackDelaysMs = longArrayOf(1_500L, 3_000L)") &&
                service.contains("scheduleFinalVehicleModeReadback(\n                                app, helper, trigger, lifecycleGeneration"))
        assertTrue("remaining mismatch is logged as exhausted, not successful",
            service.contains("nextAttempt < vehicleModeFinalReadbackDelaysMs.size") &&
                service.contains("\"exhausted\""))

        val requestStart = service.indexOf("private fun requestVehicleModeRestore(")
        val requestEnd = service.indexOf("private fun scheduleSettledVehicleModesRestore(", requestStart)
        val request = service.substring(requestStart, requestEnd)
        assertFalse("queued restore reads are not discarded by a newer screen-cycle generation",
            request.contains("vehicleModeRestoreRetryGeneration.get() != generation"))
        assertTrue("queued restore reads are cancelled only when the service is destroyed",
            request.contains("vehicleModeRestoreLifecycleGeneration.get() != lifecycleGeneration"))

        val settledStart = service.indexOf("private fun scheduleSettledVehicleModesRestore(")
        val settledEnd = service.indexOf("private fun pendingVehicleModeLabels(", settledStart)
        assertTrue("settled scheduler exists", settledStart >= 0 && settledEnd > settledStart)
        val settled = service.substring(settledStart, settledEnd)
        assertFalse("screen-cycle changes cannot make a scheduled VHAL check silently skip",
            settled.contains("screen_cycle_changed") || settled.contains("vehicleModeWakeRestoreGeneration"))

        val screenOffStart = service.indexOf("Intent.ACTION_SCREEN_OFF -> {")
        val screenOffEnd = service.indexOf("\n                    }", screenOffStart)
        val screenOff = if (screenOffStart >= 0 && screenOffEnd > screenOffStart) {
            service.substring(screenOffStart, screenOffEnd)
        } else {
            ""
        }
        assertTrue("screen-off still cancels short write retries",
            screenOff.contains("vehicleModeRestoreRetryGeneration.incrementAndGet()"))
        assertFalse("screen-off no longer invalidates independent settled readbacks",
            screenOff.contains("vehicleModeWakeRestoreGeneration"))
        assertTrue("USER_PRESENT cancels stale immediate retries before its later checkpoints",
            service.contains("vehicleModeRestoreRetryGeneration.incrementAndGet()\n" +
                "                            scheduleSettledVehicleModesRestore(\"user_present\")"))
    }

    @Test
    fun driveAndRecupModesAreValidatedInTheExistingExternalPreferencesBackup() {
        val prefs = source("src/main/java/com/example/voiceapp3/tools/Prefs2.kt")
        assertTrue(prefs.contains("EXTERNAL_BACKUP_PATH = \"\$EXTERNAL_BACKUP_DIRECTORY/prefs_backup.json\""))
        assertTrue(prefs.contains("\"vehicle_mode\", \"recuperation_mode\", \"lock_car_audio_path\""))
        assertTrue(prefs.contains("\"vehicle_mode\" -> value in setOf(\"eco\", \"comfort\", \"sport\")"))
        assertTrue(prefs.contains("\"recuperation_mode\" -> value in setOf(\"weak\", \"medium\", \"strong\")"))
    }
}
