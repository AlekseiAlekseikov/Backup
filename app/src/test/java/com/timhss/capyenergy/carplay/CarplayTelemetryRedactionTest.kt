package com.timhss.capyenergy.carplay

import com.example.voiceapp3.tools.LogRedact
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarplayTelemetryRedactionTest {
    @Test
    fun appLogSanitizerMasksSecretsAndNetworkIdentifiersInCarplayEvents() {
        val source = "CARPLAY_CONNECT state=connected password=superSecret " +
            "ssid=PrivateNetwork mac=12:34:56:78:9a:bc peer=192.168.1.44:8080"

        val safe = LogRedact.text(source, maxLen = 1_000)

        assertTrue(safe.contains("password=<redacted>"))
        assertTrue(safe.contains("ssid=<redacted>"))
        assertTrue(safe.contains("<mac>"))
        assertTrue(safe.contains("<ip4>"))
        assertFalse(safe.contains("superSecret"))
        assertFalse(safe.contains("PrivateNetwork"))
        assertFalse(safe.contains("12:34:56:78:9a:bc"))
        assertFalse(safe.contains("192.168.1.44"))
    }
}
