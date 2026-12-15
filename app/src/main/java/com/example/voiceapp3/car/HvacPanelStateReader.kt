package com.example.voiceapp3.car

import com.timhss.capyenergy.telemetry.vhalStatusIsAvailable

/**
 * Консервативный срок свежести HVAC-readback для отображения в QuickPanel.
 * Это политика UI, а не подтверждённый контракт VHAL: целевую семантику timestamp
 * всё ещё нужно проверить на автомобиле. После срока значение становится unknown,
 * но никогда не остаётся подтверждённым ON.
 */
internal const val HVAC_GLASS_HEAT_MAX_SAMPLE_AGE_MS = 30_000L

/**
 * Фактический снимок климата для QuickPanel. null означает, что VHAL не дал
 * достоверного readback; null намеренно не подменяется prefs, последней командой
 * или значением «выключено».
 */
data class HvacPanelState(
    val airflowDirection: Int? = null,
    val recirculationOn: Boolean? = null,
    val windshieldHeatOn: Boolean? = null,
    /** Причина unknown/stale, не используется как замена Boolean-факту. */
    val windshieldHeatReadbackReason: String? = null,
    val rearGlassHeatOn: Boolean? = null,
    val maxDefrostOn: Boolean? = null,
    val steeringWheelHeatLevel: Int? = null,
    val driverSeatHeatLevel: Int? = null,
    val passengerSeatHeatLevel: Int? = null,
) {
    fun airflowLabel(): String = when (airflowDirection) {
        null -> "нет данных"
        0 -> "не задано"
        1 -> "лицо"
        2 -> "ноги"
        3 -> "лицо + ноги"
        4 -> "стекло"
        5 -> "лицо + стекло"
        6 -> "ноги + стекло"
        7 -> "лицо + ноги + стекло"
        else -> "неизвестное значение ($airflowDirection)"
    }

    /**
     * UI-подпись явно отделяет устаревший/недоступный факт
     * от подтверждённого OFF.
     */
    fun windshieldHeatLabel(): String {
        if (windshieldHeatOn != null) return HvacPanelState.onOffLabel(windshieldHeatOn)
        val reason = windshieldHeatReadbackReason.orEmpty()
        return when {
            "stale_sample_age" in reason -> "нет данных (устарело)"
            "conflicting_readbacks" in reason -> "нет данных (конфликт источников)"
            "unavailable" in reason ||
                "vhal_status_" in reason ||
                "get_failed" in reason ||
                "no_value" in reason -> "нет данных (VHAL недоступен)"
            else -> "нет данных"
        }
    }

    companion object {
        fun onOffLabel(value: Boolean?): String = when (value) {
            true -> "вкл."
            false -> "выкл."
            null -> "нет данных"
        }

        fun levelLabel(level: Int?): String = when (level) {
            null -> "нет данных"
            0 -> "выкл."
            1 -> "уровень 1"
            2 -> "уровень 2"
            3 -> "уровень 3"
            else -> "неизвестный уровень ($level)"
        }
    }
}

/** Trigger and UI context for one real QuickPanel read. */
data class HvacReadContext(
    val trigger: String = "direct",
    val panelVisible: Boolean = true,
    val panelSessionId: Long = 0L,
    val pollSequence: Long = 0L,
    val wallTimeMillis: Long = 0L,
    val elapsedRealtimeMillis: Long = 0L,
)

/** Timestamp/status/area-bearing readback for the two windshield INT32 status properties. */
data class HvacIntReadback(
    val rawValue: Int?,
    /** VHAL sample time, in elapsed-realtime nanoseconds. */
    val sampleTimestampNanos: Long? = null,
    /** Time the app read the sample, in the same monotonic clock domain. */
    val readTimestampNanos: Long? = null,
    val status: Int? = null,
    /** Area returned by CarPropertyValue, not merely the area requested by the caller. */
    val areaId: Int? = null,
    /** Runtime wrapper type returned by CarPropertyValue, if available. */
    val valueType: String? = null,
    /** Stable error/status code; exception messages are intentionally not logged. */
    val errorCode: String? = null,
) {
    val usable: Boolean
        get() = rawValue != null && errorCode == null

    /** Reject malformed, mismatched, or over-age VHAL samples before they can confirm ON/OFF. */
    fun isUsableForArea(expectedAreaId: Int): Boolean =
        usable && status != null && vhalStatusIsAvailable(status) && areaId == expectedAreaId &&
            (valueType == null || valueType == "Integer") &&
            sampleTimestampNanos?.let { it > 0L } == true &&
            ageMillis?.let { it <= HVAC_GLASS_HEAT_MAX_SAMPLE_AGE_MS } == true

    val ageMillis: Long?
        get() {
            val sample = sampleTimestampNanos ?: return null
            val read = readTimestampNanos ?: return null
            if (sample <= 0L || read < sample) return null
            return (read - sample) / NANOS_PER_MILLI
        }

    companion object {
        private const val NANOS_PER_MILLI = 1_000_000L
    }
}

/** Read-only observation of the reference-app Boolean ID; never an authoritative UI source. */
data class HvacBooleanReadback(
    val rawValue: Boolean?,
    val sampleTimestampNanos: Long? = null,
    val readTimestampNanos: Long? = null,
    val status: Int? = null,
    val areaId: Int? = null,
    val valueType: String? = null,
    val errorCode: String? = null,
) {
    val usable: Boolean
        get() = rawValue != null && errorCode == null

    fun isUsableForArea(expectedAreaId: Int): Boolean =
        usable && status != null && vhalStatusIsAvailable(status) && areaId == expectedAreaId &&
            (valueType == null || valueType == "Boolean") &&
            sampleTimestampNanos?.let { it > 0L } == true &&
            ageMillis?.let { it <= HVAC_GLASS_HEAT_MAX_SAMPLE_AGE_MS } == true

    val ageMillis: Long?
        get() {
            val sample = sampleTimestampNanos ?: return null
            val read = readTimestampNanos ?: return null
            if (sample <= 0L || read < sample) return null
            return (read - sample) / NANOS_PER_MILLI
        }

    companion object {
        private const val NANOS_PER_MILLI = 1_000_000L
    }
}

/** Narrow read-only surface so status policy stays JVM-testable. */
interface HvacPanelPropertySource {
    fun readInt(propertyId: Int, areaId: Int): Int?
    fun readBoolean(propertyId: Int, areaId: Int): Boolean?

    /** Reference-alias probe; production supplies VHAL status/area/timestamps. */
    fun readBooleanReadback(propertyId: Int, areaId: Int): HvacBooleanReadback {
        val raw = readBoolean(propertyId, areaId)
        return HvacBooleanReadback(
            rawValue = raw,
            status = if (raw != null) 0 else null,
            areaId = if (raw != null) areaId else null,
            valueType = if (raw != null) "Boolean" else null,
        )
    }

    /** Legacy/test sources may omit timestamps; production overrides this with CarPropertyValue data. */
    fun readIntReadback(propertyId: Int, areaId: Int): HvacIntReadback {
        val raw = readInt(propertyId, areaId)
        return HvacIntReadback(
            rawValue = raw,
            status = if (raw != null) 0 else null,
            areaId = if (raw != null) areaId else null,
            valueType = if (raw != null) "Integer" else null,
        )
    }
}

data class HvacGlassFlagEvidence(
    val propertyId: Int,
    val requestedAreaId: Int,
    val returnedAreaId: Int?,
    val propertyType: String,
    val valueType: String?,
    val status: Int?,
    val rawValue: Int?,
    val decodedOn: Boolean?,
    val sampleTimestampNanos: Long?,
    val readTimestampNanos: Long?,
    val ageMillis: Long?,
    val errorCode: String?,
    val readbackReason: String,
)

data class HvacGlassAliasEvidence(
    val propertyId: Int,
    val requestedAreaId: Int,
    val returnedAreaId: Int?,
    val propertyType: String,
    val valueType: String?,
    val status: Int?,
    val rawValue: Boolean?,
    val sampleTimestampNanos: Long?,
    val readTimestampNanos: Long?,
    val ageMillis: Long?,
    val errorCode: String?,
    val readbackReason: String,
)

data class HvacGlassHeatDiagnostic(
    val source: String,
    val enable: HvacGlassFlagEvidence,
    val scene: HvacGlassFlagEvidence,
    /** Read-only observation only; it never contributes to [decodedOn]. */
    val aliasCandidate: HvacGlassAliasEvidence,
    val decodedOn: Boolean?,
    val reason: String,
    val readContext: HvacReadContext = HvacReadContext(),
) {
    /** One structured, non-personal line; caller emits on edges, panel open, and heartbeat. */
    fun toLogLine(): String =
        "HVAC_WINDSHIELD_READBACK source=$source trigger=${readContext.trigger} " +
            "panel_visible=${readContext.panelVisible} panel_session=${readContext.panelSessionId} " +
            "poll_seq=${readContext.pollSequence} wall_ms=${readContext.wallTimeMillis} " +
            "elapsed_ms=${readContext.elapsedRealtimeMillis} " +
            "freshness_max_age_ms=$HVAC_GLASS_HEAT_MAX_SAMPLE_AGE_MS " +
            "enable_id=${enable.propertyId.toHexId()} enable_area_requested=${enable.requestedAreaId} " +
            "enable_area_returned=${enable.returnedAreaId ?: "none"} " +
            "enable_type=${enable.propertyType} enable_value_type=${enable.valueType ?: "unknown"} " +
            "enable_status=${enable.status ?: "none"} enable_raw=${enable.rawValue ?: "none"} " +
            "enable_decoded=${enable.decodedOn.asToken()} enable_readback_reason=${enable.readbackReason} " +
            "enable_timestamp_ns=${enable.sampleTimestampNanos ?: "none"} " +
            "enable_read_ns=${enable.readTimestampNanos ?: "none"} " +
            "enable_age_ms=${enable.ageMillis ?: "unknown"} enable_error=${enable.errorCode ?: "none"} " +
            "scene_id=${scene.propertyId.toHexId()} scene_area_requested=${scene.requestedAreaId} " +
            "scene_area_returned=${scene.returnedAreaId ?: "none"} " +
            "scene_type=${scene.propertyType} scene_value_type=${scene.valueType ?: "unknown"} " +
            "scene_status=${scene.status ?: "none"} scene_raw=${scene.rawValue ?: "none"} " +
            "scene_decoded=${scene.decodedOn.asToken()} scene_readback_reason=${scene.readbackReason} " +
            "scene_timestamp_ns=${scene.sampleTimestampNanos ?: "none"} " +
            "scene_read_ns=${scene.readTimestampNanos ?: "none"} " +
            "scene_age_ms=${scene.ageMillis ?: "unknown"} scene_error=${scene.errorCode ?: "none"} " +
            "alias_probe=read_only_non_authoritative " +
            "alias_id=${aliasCandidate.propertyId.toHexId()} " +
            "alias_area_requested=${aliasCandidate.requestedAreaId} " +
            "alias_area_returned=${aliasCandidate.returnedAreaId ?: "none"} " +
            "alias_type=${aliasCandidate.propertyType} " +
            "alias_value_type=${aliasCandidate.valueType ?: "unknown"} " +
            "alias_status=${aliasCandidate.status ?: "none"} " +
            "alias_raw=${aliasCandidate.rawValue ?: "none"} " +
            "alias_timestamp_ns=${aliasCandidate.sampleTimestampNanos ?: "none"} " +
            "alias_read_ns=${aliasCandidate.readTimestampNanos ?: "none"} " +
            "alias_age_ms=${aliasCandidate.ageMillis ?: "unknown"} " +
            "alias_error=${aliasCandidate.errorCode ?: "none"} " +
            "alias_readback_reason=${aliasCandidate.readbackReason} " +
            "decoded=${decodedOn.asToken()} reason=$reason"

    private fun Int.toHexId(): String = "0x" + toUInt().toString(16).uppercase().padStart(8, '0')

    private fun Boolean?.asToken(): String = when (this) {
        true -> "on"
        false -> "off"
        null -> "unknown"
    }
}

/** Identifiers for facts used by the native QuickPanel. */
data class HvacPanelPropertyIds(
    val fanDirection: Int,
    val vendorFanDirection: Int,
    val recirculation: Int,
    val vendorRecirculation: Int,
    val seatTemperature: Int,
    val vendorSeatHeat: Int,
    val steeringWheelHeat: Int,
    val glassHeatEnable: Int,
    val glassHeatScene: Int,
    val rearGlassHeat: Int,
    val maxDefrost: Int,
) {
    companion object {
        fun forEx2() = HvacPanelPropertyIds(
            fanDirection = Ex2Vehicle.HVAC_FAN_DIRECTION,
            vendorFanDirection = Ex2Vehicle.HVAC_FAN_DIR_VENDOR,
            recirculation = Ex2Vehicle.HVAC_RECIRC_ON,
            vendorRecirculation = Ex2Vehicle.HVAC_RECIRC_ON_VENDOR,
            seatTemperature = Ex2Vehicle.HVAC_SEAT_TEMPERATURE,
            vendorSeatHeat = Ex2Vehicle.HVAC_SEAT_HEAT_VENDOR,
            steeringWheelHeat = Ex2Vehicle.STEERING_WHEEL_HEAT,
            // WINDSHIELD_HEAT (0x10200C00) is logged as a diagnostic-only GET candidate; not a status source.
            glassHeatEnable = Ex2Vehicle.GLASS_HEAT_ENABLE,
            glassHeatScene = Ex2Vehicle.GLASS_HEAT_SCENE,
            rearGlassHeat = Ex2Vehicle.REAR_DEFROST,
            maxDefrost = Ex2Vehicle.HVAC_MAX_DEFROST_ON,
        )
    }
}

private data class HvacGlassHeatResolution(
    val decodedOn: Boolean?,
    val reason: String,
)

/**
 * Read-only HVAC snapshot. Windshield status follows the existing v69 source policy:
 * use global GLASS_HEAT_ENABLE / GLASS_HEAT_SCENE INT32 readbacks, resolve a
 * single fresh/valid source, report conflicts/missing/stale data as unknown, and never
 * retain a previous value as current. Reference-alias GET remains probe-only and cannot
 * drive UI status; both raw mappings and the conservative age limit still need target validation.
 */
class HvacPanelStateReader(
    private val properties: HvacPanelPropertySource,
    private val ids: HvacPanelPropertyIds,
    private val onGlassHeatDiagnostic: (HvacGlassHeatDiagnostic) -> Unit = {},
) {
    constructor(
        helper: VehiclePropertyHelper,
        onGlassHeatDiagnostic: (HvacGlassHeatDiagnostic) -> Unit = {},
    ) : this(
        properties = object : HvacPanelPropertySource {
            override fun readInt(propertyId: Int, areaId: Int): Int? =
                helper.getIntPropertyOrNull(propertyId, areaId)

            override fun readBoolean(propertyId: Int, areaId: Int): Boolean? =
                helper.getBooleanPropertyOrNull(propertyId, areaId)

            override fun readBooleanReadback(propertyId: Int, areaId: Int): HvacBooleanReadback =
                helper.getBooleanPropertyReadback(propertyId, areaId)

            override fun readIntReadback(propertyId: Int, areaId: Int): HvacIntReadback =
                helper.getIntPropertyReadback(propertyId, areaId)
        },
        ids = HvacPanelPropertyIds.forEx2(),
        onGlassHeatDiagnostic = onGlassHeatDiagnostic,
    )

    private var lastDiagnosticSignature: String? = null
    private var lastDiagnosticPanelSessionId: Long? = null
    private var lastDiagnosticElapsedRealtimeMillis: Long? = null

    @Synchronized
    fun read(readContext: HvacReadContext = HvacReadContext()): HvacPanelState {
        val windshieldHeat = readGlobalGlassHeatFlag(readContext)
        return HvacPanelState(
            airflowDirection = firstInt(
                { it in FAN_DIRECTION_MIN..FAN_DIRECTION_MAX },
                ids.fanDirection to Ex2Vehicle.HVAC_AREA,
                ids.fanDirection to Ex2Vehicle.TEMP_ROW1_LEFT,
                ids.fanDirection to Ex2Vehicle.TEMP_ROW1_RIGHT,
                ids.vendorFanDirection to AREA_GLOBAL,
            ),
            recirculationOn = firstBoolean(
                ids.recirculation to Ex2Vehicle.HVAC_AREA,
                ids.recirculation to Ex2Vehicle.TEMP_ROW1_LEFT,
                ids.vendorRecirculation to AREA_GLOBAL,
            ),
            windshieldHeatOn = windshieldHeat.decodedOn,
            windshieldHeatReadbackReason = windshieldHeat.reason,
            // REAR_DEFROST — отдельное окно/зона 2. AOSP ELECTRIC_DEFROSTER
            // на этом ГУ читался постоянно false, поэтому не используем его как fallback.
            rearGlassHeatOn = firstBoolean(ids.rearGlassHeat to Ex2Vehicle.WINDSHIELD_REAR),
            maxDefrostOn = firstBoolean(
                ids.maxDefrost to Ex2Vehicle.HVAC_AREA,
                ids.maxDefrost to Ex2Vehicle.WINDSHIELD_FRONT,
            ),
            steeringWheelHeatLevel = firstInt(
                { it in SEAT_LEVEL_MIN..SEAT_LEVEL_MAX },
                ids.steeringWheelHeat to AREA_GLOBAL,
            ),
            driverSeatHeatLevel = readSeatLevel(Ex2Vehicle.SEAT_DRIVER),
            passengerSeatHeatLevel = readSeatLevel(Ex2Vehicle.SEAT_PASSENGER),
        )
    }

    private fun readSeatLevel(area: Int): Int? = firstInt(
        { it in SEAT_LEVEL_MIN..SEAT_LEVEL_MAX },
        ids.seatTemperature to area,
        ids.vendorSeatHeat to area,
    )

    /** EX2 status flags are independent readbacks: enable uses 1/0; scene uses 1/4. */
    private fun readGlobalGlassHeatFlag(readContext: HvacReadContext): HvacGlassHeatResolution {
        val enableRead = properties.readIntReadback(ids.glassHeatEnable, AREA_GLOBAL)
        val sceneRead = properties.readIntReadback(ids.glassHeatScene, AREA_GLOBAL)
        // Investigative GET only: mirror the reference's Boolean ID/area, but never use it for UI status.
        val aliasRead = properties.readBooleanReadback(Ex2Vehicle.WINDSHIELD_HEAT, Ex2Vehicle.HVAC_AREA)
        val enableUsable = enableRead.isUsableForArea(AREA_GLOBAL)
        val sceneUsable = sceneRead.isUsableForArea(AREA_GLOBAL)
        val enabled = enableRead.rawValue.toBooleanFlag(1, 0).takeIf { enableUsable }
        val scene = sceneRead.rawValue.toBooleanFlag(1, 4).takeIf { sceneUsable }
        val state = when {
            enabled != null && scene != null && enabled != scene -> null
            enabled != null -> enabled
            else -> scene
        }
        val reason = when {
            enabled != null && scene != null && enabled != scene -> "conflicting_readbacks"
            enabled != null && scene != null -> "sources_agree"
            enabled != null -> "enable_only"
            scene != null -> "scene_only"
            else -> listOfNotNull(
                unknownReason("enable", enableRead, AREA_GLOBAL),
                unknownReason("scene", sceneRead, AREA_GLOBAL),
            ).joinToString("+").ifEmpty { "no_valid_readback" }
        }
        val diagnostic = HvacGlassHeatDiagnostic(
            source = "vhal_int32_readback",
            enable = enableRead.toEvidence(ids.glassHeatEnable, AREA_GLOBAL, enabled),
            scene = sceneRead.toEvidence(ids.glassHeatScene, AREA_GLOBAL, scene),
            aliasCandidate = aliasRead.toAliasEvidence(Ex2Vehicle.WINDSHIELD_HEAT, Ex2Vehicle.HVAC_AREA),
            decodedOn = state,
            reason = reason,
            readContext = readContext,
        )
        emitDiagnosticIfChanged(diagnostic)
        return HvacGlassHeatResolution(decodedOn = state, reason = reason)
    }

    private fun HvacIntReadback.toEvidence(
        propertyId: Int,
        requestedAreaId: Int,
        decodedOn: Boolean?,
    ) = HvacGlassFlagEvidence(
        propertyId = propertyId,
        requestedAreaId = requestedAreaId,
        returnedAreaId = areaId,
        propertyType = "INT32",
        valueType = valueType,
        status = status,
        rawValue = rawValue,
        decodedOn = decodedOn,
        sampleTimestampNanos = sampleTimestampNanos,
        readTimestampNanos = readTimestampNanos,
        ageMillis = ageMillis,
        errorCode = errorCode,
        readbackReason = readbackReason(this, requestedAreaId, decodedOn),
    )

    private fun HvacBooleanReadback.toAliasEvidence(
        propertyId: Int,
        requestedAreaId: Int,
    ) = HvacGlassAliasEvidence(
        propertyId = propertyId,
        requestedAreaId = requestedAreaId,
        returnedAreaId = areaId,
        propertyType = "BOOLEAN",
        valueType = valueType,
        status = status,
        rawValue = rawValue,
        sampleTimestampNanos = sampleTimestampNanos,
        readTimestampNanos = readTimestampNanos,
        ageMillis = ageMillis,
        errorCode = errorCode,
        readbackReason = when {
            errorCode != null -> errorCode
            rawValue == null -> "missing_value"
            status == null -> "missing_status"
            !vhalStatusIsAvailable(status) -> "unavailable_status_$status"
            areaId == null -> "missing_returned_area"
            areaId != requestedAreaId -> "area_mismatch"
            valueType != null && valueType != "Boolean" -> "value_type_mismatch"
            ageMillis == null -> "timestamp_unknown_probe_only"
            ageMillis?.let { it > HVAC_GLASS_HEAT_MAX_SAMPLE_AGE_MS } == true -> "stale_sample_age_probe_only"
            else -> "observed_probe_only"
        },
    )

    private fun readbackReason(
        read: HvacIntReadback,
        expectedAreaId: Int,
        decodedOn: Boolean?,
    ): String = when {
        read.errorCode != null -> read.errorCode
        read.rawValue == null -> "missing_value"
        read.status == null -> "missing_status"
        !vhalStatusIsAvailable(read.status) -> "unavailable_status_${read.status}"
        read.areaId == null -> "missing_returned_area"
        read.areaId != expectedAreaId -> "area_mismatch"
        read.valueType != null && read.valueType != "Integer" -> "value_type_mismatch"
        read.sampleTimestampNanos == null -> "missing_sample_timestamp"
        read.sampleTimestampNanos <= 0L -> "invalid_sample_timestamp"
        read.readTimestampNanos == null -> "missing_read_timestamp"
        read.readTimestampNanos <= 0L -> "invalid_read_timestamp"
        read.readTimestampNanos < read.sampleTimestampNanos -> "sample_after_read"
        read.ageMillis == null -> "invalid_sample_age"
        read.ageMillis?.let { it > HVAC_GLASS_HEAT_MAX_SAMPLE_AGE_MS } == true -> "stale_sample_age"
        decodedOn == null -> "invalid_raw_${read.rawValue}"
        else -> "valid"
    }

    private fun unknownReason(name: String, read: HvacIntReadback, expectedAreaId: Int): String? {
        val reason = readbackReason(read, expectedAreaId, read.rawValue.toBooleanFlagFor(name))
        return if (reason == "valid") null else "${name}_$reason"
    }

    /** Each unchanged poll is silent; emit on evidence change, panel session edge, or a 30s heartbeat. */
    private fun emitDiagnosticIfChanged(diagnostic: HvacGlassHeatDiagnostic) {
        val signature = listOf(
            diagnostic.enable.rawValue,
            diagnostic.enable.status,
            diagnostic.enable.returnedAreaId,
            diagnostic.enable.valueType,
            diagnostic.enable.decodedOn,
            diagnostic.enable.errorCode,
            diagnostic.enable.readbackReason,
            diagnostic.scene.rawValue,
            diagnostic.scene.status,
            diagnostic.scene.returnedAreaId,
            diagnostic.scene.valueType,
            diagnostic.scene.decodedOn,
            diagnostic.scene.errorCode,
            diagnostic.scene.readbackReason,
            diagnostic.aliasCandidate.rawValue,
            diagnostic.aliasCandidate.status,
            diagnostic.aliasCandidate.returnedAreaId,
            diagnostic.aliasCandidate.valueType,
            diagnostic.aliasCandidate.errorCode,
            diagnostic.aliasCandidate.readbackReason,
            diagnostic.decodedOn,
            diagnostic.reason,
        ).joinToString("|")
        val elapsed = diagnostic.readContext.elapsedRealtimeMillis
        val newPanelSession = diagnostic.readContext.panelSessionId != lastDiagnosticPanelSessionId
        val heartbeatDue = lastDiagnosticElapsedRealtimeMillis?.let {
            elapsed < it || elapsed - it >= DIAGNOSTIC_HEARTBEAT_MS
        } ?: true
        val eventTriggered = diagnostic.readContext.trigger == "panel_open" ||
            diagnostic.readContext.trigger == "post_action"
        if (signature == lastDiagnosticSignature && !newPanelSession && !heartbeatDue && !eventTriggered) return

        lastDiagnosticSignature = signature
        lastDiagnosticPanelSessionId = diagnostic.readContext.panelSessionId
        lastDiagnosticElapsedRealtimeMillis = elapsed
        runCatching { onGlassHeatDiagnostic(diagnostic) }
    }

    private fun Int?.toBooleanFlagFor(name: String): Boolean? = when (name) {
        "enable" -> toBooleanFlag(1, 0)
        "scene" -> toBooleanFlag(1, 4)
        else -> null
    }

    private fun Int?.toBooleanFlag(on: Int, off: Int): Boolean? = when (this) {
        on -> true
        off -> false
        else -> null
    }

    private fun firstInt(valid: (Int) -> Boolean, vararg candidates: Pair<Int, Int>): Int? {
        for ((propertyId, areaId) in candidates) {
            val value = properties.readInt(propertyId, areaId) ?: continue
            if (valid(value)) return value
        }
        return null
    }

    private fun firstBoolean(vararg candidates: Pair<Int, Int>): Boolean? {
        for ((propertyId, areaId) in candidates) {
            val value = properties.readBoolean(propertyId, areaId) ?: continue
            return value
        }
        return null
    }

    private companion object {
        const val AREA_GLOBAL = 0
        const val FAN_DIRECTION_MIN = 0
        const val FAN_DIRECTION_MAX = 7
        const val SEAT_LEVEL_MIN = 0
        const val SEAT_LEVEL_MAX = 3
        const val DIAGNOSTIC_HEARTBEAT_MS = 30_000L
    }
}
