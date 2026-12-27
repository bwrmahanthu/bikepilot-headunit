package com.andrerinas.openheadunit.bike.model

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

enum class HealthSeverity { OK, INFO, WARN, CRIT }

data class HealthVerdict(
    val severity: HealthSeverity,
    val title: String,
    val detail: String
)

enum class WarmUpStage { OFF, COLD, WARMING, READY }

data class WarmUpStatus(
    val stage: WarmUpStage,
    val label: String,
    val progressPct: Int
)

enum class ShiftAlertLevel { NONE, AMBER, RED, OVER_TEMP, LOW_VOLT }

data class EffectiveRedline(
    val amberRpm: Int,
    val redlineRpm: Int,
    val coldRedlineActive: Boolean
)

data class FreezeFrameSnapshot(
    val vin: String? = null,
    val freezeDtc: String? = null,
    val rpm: Int? = null,
    val speedKmh: Int? = null,
    val coolantTempC: Int? = null,
    val throttlePct: Float? = null,
    val stftPct: Float? = null,
    val ltftPct: Float? = null,
    val loadPct: Float? = null,
    val capturedAtMs: Long = 0L
)

data class ImuSnapshot(
    val leanDeg: Float = 0f,
    val peakLeftDeg: Float = 0f,
    val peakRightDeg: Float = 0f,
    val longG: Float = 0f,
    val peakBrakeG: Float = 0f,
    val peakAccelG: Float = 0f,
    val available: Boolean = false
)

data class RideHistoryEntry(
    val timestampMs: Long,
    val distanceKm: Float,
    val durationSec: Long,
    val avgSpeedKmh: Float,
    val maxSpeedKmh: Int,
    val maxRpm: Int,
    val avgFuelKmL: Float,
    val fuelUsedL: Float,
    val peakTempC: Int,
    val elevGainM: Int,
    val rideScore: Float,
    val peakLeanLeftDeg: Float,
    val peakLeanRightDeg: Float
)

data class ServiceItemSpec(
    val id: String,
    val label: String,
    val intervalKm: Int
)

data class ServiceItemStatus(
    val spec: ServiceItemSpec,
    val lastOdoKm: Float,
    val remainingKm: Float,
    val dueSoon: Boolean,
    val overdue: Boolean
)

/**
 * Pure-Kotlin analytics for engine health verdicts, warm-up readiness, shift/safety alerts,
 * elevation/slope tracking, 0-60 / 0-100 / 40-80 timers, ride history, and service reminders.
 */
object BikeAnalytics {

    val SERVICE_ITEMS = listOf(
        ServiceItemSpec("oil", "Engine Oil", 5000),
        ServiceItemSpec("chain", "Chain Lube & Tension", 500),
        ServiceItemSpec("air_filter", "Air Filter", 10000),
        ServiceItemSpec("brake_pads", "Brake Pads", 12000),
        ServiceItemSpec("valves", "Valve Clearance", 10000)
    )

    fun evaluateWarmUp(t: BikeTelemetry): WarmUpStatus {
        val active = t.connectionState == ObdConnectionState.CONNECTED || t.connectionState == ObdConnectionState.DEMO
        if (!active || t.rpm < 300) {
            return WarmUpStatus(WarmUpStage.OFF, "OFF", 0)
        }
        val coolant = t.coolantTempC
        val closedLoop = t.advanced.fuelSystemStatus?.contains("Closed", ignoreCase = true) == true
        val runSec = t.advanced.runTimeSec ?: t.sessionElapsedSec.toInt()
        val tempPct = ((coolant - 25f) / 50f * 100f).toInt().coerceIn(0, 100)
        val timePct = (runSec / 180f * 100f).toInt().coerceIn(0, 100)
        val pct = if (coolant > 0) ((tempPct * 0.7f + timePct * 0.3f).toInt()).coerceIn(5, 100) else timePct
        return when {
            coolant >= 75 || (closedLoop && coolant >= 65 && runSec >= 90) ->
                WarmUpStatus(WarmUpStage.READY, "READY", 100)
            coolant >= 45 || closedLoop ->
                WarmUpStatus(WarmUpStage.WARMING, "WARMING", pct.coerceIn(30, 95))
            else ->
                WarmUpStatus(WarmUpStage.COLD, "COLD", pct.coerceIn(5, 45))
        }
    }

    fun computeEffectiveRedline(
        profile: VehicleProfile,
        coolantTempC: Int,
        enabled: Boolean
    ): EffectiveRedline {
        if (!enabled || coolantTempC !in 1..64) {
            return EffectiveRedline(
                amberRpm = profile.amberRpm,
                redlineRpm = profile.redlineRpm,
                coldRedlineActive = false
            )
        }
        val t = ((coolantTempC - 30f) / 35f).coerceIn(0f, 1f)
        val minBound = (profile.topRpm / 3).coerceAtLeast(1500).coerceAtMost(profile.redlineRpm)
        val coldStartRedline = (profile.redlineRpm * 0.68f).toInt().coerceIn(minBound, profile.redlineRpm)
        val effRedline = (coldStartRedline + ((profile.redlineRpm - coldStartRedline) * t))
            .toInt()
            .coerceIn(minBound, profile.redlineRpm)
        val effAmber = (effRedline - 500)
            .coerceIn((profile.topRpm / 3).coerceAtLeast(1200).coerceAtMost(effRedline), effRedline)
        return EffectiveRedline(
            amberRpm = effAmber,
            redlineRpm = effRedline,
            coldRedlineActive = true
        )
    }

    fun evaluateSafetyAlert(t: BikeTelemetry, profile: VehicleProfile, enabled: Boolean): ShiftAlertLevel {
        if (!enabled) return ShiftAlertLevel.NONE
        val active = t.connectionState == ObdConnectionState.CONNECTED || t.connectionState == ObdConnectionState.DEMO
        if (!active || t.rpm < 300) return ShiftAlertLevel.NONE
        val amber = if (t.effectiveAmberRpm > 0) t.effectiveAmberRpm else profile.amberRpm
        val redline = if (t.effectiveRedlineRpm > 0) t.effectiveRedlineRpm else profile.redlineRpm
        return when {
            t.coolantTempC >= profile.coolantWarnC && t.coolantTempC > 0 -> ShiftAlertLevel.OVER_TEMP
            t.batteryVoltageV > 1.0f && t.batteryVoltageV < 12.2f && t.rpm > 1800 -> ShiftAlertLevel.LOW_VOLT
            t.rpm >= redline -> ShiftAlertLevel.RED
            t.rpm >= amber -> ShiftAlertLevel.AMBER
            else -> ShiftAlertLevel.NONE
        }
    }

    fun evaluateEngineHealth(t: BikeTelemetry, profile: VehicleProfile): HealthVerdict {
        val active = t.connectionState == ObdConnectionState.CONNECTED || t.connectionState == ObdConnectionState.DEMO
        if (!active) {
            return HealthVerdict(HealthSeverity.INFO, "Waiting for ECU", "Connect OBD-II to analyze fuel trims, temp, and charging")
        }
        if (t.milOn || t.dtcCodes.isNotEmpty()) {
            val n = t.dtcCodes.size
            val msg = if (n > 0) "$n fault code${if (n > 1) "s" else ""} stored — check Diagnostics" else "ECU MIL active — tap Read DTCs"
            return HealthVerdict(HealthSeverity.CRIT, "Check Engine Active", msg)
        }
        if (t.coolantTempC >= profile.coolantWarnC && t.coolantTempC > 0) {
            return HealthVerdict(HealthSeverity.CRIT, "High Engine Temp (${t.coolantTempC}°C)", "Ease off throttle and check airflow / oil level")
        }
        if (t.batteryVoltageV > 1.0f && t.batteryVoltageV < 12.2f && t.rpm > 1800) {
            return HealthVerdict(HealthSeverity.CRIT, "Low Charging (${String.format(java.util.Locale.US, "%.1fV", t.batteryVoltageV)})", "Stator / RR unit may not be charging battery")
        }
        val ltft = t.advanced.ltftPct
        val stft = t.advanced.stftPct
        if (ltft != null && abs(ltft) >= 8f) {
            return if (ltft > 0f) {
                HealthVerdict(HealthSeverity.WARN, "Running Lean (LTFT +${fmt1(ltft)}%)", "Check intake air leak, injector, or fuel pressure")
            } else {
                HealthVerdict(HealthSeverity.WARN, "Running Rich (LTFT ${fmt1(ltft)}%)", "Check dirty air filter, O₂ sensor, or spark plug")
            }
        }
        if (stft != null && abs(stft) >= 12f) {
            val dir = if (stft > 0f) "adding fuel" else "pulling fuel"
            return HealthVerdict(HealthSeverity.WARN, "Active Fuel Trim (STFT ${fmtSigned1(stft)}%)", "ECU is $dir right now — watch LTFT trend")
        }
        val loop = t.advanced.fuelSystemStatus
        if (t.rpm > 0 && loop != null && loop.contains("Open", ignoreCase = true) && t.coolantTempC in 1..60) {
            return HealthVerdict(HealthSeverity.INFO, "Warming Up ($loop)", "Let engine reach ~75°C / Closed Loop before hard revs")
        }
        val trimNote = if (ltft != null) "LTFT ${fmtSigned1(ltft)}%" else "no fault codes"
        val voltNote = if (t.batteryVoltageV > 1f) "${String.format(java.util.Locale.US, "%.1fV", t.batteryVoltageV)}" else "voltage OK"
        return HealthVerdict(HealthSeverity.OK, "Engine Healthy", "$trimNote · $voltNote · ${loop ?: "monitoring"}")
    }

    fun evaluateServiceStatuses(odoKm: Float, lastOdoCsv: String?): List<ServiceItemStatus> {
        val map = decodeServiceMap(lastOdoCsv)
        return SERVICE_ITEMS.map { spec ->
            val last = map[spec.id] ?: 0f
            val used = (odoKm - last).coerceAtLeast(0f)
            val rem = spec.intervalKm - used
            ServiceItemStatus(
                spec = spec,
                lastOdoKm = last,
                remainingKm = rem,
                dueSoon = rem <= spec.intervalKm * 0.12f && rem > 0f,
                overdue = rem <= 0f
            )
        }
    }

    fun decodeServiceMap(csv: String?): MutableMap<String, Float> {
        val out = LinkedHashMap<String, Float>()
        val raw = csv?.trim().orEmpty()
        if (raw.isEmpty()) return out
        for (part in raw.split(',')) {
            val kv = part.split('=')
            if (kv.size == 2) {
                val v = kv[1].toFloatOrNull()
                if (v != null && v.isFinite() && v >= 0f) {
                    out[kv[0].trim()] = v
                }
            }
        }
        return out
    }

    fun encodeServiceMap(map: Map<String, Float>): String =
        map.entries.joinToString(",") { "${it.key}=${String.format(java.util.Locale.US, "%.1f", it.value)}" }

    fun encodeRideHistory(list: List<RideHistoryEntry>): String {
        val arr = JSONArray()
        for (r in list.take(50)) {
            arr.put(
                JSONObject().apply {
                    put("ts", r.timestampMs)
                    put("dist", r.distanceKm.toDouble())
                    put("dur", r.durationSec)
                    put("avgSpd", r.avgSpeedKmh.toDouble())
                    put("maxSpd", r.maxSpeedKmh)
                    put("maxRpm", r.maxRpm)
                    put("avgKmL", r.avgFuelKmL.toDouble())
                    put("fuelL", r.fuelUsedL.toDouble())
                    put("temp", r.peakTempC)
                    put("elev", r.elevGainM)
                    put("score", r.rideScore.toDouble())
                    put("leanL", r.peakLeanLeftDeg.toDouble())
                    put("leanR", r.peakLeanRightDeg.toDouble())
                }
            )
        }
        return arr.toString()
    }

    fun decodeRideHistory(json: String?): MutableList<RideHistoryEntry> {
        val out = ArrayList<RideHistoryEntry>()
        val raw = json?.trim().orEmpty()
        if (raw.isEmpty()) return out
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    RideHistoryEntry(
                        timestampMs = o.optLong("ts", 0L),
                        distanceKm = o.optDouble("dist", 0.0).toFloat(),
                        durationSec = o.optLong("dur", 0L),
                        avgSpeedKmh = o.optDouble("avgSpd", 0.0).toFloat(),
                        maxSpeedKmh = o.optInt("maxSpd", 0),
                        maxRpm = o.optInt("maxRpm", 0),
                        avgFuelKmL = o.optDouble("avgKmL", 0.0).toFloat(),
                        fuelUsedL = o.optDouble("fuelL", 0.0).toFloat(),
                        peakTempC = o.optInt("temp", 0),
                        elevGainM = o.optInt("elev", 0),
                        rideScore = o.optDouble("score", 10.0).toFloat(),
                        peakLeanLeftDeg = o.optDouble("leanL", 0.0).toFloat(),
                        peakLeanRightDeg = o.optDouble("leanR", 0.0).toFloat()
                    )
                )
            }
        } catch (_: Throwable) {
        }
        return out
    }

    private fun fmt1(v: Float): String = String.format(java.util.Locale.US, "%.1f", v)
    private fun fmtSigned1(v: Float): String = String.format(java.util.Locale.US, "%+.1f", v)
}

/** Tracks auto-armed 0-60, 0-100, and 40-80 km/h acceleration runs using raw wheel speed. */
class AccelTimerTracker(
    var best0to60Sec: Float = 0f,
    var best0to100Sec: Float = 0f,
    var best40to80Sec: Float = 0f
) {
    private var launchStartMs = 0L
    private var launch60Done = false
    private var launch100Done = false
    private var rollStartMs = 0L
    private var lastSpeed = 0f

    var last0to60Sec: Float = 0f
        private set
    var last0to100Sec: Float = 0f
        private set
    var last40to80Sec: Float = 0f
        private set

    /** Updates timers; returns true if any personal best improved. */
    fun update(speedKmh: Float, nowMs: Long): Boolean {
        var bestImproved = false

        // Launch run (0-60 & 0-100 km/h)
        if (speedKmh < 1.5f) {
            launchStartMs = 0L
            launch60Done = false
            launch100Done = false
        } else if (launchStartMs == 0L && lastSpeed < 2.0f && speedKmh >= 2.0f) {
            launchStartMs = nowMs
            launch60Done = false
            launch100Done = false
        } else if (launchStartMs > 0L) {
            val elapsedSec = (nowMs - launchStartMs) / 1000f
            if (elapsedSec > 25f) {
                launchStartMs = 0L
            } else {
                if (!launch60Done && speedKmh >= 60f) {
                    launch60Done = true
                    last0to60Sec = elapsedSec
                    if (elapsedSec >= 1.5f && (best0to60Sec <= 0f || elapsedSec < best0to60Sec)) {
                        best0to60Sec = elapsedSec
                        bestImproved = true
                    }
                }
                if (!launch100Done && speedKmh >= 100f) {
                    launch100Done = true
                    last0to100Sec = elapsedSec
                    if (elapsedSec >= 3.0f && (best0to100Sec <= 0f || elapsedSec < best0to100Sec)) {
                        best0to100Sec = elapsedSec
                        bestImproved = true
                    }
                }
            }
        }

        // Roll-on (40-80 km/h)
        if (speedKmh < 36f) {
            rollStartMs = 0L
        } else if (rollStartMs == 0L && lastSpeed < 40f && speedKmh >= 40f) {
            rollStartMs = nowMs
        } else if (rollStartMs > 0L) {
            val elapsedSec = (nowMs - rollStartMs) / 1000f
            if (elapsedSec > 20f) {
                rollStartMs = 0L
            } else if (speedKmh >= 80f) {
                last40to80Sec = elapsedSec
                rollStartMs = 0L
                if (elapsedSec >= 1.2f && (best40to80Sec <= 0f || elapsedSec < best40to80Sec)) {
                    best40to80Sec = elapsedSec
                    bestImproved = true
                }
            }
        }

        lastSpeed = speedKmh
        return bestImproved
    }

    fun resetBests() {
        best0to60Sec = 0f
        best0to100Sec = 0f
        best40to80Sec = 0f
        last0to60Sec = 0f
        last0to100Sec = 0f
        last40to80Sec = 0f
    }
}

/** Tracks cumulative elevation gain (m) and smoothed hill slope (%) from baro altitude. */
class ElevationTracker {
    private var lastAnchorAltM: Int? = null
    private var lastAnchorDistKm: Float = 0f
    var gainMeters: Int = 0
        private set
    var slopePct: Float = 0f
        private set

    fun update(altitudeM: Int?, tripDistKm: Float, speedKmh: Float) {
        if (altitudeM == null) return
        val prevAlt = lastAnchorAltM
        if (prevAlt == null) {
            lastAnchorAltM = altitudeM
            lastAnchorDistKm = tripDistKm
            return
        }
        val dAlt = altitudeM - prevAlt
        val dDistM = ((tripDistKm - lastAnchorDistKm) * 1000f).coerceAtLeast(0f)
        // Baro pressure changes in 1 kPa steps (~83 m), so only anchor on real step changes.
        if (abs(dAlt) >= 8) {
            if (speedKmh >= 5f && dAlt > 0 && dDistM >= 20f) {
                gainMeters += dAlt
            }
            slopePct = if (dDistM >= 25f) {
                ((dAlt / dDistM) * 100f).coerceIn(-35f, 35f)
            } else {
                0f
            }
            lastAnchorAltM = altitudeM
            lastAnchorDistKm = tripDistKm
        } else if (speedKmh < 3f) {
            slopePct *= 0.8f
        }
    }

    fun reset() {
        lastAnchorAltM = null
        lastAnchorDistKm = 0f
        gainMeters = 0
        slopePct = 0f
    }
}

/**
 * Rolling STFT (0106) and LTFT (0107) health analyzer.
 * Accumulates ~36 warm closed-loop samples to detect lean, rich, or intake air-leak trends.
 */
class FuelTrimHealthTracker(private val capacity: Int = 36) {
    private val stftBuf = FloatArray(capacity)
    private var stftHead = 0
    private var stftCount = 0

    private val ltftBuf = FloatArray(capacity)
    private var ltftHead = 0
    private var ltftCount = 0

    private val lowLoadBuf = BooleanArray(capacity)
    private var lowLoadHead = 0
    private var lowLoadCount = 0

    var status: FuelTrimStatus = FuelTrimStatus.UNKNOWN
        private set
    var summary: String = "--"
        private set
    var avgStftPct: Float? = null
        private set
    var avgLtftPct: Float? = null
        private set

    fun update(
        stftPct: Float?,
        ltftPct: Float?,
        coolantTempC: Int,
        rpm: Int,
        speedKmh: Float,
        loadPct: Float,
        fuelSystemStatus: String?
    ) {
        val isClosedLoop = fuelSystemStatus == null || fuelSystemStatus.contains("Closed", ignoreCase = true)
        val eligible = coolantTempC >= 55 && rpm > 900 && isClosedLoop
        if (!eligible) return

        var added = false
        if (stftPct != null && stftPct.isFinite() && stftPct in -50f..50f) {
            stftBuf[stftHead] = stftPct
            stftHead = (stftHead + 1) % capacity
            if (stftCount < capacity) stftCount++
            added = true
        }
        if (ltftPct != null && ltftPct.isFinite() && ltftPct in -50f..50f) {
            ltftBuf[ltftHead] = ltftPct
            ltftHead = (ltftHead + 1) % capacity
            if (ltftCount < capacity) ltftCount++
            added = true
        }
        if (!added) return

        lowLoadBuf[lowLoadHead] = (speedKmh < 8f || loadPct < 28f)
        lowLoadHead = (lowLoadHead + 1) % capacity
        if (lowLoadCount < capacity) lowLoadCount++

        val sAvg = if (stftCount > 0) mean(stftBuf, stftCount) else null
        val lAvg = if (ltftCount > 0) mean(ltftBuf, ltftCount) else null
        avgStftPct = sAvg
        avgLtftPct = lAvg

        val sText = if (sAvg != null) String.format(Locale.US, "S%+.1f%%", sAvg) else "S--"
        val lText = if (lAvg != null) String.format(Locale.US, "L%+.1f%%", lAvg) else "L--"
        summary = "$sText $lText"

        val totalSamples = stftCount + ltftCount
        if (totalSamples < MIN_SAMPLES) {
            status = FuelTrimStatus.UNKNOWN
            return
        }

        val s = sAvg ?: 0f
        val l = lAvg ?: 0f
        val combined = s + l
        var lowLoadHits = 0
        for (i in 0 until lowLoadCount) {
            if (lowLoadBuf[i]) lowLoadHits++
        }
        val lowLoadRatio = if (lowLoadCount > 0) lowLoadHits.toFloat() / lowLoadCount else 0f

        status = when {
            (abs(l) >= 12f && l > 0f && s >= 6f) || combined >= 15f ->
                if (lowLoadRatio >= 0.5f) FuelTrimStatus.AIR_LEAK else FuelTrimStatus.RUNNING_LEAN
            combined <= -14f -> FuelTrimStatus.RUNNING_RICH
            else -> FuelTrimStatus.OK
        }
    }

    fun reset() {
        stftHead = 0
        stftCount = 0
        ltftHead = 0
        ltftCount = 0
        lowLoadHead = 0
        lowLoadCount = 0
        avgStftPct = null
        avgLtftPct = null
        status = FuelTrimStatus.UNKNOWN
        summary = "--"
    }

    private fun mean(buf: FloatArray, count: Int): Float {
        var sum = 0f
        for (i in 0 until count) sum += buf[i]
        return sum / count
    }

    companion object {
        private const val MIN_SAMPLES = 10
    }
}

/**
 * Monitors battery voltage dip during engine cranking (~3s window) to flag weak batteries.
 * Valid crank voltages are clamped to `5.0..16.5 V`; `<= 9.59 V` is flagged weak.
 */
class CrankDipTracker(
    initialMinVolt: Float = 0f,
    initialTimeMs: Long = 0L
) {
    var minVolt: Float = if (initialMinVolt in VALID_VOLT_MIN..VALID_VOLT_MAX) initialMinVolt else 0f
        private set
    var lastCrankTimeMs: Long = initialTimeMs.coerceAtLeast(0L)
        private set

    val isWeak: Boolean
        get() = minVolt in VALID_VOLT_MIN..WEAK_THRESHOLD_V

    private var prevRpm = 0
    private var baselineVolt = 0f
    private var crankActive = false
    private var crankStartMs = 0L
    private var activeMinVolt = 99f

    /**
     * Feeds a live sample; returns `true` when a cranking window finishes and callers should
     * persist [minVolt] and [lastCrankTimeMs] to Settings.
     */
    fun update(rpm: Int, voltageV: Float, nowMs: Long, wallClockMs: Long = System.currentTimeMillis()): Boolean {
        val validVolt = voltageV.isFinite() && voltageV in VALID_VOLT_MIN..VALID_VOLT_MAX
        var completed = false

        val rpmCrankTrigger = prevRpm < 120 && rpm > 250
        val voltDropTrigger = validVolt && baselineVolt >= 11.4f && (baselineVolt - voltageV) >= 1.2f

        if (!crankActive && (rpmCrankTrigger || voltDropTrigger)) {
            crankActive = true
            crankStartMs = nowMs
            activeMinVolt = if (validVolt) voltageV else 99f
        } else if (crankActive) {
            if (validVolt && voltageV < activeMinVolt) {
                activeMinVolt = voltageV
            }
            val elapsed = nowMs - crankStartMs
            val recovered = elapsed >= 600L && rpm > 600 && validVolt && voltageV >= 11.5f
            if (elapsed >= CRANK_WINDOW_MS || recovered) {
                crankActive = false
                if (activeMinVolt in VALID_VOLT_MIN..VALID_VOLT_MAX) {
                    minVolt = activeMinVolt
                    lastCrankTimeMs = wallClockMs
                    completed = true
                }
            }
        }

        if (!crankActive && validVolt && rpm < 120) {
            baselineVolt = if (baselineVolt <= 0f) voltageV else (baselineVolt * 0.85f + voltageV * 0.15f)
        } else if (!crankActive && validVolt && baselineVolt <= 0f) {
            baselineVolt = voltageV
        }
        prevRpm = rpm
        return completed
    }

    companion object {
        private const val VALID_VOLT_MIN = 5.0f
        private const val VALID_VOLT_MAX = 16.5f
        private const val WEAK_THRESHOLD_V = 9.59f
        private const val CRANK_WINDOW_MS = 3_000L
    }
}

data class EcoSnapshot(
    val pct: Int = 0,
    val state: EcoState = EcoState.STANDBY,
    val hint: String = "STANDBY"
)

/**
 * Computes a smooth 0–100% live Economy / Optimal-Running Index from 6 real ECU signals:
 * 1. Optimal RPM / gear band (28%)
 * 2. Instant fuel efficiency vs baseline (28%)
 * 3. Throttle discipline & smoothness (20%)
 * 4. Engine warm-up / thermal window (12%)
 * 5. Fuel-trim mixture health (7%)
 * 6. Braking / decel smoothness (5%)
 */
class EconomyAnalyzer {
    private var smoothedPct: Float = 0f
    private var prevSpeedKmh: Float = 0f
    private var prevThrottlePct: Float = 0f
    private var hasSample: Boolean = false

    fun reset() {
        smoothedPct = 0f
        prevSpeedKmh = 0f
        prevThrottlePct = 0f
        hasSample = false
    }

    fun update(
        rpm: Int,
        speedKmh: Float,
        throttlePct: Float,
        instantFuelKmL: Float,
        avgFuelKmL: Float,
        coolantTempC: Int,
        fuelTrimStatus: FuelTrimStatus,
        effectiveAmberRpm: Int,
        effectiveRedlineRpm: Int,
        dtSec: Float,
        profile: VehicleProfile
    ): EcoSnapshot {
        if (rpm < 250) {
            prevSpeedKmh = speedKmh
            prevThrottlePct = throttlePct
            if (hasSample) {
                smoothedPct = (smoothedPct * 0.72f).coerceAtLeast(0f)
                if (smoothedPct < 1f) {
                    smoothedPct = 0f
                    hasSample = false
                }
            }
            return EcoSnapshot(0, EcoState.STANDBY, "STANDBY")
        }

        val safeDt = dtSec.coerceIn(0.05f, 1.5f)
        val decelRate = if (hasSample) (speedKmh - prevSpeedKmh) / safeDt else 0f
        val thrRate = if (hasSample) abs(throttlePct - prevThrottlePct) / safeDt else 0f
        prevSpeedKmh = speedKmh
        prevThrottlePct = throttlePct

        if (speedKmh < 3.0f) {
            val idleTarget = if (coolantTempC in 1..54) 48f else 62f
            smoothedPct = if (!hasSample) idleTarget else smoothedPct * 0.85f + idleTarget * 0.15f
            hasSample = true
            val hint = if (coolantTempC in 1..54) "WARMING" else "IDLE"
            return EcoSnapshot(smoothedPct.toInt().coerceIn(0, 100), EcoState.IDLE, hint)
        }

        val top = profile.topRpm.coerceAtLeast(4000).toFloat()
        val amber = (if (effectiveAmberRpm > 0) effectiveAmberRpm else profile.amberRpm).toFloat()
        val redline = (if (effectiveRedlineRpm > 0) effectiveRedlineRpm else profile.redlineRpm).toFloat()
        val rpmF = rpm.toFloat()

        // 1. Optimal RPM / gear band (28%)
        val lugging = rpmF < top * 0.24f && speedKmh > 25f && throttlePct > 35f
        val rpmScore = when {
            lugging -> 35f
            rpmF >= redline -> 5f
            rpmF >= amber -> 28f
            rpmF in (top * 0.28f)..(top * 0.64f) -> 100f
            rpmF > (top * 0.64f) -> {
                val t = ((rpmF - top * 0.64f) / (amber - top * 0.64f).coerceAtLeast(250f)).coerceIn(0f, 1f)
                100f - t * 65f
            }
            else -> 78f
        }

        // 2. Instant fuel efficiency vs baseline (28%)
        val coasting = speedKmh > 10f && throttlePct <= 3.0f
        val base = profile.baselineKmL.coerceAtLeast(5f)
        val liveFuel = when {
            coasting -> base * 1.4f
            instantFuelKmL in 1.0f..99.9f -> instantFuelKmL
            avgFuelKmL in 1.0f..99.9f -> avgFuelKmL
            else -> base * 0.85f
        }
        val fuelRatio = (liveFuel / base).coerceIn(0.25f, 1.4f)
        val fuelScore = when {
            coasting -> 100f
            fuelRatio >= 1.15f -> 100f
            fuelRatio >= 1.0f -> 84f + ((fuelRatio - 1.0f) / 0.15f) * 16f
            else -> ((fuelRatio - 0.35f) / 0.65f * 84f).coerceIn(8f, 84f)
        }

        // 3. Throttle discipline & smoothness (20%)
        val thrBase = when {
            throttlePct <= 32f -> 100f
            throttlePct <= 55f -> 100f - ((throttlePct - 32f) / 23f) * 25f
            throttlePct <= 75f -> 75f - ((throttlePct - 55f) / 20f) * 35f
            else -> (40f - ((throttlePct - 75f) / 25f) * 32f).coerceIn(8f, 40f)
        }
        val spikePenalty = ((thrRate - 28f) * 0.9f).coerceIn(0f, 35f)
        val thrScore = (thrBase - spikePenalty).coerceIn(5f, 100f)

        // 4. Engine warm-up / thermal window (12%)
        val warmMax = (profile.coolantWarnC - 15).coerceAtLeast(95)
        val thermalScore = when {
            coolantTempC <= 0 -> 80f
            coolantTempC >= profile.coolantWarnC - 4 -> 22f
            coolantTempC > warmMax -> 65f
            coolantTempC >= 70 -> 100f
            coolantTempC >= 55 -> 72f + ((coolantTempC - 55f) / 15f) * 28f
            else -> {
                val coldPenalty = if (rpmF > amber * 0.85f) 28f else 0f
                (52f - coldPenalty).coerceIn(15f, 60f)
            }
        }

        // 5. Fuel-trim mixture health (7%)
        val trimScore = when (fuelTrimStatus) {
            FuelTrimStatus.OK, FuelTrimStatus.UNKNOWN -> 100f
            FuelTrimStatus.RUNNING_LEAN, FuelTrimStatus.RUNNING_RICH -> 52f
            FuelTrimStatus.AIR_LEAK -> 28f
        }

        // 6. Braking / decel smoothness (5%)
        val decelScore = when {
            decelRate < -14f -> 20f
            decelRate < -8f -> 58f
            else -> 100f
        }

        val instant = (
            rpmScore * 0.28f +
                fuelScore * 0.28f +
                thrScore * 0.20f +
                thermalScore * 0.12f +
                trimScore * 0.07f +
                decelScore * 0.05f
            ).coerceIn(0f, 100f)

        smoothedPct = if (!hasSample) instant else (smoothedPct * 0.82f + instant * 0.18f)
        hasSample = true
        val pct = smoothedPct.toInt().coerceIn(0, 100)

        val state = when {
            pct >= 78 -> EcoState.OPTIMAL
            pct >= 56 -> EcoState.GOOD
            pct >= 36 -> EcoState.MODERATE
            else -> EcoState.PUSHING
        }

        val hint = when {
            coolantTempC >= profile.coolantWarnC - 4 && coolantTempC > 0 -> "HOT ENG"
            coasting -> "COASTING"
            rpmF >= amber -> "HIGH RPM"
            lugging -> "LUGGING"
            throttlePct > 72f -> "HARD THR"
            coolantTempC in 1..54 -> "WARMING"
            fuelTrimStatus == FuelTrimStatus.AIR_LEAK -> "AIR LEAK"
            fuelTrimStatus == FuelTrimStatus.RUNNING_LEAN -> "LEAN MIX"
            fuelTrimStatus == FuelTrimStatus.RUNNING_RICH -> "RICH MIX"
            decelRate < -10f -> "HARD BRK"
            state == EcoState.OPTIMAL -> "OPTIMAL"
            state == EcoState.GOOD -> "CRUISING"
            state == EcoState.MODERATE -> "ECO DIP"
            else -> "PUSHING"
        }

        return EcoSnapshot(pct, state, hint)
    }
}
