package com.andrerinas.openheadunit.bike.model

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure-Kotlin calculations for gear estimation, fuel economy, range, and display formatting.
 * Zero Android dependencies so every function runs directly in plain JVM unit tests.
 */
object BikeCalculations {

    private const val KMH_TO_MPH = 0.621371f
    private const val KML_TO_US_MPG = 2.3521458f
    private const val STOICH_AIR_FUEL_GASOLINE = 14.7f
    private const val GASOLINE_GRAMS_PER_LITER = 740f
    private const val GEAR_HYSTERESIS_FACTOR = 0.10f

    // Typical 6-speed motorcycle RPM per km/h ratios (e.g. 300-650cc class).
    private val SIX_SPEED_RATIOS = listOf(180f, 125f, 95f, 76f, 64f, 55f)

    /**
     * Generates realistic descending RPM/(km/h) ratios for a gearbox of [totalGears] speeds.
     * For 6 gears, returns standard motorcycle ratios `[180, 125, 95, 76, 64, 55]`.
     */
    fun defaultGearRatios(totalGears: Int): List<Float> {
        val count = totalGears.coerceIn(1, 8)
        if (count == 6) return SIX_SPEED_RATIOS
        if (count == 1) return listOf(80f)
        val first = 180f
        val last = when {
            count <= 4 -> 66f
            count == 5 -> 60f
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
     * Estimates current gear (`0` = Neutral, `1..totalGears`) from RPM and speed using
     * hysteresis around [previousGear] to prevent rapid flicker during coasting or shifts.
     */
    fun estimateGear(
        rpm: Int,
        speedKmh: Float,
        profile: VehicleProfile,
        previousGear: Int = 0
    ): Int {
        if (speedKmh < 3.5f || rpm < 700) return 0

        val ratios = resolveGearRatios(profile)
        val observed = rpm.toFloat() / speedKmh
        val maxGear = ratios.size

        // Clutch-in / coasting protection: ratio way below top gear or way above 1st gear.
        if (observed < ratios.last() * 0.55f || observed > ratios.first() * 1.45f) {
            return if (previousGear in 1..maxGear && speedKmh >= 5f) previousGear else 0
        }

        var bestGear = 1
        var bestError = Float.MAX_VALUE
        for (i in ratios.indices) {
            val err = abs(observed - ratios[i]) / ratios[i]
            if (err < bestError) {
                bestError = err
                bestGear = i + 1
            }
        }

        // Apply hysteresis: stay in previousGear unless bestGear is meaningfully closer.
        if (previousGear in 1..maxGear && bestGear != previousGear) {
            val prevRatio = ratios[previousGear - 1]
            val prevError = abs(observed - prevRatio) / prevRatio
            if (prevError <= bestError + GEAR_HYSTERESIS_FACTOR && prevError <= 0.25f) {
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
