package com.example.voiceapp3.car

/**
 * Фактический снимок климата для QuickPanel. null означает, что VHAL не дал
 * достоверного readback; null намеренно не подменяется prefs, последней командой
 * или значением «выключено».
 */
data class HvacPanelState(
    val airflowDirection: Int? = null,
    val recirculationOn: Boolean? = null,
    val windshieldHeatOn: Boolean? = null,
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

/** Timestamp-bearing readback for the two windshield status properties. */
data class HvacIntReadback(
    val rawValue: Int?,
    /** VHAL sample time, in elapsed-realtime nanoseconds. */
    val sampleTimestampNanos: Long? = null,
    /** Time the app read the sample, in the same monotonic clock domain. */
    val readTimestampNanos: Long? = null,
    /** Stable error/status code; exception messages are intentionally not logged. */
    val errorCode: String? = null,
) {
    val usable: Boolean
        get() = rawValue != null && errorCode == null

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

    /** Legacy/test sources may omit timestamps; production overrides this with CarPropertyValue data. */
    fun readIntReadback(propertyId: Int, areaId: Int): HvacIntReadback =
        HvacIntReadback(rawValue = readInt(propertyId, areaId))
}

data class HvacGlassFlagEvidence(
    val propertyId: Int,
    val areaId: Int,
    val rawValue: Int?,
    val decodedOn: Boolean?,
    val sampleTimestampNanos: Long?,
    val readTimestampNanos: Long?,
    val ageMillis: Long?,
    val errorCode: String?,
)

data class HvacGlassHeatDiagnostic(
    val source: String,
    val enable: HvacGlassFlagEvidence,
    val scene: HvacGlassFlagEvidence,
    val decodedOn: Boolean?,
    val reason: String,
) {
    /** One structured, non-personal line; caller logs it only when the evidence changes. */
    fun toLogLine(): String =
        "HVAC_WINDSHIELD_READBACK source=$source " +
            "enable_id=${enable.propertyId.toHexId()} enable_area=${enable.areaId} " +
            "enable_raw=${enable.rawValue ?: "none"} enable_decoded=${enable.decodedOn.asToken()} " +
            "enable_timestamp_ns=${enable.sampleTimestampNanos ?: "none"} " +
            "enable_read_ns=${enable.readTimestampNanos ?: "none"} " +
            "enable_age_ms=${enable.ageMillis ?: "unknown"} enable_error=${enable.errorCode ?: "none"} " +
            "scene_id=${scene.propertyId.toHexId()} scene_area=${scene.areaId} " +
            "scene_raw=${scene.rawValue ?: "none"} scene_decoded=${scene.decodedOn.asToken()} " +
            "scene_timestamp_ns=${scene.sampleTimestampNanos ?: "none"} " +
            "scene_read_ns=${scene.readTimestampNanos ?: "none"} " +
            "scene_age_ms=${scene.ageMillis ?: "unknown"} scene_error=${scene.errorCode ?: "none"} " +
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
            // WINDSHIELD_HEAT (0x10200C00) remains a command alias, not a verified GET source.
            glassHeatEnable = Ex2Vehicle.GLASS_HEAT_ENABLE,
            glassHeatScene = Ex2Vehicle.GLASS_HEAT_SCENE,
            rearGlassHeat = Ex2Vehicle.REAR_DEFROST,
            maxDefrost = Ex2Vehicle.HVAC_MAX_DEFROST_ON,
        )
    }
}

/**
 * Read-only HVAC snapshot. Windshield status follows the confirmed v69 policy:
 * use the global GLASS_HEAT_ENABLE / GLASS_HEAT_SCENE readbacks, resolve a
 * single valid source, report conflicts/missing data as unknown, and never
 * retain a previous value as current. The unverified Sapo SET alias is excluded.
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

            override fun readIntReadback(propertyId: Int, areaId: Int): HvacIntReadback =
                helper.getIntPropertyReadback(propertyId, areaId)
        },
        ids = HvacPanelPropertyIds.forEx2(),
        onGlassHeatDiagnostic = onGlassHeatDiagnostic,
    )

    private var lastDiagnosticSignature: String? = null

    @Synchronized
    fun read(): HvacPanelState {
        val windshieldHeat = readGlobalGlassHeatFlag()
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
            windshieldHeatOn = windshieldHeat,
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
    private fun readGlobalGlassHeatFlag(): Boolean? {
        val enableRead = properties.readIntReadback(ids.glassHeatEnable, AREA_GLOBAL)
        val sceneRead = properties.readIntReadback(ids.glassHeatScene, AREA_GLOBAL)
        val enabled = enableRead.rawValue.toBooleanFlag(1, 0).takeIf { enableRead.usable }
        val scene = sceneRead.rawValue.toBooleanFlag(1, 4).takeIf { sceneRead.usable }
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
                unknownReason("enable", enableRead),
                unknownReason("scene", sceneRead),
            ).joinToString("+").ifEmpty { "no_valid_readback" }
        }
        val diagnostic = HvacGlassHeatDiagnostic(
            source = "vhal_readback",
            enable = enableRead.toEvidence(ids.glassHeatEnable, AREA_GLOBAL, enabled),
            scene = sceneRead.toEvidence(ids.glassHeatScene, AREA_GLOBAL, scene),
            decodedOn = state,
            reason = reason,
        )
        emitDiagnosticIfChanged(diagnostic)
        return state
    }

    private fun HvacIntReadback.toEvidence(
        propertyId: Int,
        areaId: Int,
        decodedOn: Boolean?,
    ) = HvacGlassFlagEvidence(
        propertyId = propertyId,
        areaId = areaId,
        rawValue = rawValue,
        decodedOn = decodedOn,
        sampleTimestampNanos = sampleTimestampNanos,
        readTimestampNanos = readTimestampNanos,
        ageMillis = ageMillis,
        errorCode = errorCode,
    )

    private fun unknownReason(name: String, read: HvacIntReadback): String? {
        if (read.usable && read.rawValue != null) return null
        val reason = read.errorCode ?: if (read.rawValue == null) "missing" else "invalid_${read.rawValue}"
        return "${name}_$reason"
    }

    private fun emitDiagnosticIfChanged(diagnostic: HvacGlassHeatDiagnostic) {
        // Timestamps age on every poll; they are deliberately excluded so a stable
        // value does not generate a log line every 1.5 seconds.
        val signature = listOf(
            diagnostic.enable.rawValue,
            diagnostic.enable.decodedOn,
            diagnostic.enable.errorCode,
            diagnostic.scene.rawValue,
            diagnostic.scene.decodedOn,
            diagnostic.scene.errorCode,
            diagnostic.decodedOn,
            diagnostic.reason,
        ).joinToString("|")
        if (signature == lastDiagnosticSignature) return
        lastDiagnosticSignature = signature
        runCatching { onGlassHeatDiagnostic(diagnostic) }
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
    }
}
