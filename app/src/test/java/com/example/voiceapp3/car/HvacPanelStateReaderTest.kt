package com.example.voiceapp3.car

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HvacPanelStateReaderTest {
    private val ids = HvacPanelPropertyIds(
        fanDirection = 101,
        vendorFanDirection = 102,
        recirculation = 103,
        vendorRecirculation = 104,
        seatTemperature = 105,
        vendorSeatHeat = 106,
        steeringWheelHeat = 107,
        glassHeatEnable = 109,
        glassHeatScene = 110,
        rearGlassHeat = 111,
        maxDefrost = 112,
    )

    private class FakeProperties : HvacPanelPropertySource {
        val ints = mutableMapOf<Pair<Int, Int>, Int>()
        val intReadbacks = mutableMapOf<Pair<Int, Int>, HvacIntReadback>()
        val booleans = mutableMapOf<Pair<Int, Int>, Boolean>()

        override fun readInt(propertyId: Int, areaId: Int): Int? = ints[propertyId to areaId]
        override fun readBoolean(propertyId: Int, areaId: Int): Boolean? = booleans[propertyId to areaId]
        override fun readIntReadback(propertyId: Int, areaId: Int): HvacIntReadback =
            intReadbacks[propertyId to areaId] ?: HvacIntReadback(ints[propertyId to areaId])
    }

    private fun read(properties: FakeProperties): HvacPanelState =
        HvacPanelStateReader(properties, ids).read()

    @Test
    fun missingReadbackRemainsUnknownInsteadOfInventingOffOrDefaultDirection() {
        val state = read(FakeProperties())

        assertNull(state.airflowDirection)
        assertNull(state.recirculationOn)
        assertNull(state.windshieldHeatOn)
        assertNull(state.rearGlassHeatOn)
        assertNull(state.steeringWheelHeatLevel)
        assertEquals("нет данных", state.airflowLabel())
        assertEquals("нет данных", HvacPanelState.onOffLabel(state.windshieldHeatOn))
        assertEquals("нет данных", HvacPanelState.onOffLabel(state.recirculationOn))
        assertEquals("нет данных", HvacPanelState.levelLabel(state.driverSeatHeatLevel))
    }

    @Test
    fun aospDirectionReadbackWinsAndCompositeWindshieldModeIsDecoded() {
        val props = FakeProperties().apply {
            ints[ids.fanDirection to 117] = 6
            ints[ids.vendorFanDirection to 0] = 1
        }

        val state = read(props)

        assertEquals(6, state.airflowDirection)
        assertEquals("ноги + стекло", state.airflowLabel())
    }

    @Test
    fun knownZeroIsNotReplacedByVendorDirectionAndInvalidValuesFallBack() {
        val zeroProps = FakeProperties().apply {
            ints[ids.fanDirection to 117] = 0
            ints[ids.vendorFanDirection to 0] = 2
        }
        assertEquals(0, read(zeroProps).airflowDirection)
        assertEquals("не задано", read(zeroProps).airflowLabel())

        val fallbackProps = FakeProperties().apply {
            ints[ids.fanDirection to 117] = 99
            ints[ids.vendorFanDirection to 0] = 4
        }
        assertEquals(4, read(fallbackProps).airflowDirection)
    }

    @Test
    fun explicitOffAndSeatLevelsAreReadAsFacts() {
        val props = FakeProperties().apply {
            booleans[ids.recirculation to 117] = false
            booleans[ids.rearGlassHeat to 2] = false
            booleans[ids.maxDefrost to 117] = false
            ints[ids.glassHeatEnable to 0] = 0
            ints[ids.glassHeatScene to 0] = 4
            ints[ids.steeringWheelHeat to 0] = 3
            ints[ids.seatTemperature to 1] = 0
            ints[ids.vendorSeatHeat to 1] = 3
            ints[ids.seatTemperature to 4] = 9
            ints[ids.vendorSeatHeat to 4] = 2
        }

        val state = read(props)

        assertEquals(false, state.recirculationOn)
        assertEquals(false, state.windshieldHeatOn)
        assertEquals(false, state.rearGlassHeatOn)
        assertEquals(false, state.maxDefrostOn)
        assertEquals(3, state.steeringWheelHeatLevel)
        assertEquals(0, state.driverSeatHeatLevel)
        assertEquals(2, state.passengerSeatHeatLevel)
        assertEquals("выкл.", HvacPanelState.onOffLabel(state.windshieldHeatOn))
        assertEquals("уровень 3", HvacPanelState.levelLabel(state.steeringWheelHeatLevel))
    }

    @Test
    fun enableOneAndSceneOneConfirmOnWhileEnableZeroAndSceneFourConfirmOff() {
        val props = FakeProperties().apply {
            ints[ids.glassHeatEnable to 0] = 1
            ints[ids.glassHeatScene to 0] = 1
        }
        val reader = HvacPanelStateReader(props, ids)

        assertEquals(true, reader.read().windshieldHeatOn)
        props.ints[ids.glassHeatEnable to 0] = 0
        props.ints[ids.glassHeatScene to 0] = 4
        assertEquals(false, reader.read().windshieldHeatOn)
    }

    @Test
    fun eitherSingleValidGlobalSourceCanResolveTheStatus() {
        val props = FakeProperties()
        val reader = HvacPanelStateReader(props, ids)

        props.ints[ids.glassHeatEnable to 0] = 1
        assertEquals(true, reader.read().windshieldHeatOn)
        props.ints.remove(ids.glassHeatEnable to 0)
        props.ints[ids.glassHeatScene to 0] = 4
        assertEquals(false, reader.read().windshieldHeatOn)

        props.ints.remove(ids.glassHeatScene to 0)
        props.ints[ids.glassHeatEnable to 0] = 0
        assertEquals(false, reader.read().windshieldHeatOn)
        props.ints.remove(ids.glassHeatEnable to 0)
        props.ints[ids.glassHeatScene to 0] = 1
        assertEquals(true, reader.read().windshieldHeatOn)
    }

    @Test
    fun conflictingValidGlobalSourcesAreUnknown() {
        val props = FakeProperties().apply {
            ints[ids.glassHeatEnable to 0] = 1
            ints[ids.glassHeatScene to 0] = 4
        }

        val state = read(props)

        assertNull(state.windshieldHeatOn)
        assertEquals("нет данных", HvacPanelState.onOffLabel(state.windshieldHeatOn))
    }

    @Test
    fun invalidMissingAndUnreadableSourcesAreNotTreatedAsOff() {
        val props = FakeProperties().apply {
            ints[ids.glassHeatEnable to 0] = 2 // Not one of the confirmed values 1/0.
            ints[ids.glassHeatScene to 0] = 7 // Not one of the confirmed values 1/4.
        }
        val reader = HvacPanelStateReader(props, ids)

        assertNull(reader.read().windshieldHeatOn)
        assertNull(read(FakeProperties()).windshieldHeatOn)

        props.intReadbacks[ids.glassHeatEnable to 0] = HvacIntReadback(
            rawValue = 1,
            sampleTimestampNanos = 1_000_000_000L,
            readTimestampNanos = 1_010_000_000L,
            errorCode = "vhal_status_2",
        )
        props.intReadbacks[ids.glassHeatScene to 0] = HvacIntReadback(rawValue = 4)
        assertEquals(false, reader.read().windshieldHeatOn)

        props.intReadbacks[ids.glassHeatScene to 0] = HvacIntReadback(
            rawValue = 4,
            sampleTimestampNanos = 1_001_000_000L,
            readTimestampNanos = 1_011_000_000L,
            errorCode = "get_failed_IllegalStateException",
        )
        assertNull(reader.read().windshieldHeatOn)
    }

    @Test
    fun carDrivenOnToOffChangeUpdatesImmediatelyAndUnknownNeverRetainsTheLastValue() {
        val props = FakeProperties().apply {
            ints[ids.glassHeatEnable to 0] = 1
            ints[ids.glassHeatScene to 0] = 1
        }
        val reader = HvacPanelStateReader(props, ids)

        assertEquals(true, reader.read().windshieldHeatOn)

        // Models the observed park-to-motion values; the unit test validates decoding,
        // not that this transition has been independently captured on the head unit.
        props.ints[ids.glassHeatEnable to 0] = 0
        props.ints[ids.glassHeatScene to 0] = 4
        assertEquals(false, reader.read().windshieldHeatOn)

        props.ints[ids.glassHeatScene to 0] = 1 // conflicting on/off sources
        assertNull(reader.read().windshieldHeatOn)
        props.ints.remove(ids.glassHeatEnable to 0)
        props.ints.remove(ids.glassHeatScene to 0)
        assertNull(reader.read().windshieldHeatOn)
    }

    @Test
    fun ex2UsesTheConfirmedGlassHeatReadbackIds() {
        val ex2Ids = HvacPanelPropertyIds.forEx2()

        assertEquals(0x2140A606, ex2Ids.glassHeatEnable)
        assertEquals(0x2140A605, ex2Ids.glassHeatScene)
    }

    @Test
    fun unverifiedSapoCommandAliasCannotSupplyStatus() {
        val commandAlias = Ex2Vehicle.WINDSHIELD_HEAT to Ex2Vehicle.HVAC_AREA
        val props = FakeProperties().apply {
            booleans[commandAlias] = true
        }
        val reader = HvacPanelStateReader(props, HvacPanelPropertyIds.forEx2())

        assertNull(reader.read().windshieldHeatOn)
        props.ints[Ex2Vehicle.GLASS_HEAT_ENABLE to 0] = 1
        props.ints[Ex2Vehicle.GLASS_HEAT_SCENE to 0] = 1
        assertEquals(true, reader.read().windshieldHeatOn)

        props.booleans[commandAlias] = false
        assertEquals(true, reader.read().windshieldHeatOn)
    }

    @Test
    fun diagnosticsContainRawDecodedTimestampAgeReasonAndEmitOnlyOnEvidenceChanges() {
        val props = FakeProperties().apply {
            intReadbacks[ids.glassHeatEnable to 0] = HvacIntReadback(
                rawValue = 1,
                sampleTimestampNanos = 1_000_000_000L,
                readTimestampNanos = 1_025_000_000L,
            )
            intReadbacks[ids.glassHeatScene to 0] = HvacIntReadback(
                rawValue = 1,
                sampleTimestampNanos = 1_005_000_000L,
                readTimestampNanos = 1_030_000_000L,
            )
        }
        val diagnostics = mutableListOf<HvacGlassHeatDiagnostic>()
        val reader = HvacPanelStateReader(props, ids, diagnostics::add)

        assertEquals(true, reader.read().windshieldHeatOn)
        assertEquals(1, diagnostics.size)
        val first = diagnostics.single()
        assertEquals("vhal_readback", first.source)
        assertEquals("sources_agree", first.reason)
        assertEquals(1, first.enable.rawValue)
        assertEquals(true, first.enable.decodedOn)
        assertEquals(1_000_000_000L, first.enable.sampleTimestampNanos)
        assertEquals(1_025_000_000L, first.enable.readTimestampNanos)
        assertEquals(25L, first.enable.ageMillis)
        val line = first.toLogLine()
        assertTrue(line.contains("enable_id=0x0000006D"))
        assertTrue(line.contains("enable_raw=1"))
        assertTrue(line.contains("enable_decoded=on"))
        assertTrue(line.contains("enable_timestamp_ns=1000000000"))
        assertTrue(line.contains("enable_age_ms=25"))
        assertTrue(line.contains("scene_id=0x0000006E"))
        assertTrue(line.contains("scene_raw=1"))
        assertTrue(line.contains("scene_decoded=on"))
        assertTrue(line.contains("scene_timestamp_ns=1005000000"))
        assertTrue(line.contains("scene_age_ms=25"))
        assertTrue(line.contains("decoded=on reason=sources_agree"))

        // Repeated polling with the same raw status does not emit timestamp-only log noise.
        props.intReadbacks[ids.glassHeatEnable to 0] = HvacIntReadback(
            rawValue = 1,
            sampleTimestampNanos = 1_010_000_000L,
            readTimestampNanos = 1_035_000_000L,
        )
        props.intReadbacks[ids.glassHeatScene to 0] = HvacIntReadback(
            rawValue = 1,
            sampleTimestampNanos = 1_015_000_000L,
            readTimestampNanos = 1_040_000_000L,
        )
        assertEquals(true, reader.read().windshieldHeatOn)
        assertEquals(1, diagnostics.size)

        props.intReadbacks[ids.glassHeatEnable to 0] = HvacIntReadback(rawValue = 0)
        props.intReadbacks[ids.glassHeatScene to 0] = HvacIntReadback(rawValue = 4)
        assertEquals(false, reader.read().windshieldHeatOn)
        assertEquals(2, diagnostics.size)
        assertEquals("off", diagnostics.last().toLogLine().let {
            Regex("decoded=(on|off|unknown)").find(it)?.groupValues?.get(1)
        })

        props.intReadbacks[ids.glassHeatScene to 0] = HvacIntReadback(rawValue = 1)
        assertNull(reader.read().windshieldHeatOn)
        assertEquals("conflicting_readbacks", diagnostics.last().reason)
        assertTrue(diagnostics.last().toLogLine().contains("decoded=unknown reason=conflicting_readbacks"))

        props.intReadbacks[ids.glassHeatEnable to 0] = HvacIntReadback(
            rawValue = 1,
            sampleTimestampNanos = 1_020_000_000L,
            readTimestampNanos = 1_030_000_000L,
            errorCode = "vhal_status_2",
        )
        props.intReadbacks[ids.glassHeatScene to 0] = HvacIntReadback(
            rawValue = 4,
            sampleTimestampNanos = 1_021_000_000L,
            readTimestampNanos = 1_031_000_000L,
            errorCode = "get_failed_IllegalStateException",
        )
        assertNull(reader.read().windshieldHeatOn)
        assertEquals("enable_vhal_status_2+scene_get_failed_IllegalStateException", diagnostics.last().reason)
        assertTrue(diagnostics.last().toLogLine().contains("enable_error=vhal_status_2"))
        assertTrue(diagnostics.last().toLogLine().contains("scene_error=get_failed_IllegalStateException"))
    }
}
