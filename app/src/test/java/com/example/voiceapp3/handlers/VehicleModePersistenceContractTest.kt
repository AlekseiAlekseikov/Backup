package com.example.voiceapp3.handlers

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
    fun savedDriveAndRecupAreRestoredAtServiceStartAndAfterScreenWake() {
        val service = source("src/main/java/com/example/voiceapp3/VoiceAssistantService.kt")
        assertTrue(service.contains("requestVehicleModeRestore(\"service_start\")"))
        assertTrue(service.contains("requestVehicleModeRestore(\"screen_on\")"))
        assertTrue(service.contains("BgWorker.post(\"VehicleMode.restore.\$trigger\")"))

        val prefs = source("src/main/java/com/example/voiceapp3/handlers/VehicleModePreferences.kt")
        val restoreStart = prefs.indexOf("fun restoreSaved(")
        val restoreEnd = prefs.indexOf("fun retryFailed(", restoreStart)
        val restore = prefs.substring(restoreStart, restoreEnd)
        assertTrue(restore.contains("readDriveMode(context, migrateLegacy = true)"))
        assertTrue(restore.contains("readRecupMode(context, migrateLegacy = true)"))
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
