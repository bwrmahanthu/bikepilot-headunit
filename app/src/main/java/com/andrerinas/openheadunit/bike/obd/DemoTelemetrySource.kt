package com.andrerinas.openheadunit.bike.obd

import com.andrerinas.openheadunit.bike.model.AdvancedTelemetry
import com.andrerinas.openheadunit.bike.model.BikeCalculations
import com.andrerinas.openheadunit.bike.model.DtcCode
import com.andrerinas.openheadunit.bike.model.DtcDictionary
import com.andrerinas.openheadunit.bike.model.RawPidEntry
import com.andrerinas.openheadunit.bike.model.VehicleProfile
import java.util.Locale
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

/** Raw frame emitted by [DemoTelemetrySource] at ~15 Hz. */
data class DemoFrame(
    val rpm: Int,
    val speedKmh: Float,
    val gear: Int,
    val coolantTempC: Int,
    val throttlePct: Float,
    val batteryVoltageV: Float,
    val engineLoadPct: Float,
    val intakeTempC: Int,
    val mafGps: Float,
    val demoFaultActive: Boolean,
    val dtcCodes: List<DtcCode>,
    val milOn: Boolean,
    val rawPids: List<RawPidEntry>,
    val supportedPids: Set<String>,
    val advanced: AdvancedTelemetry = AdvancedTelemetry()
)

/**
 * Pure-Kotlin smooth motorcycle ride simulator for testing & offline demo mode.
 * Cycles through: idle -> accelerate gears 1..topGear -> highway cruise -> decel with rev-match -> loop.
 * Avoids heavy allocations on every 66 ms tick.
 */
class DemoTelemetrySource {

    companion object {
        const val TICK_INTERVAL_MS = 66L // ~15 Hz
        private const val LOOP_DURATION_SEC = 48.0

        val SUPPORTED_PIDS: Set<String> = setOf(
            "01", "04", "05", "0B", "0C", "0D", "0F", "10", "11", "42"
        )

        private val DEMO_FAULT_CODES: List<DtcCode> = listOf(
            DtcDictionary.decode("P0171", isPending = false),
            DtcDictionary.decode("P0300", isPending = false),
            DtcDictionary.decode("P0122", isPending = true)
        )
    }

    @Volatile
    var demoFaultActive: Boolean = false
        private set

    private var elapsedSec = 0.0
    private var currentRpm = 1350f
    private var currentSpeedKmh = 0f
    private var currentThrottle = 2f
    private var coolantTempC = 42f
    private var avgMaf = 2.8f
    private var tickCounter = 0

    // Reused raw PID entries list refreshed periodically to cut GC pressure on 1.8 GB RAM devices.
    private var cachedRawPids: List<RawPidEntry> = emptyList()

    fun setDemoFault(enabled: Boolean) {
        demoFaultActive = enabled
    }

    fun reset() {
        elapsedSec = 0.0
        currentRpm = 1350f
        currentSpeedKmh = 0f
        currentThrottle = 2f
        coolantTempC = 42f
        avgMaf = 2.8f
        tickCounter = 0
        cachedRawPids = emptyList()
    }

    /** Advances the simulation by [dtSec] seconds and returns the next [DemoFrame]. */
    fun step(dtSec: Double, profile: VehicleProfile): DemoFrame {
        val safeDt = dtSec.coerceIn(0.0, 0.5)
        elapsedSec += safeDt
        val cycleT = elapsedSec % LOOP_DURATION_SEC

        val ratios = BikeCalculations.resolveGearRatios(profile)
        val topGear = ratios.size
        val topRpm = profile.topRpm.coerceIn(3000, 20000).toFloat()
        val shiftRpm = (profile.amberRpm.coerceIn(2500, topRpm.toInt()) * 0.92f).coerceAtLeast(3500f)
        val idleRpm = if (profile.topRpm <= 8500) 850f else 1350f

        val targetSpeed: Float
        val targetThrottle: Float
        var activeGear = 0
        var revMatchSpike = 0f

        when {
            // Phase 1: Warm idle with gentle throttle blip (0..6s)
            cycleT < 6.0 -> {
                targetSpeed = 0f
                val blip = if (cycleT in 3.2..4.1) {
                    (sin((cycleT - 3.2) / 0.9 * PI) * 28.0).toFloat()
                } else 0f
                targetThrottle = 2f + blip
                activeGear = 0
                revMatchSpike = blip * 95f
            }
            // Phase 2: Brisk acceleration through gears 1..topGear (6..24s)
            cycleT < 24.0 -> {
                val p = ((cycleT - 6.0) / 18.0).toFloat()
                val peakCruise = (shiftRpm / ratios.last()).coerceIn(65f, 150f)
                targetSpeed = peakCruise * (p * p * 0.35f + p * 0.65f)
                targetThrottle = 48f + (sin(p * PI) * 34.0).toFloat()
                activeGear = pickAccelGear(targetSpeed, ratios, shiftRpm)
            }
            // Phase 3: Realistic top-gear cruise (~68..102 km/h) with aero-drag throttle scaling (24..36s)
            cycleT < 36.0 -> {
                val p = cycleT - 24.0
                val sweetCruise = (shiftRpm / ratios.last()).coerceIn(65f, 150f) * 0.72f
                targetSpeed = sweetCruise + (sin(p * 0.7) * 16.0).toFloat()
                // Approximate quadratic aero drag so 70 km/h sits ~24% and 100+ km/h climbs to ~58-68%
                val dragThr = 10f + (targetSpeed * targetSpeed) * 0.0046f
                targetThrottle = dragThr.coerceIn(18f, 76f)
                activeGear = topGear
            }
            // Phase 4: Engine-braking deceleration with downshift rev-matches (36..48s)
            else -> {
                val p = ((cycleT - 36.0) / 12.0).toFloat()
                val cruiseStart = (shiftRpm / ratios.last()).coerceIn(65f, 150f) * 0.78f
                targetSpeed = (cruiseStart * (1f - p * 1.12f)).coerceAtLeast(0f)
                activeGear = if (targetSpeed < 4f) 0 else pickAccelGear(targetSpeed, ratios, shiftRpm * 0.78f)
                // Brief rev-match blips at downshift moments.
                val blipPhase = (cycleT - 36.0) % 2.4
                val blip = if (targetSpeed > 15f && blipPhase in 0.8..1.25) {
                    (sin((blipPhase - 0.8) / 0.45 * PI) * 26.0).toFloat()
                } else 0f
                targetThrottle = 3f + blip
                revMatchSpike = blip * 65f
            }
        }

        // Smooth first-order inertia so gauges sweep naturally.
        val speedAlpha = (safeDt * 2.8).toFloat().coerceIn(0f, 1f)
        currentSpeedKmh += (targetSpeed - currentSpeedKmh) * speedAlpha
        if (currentSpeedKmh < 0.4f && targetSpeed == 0f) currentSpeedKmh = 0f

        val throttleAlpha = (safeDt * 5.0).toFloat().coerceIn(0f, 1f)
        currentThrottle += (targetThrottle - currentThrottle) * throttleAlpha

        val targetRpm = if (activeGear == 0 || currentSpeedKmh < 2.5f) {
            idleRpm + (sin(elapsedSec * 5.5) * 45.0).toFloat() + revMatchSpike
        } else {
            val gearRatio = ratios[(activeGear - 1).coerceIn(0, ratios.lastIndex)]
            (currentSpeedKmh * gearRatio + revMatchSpike).coerceIn(idleRpm, topRpm * 0.96f)
        }
        // Keep simulated RPM tightly mechanically coupled to gear × wheel speed (no fake ratio lag).
        val rpmAlpha = (safeDt * 18.0).toFloat().coerceIn(0f, 1f)
        currentRpm += (targetRpm - currentRpm) * rpmAlpha

        // Realistic coolant warm-up curve: 42°C -> ~92°C asymptotically (shows dynamic cold redline initially).
        val targetTemp = 91.5f + (sin(elapsedSec * 0.25) * 1.5).toFloat()
        val warmRate = if (coolantTempC < 65f) 0.055 else if (coolantTempC < 75f) 0.075 else 0.045
        coolantTempC += ((targetTemp - coolantTempC) * (safeDt * warmRate).toFloat())

        val rpmInt = currentRpm.roundToInt().coerceIn(0, profile.topRpm)
        val loadPct = ((currentThrottle * 0.78f) + (rpmInt / topRpm) * 24f).coerceIn(10f, 99f)
        val intakeTemp = (27f + (coolantTempC - 30f) * 0.14f).roundToInt()
        val voltage = if (rpmInt > 1800) {
            14.1f + (sin(elapsedSec * 0.8) * 0.12).toFloat()
        } else {
            13.6f + (sin(elapsedSec * 0.8) * 0.1).toFloat()
        }

        // Fuel-calibrated MAF estimate factoring speed aero drag so high speeds burn realistically more fuel.
        val targetMaf = if (currentSpeedKmh < 2f) {
            1.6f + (rpmInt / 1000f) * 0.35f
        } else {
            val baseKmL = BikeCalculations.estimateFuelKmL(currentSpeedKmh, 0f, currentThrottle, profile.baselineKmL)
            val aeroPenalty = if (currentSpeedKmh > 78f) (1f + ((currentSpeedKmh - 78f) / 42f) * 0.55f) else 1f
            val fuelKmL = (baseKmL / aeroPenalty).coerceAtLeast(8f)
            val litersPerHour = currentSpeedKmh / fuelKmL
            ((litersPerHour * 14.7f * 740f) / 3600f).coerceIn(1.5f, 80f)
        }
        avgMaf += (targetMaf - avgMaf) * (safeDt * 3.0).toFloat().coerceIn(0f, 1f)

        val faultOn = demoFaultActive
        val dtcs = if (faultOn) DEMO_FAULT_CODES else emptyList()

        // Rebuild formatted raw PID strings at ~3 Hz instead of every 66 ms frame.
        if (tickCounter % 5 == 0 || cachedRawPids.isEmpty()) {
            cachedRawPids = buildRawPids(
                rpm = rpmInt,
                speed = currentSpeedKmh.roundToInt(),
                coolant = coolantTempC.roundToInt(),
                throttle = currentThrottle,
                load = loadPct,
                intake = intakeTemp,
                maf = avgMaf,
                voltage = voltage
            )
        }
        tickCounter++

        val demoAdv = AdvancedTelemetry(
            timingAdvanceDeg = 12f + (sin(elapsedSec * 0.7) * 8.0).toFloat(),
            stftPct = (sin(elapsedSec * 1.1) * 2.8).toFloat(),
            ltftPct = (1.6 + sin(elapsedSec * 0.14) * 0.7).toFloat(),
            baroKpa = 99,
            altitudeM = BikeCalculations.estimateAltitudeMeters(99),
            runTimeSec = elapsedSec.toInt(),
            fuelSystemStatus = if (coolantTempC >= 55f) "Closed Loop" else "Open Loop",
            commandedLambda = if (currentThrottle > 70f) 0.90f else 1.00f,
            widebandO2Lambda = if (currentThrottle > 70f) 0.91f else 1.00f,
            widebandO2VoltageV = 4.98f,
            absLoadPct = (loadPct * 0.92f).coerceIn(0f, 100f),
            relThrottlePct = (currentThrottle - 2f).coerceAtLeast(0f),
            injectionTimingDeg = (sin(elapsedSec * 0.5) * 3.0).toFloat(),
            evapPurgePct = if (coolantTempC > 65f) 18.0f else 0.0f,
            narrowbandO2VoltageV = 0.45f + (sin(elapsedSec * 2.0) * 0.35).toFloat(),
            narrowbandO2TrimPct = 0.0f,
            cmdThrottlePct = currentThrottle.coerceIn(0f, 100f),
            oilTempC = (coolantTempC + 6f).roundToInt(),
            mapKpa = (34f + currentThrottle * 0.65f).roundToInt().coerceIn(25, 101),
            distSinceClearKm = 5886,
            timeSinceClearMin = 9008,
            warmupsSinceClear = 255,
            distMilOnKm = 0,
            timeMilOnMin = 0,
            fuelTypeLabel = "Petrol",
            obdStandardLabel = "EOBD/OBD-II",
            secAirStatusHex = "0x04",
            o2SensorsHex = "0x01",
            monitorCycleLabel = "Ready"
        )

        return DemoFrame(
            rpm = rpmInt,
            speedKmh = currentSpeedKmh,
            gear = activeGear,
            coolantTempC = coolantTempC.roundToInt(),
            throttlePct = currentThrottle.coerceIn(0f, 100f),
            batteryVoltageV = voltage,
            engineLoadPct = loadPct,
            intakeTempC = intakeTemp,
            mafGps = avgMaf,
            demoFaultActive = faultOn,
            dtcCodes = dtcs,
            milOn = faultOn,
            rawPids = cachedRawPids,
            supportedPids = SUPPORTED_PIDS,
            advanced = demoAdv
        )
    }

    private fun pickAccelGear(speedKmh: Float, ratios: List<Float>, shiftRpm: Float): Int {
        if (speedKmh < 3.5f) return 0
        for (i in ratios.indices) {
            if (speedKmh * ratios[i] <= shiftRpm) return i + 1
        }
        return ratios.size
    }

    private fun buildRawPids(
        rpm: Int,
        speed: Int,
        coolant: Int,
        throttle: Float,
        load: Float,
        intake: Int,
        maf: Float,
        voltage: Float
    ): List<RawPidEntry> {
        val rpmVal = rpm * 4
        val thrByte = ((throttle / 100f) * 255f).roundToInt().coerceIn(0, 255)
        val loadByte = ((load / 100f) * 255f).roundToInt().coerceIn(0, 255)
        val mafVal = (maf * 100f).roundToInt().coerceIn(0, 65535)
        val voltMv = (voltage * 1000f).roundToInt().coerceIn(0, 65535)
        return listOf(
            RawPidEntry("010C", "Engine RPM", "$rpm rpm", String.format(Locale.US, "41 0C %02X %02X", (rpmVal shr 8) and 0xFF, rpmVal and 0xFF)),
            RawPidEntry("010D", "Vehicle Speed", "$speed km/h", String.format(Locale.US, "41 0D %02X", speed.coerceIn(0, 255))),
            RawPidEntry("0105", "Coolant Temp", "$coolant °C", String.format(Locale.US, "41 05 %02X", (coolant + 40).coerceIn(0, 255))),
            RawPidEntry("0111", "Throttle Pos", String.format(Locale.US, "%.1f%%", throttle), String.format(Locale.US, "41 11 %02X", thrByte)),
            RawPidEntry("0104", "Engine Load", String.format(Locale.US, "%.1f%%", load), String.format(Locale.US, "41 04 %02X", loadByte)),
            RawPidEntry("010F", "Intake Temp", "$intake °C", String.format(Locale.US, "41 0F %02X", (intake + 40).coerceIn(0, 255))),
            RawPidEntry("0110", "MAF Airflow", String.format(Locale.US, "%.2f g/s", maf), String.format(Locale.US, "41 10 %02X %02X", (mafVal shr 8) and 0xFF, mafVal and 0xFF)),
            RawPidEntry("0142", "Module Voltage", String.format(Locale.US, "%.1f V", voltage), String.format(Locale.US, "41 42 %02X %02X", (voltMv shr 8) and 0xFF, voltMv and 0xFF))
        )
    }
}
