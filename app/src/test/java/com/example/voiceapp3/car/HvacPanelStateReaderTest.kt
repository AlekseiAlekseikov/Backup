package com.example.voiceapp3.car

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        val booleanReadbacks = mutableMapOf<Pair<Int, Int>, HvacBooleanReadback>()
        val booleans = mutableMapOf<Pair<Int, Int>, Boolean>()

        override fun readInt(propertyId: Int, areaId: Int): Int? = ints[propertyId to areaId]
        override fun readBoolean(propertyId: Int, areaId: Int): Boolean? = booleans[propertyId to areaId]
        override fun readIntReadback(propertyId: Int, areaId: Int): HvacIntReadback =
            intReadbacks[propertyId to areaId] ?: ints[propertyId to areaId].let { raw ->
                HvacIntReadback(
                    rawValue = raw,
                    sampleTimestampNanos = if (raw != null) 1_000_000_000L else null,
                    readTimestampNanos = if (raw != null) 1_010_000_000L else null,
                    status = if (raw != null) 0 else null,
                    areaId = if (raw != null) areaId else null,
                    valueType = if (raw != null) "Integer" else null,
                )
            }
        override fun readBooleanReadback(propertyId: Int, areaId: Int): HvacBooleanReadback =
            booleanReadbacks[propertyId to areaId] ?: booleans[propertyId to areaId].let { raw ->
                HvacBooleanReadback(
                    rawValue = raw,
                    status = if (raw != null) 0 else null,
                    areaId = if (raw != null) areaId else null,
                    valueType = if (raw != null) "Boolean" else null,
                )
            }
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
    fun pendingIntentLabelStaysSeparateFromConfirmedOrUnknownReadback() {
        val confirmedOff = HvacPanelState(windshieldHeatOn = false)
        val pendingOn = confirmedOff.windshieldHeatDisplayLabel(pendingRequestedOn = true)

        assertTrue(pendingOn.contains("ожидает подтверждения"))
        assertTrue(pendingOn.contains("запрос: вкл."))
        assertTrue(pendingOn.contains("readback: выкл."))
        assertFalse(pendingOn.contains("readback: вкл."))
        assertEquals(false, confirmedOff.windshieldHeatOn)

        val unavailable = HvacPanelState(
            windshieldHeatReadbackReason = "enable_get_failed_IllegalStateException",
        ).windshieldHeatDisplayLabel(pendingRequestedOn = true)
        assertTrue(unavailable.contains("ожидает подтверждения"))
        assertTrue(unavailable.contains("readback: нет данных (VHAL недоступен)"))
        assertEquals("вкл.", HvacPanelState(windshieldHeatOn = true).windshieldHeatDisplayLabel(null))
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
            status = 2,
            areaId = 0,
            valueType = "Integer",
            errorCode = "vhal_status_2",
        )
        props.intReadbacks[ids.glassHeatScene to 0] = HvacIntReadback(
            rawValue = 4,
            sampleTimestampNanos = 1_000_000_000L,
            readTimestampNanos = 1_010_000_000L,
            status = 0,
            areaId = 0,
            valueType = "Integer",
        )
        assertEquals(false, reader.read().windshieldHeatOn)

        props.intReadbacks[ids.glassHeatScene to 0] = HvacIntReadback(
            rawValue = 4,
            sampleTimestampNanos = 1_001_000_000L,
            readTimestampNanos = 1_011_000_000L,
            status = 0,
            areaId = 0,
            valueType = "Integer",
            errorCode = "get_failed_IllegalStateException",
        )
        assertNull(reader.read().windshieldHeatOn)
    }

    @Test
    fun missingOrMalformedTimestampsCannotConfirmOn() {
        val props = FakeProperties()
        val diagnostics = mutableListOf<HvacGlassHeatDiagnostic>()
        val reader = HvacPanelStateReader(props, ids, diagnostics::add)

        props.intReadbacks[ids.glassHeatEnable to 0] = HvacIntReadback(
            rawValue = 1,
            status = 0,
            areaId = 0,
            valueType = "Integer",
        )
        assertNull(reader.read().windshieldHeatOn)
        assertEquals("missing_sample_timestamp", diagnostics.last().enable.readbackReason)

        props.intReadbacks[ids.glassHeatEnable to 0] = HvacIntReadback(
            rawValue = 1,
            sampleTimestampNanos = 2_000_000_000L,
            readTimestampNanos = 1_000_000_000L,
            status = 0,
            areaId = 0,
            valueType = "Integer",
        )
        assertNull(reader.read().windshieldHeatOn)
        assertEquals("sample_after_read", diagnostics.last().enable.readbackReason)
    }

    @Test
    fun monotonicReadbackTimestampAgeHasNoGenericExpiryThreshold() {
        fun readback(ageMillis: Long) = HvacIntReadback(
            rawValue = 1,
            sampleTimestampNanos = 1_000_000_000L,
            readTimestampNanos = 1_000_000_000L + ageMillis * 1_000_000L,
            status = 0,
            areaId = 0,
            valueType = "Integer",
        )

        assertTrue(readback(30_000L).isUsableForArea(0))
        assertTrue(readback(30_001L).isUsableForArea(0))
        // Supplied device capture included otherwise-valid samples older than 20 million ms.
        assertTrue(readback(20_700_000L).isUsableForArea(0))
        assertFalse(readback(20_700_000L).copy(readTimestampNanos = 999_999_999L).isUsableForArea(0))
    }

    @Test
    fun oldOnSamplesRemainUsableAndConflictingValuesStayUnknown() {
        val props = FakeProperties()
        val sampleNanos = 10_000_000_000L
        fun intReadback(raw: Int, ageMillis: Long) = HvacIntReadback(
            rawValue = raw,
            sampleTimestampNanos = sampleNanos,
            readTimestampNanos = sampleNanos + ageMillis * 1_000_000L,
            status = 0,
            areaId = 0,
            valueType = "Integer",
        )
        props.intReadbacks[ids.glassHeatEnable to 0] = intReadback(1, 20_364_590L)
        props.intReadbacks[ids.glassHeatScene to 0] = intReadback(1, 1_750_201L)
        props.booleanReadbacks[Ex2Vehicle.WINDSHIELD_HEAT to Ex2Vehicle.HVAC_AREA] =
            HvacBooleanReadback(
                rawValue = true,
                sampleTimestampNanos = sampleNanos,
                readTimestampNanos = sampleNanos + 20_364_591L * 1_000_000L,
                status = 0,
                areaId = Ex2Vehicle.HVAC_AREA,
                valueType = "Boolean",
            )

        val diagnostics = mutableListOf<HvacGlassHeatDiagnostic>()
        val reader = HvacPanelStateReader(props, ids, diagnostics::add)
        val context = HvacReadContext(
            trigger = "panel_open",
            panelSessionId = 1,
            pollSequence = 1,
            elapsedRealtimeMillis = 1_000L,
        )

        val oldOn = reader.read(context)
        assertEquals(true, oldOn.windshieldHeatOn)
        assertEquals("вкл.", oldOn.windshieldHeatLabel())
        assertEquals(1, diagnostics.size)
        assertEquals("valid", diagnostics.last().enable.readbackReason)
        assertEquals("valid", diagnostics.last().scene.readbackReason)
        assertEquals("observed_probe_only", diagnostics.last().aliasCandidate.readbackReason)
        assertTrue(diagnostics.last().toLogLine().contains("sample_age_policy=diagnostic_only"))
        assertTrue(diagnostics.last().toLogLine().contains("enable_age_ms=20364590"))

        // Age-only drift does not invent an expiry transition or produce poll noise.
        props.intReadbacks[ids.glassHeatEnable to 0] = intReadback(1, 20_395_231L)
        props.intReadbacks[ids.glassHeatScene to 0] = intReadback(1, 1_780_845L)
        val stillOn = reader.read(context.copy(trigger = "poll", pollSequence = 2, elapsedRealtimeMillis = 1_500L))
        assertEquals(true, stillOn.windshieldHeatOn)
        assertEquals(1, diagnostics.size)

        // A newer/younger OFF candidate does not silently overrule a conflicting valid ON.
        props.intReadbacks[ids.glassHeatScene to 0] = intReadback(4, 10L)
        val conflict = reader.read(context.copy(trigger = "poll", pollSequence = 3, elapsedRealtimeMillis = 2_000L))
        assertNull(conflict.windshieldHeatOn)
        assertEquals("нет данных (конфликт источников)", conflict.windshieldHeatLabel())
        assertEquals("conflicting_readbacks", diagnostics.last().reason)
        assertTrue(diagnostics.last().toLogLine().contains("decoded=unknown reason=conflicting_readbacks"))

        // When both valid properties report OFF, old sample age still does not become OFF/unknown policy.
        props.intReadbacks[ids.glassHeatEnable to 0] = intReadback(0, 20_500_000L)
        props.intReadbacks[ids.glassHeatScene to 0] = intReadback(4, 20_499_999L)
        val oldOff = reader.read(context.copy(trigger = "poll", pollSequence = 4, elapsedRealtimeMillis = 2_500L))
        assertEquals(false, oldOff.windshieldHeatOn)
        assertEquals("выкл.", oldOff.windshieldHeatLabel())
    }

    @Test
    fun ecarxSupportedStatusThreeIsAcceptedAsAvailable() {
        val props = FakeProperties().apply {
            intReadbacks[ids.glassHeatEnable to 0] = HvacIntReadback(
                rawValue = 1,
                sampleTimestampNanos = 1_000_000_000L,
                readTimestampNanos = 1_010_000_000L,
                status = 3,
                areaId = 0,
                valueType = "Integer",
            )
        }
        val diagnostics = mutableListOf<HvacGlassHeatDiagnostic>()
        val reader = HvacPanelStateReader(props, ids, diagnostics::add)

        assertEquals(true, reader.read().windshieldHeatOn)
        assertEquals("valid", diagnostics.single().enable.readbackReason)
        assertEquals("enable_only", diagnostics.single().reason)
    }

    @Test
    fun mismatchedStatusAreaOrReturnedTypeCannotConfirmOn() {
        val props = FakeProperties().apply {
            intReadbacks[ids.glassHeatEnable to 0] = HvacIntReadback(
                rawValue = 1,
                sampleTimestampNanos = 1_000_000_000L,
                readTimestampNanos = 1_010_000_000L,
                status = 0,
                areaId = 1,
                valueType = "Integer",
            )
            intReadbacks[ids.glassHeatScene to 0] = HvacIntReadback(
                rawValue = 1,
                sampleTimestampNanos = 1_000_000_000L,
                readTimestampNanos = 1_010_000_000L,
                status = 2,
                areaId = 0,
                valueType = "Integer",
            )
        }
        val diagnostics = mutableListOf<HvacGlassHeatDiagnostic>()
        val reader = HvacPanelStateReader(props, ids, diagnostics::add)

        assertNull(reader.read().windshieldHeatOn)
        assertEquals("area_mismatch", diagnostics.last().enable.readbackReason)
        assertEquals("unavailable_status_2", diagnostics.last().scene.readbackReason)

        props.intReadbacks[ids.glassHeatEnable to 0] = HvacIntReadback(
            rawValue = 1,
            sampleTimestampNanos = 1_000_000_000L,
            readTimestampNanos = 1_010_000_000L,
            status = 0,
            areaId = 0,
            valueType = "Long",
        )
        props.intReadbacks[ids.glassHeatScene to 0] = HvacIntReadback(
            rawValue = 1,
            sampleTimestampNanos = 1_000_000_000L,
            readTimestampNanos = 1_010_000_000L,
            status = 2,
            areaId = 0,
            valueType = "Integer",
        )
        assertNull(reader.read().windshieldHeatOn)
        assertEquals("value_type_mismatch", diagnostics.last().enable.readbackReason)
        assertEquals("unavailable_status_2", diagnostics.last().scene.readbackReason)
        assertTrue(diagnostics.last().toLogLine().contains("enable_value_type=Long"))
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
        assertEquals(0x10200C00, Ex2Vehicle.WINDSHIELD_HEAT)
    }

    @Test
    fun unverifiedSapoAliasIsProbedButNeverSuppliesStatus() {
        val commandAlias = Ex2Vehicle.WINDSHIELD_HEAT to Ex2Vehicle.HVAC_AREA
        val props = FakeProperties().apply {
            booleans[commandAlias] = true
        }
        val diagnostics = mutableListOf<HvacGlassHeatDiagnostic>()
        val reader = HvacPanelStateReader(props, HvacPanelPropertyIds.forEx2(), diagnostics::add)

        assertNull(reader.read().windshieldHeatOn)
        assertEquals(true, diagnostics.last().aliasCandidate.rawValue)
        assertEquals(0x10200C00, diagnostics.last().aliasCandidate.propertyId)
        assertEquals(117, diagnostics.last().aliasCandidate.requestedAreaId)

        props.ints[Ex2Vehicle.GLASS_HEAT_ENABLE to 0] = 1
        props.ints[Ex2Vehicle.GLASS_HEAT_SCENE to 0] = 1
        assertEquals(true, reader.read().windshieldHeatOn)

        props.booleans[commandAlias] = false
        assertEquals(true, reader.read().windshieldHeatOn)
        assertEquals(false, diagnostics.last().aliasCandidate.rawValue)
        assertTrue(diagnostics.last().toLogLine().contains("alias_probe=read_only_non_authoritative"))
        assertTrue(diagnostics.last().toLogLine().contains("alias_id=0x10200C00"))
    }

    @Test
    fun unchangedPostActionDoesNotDuplicateBoundedReadbackDiagnostics() {
        val props = FakeProperties().apply {
            ints[ids.glassHeatEnable to 0] = 1
            ints[ids.glassHeatScene to 0] = 1
        }
        val diagnostics = mutableListOf<HvacGlassHeatDiagnostic>()
        val reader = HvacPanelStateReader(props, ids, diagnostics::add)
        val context = HvacReadContext(
            trigger = "panel_open",
            panelVisible = true,
            panelSessionId = 4,
            pollSequence = 1,
            wallTimeMillis = 1_700_000_000_000L,
            elapsedRealtimeMillis = 1_000L,
        )

        assertEquals(true, reader.read(context).windshieldHeatOn)
        reader.read(context.copy(trigger = "poll", pollSequence = 2, elapsedRealtimeMillis = 1_500L))
        reader.read(context.copy(trigger = "post_action", pollSequence = 3, elapsedRealtimeMillis = 2_000L))
        assertEquals(1, diagnostics.size)

        // A post-action readback still emits immediately when it contains a meaningful state change.
        props.ints[ids.glassHeatScene to 0] = 4
        assertNull(reader.read(context.copy(trigger = "post_action", pollSequence = 4, elapsedRealtimeMillis = 2_500L)).windshieldHeatOn)
        assertEquals(2, diagnostics.size)
        assertTrue(diagnostics.last().toLogLine().contains("trigger=post_action"))
        assertEquals("conflicting_readbacks", diagnostics.last().reason)
    }

    @Test
    fun diagnosticsContainRawDecodedTimestampAgeReasonAndEmitOnlyOnEvidenceChanges() {
        val props = FakeProperties().apply {
            intReadbacks[ids.glassHeatEnable to 0] = HvacIntReadback(
                rawValue = 1,
                sampleTimestampNanos = 1_000_000_000L,
                readTimestampNanos = 1_025_000_000L,
                status = 0,
                areaId = 0,
                valueType = "Integer",
            )
            intReadbacks[ids.glassHeatScene to 0] = HvacIntReadback(
                rawValue = 1,
                sampleTimestampNanos = 1_005_000_000L,
                readTimestampNanos = 1_030_000_000L,
                status = 0,
                areaId = 0,
                valueType = "Integer",
            )
            booleanReadbacks[Ex2Vehicle.WINDSHIELD_HEAT to Ex2Vehicle.HVAC_AREA] =
                HvacBooleanReadback(
                    rawValue = true,
                    sampleTimestampNanos = 1_010_000_000L,
                    readTimestampNanos = 1_035_000_000L,
                    status = 0,
                    areaId = 117,
                    valueType = "Boolean",
                )
        }
        val diagnostics = mutableListOf<HvacGlassHeatDiagnostic>()
        val reader = HvacPanelStateReader(props, ids, diagnostics::add)

        val panelOpen = HvacReadContext(
            trigger = "panel_open",
            panelVisible = true,
            panelSessionId = 7,
            pollSequence = 1,
            wallTimeMillis = 1_700_000_000_000L,
            elapsedRealtimeMillis = 1_000L,
        )
        assertEquals(true, reader.read(panelOpen).windshieldHeatOn)
        assertEquals(1, diagnostics.size)
        val first = diagnostics.single()
        assertEquals("vhal_int32_readback", first.source)
        assertEquals(panelOpen, first.readContext)
        assertEquals("sources_agree", first.reason)
        assertEquals(1, first.enable.rawValue)
        assertEquals(true, first.enable.decodedOn)
        assertEquals(1_000_000_000L, first.enable.sampleTimestampNanos)
        assertEquals(1_025_000_000L, first.enable.readTimestampNanos)
        assertEquals(25L, first.enable.ageMillis)
        val line = first.toLogLine()
        assertTrue(line.contains("trigger=panel_open panel_visible=true panel_session=7 poll_seq=1"))
        assertTrue(line.contains("wall_ms=1700000000000 elapsed_ms=1000"))
        assertTrue(line.contains("enable_id=0x0000006D"))
        assertTrue(line.contains("enable_area_requested=0 enable_area_returned=0"))
        assertTrue(line.contains("enable_type=INT32 enable_value_type=Integer enable_status=0"))
        assertTrue(line.contains("enable_raw=1"))
        assertTrue(line.contains("enable_decoded=on"))
        assertTrue(line.contains("enable_timestamp_ns=1000000000"))
        assertTrue(line.contains("enable_age_ms=25"))
        assertTrue(line.contains("scene_id=0x0000006E"))
        assertTrue(line.contains("scene_raw=1"))
        assertTrue(line.contains("scene_decoded=on"))
        assertTrue(line.contains("scene_timestamp_ns=1005000000"))
        assertTrue(line.contains("scene_age_ms=25"))
        assertTrue(line.contains("alias_probe=read_only_non_authoritative"))
        assertTrue(line.contains("alias_id=0x10200C00 alias_area_requested=117 alias_area_returned=117"))
        assertTrue(line.contains("alias_type=BOOLEAN alias_value_type=Boolean alias_status=0 alias_raw=true"))
        assertTrue(line.contains("alias_age_ms=25 alias_error=none alias_readback_reason=observed_probe_only"))
        assertTrue(line.contains("decoded=on reason=sources_agree"))

        // Repeated polling with the same raw status does not emit timestamp-only log noise.
        props.intReadbacks[ids.glassHeatEnable to 0] = HvacIntReadback(
            rawValue = 1,
            sampleTimestampNanos = 1_010_000_000L,
            readTimestampNanos = 1_035_000_000L,
            status = 0,
            areaId = 0,
            valueType = "Integer",
        )
        props.intReadbacks[ids.glassHeatScene to 0] = HvacIntReadback(
            rawValue = 1,
            sampleTimestampNanos = 1_015_000_000L,
            readTimestampNanos = 1_040_000_000L,
            status = 0,
            areaId = 0,
            valueType = "Integer",
        )
        assertEquals(true, reader.read(panelOpen.copy(trigger = "poll", pollSequence = 2, elapsedRealtimeMillis = 2_500L)).windshieldHeatOn)
        assertEquals(1, diagnostics.size)

        props.intReadbacks[ids.glassHeatEnable to 0] = HvacIntReadback(
            rawValue = 0,
            sampleTimestampNanos = 1_020_000_000L,
            readTimestampNanos = 1_030_000_000L,
            status = 0,
            areaId = 0,
            valueType = "Integer",
        )
        props.intReadbacks[ids.glassHeatScene to 0] = HvacIntReadback(
            rawValue = 4,
            sampleTimestampNanos = 1_020_000_000L,
            readTimestampNanos = 1_030_000_000L,
            status = 0,
            areaId = 0,
            valueType = "Integer",
        )
        assertEquals(false, reader.read(panelOpen.copy(trigger = "poll", pollSequence = 3, elapsedRealtimeMillis = 4_000L)).windshieldHeatOn)
        assertEquals(2, diagnostics.size)
        assertEquals("off", diagnostics.last().toLogLine().let {
            Regex("decoded=(on|off|unknown)").find(it)?.groupValues?.get(1)
        })

        props.intReadbacks[ids.glassHeatScene to 0] = HvacIntReadback(
            rawValue = 1,
            sampleTimestampNanos = 1_025_000_000L,
            readTimestampNanos = 1_035_000_000L,
            status = 0,
            areaId = 0,
            valueType = "Integer",
        )
        assertNull(reader.read(panelOpen.copy(trigger = "poll", pollSequence = 4, elapsedRealtimeMillis = 5_000L)).windshieldHeatOn)
        assertEquals("conflicting_readbacks", diagnostics.last().reason)
        assertTrue(diagnostics.last().toLogLine().contains("decoded=unknown reason=conflicting_readbacks"))

        props.intReadbacks[ids.glassHeatEnable to 0] = HvacIntReadback(
            rawValue = 1,
            sampleTimestampNanos = 1_020_000_000L,
            readTimestampNanos = 1_030_000_000L,
            status = 2,
            areaId = 0,
            valueType = "Integer",
            errorCode = "vhal_status_2",
        )
        props.intReadbacks[ids.glassHeatScene to 0] = HvacIntReadback(
            rawValue = 4,
            sampleTimestampNanos = 1_021_000_000L,
            readTimestampNanos = 1_031_000_000L,
            errorCode = "get_failed_IllegalStateException",
        )
        assertNull(reader.read(panelOpen.copy(trigger = "poll", pollSequence = 5, elapsedRealtimeMillis = 6_000L)).windshieldHeatOn)
        assertEquals("enable_vhal_status_2+scene_get_failed_IllegalStateException", diagnostics.last().reason)
        assertTrue(diagnostics.last().toLogLine().contains("enable_error=vhal_status_2"))
        assertTrue(diagnostics.last().toLogLine().contains("scene_error=get_failed_IllegalStateException"))

        val beforeHeartbeat = diagnostics.size
        reader.read(panelOpen.copy(trigger = "poll", pollSequence = 6, elapsedRealtimeMillis = 35_999L))
        assertEquals(beforeHeartbeat, diagnostics.size)
        reader.read(panelOpen.copy(trigger = "poll", pollSequence = 7, elapsedRealtimeMillis = 36_000L))
        assertEquals(beforeHeartbeat + 1, diagnostics.size)
        assertTrue(diagnostics.last().toLogLine().contains("poll_seq=7"))

        reader.read(panelOpen.copy(panelSessionId = 8, trigger = "panel_open", pollSequence = 8, elapsedRealtimeMillis = 36_001L))
        assertEquals(beforeHeartbeat + 2, diagnostics.size)
        assertTrue(diagnostics.last().toLogLine().contains("panel_session=8"))
    }
}
