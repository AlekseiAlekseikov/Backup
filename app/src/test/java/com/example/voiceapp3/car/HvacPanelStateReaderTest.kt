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
        windshieldHeat = 108,
        glassHeatEnable = 109,
        glassHeatScene = 110,
        rearGlassHeat = 111,
        maxDefrost = 112,
    )

    private class FakeProperties : HvacPanelPropertySource {
        val ints = mutableMapOf<Pair<Int, Int>, Int>()
        val booleans = mutableMapOf<Pair<Int, Int>, Boolean>()

        override fun readInt(propertyId: Int, areaId: Int): Int? = ints[propertyId to areaId]
        override fun readBoolean(propertyId: Int, areaId: Int): Boolean? = booleans[propertyId to areaId]
    }

    private fun read(properties: FakeProperties): HvacPanelState =
        HvacPanelStateReader(properties, ids).read()

    @Test
    fun missingReadbackRemainsUnknownInsteadOfInventingOffOrDefaultDirection() {
        val state = read(FakeProperties())

        assertNull(state.airflowDirection)
        assertNull(state.recirculationOn)
        assertNull(state.windshieldHeatOn)
        assertEquals(false, state.windshieldHeatIsStale)
        assertNull(state.rearGlassHeatOn)
        assertNull(state.steeringWheelHeatLevel)
        assertEquals("нет данных", state.airflowLabel())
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
            booleans[requireNotNull(ids.windshieldHeat) to 117] = false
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
    fun conflictingWindshieldReadbackIsUnknownAndVendorRecirculationCanSupplyMissingAospValue() {
        val props = FakeProperties().apply {
            booleans[requireNotNull(ids.windshieldHeat) to 117] = false
            ints[ids.glassHeatEnable to 0] = 1
            ints[ids.glassHeatScene to 0] = 1
            booleans[ids.vendorRecirculation to 0] = true
        }

        val state = read(props)

        assertNull(state.windshieldHeatOn)
        assertTrue(state.recirculationOn == true)
    }

    @Test
    fun unverifiedSapoCommandAliasCannotOverrideOrClearConfirmedHeadUnitReadback() {
        val commandAlias = Ex2Vehicle.WINDSHIELD_HEAT to Ex2Vehicle.HVAC_AREA
        val props = FakeProperties().apply {
            // A value from this SET-only alias is not accepted as a UI fact.
            booleans[commandAlias] = false
        }
        val reader = HvacPanelStateReader(props, HvacPanelPropertyIds.forEx2())

        assertNull(reader.read().windshieldHeatOn)
        props.ints[Ex2Vehicle.GLASS_HEAT_ENABLE to 0] = 1
        props.ints[Ex2Vehicle.GLASS_HEAT_SCENE to 0] = 1
        val on = reader.read()
        assertEquals(true, on.windshieldHeatOn)
        assertEquals(false, on.windshieldHeatIsStale)

        props.booleans[commandAlias] = true
        assertEquals(true, reader.read().windshieldHeatOn)
        props.ints.remove(Ex2Vehicle.GLASS_HEAT_ENABLE to 0)
        props.ints.remove(Ex2Vehicle.GLASS_HEAT_SCENE to 0)
        props.booleans[commandAlias] = false
        val unavailable = reader.read()
        assertEquals(true, unavailable.windshieldHeatOn)
        assertTrue(unavailable.windshieldHeatIsStale)

        props.ints[Ex2Vehicle.GLASS_HEAT_ENABLE to 0] = 0
        props.ints[Ex2Vehicle.GLASS_HEAT_SCENE to 0] = 4
        val off = reader.read()
        assertEquals(false, off.windshieldHeatOn)
        assertEquals(false, off.windshieldHeatIsStale)
    }

    @Test
    fun conflictingHeadUnitReadbacksRetainOnlyTheLastConfirmedFactAsStale() {
        val props = FakeProperties().apply {
            ints[Ex2Vehicle.GLASS_HEAT_ENABLE to 0] = 1
            ints[Ex2Vehicle.GLASS_HEAT_SCENE to 0] = 1
        }
        val reader = HvacPanelStateReader(props, HvacPanelPropertyIds.forEx2())

        assertEquals(true, reader.read().windshieldHeatOn)
        props.ints[Ex2Vehicle.GLASS_HEAT_SCENE to 0] = 4
        val conflict = reader.read()

        assertEquals(true, conflict.windshieldHeatOn)
        assertTrue(conflict.windshieldHeatIsStale)
    }

    @Test
    fun conflictingHeadUnitFlagsRemainUnknownWhenEx2CommandAliasIsExcluded() {
        val props = FakeProperties().apply {
            ints[Ex2Vehicle.GLASS_HEAT_ENABLE to 0] = 1
            ints[Ex2Vehicle.GLASS_HEAT_SCENE to 0] = 4
        }

        val state = HvacPanelStateReader(props, HvacPanelPropertyIds.forEx2()).read()

        assertNull(state.windshieldHeatOn)
    }

    @Test
    fun ex2DoesNotConfigureTheUnlistedSapoCommandAliasForReadback() {
        assertNull(HvacPanelPropertyIds.forEx2().windshieldHeat)
    }

    @Test
    fun knownHeadUnitGlassStatusFillsAnUnavailableWindshieldAlias() {
        val props = FakeProperties().apply {
            ints[ids.glassHeatEnable to 0] = 1
            ints[ids.glassHeatScene to 0] = 1
        }

        assertEquals(true, read(props).windshieldHeatOn)
    }

    @Test
    fun inconsistentGlobalGlassFlagsDoNotOverrideAValidSpecificReadback() {
        val props = FakeProperties().apply {
            booleans[requireNotNull(ids.windshieldHeat) to 117] = false
            ints[ids.glassHeatEnable to 0] = 1
            ints[ids.glassHeatScene to 0] = 4
        }

        assertEquals(false, read(props).windshieldHeatOn)
    }
}
