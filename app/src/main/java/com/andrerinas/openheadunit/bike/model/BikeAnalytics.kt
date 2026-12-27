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
        val ltftKey = ltft?.let { (it * 10f).toInt() } ?: Int.MIN_VALUE
        val voltKey = if (t.batteryVoltageV > 1f) (t.batteryVoltageV * 10f).toInt() else -1
        val loopKey = loop ?: "monitoring"
        if (ltftKey == cachedOkLtftKey && voltKey == cachedOkVoltKey && loopKey == cachedOkLoopKey) {
            val hit = cachedOkVerdict
            if (hit != null) return hit
        }
        val trimNote = if (ltft != null) "LTFT ${fmtSigned1(ltft)}%" else "no fault codes"
        val voltNote = if (t.batteryVoltageV > 1f) "${String.format(java.util.Locale.US, "%.1fV", t.batteryVoltageV)}" else "voltage OK"
        val verdict = HealthVerdict(HealthSeverity.OK, "Engine Healthy", "$trimNote · $voltNote · $loopKey")
        cachedOkLtftKey = ltftKey
        cachedOkVoltKey = voltKey
        cachedOkLoopKey = loopKey
        cachedOkVerdict = verdict
        return verdict
    }

    @Volatile private var cachedOkLtftKey: Int = Int.MAX_VALUE
    @Volatile private var cachedOkVoltKey: Int = Int.MAX_VALUE
    @Volatile private var cachedOkLoopKey: String? = null
    @Volatile private var cachedOkVerdict: HealthVerdict? = null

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
 * Physics-accurate 0–100% live Economy / Optimal-Running Analyzer:
 * - Weighted core:
 *   1. Fuel economy vs baseline (30%)
 *   2. RPM sweet spot & gear choice (25%)
 *   3. Aerodynamic speed / drag curve (20%)
 *   4. Throttle, engine load & lambda enrichment (15%)
 *   5. Thermal window & fuel-trim health (10%)
 * - Plus multiplicative/hard physics caps for high aero drag, cold revving, and power enrichment
 *   so one wasteful condition can never be hidden behind five 100s.
 */
class EconomyAnalyzer {
    private var smoothedPct: Float = 0f
    private var smoothedDecelRate: Float = 0f
    private var prevSpeedKmh: Float = 0f
    private var prevThrottlePct: Float = 0f
    private var hasSample: Boolean = false

    fun reset() {
        smoothedPct = 0f
        smoothedDecelRate = 0f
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
        profile: VehicleProfile,
        gearNumber: Int = 0,
        engineLoadPct: Float = 0f,
        commandedLambda: Float? = null
    ): EcoSnapshot {
        if (rpm < 250) {
            smoothedDecelRate = 0f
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
        val rawDecel = if (hasSample) (speedKmh - prevSpeedKmh) / safeDt else 0f
        val decelRate = if (hasSample) (smoothedDecelRate * 0.55f + rawDecel * 0.45f) else 0f
        smoothedDecelRate = decelRate
        val thrRate = if (hasSample) abs(throttlePct - prevThrottlePct) / safeDt else 0f
        prevSpeedKmh = speedKmh
        prevThrottlePct = throttlePct

        if (speedKmh < 3.0f) {
            val idleTarget = if (coolantTempC in 1..54) 42f else 56f
            smoothedPct = if (!hasSample) idleTarget else smoothedPct * 0.82f + idleTarget * 0.18f
            hasSample = true
            val hint = if (coolantTempC in 1..54) "WARMING" else "IDLE"
            return EcoSnapshot(smoothedPct.toInt().coerceIn(0, 100), EcoState.IDLE, hint)
        }

        val top = profile.topRpm.coerceAtLeast(4000).toFloat()
        val amber = (if (effectiveAmberRpm > 0) effectiveAmberRpm else profile.amberRpm).toFloat()
        val redline = (if (effectiveRedlineRpm > 0) effectiveRedlineRpm else profile.redlineRpm).toFloat()
        val rpmF = rpm.toFloat()
        val rpmFrac = (rpmF / top).coerceIn(0f, 1.2f)
        val topGear = profile.totalGears.coerceIn(1, 8)
        val isBike = profile.vehicleType != VehicleType.CAR

        // 1. Fuel economy vs baseline (30%)
        val throttleClosed = throttlePct <= 2.5f
        val inGear = gearNumber in 1..topGear || profile.hasPrnd
        val engineBraking = speedKmh >= 10f && throttleClosed && rpm >= 1800 && inGear
        val coasting = speedKmh >= 10f && throttleClosed && !engineBraking && decelRate <= 1.0f
        val base = profile.baselineKmL.coerceAtLeast(5f)
        val liveFuel = when {
            instantFuelKmL in 1.0f..99.9f -> instantFuelKmL
            avgFuelKmL in 1.0f..99.9f -> avgFuelKmL
            else -> base * 0.85f
        }
        val fuelRatio = (liveFuel / base).coerceIn(0.25f, 1.45f)
        val fuelScore = when {
            (engineBraking || coasting) && speedKmh < 85f -> 96f
            engineBraking -> 90f
            fuelRatio >= 1.18f -> 100f
            fuelRatio >= 1.0f -> 85f + ((fuelRatio - 1.0f) / 0.18f) * 15f
            fuelRatio >= 0.70f -> 40f + ((fuelRatio - 0.70f) / 0.30f) * 45f
            else -> ((fuelRatio - 0.45f) / 0.25f * 35f + 5f).coerceIn(5f, 40f)
        }

        // 2. RPM sweet spot & gear choice (25%)
        val lugging = !throttleClosed && rpmFrac < 0.26f && speedKmh > 25f && (engineLoadPct > 55f || throttlePct > 35f)
        val wrongGearLow = !engineBraking && !coasting && !profile.hasPrnd && gearNumber in 1 until topGear && throttlePct < 55f && (
            (gearNumber <= 3 && speedKmh > 45f) ||
                (gearNumber == 4 && topGear >= 5 && speedKmh > 68f)
            )
        var rpmScore = when {
            lugging -> 28f
            rpmF >= redline -> 5f
            rpmF >= amber -> 16f
            rpmFrac in 0.38f..0.58f -> 100f
            rpmFrac in 0.28f..0.38f -> 82f + ((rpmFrac - 0.28f) / 0.10f) * 18f
            rpmFrac in 0.58f..0.67f -> 100f - ((rpmFrac - 0.58f) / 0.09f) * 45f
            rpmFrac in 0.67f..0.78f -> 55f - ((rpmFrac - 0.67f) / 0.11f) * 30f
            rpmFrac > 0.78f -> (25f - ((rpmFrac - 0.78f) / 0.20f) * 18f).coerceIn(5f, 25f)
            else -> 65f
        }
        if (wrongGearLow) {
            val gearGap = (topGear - gearNumber).coerceAtLeast(1)
            rpmScore = (rpmScore - (if (gearGap >= 2) 32f else 18f)).coerceIn(8f, 100f)
        }

        // 3. Aerodynamic speed / drag curve (20%)
        val spdPeakEnd = if (isBike) 78f else 95f
        val spdMidEnd = if (isBike) 88f else 108f
        val spdHighEnd = if (isBike) 100f else 120f
        val spdVeryHighEnd = if (isBike) 115f else 140f
        val speedScore = when {
            speedKmh < 10f -> 55f
            speedKmh < 35f -> 62f + ((speedKmh - 10f) / 25f) * 33f
            speedKmh < 40f -> 95f + ((speedKmh - 35f) / 5f) * 5f
            speedKmh <= spdPeakEnd -> 100f
            speedKmh <= spdMidEnd -> 100f - ((speedKmh - spdPeakEnd) / (spdMidEnd - spdPeakEnd)) * 20f
            speedKmh <= spdHighEnd -> 80f - ((speedKmh - spdMidEnd) / (spdHighEnd - spdMidEnd)) * 28f
            speedKmh <= spdVeryHighEnd -> 52f - ((speedKmh - spdHighEnd) / (spdVeryHighEnd - spdHighEnd)) * 27f
            else -> (20f - ((speedKmh - spdVeryHighEnd) / 25f) * 15f).coerceIn(5f, 20f)
        }

        // 4. Throttle, engine load & ECU commanded lambda enrichment (15%)
        val thrPart = when {
            throttlePct <= 28f -> 100f
            throttlePct <= 50f -> 100f - ((throttlePct - 28f) / 22f) * 28f
            throttlePct <= 72f -> 72f - ((throttlePct - 50f) / 22f) * 36f
            else -> (36f - ((throttlePct - 72f) / 28f) * 30f).coerceIn(6f, 36f)
        }
        val loadPart = when {
            engineLoadPct <= 0f -> thrPart
            engineLoadPct <= 50f -> 100f
            engineLoadPct <= 75f -> 100f - ((engineLoadPct - 50f) / 25f) * 38f
            else -> (62f - ((engineLoadPct - 75f) / 25f) * 50f).coerceIn(10f, 62f)
        }
        val enrichActive = commandedLambda != null && commandedLambda.isFinite() && commandedLambda in 0.65f..0.955f
        val spikePenalty = ((thrRate - 25f) * 0.85f).coerceIn(0f, 30f)
        var loadThrScore = (thrPart * 0.55f + loadPart * 0.45f - spikePenalty).coerceIn(5f, 100f)
        if (enrichActive) {
            loadThrScore = (loadThrScore * 0.42f).coerceIn(5f, 45f)
        }

        // 5. Thermal & fuel-trim mixture health (10%)
        val warmMax = (profile.coolantWarnC - 15).coerceAtLeast(95)
        val thermalBase = when {
            coolantTempC <= 0 -> 82f
            coolantTempC >= profile.coolantWarnC - 4 -> 15f
            coolantTempC > warmMax -> 62f
            coolantTempC >= 72 -> 100f
            coolantTempC >= 55 -> 68f + ((coolantTempC - 55f) / 17f) * 32f
            else -> 45f + ((coolantTempC - 25f) / 30f).coerceIn(0f, 1f) * 15f
        }
        val trimPenalty = when (fuelTrimStatus) {
            FuelTrimStatus.OK, FuelTrimStatus.UNKNOWN -> 0f
            FuelTrimStatus.RUNNING_LEAN, FuelTrimStatus.RUNNING_RICH -> 30f
            FuelTrimStatus.AIR_LEAK -> 50f
        }
        val healthScore = (thermalBase - trimPenalty).coerceIn(5f, 100f)

        var instant = (
            fuelScore * 0.30f +
                rpmScore * 0.25f +
                speedScore * 0.20f +
                loadThrScore * 0.15f +
                healthScore * 0.10f
            ).coerceIn(0f, 100f)

        // Braking penalty
        if (decelRate < -14f) instant -= 22f
        else if (decelRate < -8f) instant -= 10f

        // Physics reality caps (prevent high fake scores under major waste)
        val coldRevving = coolantTempC in 1..54 && rpmF > amber * 0.60f
        val richLoad = commandedLambda != null && commandedLambda.isFinite() && commandedLambda in 0.65f..0.94f
        if (isBike && speedKmh >= 88f) {
            val speedCap = when {
                speedKmh <= 100f -> 82f - ((speedKmh - 88f) / 12f) * 20f // 82 -> 62%
                speedKmh <= 106f -> 62f - ((speedKmh - 100f) / 6f) * 12f // 62 -> 50%
                speedKmh <= 120f -> 50f - ((speedKmh - 106f) / 14f) * 15f // 50 -> 35%
                else -> 32f
            }
            instant = instant.coerceAtMost(speedCap)
        } else if (!isBike && speedKmh >= 108f) {
            val speedCap = (80f - ((speedKmh - 108f) / 30f) * 35f).coerceIn(35f, 80f)
            instant = instant.coerceAtMost(speedCap)
        }
        if (coldRevving) {
            instant = instant.coerceAtMost(45f)
        }
        if (rpmF >= amber || richLoad) {
            instant = instant.coerceAtMost(48f)
        }
        instant = instant.coerceIn(0f, 100f)

        smoothedPct = if (!hasSample) instant else (smoothedPct * 0.78f + instant * 0.22f)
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
            coldRevving -> "COLD REV"
            rpmF >= amber -> "HIGH RPM"
            richLoad -> "RICH LOAD"
            lugging -> "LUGGING"
            decelRate < -10f -> "HARD BRK"
            throttlePct > 72f -> "HARD THR"
            wrongGearLow -> "SHIFT UP"
            engineBraking -> "ENG BRK"
            coasting && speedKmh < 85f -> "COASTING"
            coolantTempC in 1..54 -> "WARMING"
            fuelTrimStatus == FuelTrimStatus.AIR_LEAK -> "AIR LEAK"
            fuelTrimStatus == FuelTrimStatus.RUNNING_LEAN -> "LEAN MIX"
            fuelTrimStatus == FuelTrimStatus.RUNNING_RICH -> "RICH MIX"
            state == EcoState.OPTIMAL -> "OPTIMAL"
            state == EcoState.GOOD -> "CRUISING"
            state == EcoState.MODERATE -> "ECO DIP"
            else -> "PUSHING"
        }

        return EcoSnapshot(pct, state, hint)
    }
}
