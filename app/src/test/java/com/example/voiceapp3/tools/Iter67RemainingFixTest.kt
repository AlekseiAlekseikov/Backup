package com.example.voiceapp3.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Regression checks for the remaining v67 acceptance items. */
class Iter67RemainingFixTest {
    private fun source(path: String): String {
        val file = listOf(File(path), File("app/$path")).firstOrNull { it.isFile }
            ?: error("Source not found: $path (cwd=${File(".").absolutePath})")
        return file.readText()
    }

    private fun methodBody(source: String, start: String, end: String): String {
        val from = source.indexOf(start)
        assertTrue("missing method marker: $start", from >= 0)
        val to = source.indexOf(end, from + start.length)
        assertTrue("missing end marker: $end", to > from)
        return source.substring(from, to)
    }

    @Test
    fun releaseVersionIs73() {
        val gradle = source("app/build.gradle.kts")
        assertTrue(gradle.contains("versionCode = 73"))
        assertTrue(gradle.contains("versionName = \"1.0.73\""))
    }

    @Test
    fun statusPageContainsOnlyTogglesAndHelp() {
        val panel = source("app/src/main/java/com/example/voiceapp3/ui/ToolsPanel.kt")
        val status = methodBody(panel, "private fun pageStatus() {", "private fun pageWindows()")
        assertFalse("one-shot actions do not belong on the status page", status.contains("addOneShot("))
        assertFalse("execute controls do not belong on the status page", status.contains("ВЫПОЛНИТЬ"))
        assertFalse("plugin mounting does not belong on the status page", status.contains("Монтировать плагин"))
        listOf("tempProbe_btn", "hvac_mount_btn", "hvac_ext_probe_btn", "hvac_restore_btn")
            .forEach { assertFalse("$it must be outside pageStatus", status.contains(it)) }
    }

    @Test
    fun hvacActionsAreUnderDeveloperDebugAndToggleAppliesDirectly() {
        val panel = source("app/src/main/java/com/example/voiceapp3/ui/ToolsPanel.kt")
        val dev = methodBody(panel, "private fun pageDevDiagnostics() {", "private fun addRootBanner()")
        listOf("tempProbe_btn", "hvac_mount_btn", "hvac_ext_probe_btn", "hvac_restore_btn")
            .forEach { assertTrue("$it moved to developer menu", dev.contains(it)) }
        assertTrue(dev.contains("addSect(\"page.devDebug\")"))
        assertFalse("unhandled gong button removed", panel.contains("dev.playAllCarnos"))
        assertFalse("door-event injection buttons removed", panel.contains("dev.simulateDoorOpen"))
        assertFalse("door-event injection buttons removed", panel.contains("dev.simulateDoorClose"))

        val backend = source("app/src/main/java/com/example/voiceapp3/tools/ToolsBackend.kt")
        assertTrue(backend.contains("return StatusIcons.setHvacDigital(appContext, toggle.pref, value)"))
        listOf("tempProbe_btn", "hvac_ext_probe_btn", "hvac_restore_btn", "hvac_mount_btn")
            .forEach { key -> assertTrue("ToolsBackend must handle settings action $key", backend.contains("\"$key\" ->")) }
        assertTrue(backend.contains("AppLog.logAction(appContext, \"status.tempProbe\", res)"))
        assertTrue(backend.contains("AppLog.logAction(appContext, \"hvacdigital.extProbeV2\", res)"))
        assertTrue(backend.contains("AppLog.logAction(appContext, \"hvacdigital.plugin.enable\", res)"))
        assertTrue(backend.contains("AppLog.logAction(appContext, \"hvacdigital.restore\", res)"))
        val icons = source("app/src/main/java/com/example/voiceapp3/tools/StatusIcons.kt")
        assertFalse("StatusIcons must not own a standalone mount action", icons.contains("hvac_mount_btn"))
        assertFalse("toggle path must not install or mount the plugin", icons.contains("HvacDigitalPlugin.enable"))
        assertTrue(icons.contains("HvacFlagsApply.toggleOutcome(ctx, pref, value)"))
    }

    @Test
    fun hiddenSoundNamesAreExcludedFromCopyAndPicker() {
        val lockSound = source("app/src/main/java/com/example/voiceapp3/tools/LockSound.kt")
        assertTrue(lockSound.contains("name.isNotEmpty() && !name.startsWith(\".\")"))
        val scanner = methodBody(lockSound, "private fun scanAndCopy(", "fun getAvailableSoundList(")
        assertTrue(scanner.contains("if (!isVisibleSoundFileName(f.name)) continue"))
        val list = methodBody(lockSound, "fun getAvailableSoundList(", "fun selectFileByName(")
        assertTrue(list.contains("isVisibleSoundFileName(f.name)"))
    }

    @Test
    fun prefsBackupHasFixedPathAllowlistAndStrictEmptyStoreGate() {
        assertEquals("/sdcard/voiceapp3/prefs_backup.json", Prefs2.EXTERNAL_BACKUP_PATH)
        assertTrue(Prefs2.isCriticalBackupKey("lock_car_audio_enable"))
        assertTrue(Prefs2.isCriticalBackupKey("ttl_65_ativo"))
        assertTrue(Prefs2.isCriticalBackupKey("wake_word_enabled"))
        assertTrue(Prefs2.isCriticalBackupKey("theme_mode"))
        assertTrue(Prefs2.isCriticalBackupKey("nav_style_mode"))
        assertTrue("the selected driving mode is a backed-up user preference",
            Prefs2.isCriticalBackupKey("vehicle_mode"))
        assertEquals("sport", Prefs2.decodeExternalBackupValue("vehicle_mode", "string", "sport"))
        listOf("eco", "comfort", "sport").forEach { mode ->
            assertEquals(mode, Prefs2.decodeExternalBackupValue("vehicle_mode", "string", mode))
        }
        assertNull(Prefs2.decodeExternalBackupValue("vehicle_mode", "string", "drift"))
        assertFalse("an app intent is not a backed-up confirmed mode", Prefs2.isCriticalBackupKey("vehicle_mode_app_intent"))
        assertTrue("the selected recuperation level is a backed-up user preference",
            Prefs2.isCriticalBackupKey("recuperation_mode"))
        assertEquals("medium", Prefs2.decodeExternalBackupValue("recuperation_mode", "string", "medium"))
        listOf("weak", "medium", "strong").forEach { mode ->
            assertEquals(mode, Prefs2.decodeExternalBackupValue("recuperation_mode", "string", mode))
        }
        assertNull(Prefs2.decodeExternalBackupValue("recuperation_mode", "string", "max"))
        assertFalse("arbitrary or secret-like keys are not backed up", Prefs2.isCriticalBackupKey("access_token"))
        assertFalse("JIT diagnostic state is not backed up", Prefs2.isCriticalBackupKey("jit_learning_next_round"))
        assertFalse("window ownership is vehicle runtime state", Prefs2.isCriticalBackupKey("vent_owners"))
        assertFalse("legacy window ownership is not a user preference", Prefs2.isCriticalBackupKey("vent_windows"))
        assertFalse("effective theme is derived from the chosen theme", Prefs2.isCriticalBackupKey("ui_theme_effective_id"))
        assertFalse("telemetry theme mirror is synchronization state", Prefs2.isCriticalBackupKey("telemetry_mirrored_theme_mode"))
        val emptyPrefs = emptyMap<String, Any>()
        assertTrue(Prefs2.shouldRestoreBackup(emptyPrefs, emptyPrefs))
        assertFalse(Prefs2.shouldRestoreBackup(mapOf("other" to true), emptyPrefs))
        assertFalse(Prefs2.shouldRestoreBackup(emptyPrefs, mapOf("other" to true)))
    }

    @Test
    fun legacyBackupSnapshotRejectsMissingOrDivergentStoreCopies() {
        val absent = Prefs2.resolveLegacyExternalBackupValue(
            cpsHas = false, cpsValue = null, dpsHas = false, dpsValue = null, type = "boolean"
        )
        assertTrue(absent.consistent)
        assertNull(absent.value)

        val onlyCps = Prefs2.resolveLegacyExternalBackupValue(
            cpsHas = true, cpsValue = true, dpsHas = false, dpsValue = null, type = "boolean"
        )
        assertFalse(onlyCps.consistent)

        val splitBoolean = Prefs2.resolveLegacyExternalBackupValue(
            cpsHas = true, cpsValue = true, dpsHas = true, dpsValue = false, type = "boolean"
        )
        assertFalse(splitBoolean.consistent)

        val matching = Prefs2.resolveLegacyExternalBackupValue(
            cpsHas = true, cpsValue = "dark", dpsHas = true, dpsValue = "dark", type = "string"
        )
        assertTrue(matching.consistent)
        assertEquals("dark", matching.value)
    }

    @Test
    fun versionedBackupSnapshotUsesWinningRevisionAndRejectsMissingValues() {
        val latestCps = Prefs2.resolveVersionedExternalBackupValue(
            cpsHas = true, cpsValue = false, cpsRev = 8L, cpsDeleted = false,
            dpsHas = true, dpsValue = true, dpsRev = 7L, dpsDeleted = false,
            type = "boolean"
        )
        assertTrue(latestCps.consistent)
        assertEquals(false, latestCps.value)

        val tombstone = Prefs2.resolveVersionedExternalBackupValue(
            cpsHas = false, cpsValue = null, cpsRev = 9L, cpsDeleted = true,
            dpsHas = true, dpsValue = true, dpsRev = 8L, dpsDeleted = false,
            type = "boolean"
        )
        assertTrue(tombstone.consistent)
        assertNull(tombstone.value)

        val tombstoneWithStaleValue = Prefs2.resolveVersionedExternalBackupValue(
            cpsHas = true, cpsValue = false, cpsRev = 9L, cpsDeleted = true,
            dpsHas = true, dpsValue = true, dpsRev = 8L, dpsDeleted = false,
            type = "boolean"
        )
        assertFalse(tombstoneWithStaleValue.consistent)

        val missingBothWithoutTombstone = Prefs2.resolveVersionedExternalBackupValue(
            cpsHas = false, cpsValue = null, cpsRev = 9L, cpsDeleted = false,
            dpsHas = false, dpsValue = null, dpsRev = 9L, dpsDeleted = false,
            type = "boolean"
        )
        assertFalse(missingBothWithoutTombstone.consistent)
    }

    @Test
    fun backupDecoderRejectsWrongTypesAndOutOfRangeValues() {
        assertEquals(75, Prefs2.decodeExternalBackupValue("lock_car_audio_volume", "int", 75))
        assertNull(Prefs2.decodeExternalBackupValue("lock_car_audio_volume", "int", 101))
        assertEquals("dark", Prefs2.decodeExternalBackupValue("theme_mode", "string", "dark"))
        assertNull(Prefs2.decodeExternalBackupValue("theme_mode", "string", "root"))
        assertNull(Prefs2.decodeExternalBackupValue("lock_car_audio_enable", "boolean", "true"))
    }

    @Test
    fun backupStartupAndPermissionRetryAreWired() {
        val app = source("app/src/main/java/com/example/voiceapp3/App.kt")
        val activity = source("app/src/main/java/com/example/voiceapp3/MainActivity.kt")
        val manifest = source("app/src/main/AndroidManifest.xml")
        assertTrue(app.contains("Prefs2.initializeExternalBackup(this)"))
        assertTrue(activity.contains("Prefs2.retryExternalBackupAfterPermission(this)"))
        assertTrue(manifest.contains("android.permission.READ_EXTERNAL_STORAGE"))
        assertTrue(manifest.contains("android.permission.WRITE_EXTERNAL_STORAGE"))
    }

    @Test
    fun developerButtonsHaveConcreteBridgeRoutesAndVisibleFeedback() {
        val panel = source("app/src/main/java/com/example/voiceapp3/ui/ToolsPanel.kt")
        val bridge = source("app/src/main/java/com/example/voiceapp3/ui/UiBridge.kt")
        listOf(
            "dev.checkRoot", "perf.recoverAdbd", "perf.jitRound", "perf.optimizeAll",
            "dev.testAvasSound", "dev.testNotificationIcons", "dev.dumpVhal",
            "perf.restartCarplay", "dev.getLogcat", "dev.showAppLog", "dev.runCommand"
        ).forEach { route ->
            assertTrue("panel should invoke $route", panel.contains("\"$route\""))
            assertTrue("bridge should handle $route", bridge.contains("\"$route\" ->"))
        }
        assertTrue(panel.contains("exitCode="))
        assertTrue(panel.contains("grep -E 'dalvik.vm.usejit|ro.product.model'"))
        assertTrue(bridge.contains("AVAS_TEST ok="))
    }
}
