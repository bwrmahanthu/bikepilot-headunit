package com.andrerinas.openheadunit.bike.model

import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Pure-Kotlin calculations for gear estimation, fuel economy, range, and display formatting.
 * Zero Android dependencies so every function runs directly in plain JVM unit tests.
 */
object BikeCalculations {

    private const val KMH_TO_MPH = 0.621371f
    private const val KML_TO_US_MPG = 2.3521458f
    private const val STOICH_AIR_FUEL_GASOLINE = 14.7f
    private const val GASOLINE_GRAMS_PER_LITER = 745f
    private const val GEAR_HYSTERESIS_FACTOR = 0.06f
    private const val GEAR_MAX_LOG_ERROR = 0.145f // ~±15.6% max deviation around nearest ratio
    private const val GEAR_HOLD_MAX_LOG_ERROR = 0.20f

    // Royal Enfield Scram 411 factory RPM/(km/h) ratios:
    // Primary 2.312 * Final (38/15 = 2.533) * [2.916, 1.833, 1.428, 1.173, 1.000] / loaded 120/90-17 (2.005 m).
    val SCRAM_411_FIVE_SPEED_RATIOS = listOf(142.0f, 89.3f, 69.5f, 57.1f, 48.7f)

    // Typical 6-speed motorcycle RPM per km/h ratios (e.g. 300-650cc class).
    private val SIX_SPEED_RATIOS = listOf(180f, 125f, 95f, 76f, 64f, 55f)

    /**
     * Generates realistic descending RPM/(km/h) ratios for a gearbox of [totalGears] speeds.
     * For 5 gears, returns exact Royal Enfield Scram 411 ratios `[142.0, 89.3, 69.5, 57.1, 48.7]`.
     */
    fun defaultGearRatios(totalGears: Int): List<Float> {
        val count = totalGears.coerceIn(1, 8)
        if (count == 5) return SCRAM_411_FIVE_SPEED_RATIOS
        if (count == 6) return SIX_SPEED_RATIOS
        if (count == 1) return listOf(80f)
        val first = 180f
        val last = when {
            count <= 4 -> 66f
            else -> 50f
        }
        val step = Math.pow((last / first).toDouble(), 1.0 / (count - 1)).toFloat()
        return List(count) { idx ->
            var r = first
            repeat(idx) { r *= step }
            r
        }
    }

    /** Resolves custom gear ratios from [profile], falling back to defaults of matching size. */
    fun resolveGearRatios(profile: VehicleProfile): List<Float> {
        val gears = profile.totalGears.coerceIn(1, 8)
        val custom = profile.parsedGearRatios()
        return if (custom.size == gears) {
            custom.sortedDescending()
        } else {
            defaultGearRatios(gears)
        }
    }

    /**
     * Estimates current gear (`0` = Neutral, `1..totalGears`) from RPM and RAW wheel speed using
     * symmetric logarithmic ratio matching and clutch/coasting protection.
     */
    fun estimateGear(
        rpm: Int,
        speedKmh: Float,
        profile: VehicleProfile,
        previousGear: Int = 0
    ): Int {
        val ratios = resolveGearRatios(profile)
        val maxGear = ratios.size
        val heldGear = if (previousGear in 1..maxGear) previousGear else 0

        // Show Neutral strictly when the bike is actually stopped (0 km/h).
        if (speedKmh <= 0.1f) return 0
        // While rolling with clutch pulled / very slow / low RPM, hold the last engaged gear.
        if (speedKmh < 4.0f || rpm < 800) return heldGear

        val observed = rpm.toFloat() / speedKmh

        // Clutch-in / coasting protection: ratio far outside 1st..top band holds previous gear while moving.
        if (observed < ratios.last() * 0.78f || observed > ratios.first() * 1.25f) {
            return heldGear
        }

        var bestGear = 1
        var bestLogErr = Float.MAX_VALUE
        for (i in ratios.indices) {
            val err = abs(ln((observed / ratios[i]).toDouble())).toFloat()
            if (err < bestLogErr) {
                bestLogErr = err
                bestGear = i + 1
            }
        }

        // Reject ambiguous between-gear / slipping clutch readings while moving by holding last gear.
        if (bestLogErr > GEAR_MAX_LOG_ERROR) {
            return heldGear
        }

        // Apply symmetric hysteresis around previousGear to eliminate flicker.
        if (previousGear in 1..maxGear && bestGear != previousGear) {
            val prevLogErr = abs(ln((observed / ratios[previousGear - 1]).toDouble())).toFloat()
            if (prevLogErr <= bestLogErr + GEAR_HYSTERESIS_FACTOR && prevLogErr <= GEAR_HOLD_MAX_LOG_ERROR) {
                return previousGear
            }
        }

        return bestGear
    }

    /** Formats a gear number into its display label (`"N"`, `"1".."6"`, or `"P"/"R"/"N"/"D"`). */
    fun gearLabel(gear: Int, profile: VehicleProfile): String {
        if (profile.hasPrnd) {
            return when {
                gear == -2 -> "P"
                gear == -1 -> "R"
                gear == 0 -> "N"
                else -> "D"
            }
        }
        return when {
            gear <= 0 -> "N"
            else -> gear.coerceAtMost(profile.totalGears.coerceIn(1, 8)).toString()
        }
    }

    /**
     * Estimates instantaneous fuel economy in km/L.
     * Uses MAF (g/s) when available (> 0.2 g/s), otherwise falls back to throttle & baseline.
     */
    fun estimateFuelKmL(
        speedKmh: Float,
        mafGps: Float,
        throttlePct: Float,
        baselineKmL: Float
    ): Float {
        val safeBaseline = if (baselineKmL.isFinite() && baselineKmL > 0f) baselineKmL else 28.0f
        if (speedKmh < 2.0f) return 0f

        val kmL = if (mafGps.isFinite() && mafGps > 0.2f) {
            // liters/hour = (mafGps * 3600) / (AFR * fuelDensity g/L)
            val litersPerHour = (mafGps * 3600f) / (STOICH_AIR_FUEL_GASOLINE * GASOLINE_GRAMS_PER_LITER)
            if (litersPerHour > 0.05f) speedKmh / litersPerHour else safeBaseline
        } else {
            val t = throttlePct.coerceIn(0f, 100f)
            when {
                t < 3f -> safeBaseline * 1.9f // Engine braking / fuel cut coasting
                else -> {
                    // Around ~25% throttle ~= baseline economy; heavy throttle lowers km/L.
                    val multiplier = 1.45f - (t / 100f) * 1.10f
                    safeBaseline * multiplier.coerceIn(0.30f, 1.50f)
                }
            }
        }
        return kmL.coerceIn(0f, 99.9f)
    }

    /**
     * Exact instantaneous fuel flow rate in liters/hour using MAF (g/s), commanded Lambda (0144),
     * and STFT/LTFT fuel trims (0106/0107). Returns real idle fuel burn even when stationary.
     */
    fun estimateFuelFlowLph(
        mafGps: Float,
        speedKmh: Float,
        throttlePct: Float,
        baselineKmL: Float,
        cmdLambda: Float? = null,
        stftPct: Float? = null,
        ltftPct: Float? = null,
        correctionFactor: Float = 1.0f
    ): Float {
        val corr = if (correctionFactor.isFinite()) correctionFactor.coerceIn(0.6f, 1.5f) else 1.0f
        if (mafGps.isFinite() && mafGps > 0.08f) {
            val effLambda = (cmdLambda ?: 1.0f).let { if (it.isFinite()) it.coerceIn(0.70f, 1.35f) else 1.0f }
            val totalTrimPct = ((stftPct ?: 0f) + (ltftPct ?: 0f)).let { if (it.isFinite()) it.coerceIn(-30f, 35f) else 0f }
            val trimMultiplier = 1f + (totalTrimPct / 100f)
            val fuelGramsPerSec = (mafGps / (STOICH_AIR_FUEL_GASOLINE * effLambda)) * trimMultiplier
            return (((fuelGramsPerSec * 3600f) / GASOLINE_GRAMS_PER_LITER) * corr).coerceIn(0f, 25f)
        }
        // Fallback when MAF is missing: throttle-based estimate while moving, small idle burn when stopped.
        val safeBaseline = if (baselineKmL.isFinite() && baselineKmL > 0f) baselineKmL else 28.0f
        if (speedKmh < 2.0f) return (0.35f * corr).coerceIn(0f, 25f)
        val estKmL = estimateFuelKmL(speedKmh, 0f, throttlePct, safeBaseline)
        return if (estKmL > 0.5f) ((speedKmh / estKmL) * corr).coerceIn(0f, 25f) else (0.35f * corr).coerceIn(0f, 25f)
    }

    /**
     * Cumulative fuel economy (`distanceKm / fuelUsedL`) for the dedicated AVG FUEL accumulator.
     * Returns `0f` until both distance and fuel have crossed the minimum meaningful sample, so the
     * UI can show `--` after an AVG reset instead of inventing an EMA/baseline value.
     */
    fun cumulativeAvgKmL(distanceKm: Float, fuelUsedL: Float): Float {
        if (!distanceKm.isFinite() || !fuelUsedL.isFinite()) return 0f
        if (distanceKm < 0.05f || fuelUsedL < 0.002f) return 0f
        return (distanceKm / fuelUsedL).coerceIn(1.0f, 99.9f)
    }

    /**
     * Calculates cumulative exact trip fuel economy (`totalDistanceKm / totalFuelUsedL`) when
     * sufficient real trip data has accumulated; falls back smoothly otherwise.
     */
    fun exactTripAvgKmL(
        tripDistanceKm: Float,
        tripFuelUsedL: Float,
        instantKmL: Float,
        baselineKmL: Float
    ): Float {
        if (tripDistanceKm.isFinite() && tripFuelUsedL.isFinite() && tripDistanceKm >= 0.05f && tripFuelUsedL >= 0.002f) {
            return (tripDistanceKm / tripFuelUsedL).coerceIn(1.0f, 99.9f)
        }
        if (instantKmL.isFinite() && instantKmL > 1f) return instantKmL.coerceIn(1.0f, 99.9f)
        return if (baselineKmL.isFinite() && baselineKmL > 0f) baselineKmL else 28.0f
    }

    /** Estimates elevation in meters from barometric pressure (kPa) using the ISA formula. */
    fun estimateAltitudeMeters(baroKpa: Int?): Int? {
        if (baroKpa == null || baroKpa !in 30..115) return null
        val ratio = baroKpa.toDouble() / 101.325
        return (44330.0 * (1.0 - Math.pow(ratio, 1.0 / 5.255))).roundToInt()
    }

    /** Decodes Mode 01 PID 03 fuel system status byte A. */
    fun decodeFuelSystemStatus(code: Int?): String? = when (code) {
        null -> null
        0x01 -> "Open Loop"
        0x02 -> "Closed Loop"
        0x04 -> "Open (Load)"
        0x08 -> "Open (Fault)"
        0x10 -> "Closed (Flt)"
        else -> String.format(Locale.US, "0x%02X", code and 0xFF)
    }

    /** Decodes Mode 01 PID 51 fuel type byte. */
    fun decodeFuelType(code: Int?): String? = when (code) {
        null -> null
        1 -> "Petrol"
        2 -> "Methanol"
        3 -> "Ethanol"
        4 -> "Diesel"
        5 -> "LPG"
        6 -> "CNG"
        17 -> "Bifuel Gas"
        else -> "Type $code"
    }

    /** Decodes Mode 01 PID 1C OBD compliance standard byte. */
    fun decodeObdStandard(code: Int?): String? = when (code) {
        null -> null
        1 -> "OBD-II CARB"
        2 -> "OBD EPA"
        3 -> "OBD + OBD-II"
        6 -> "EOBD"
        7 -> "EOBD/OBD-II"
        9 -> "EOBD/JOBD"
        else -> "STD $code"
    }

    /** Formats engine run time in seconds as `mm:ss` or `h:mm:ss`. */
    fun formatRunTime(totalSec: Int?): String {
        if (totalSec == null || totalSec < 0) return "--"
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    /** Estimates remaining range in km from average economy, tank capacity, and trip distance. */
    fun estimateRangeKm(avgFuelKmL: Float, tankCapacityL: Float, tripKm: Float): Int {
        if (!avgFuelKmL.isFinite() || avgFuelKmL <= 0f) return 0
        if (!tankCapacityL.isFinite() || tankCapacityL <= 0f) return 0
        val safeTrip = if (tripKm.isFinite() && tripKm > 0f) tripKm else 0f
        val usedLiters = safeTrip / avgFuelKmL
        val remainingLiters = (tankCapacityL - usedLiters).coerceAtLeast(0f)
        return (remainingLiters * avgFuelKmL).roundToInt().coerceAtLeast(0)
    }

    fun convertSpeed(speedKmh: Float, unit: SpeedUnit): Float =
        if (unit == SpeedUnit.MPH) speedKmh * KMH_TO_MPH else speedKmh

    fun convertTemp(tempC: Int, unit: TempUnit): Int =
        if (unit == TempUnit.F) ((tempC * 9f / 5f) + 32f).roundToInt() else tempC

    fun convertFuel(kmL: Float, unit: FuelUnit): Float {
        if (!kmL.isFinite() || kmL <= 0f) return 0f
        return when (unit) {
            FuelUnit.KM_L -> kmL
            FuelUnit.L_100KM -> 100f / kmL
            FuelUnit.MPG -> kmL * KML_TO_US_MPG
        }
    }

    fun formatSpeed(speedKmh: Float, unit: SpeedUnit): String =
        convertSpeed(speedKmh.coerceAtLeast(0f), unit).roundToInt().toString()

    fun formatTemp(tempC: Int, unit: TempUnit): String =
        "${convertTemp(tempC, unit)}${tempUnitLabel(unit)}"

    fun formatFuel(kmL: Float, unit: FuelUnit): String {
        val converted = convertFuel(kmL, unit)
        return if (converted <= 0f) "--" else String.format(Locale.US, "%.1f", converted)
    }

    fun formatDistance(distanceKm: Float, speedUnit: SpeedUnit): String {
        val value = convertSpeed(distanceKm.coerceAtLeast(0f), speedUnit)
        return String.format(Locale.US, "%.1f", value)
    }

    fun formatRange(rangeKm: Int, speedUnit: SpeedUnit): String {
        val value = convertSpeed(rangeKm.coerceAtLeast(0).toFloat(), speedUnit).roundToInt()
        val suffix = if (speedUnit == SpeedUnit.MPH) "mi" else "km"
        return "$value $suffix"
    }

    fun speedUnitLabel(unit: SpeedUnit): String = unit.label
    fun tempUnitLabel(unit: TempUnit): String = unit.label
    fun fuelUnitLabel(unit: FuelUnit): String = unit.label
}
