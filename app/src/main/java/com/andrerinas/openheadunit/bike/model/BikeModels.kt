package com.andrerinas.openheadunit.bike.model

import com.andrerinas.openheadunit.utils.Settings

/** Supported vehicle presets for tachometer zones, gearing display, and fuel baselines. */
enum class VehicleType(val id: String, val label: String) {
    MOTORCYCLE("MOTORCYCLE", "Motorcycle"),
    CAR("CAR", "Car"),
    CUSTOM("CUSTOM", "Custom");

    companion object {
        fun fromId(id: String?): VehicleType =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: MOTORCYCLE
    }
}

/** Speed display unit. Internal telemetry is always stored in km/h. */
enum class SpeedUnit(val id: String, val label: String) {
    KMH("KMH", "km/h"),
    MPH("MPH", "mph");

    companion object {
        fun fromId(id: String?): SpeedUnit =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: KMH
    }
}

/** Fuel economy display unit. Internal telemetry is always stored in km/L. */
enum class FuelUnit(val id: String, val label: String) {
    KM_L("KM_L", "km/L"),
    L_100KM("L_100KM", "L/100km"),
    MPG("MPG", "MPG");

    companion object {
        fun fromId(id: String?): FuelUnit =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: KM_L
    }
}

/** Engine temperature display unit. Internal telemetry is always stored in Celsius. */
enum class TempUnit(val id: String, val label: String) {
    C("C", "°C"),
    F("F", "°F");

    companion object {
        fun fromId(id: String?): TempUnit =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: C
    }
}

/** Severity level assigned to decoded diagnostic trouble codes. */
enum class DtcSeverity {
    INFO,
    WARNING,
    CRITICAL
}

/** Connection state of the OBD-II telemetry source. */
enum class ObdConnectionState {
    DISCONNECTED,
    DEMO,
    CONNECTING,
    CONNECTED,
    ERROR
}

/** Fuel-mixture health classification derived from rolling STFT/LTFT averages. */
enum class FuelTrimStatus(val label: String) {
    OK("MIX OK"),
    UNKNOWN("LEARNING"),
    RUNNING_LEAN("LEAN"),
    RUNNING_RICH("RICH"),
    AIR_LEAK("AIR LEAK")
}

enum class EcoState(val label: String) {
    STANDBY("STANDBY"),
    IDLE("IDLE"),
    OPTIMAL("OPTIMAL"),
    GOOD("GOOD"),
    MODERATE("ECO DIP"),
    PUSHING("HIGH LOAD")
}

/** Adaptive ELM327 secondary-PID polling cadence matched to the visible tab. */
enum class ActiveTabMode {
    FULL_ADV,
    NORMAL,
    NAV_LIGHT
}

/** Decoded diagnostic trouble code (SAE J2012 format, e.g. P0300). */
data class DtcCode(
    val code: String,
    val description: String,
    val severity: DtcSeverity = DtcSeverity.WARNING,
    val isPending: Boolean = false
)

/** Live raw PID reading surfaced in the Diagnostics tab. */
data class RawPidEntry(
    val pid: String,
    val name: String,
    val valueDisplay: String,
    val rawHex: String
)

/** Editable vehicle configuration persisted via [Settings]. */
data class VehicleProfile(
    val vehicleName: String = "My Bike",
    val vehicleType: VehicleType = VehicleType.MOTORCYCLE,
    val totalGears: Int = 6,
    val hasPrnd: Boolean = false,
    val topRpm: Int = 12000,
    val amberRpm: Int = 9000,
    val redlineRpm: Int = 10500,
    val tankCapacityL: Float = 15.0f,
    val baselineKmL: Float = 28.0f,
    val coolantWarnC: Int = 105,
    val speedUnit: SpeedUnit = SpeedUnit.KMH,
    val fuelUnit: FuelUnit = FuelUnit.KM_L,
    val tempUnit: TempUnit = TempUnit.C,
    val gearRatiosCsv: String = "",
    val speedScale: Float = 1.0f,
    val speedOffsetKmh: Float = 0.0f,
    val throttleMinPct: Float = 0.0f,
    val throttleMaxPct: Float = 100.0f
) {
    /** Applies speedometer error calibration (returns 0 when stationary so 0 km/h never drifts). */
    fun calibrateSpeedKmh(rawSpeedKmh: Float): Float {
        if (!rawSpeedKmh.isFinite() || rawSpeedKmh <= 0.5f) return 0f
        return (rawSpeedKmh * speedScale + speedOffsetKmh).coerceAtLeast(0f)
    }

    /** Maps raw TPS percentage (e.g. 9.8% idle .. 85% WOT on Scram 411) cleanly to 0..100%. */
    fun calibrateThrottlePct(rawPct: Float): Float {
        if (!rawPct.isFinite()) return 0f
        val span = (throttleMaxPct - throttleMinPct).coerceAtLeast(1f)
        return (((rawPct - throttleMinPct) / span) * 100f).coerceIn(0f, 100f)
    }
    /** Returns validated, positive custom RPM/(km/h) ratios or an empty list if unconfigured. */
    fun parsedGearRatios(): List<Float> {
        if (gearRatiosCsv.isBlank()) return emptyList()
        return gearRatiosCsv
            .split(',')
            .mapNotNull { it.trim().toFloatOrNull() }
            .filter { it.isFinite() && it > 0f }
    }

    /** Returns sanitized bounds ensuring amber < redline <= topRpm and valid gear/tank limits. */
    fun normalized(): VehicleProfile {
        val safeTop = topRpm.coerceIn(3000, 20000)
        val safeRedline = redlineRpm.coerceIn(2000, safeTop)
        val safeAmber = amberRpm.coerceIn(1000, safeRedline)
        val safeGears = totalGears.coerceIn(1, 8)
        val safeTank = if (tankCapacityL.isFinite() && tankCapacityL > 0f) tankCapacityL.coerceIn(1f, 200f) else 15.0f
        val safeBaseline = if (baselineKmL.isFinite() && baselineKmL > 0f) baselineKmL.coerceIn(1f, 120f) else 28.0f
        val safeWarn = coolantWarnC.coerceIn(60, 150)
        val safeScale = if (speedScale.isFinite()) speedScale.coerceIn(0.50f, 1.50f) else 1.0f
        val safeOffset = if (speedOffsetKmh.isFinite()) speedOffsetKmh.coerceIn(-30f, 30f) else 0.0f
        val safeThrMin = if (throttleMinPct.isFinite()) throttleMinPct.coerceIn(0f, 60f) else 0.0f
        val safeThrMax = if (throttleMaxPct.isFinite()) throttleMaxPct.coerceIn(safeThrMin + 5f, 100f) else 100.0f
        return copy(
            vehicleName = vehicleName.trim().ifEmpty { "My Bike" },
            totalGears = safeGears,
            topRpm = safeTop,
            amberRpm = safeAmber,
            redlineRpm = safeRedline,
            tankCapacityL = safeTank,
            baselineKmL = safeBaseline,
            coolantWarnC = safeWarn,
            gearRatiosCsv = gearRatiosCsv.trim(),
            speedScale = safeScale,
            speedOffsetKmh = safeOffset,
            throttleMinPct = safeThrMin,
            throttleMaxPct = safeThrMax
        )
    }

    /** Persists every profile field into [Settings]. */
    fun saveToSettings(settings: Settings) {
        val clean = normalized()
        settings.bikeVehicleName = clean.vehicleName
        settings.bikeVehicleType = clean.vehicleType.id
        settings.bikeTotalGears = clean.totalGears
        settings.bikeHasPrnd = clean.hasPrnd
        settings.bikeTopRpm = clean.topRpm
        settings.bikeAmberRpm = clean.amberRpm
        settings.bikeRedlineRpm = clean.redlineRpm
        settings.bikeTankCapacityL = clean.tankCapacityL
        settings.bikeBaselineKmL = clean.baselineKmL
        settings.bikeCoolantWarnC = clean.coolantWarnC
        settings.bikeSpeedUnit = clean.speedUnit.id
        settings.bikeFuelUnit = clean.fuelUnit.id
        settings.bikeTempUnit = clean.tempUnit.id
        settings.bikeGearRatiosCsv = clean.gearRatiosCsv
        settings.bikeSpeedScale = clean.speedScale
        settings.bikeSpeedOffsetKmh = clean.speedOffsetKmh
        settings.bikeThrottleMinPct = clean.throttleMinPct
        settings.bikeThrottleMaxPct = clean.throttleMaxPct
    }

    companion object {
        fun defaultFor(type: VehicleType): VehicleProfile = when (type) {
            VehicleType.MOTORCYCLE -> VehicleProfile()
            VehicleType.CAR -> VehicleProfile(
                vehicleName = "My Car",
                vehicleType = VehicleType.CAR,
                totalGears = 6,
                hasPrnd = true,
                topRpm = 8000,
                amberRpm = 5800,
                redlineRpm = 6500,
                tankCapacityL = 50.0f,
                baselineKmL = 14.0f,
                coolantWarnC = 105
            )
            VehicleType.CUSTOM -> VehicleProfile(
                vehicleName = "Custom Vehicle",
                vehicleType = VehicleType.CUSTOM
            )
        }

        fun fromSettings(settings: Settings): VehicleProfile = VehicleProfile(
            vehicleName = settings.bikeVehicleName,
            vehicleType = VehicleType.fromId(settings.bikeVehicleType),
            totalGears = settings.bikeTotalGears,
            hasPrnd = settings.bikeHasPrnd,
            topRpm = settings.bikeTopRpm,
            amberRpm = settings.bikeAmberRpm,
            redlineRpm = settings.bikeRedlineRpm,
            tankCapacityL = settings.bikeTankCapacityL,
            baselineKmL = settings.bikeBaselineKmL,
            coolantWarnC = settings.bikeCoolantWarnC,
            speedUnit = SpeedUnit.fromId(settings.bikeSpeedUnit),
            fuelUnit = FuelUnit.fromId(settings.bikeFuelUnit),
            tempUnit = TempUnit.fromId(settings.bikeTempUnit),
            gearRatiosCsv = settings.bikeGearRatiosCsv,
            speedScale = settings.bikeSpeedScale,
            speedOffsetKmh = settings.bikeSpeedOffsetKmh,
            throttleMinPct = settings.bikeThrottleMinPct,
            throttleMaxPct = settings.bikeThrottleMaxPct
        ).normalized()
    }
}

/** Selectable telemetry items that can be toggled on the Advanced Cluster screen. */
enum class AdvancedPidItem(
    val id: String,
    val pidCode: String,
    val label: String,
    val isLive: Boolean
) {
    TIMING_ADVANCE("TIMING_ADVANCE", "010E", "TIMING ADV", true),
    STFT("STFT", "0106", "STFT", true),
    LTFT("LTFT", "0107", "LTFT", true),
    BARO_KPA("BARO_KPA", "0133", "BARO", true),
    ALTITUDE_M("ALTITUDE_M", "0133*", "ALTITUDE", true),
    ENGINE_RUN_TIME("ENGINE_RUN_TIME", "011F", "RUN TIME", true),
    FUEL_SYSTEM("FUEL_SYSTEM", "0103", "FUEL LOOP", true),
    CMD_LAMBDA("CMD_LAMBDA", "0144", "CMD AFR", true),
    WB_O2_LAMBDA("WB_O2_LAMBDA", "0124", "O₂ WIDE", true),
    ABS_LOAD("ABS_LOAD", "0143", "ABS LOAD", true),
    REL_THROTTLE("REL_THROTTLE", "0145", "REL THR", true),
    INJ_TIMING("INJ_TIMING", "015D", "INJ TIMING", true),
    EVAP_PURGE("EVAP_PURGE", "012E", "EVAP PURGE", true),
    NB_O2_S1("NB_O2_S1", "0114", "O₂ S1", true),
    CMD_THROTTLE("CMD_THROTTLE", "014C", "CMD THR", true),
    OIL_TEMP("OIL_TEMP", "015C", "OIL TEMP", true),
    MAP_KPA("MAP_KPA", "010B", "MAP", true),
    MAF_GPS("MAF_GPS", "0110", "MAF", true),
    INST_FUEL("INST_FUEL", "CALC", "INST FUEL", true),
    FUEL_USED("FUEL_USED", "CALC", "FUEL USED", true),
    DIST_SINCE_CLEAR("DIST_SINCE_CLEAR", "0131", "SINCE CLR", false),
    TIME_SINCE_CLEAR("TIME_SINCE_CLEAR", "014E", "TIME CLR", false),
    WARMUPS_SINCE_CLEAR("WARMUPS_SINCE_CLEAR", "0130", "WARMUPS", false),
    DIST_MIL_ON("DIST_MIL_ON", "0121", "MIL DIST", false),
    TIME_MIL_ON("TIME_MIL_ON", "014D", "MIL TIME", false),
    FUEL_TYPE("FUEL_TYPE", "0151", "FUEL TYPE", false),
    OBD_STANDARD("OBD_STANDARD", "011C", "OBD STD", false),
    SEC_AIR_STATUS("SEC_AIR_STATUS", "0112", "SEC AIR", false),
    O2_SENSORS("O2_SENSORS", "0113", "O₂ PRESENT", false),
    MONITOR_CYCLE("MONITOR_CYCLE", "0141", "CYCLE MON", false);

    companion object {
        const val SENTINEL_ALL = "__ALL__"
        const val SENTINEL_NONE = "__NONE__"

        fun decodeEnabled(csv: String?): Set<AdvancedPidItem> {
            val raw = csv?.trim().orEmpty()
            if (raw.isEmpty() || raw == SENTINEL_ALL) return entries.toSet()
            if (raw == SENTINEL_NONE) return emptySet()
            val ids = raw.split(',').map { it.trim() }.toSet()
            return entries.filter { it.id in ids }.toSet()
        }

        fun encodeEnabled(items: Set<AdvancedPidItem>): String = when {
            items.isEmpty() -> SENTINEL_NONE
            items.size == entries.size -> SENTINEL_ALL
            else -> items.joinToString(",") { it.id }
        }
    }
}

/** Extended ECU telemetry values surfaced on the Advanced Cluster screen. Null = unavailable. */
data class AdvancedTelemetry(
    val timingAdvanceDeg: Float? = null,
    val stftPct: Float? = null,
    val ltftPct: Float? = null,
    val baroKpa: Int? = null,
    val altitudeM: Int? = null,
    val runTimeSec: Int? = null,
    val fuelSystemStatus: String? = null,
    val commandedLambda: Float? = null,
    val widebandO2Lambda: Float? = null,
    val widebandO2VoltageV: Float? = null,
    val absLoadPct: Float? = null,
    val relThrottlePct: Float? = null,
    val injectionTimingDeg: Float? = null,
    val evapPurgePct: Float? = null,
    val narrowbandO2VoltageV: Float? = null,
    val narrowbandO2TrimPct: Float? = null,
    val cmdThrottlePct: Float? = null,
    val oilTempC: Int? = null,
    val mapKpa: Int? = null,
    val distSinceClearKm: Int? = null,
    val timeSinceClearMin: Int? = null,
    val warmupsSinceClear: Int? = null,
    val distMilOnKm: Int? = null,
    val timeMilOnMin: Int? = null,
    val fuelTypeLabel: String? = null,
    val obdStandardLabel: String? = null,
    val secAirStatusHex: String? = null,
    val o2SensorsHex: String? = null,
    val monitorCycleLabel: String? = null
)

/** Immutable snapshot of live vehicle telemetry emitted to the dashboard UI. */
data class BikeTelemetry(
    val rpm: Int = 0,
    val speedKmh: Float = 0f,
    val rawSpeedKmh: Float = 0f,
    val gearNumber: Int = 0,
    val gearLabel: String = "N",
    val coolantTempC: Int = 0,
    val avgFuelKmL: Float = 0f,
    val instantFuelKmL: Float = 0f,
    val tripFuelUsedL: Float = 0f,
    val estimatedRangeKm: Int = 0,
    val throttlePct: Float = 0f,
    val rawThrottlePct: Float = 0f,
    val batteryVoltageV: Float = 0f,
    val engineLoadPct: Float = 0f,
    val intakeTempC: Int = 0,
    val mafGps: Float = 0f,
    val tripDistanceKm: Float = 0f,
    val trip2DistanceKm: Float = 0f,
    val odometerKm: Float = 0f,
    val maxRpm: Int = 0,
    val maxSpeedKmh: Int = 0,
    val peakTempC: Int = 0,
    val sessionElapsedSec: Long = 0L,
    val connectionState: ObdConnectionState = ObdConnectionState.DISCONNECTED,
    val connectionMessage: String = "Disconnected",
    val milOn: Boolean = false,
    val supportedPids: Set<String> = emptySet(),
    val rawPids: List<RawPidEntry> = emptyList(),
    val dtcCodes: List<DtcCode> = emptyList(),
    val demoFaultActive: Boolean = false,
    val rideScore: Float = 10.0f,
    val advanced: AdvancedTelemetry = AdvancedTelemetry(),
    val freezeFrame: FreezeFrameSnapshot? = null,
    val elevGainM: Int = 0,
    val slopePct: Float = 0f,
    val best0to60Sec: Float = 0f,
    val best0to100Sec: Float = 0f,
    val best40to80Sec: Float = 0f,
    val last0to60Sec: Float = 0f,
    val last0to100Sec: Float = 0f,
    val last40to80Sec: Float = 0f,
    val imu: ImuSnapshot = ImuSnapshot(),
    val warmUp: WarmUpStatus = WarmUpStatus(WarmUpStage.OFF, "OFF", 0),
    val safetyAlert: ShiftAlertLevel = ShiftAlertLevel.NONE,
    val healthVerdict: HealthVerdict = HealthVerdict(HealthSeverity.INFO, "Waiting for ECU", ""),
    val fuelTrimStatus: FuelTrimStatus = FuelTrimStatus.UNKNOWN,
    val fuelTrimSummary: String = "--",
    val crankMinVolt: Float = 0f,
    val crankWeak: Boolean = false,
    val effectiveAmberRpm: Int = 0,
    val effectiveRedlineRpm: Int = 0,
    val coldRedlineActive: Boolean = false,
    val ecoPct: Int = 0,
    val ecoState: EcoState = EcoState.STANDBY,
    val ecoHint: String = "STANDBY"
)
