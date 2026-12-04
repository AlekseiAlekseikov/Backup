package com.example.voiceapp3.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * iter67 — выбран безопасный JIT-путь: профили включаются только явной цепочкой клика,
 * автоматический раунд ждёт накопленных профилей, а `jit_pedido` снимается только после факта.
 */
class Iter67JitPolicyTest {

    private class MemoryPrefs : JitMech.Prefs {
        val values = linkedMapOf<String, Any>()
        override fun putBool(key: String, value: Boolean) = true.also { values[key] = value }
        override fun getBool(key: String): Boolean? = values[key] as? Boolean
        override fun putString(key: String, value: String) = true.also { values[key] = value }
        override fun getString(key: String): String? = values[key] as? String
        override fun remove(key: String): Boolean = (values.remove(key) != null)
        override fun contains(key: String): Boolean = values.containsKey(key)
    }

    @Test
    fun clickEnablesProfileCollectionBeforeTheExplicitZygoteRestart() {
        for ((want, expected) in listOf(true to "true", false to "false")) {
            val script = JitMech.chainScript(want)
            val jit = script.indexOf("setprop dalvik.vm.usejit $expected")
            val profiles = script.indexOf("setprop dalvik.vm.usejitprofiles $expected")
            val restart = script.indexOf("setprop ctl.restart zygote")
            assertTrue("usejit is in the chain", jit >= 0)
            assertTrue("profile saver follows usejit", profiles > jit)
            assertTrue("the framework restarts only after both properties", restart > profiles)
            assertFalse("no inert or persistent property", script.contains("persist.dalvik.vm.usejit"))
            assertFalse("no /system mutation", script.contains("prop.default") || script.contains("remount"))
            assertFalse("no manual bg-dexopt job", script.contains("bg-dexopt-job"))
        }
    }

    @Test
    fun enabledRequestNeedsAnExecutableJitMapBeforeItIsConfirmed() {
        assertFalse("missing map is not success", JitMech.verdictOk(true, true, null))
        assertFalse("non-executable map is not success", JitMech.verdictOk(true, true, false))
        assertTrue("readable executable map confirms enabled JIT", JitMech.verdictOk(true, true, true))
    }

    @Test
    fun pedidoStaysUntilDelayedFactAndMapBothConfirm() {
        val prefs = MemoryPrefs().apply { putBool(JitMech.KEY_PEDIDO, true) }
        val execMaps = "1-2 r-xp 0 0:0 1 /dev/ashmem/dalvik-jit-code-cache"
        val rwMaps = "1-2 rw-p 0 0:0 1 /dev/ashmem/dalvik-jit-code-cache"

        val noMap = JitMech.verify(prefs, object : JitMech.Shell {
            override fun exec(command: String, timeoutMs: Int) = 0 to "true"
        }, { null }, {})
        assertFalse("unknown map cannot clear the request", noMap.ok == true)
        assertFalse(noMap.pedidoRemoved)
        assertTrue(prefs.contains(JitMech.KEY_PEDIDO))

        val notExecutable = JitMech.verify(prefs, object : JitMech.Shell {
            override fun exec(command: String, timeoutMs: Int) = 0 to "true"
        }, { rwMaps }, {})
        assertFalse(notExecutable.ok == true)
        assertFalse(notExecutable.pedidoRemoved)
        assertTrue(prefs.contains(JitMech.KEY_PEDIDO))

        val confirmed = JitMech.verify(prefs, object : JitMech.Shell {
            override fun exec(command: String, timeoutMs: Int) = 0 to "true"
        }, { execMaps }, {})
        assertEquals(true, confirmed.ok)
        assertTrue(confirmed.pedidoRemoved)
        assertFalse(prefs.contains(JitMech.KEY_PEDIDO))
    }

    @Test
    fun failedOffRequestAlsoRemainsPendingUntilPropertyMatches() {
        val prefs = MemoryPrefs().apply { putBool(JitMech.KEY_PEDIDO, false) }
        val result = JitMech.verify(prefs, object : JitMech.Shell {
            override fun exec(command: String, timeoutMs: Int) = 0 to "true"
        }, { null }, {})
        assertFalse(result.ok == true)
        assertFalse(result.pedidoRemoved)
        assertTrue(prefs.contains(JitMech.KEY_PEDIDO))
    }
}
