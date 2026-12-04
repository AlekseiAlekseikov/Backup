package com.example.voiceapp3.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * JIT не пишет persist-свойства и не меняет систему на старте. Единственное разрешённое
 * `dalvik.vm.usejitprofiles` — runtime-запись в цепочке явного JIT-клика (iter67); прочие
 * механизмы обучения по-прежнему не включают её сами.
 */
class JitNoPersistTest {

    private fun code(rel: String): String =
        listOf(File(rel), File("app/$rel")).first { it.isFile }.readLines()
            .filterNot {
                val t = it.trim()
                t.startsWith("*") || t.startsWith("//") || t.startsWith("/*") || t.startsWith("#")
            }.joinToString("\n")

    @Test
    fun noPersistWrites() {
        for (f in listOf("JitNetCore.kt", "JitNet.kt", "AppPerformance.kt")) {
            val c = code("src/main/java/com/example/voiceapp3/tools/$f")
            assertFalse("$f: нет записи init-ключа", c.contains("setprop \$PROP_PERSIST_USEJIT_INIT"))
            assertFalse("$f: нет записи маркера", c.contains("setprop \$PROP_PERSIST_USEJIT"))
            assertFalse("$f: нет записи profiles", c.contains("setprop \$PROP_USEJIT_PROFILES"))
            assertFalse("$f: нет литералов persist-записи",
                c.contains("setprop persist.dalvik.vm.usejit") || c.contains("setprop persist.sys.dalvik.vm.usejit"))
        }
    }

    @Test
    fun chainAllowsOnlyClickTimeRuntimeProperties() {
        val script = JitMech.chainScript(true)
        assertTrue(script.contains("setprop dalvik.vm.usejit true"))
        assertTrue(script.contains("setprop dalvik.vm.usejitprofiles true"))
        assertEquals(1, Regex("setprop dalvik\\.vm\\.usejitprofiles true").findAll(script).count())
        assertFalse("persistent JIT remains forbidden", script.contains("persist."))
        assertFalse("no /system mutation", script.contains("prop.default") || script.contains("remount"))
    }

    @Test
    fun legacyValuesAreReadOnly() {
        val ap = code("src/main/java/com/example/voiceapp3/tools/AppPerformance.kt")
        // iter65: persist-свойства JIT больше даже не читаются (референс их не знает).
        assertFalse(ap.contains("persist.dalvik.vm.usejit") || ap.contains("persist.sys.dalvik.vm.usejit"))
        assertFalse(ap.contains("JIT_BOOT_LEGACY"))
        assertFalse("нет автоочистки старых значений", ap.contains("clearLegacy") || ap.contains("remove(\"persist"))
    }
}
