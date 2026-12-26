package com.andrerinas.openheadunit.bike.model

import org.json.JSONArray
import org.json.JSONObject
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

    fun evaluateSafetyAlert(t: BikeTelemetry, profile: VehicleProfile, enabled: Boolean): ShiftAlertLevel {
        if (!enabled) return ShiftAlertLevel.NONE
        val active = t.connectionState == ObdConnectionState.CONNECTED || t.connectionState == ObdConnectionState.DEMO
        if (!active || t.rpm < 300) return ShiftAlertLevel.NONE
        return when {
            t.coolantTempC >= profile.coolantWarnC && t.coolantTempC > 0 -> ShiftAlertLevel.OVER_TEMP
            t.batteryVoltageV > 1.0f && t.batteryVoltageV < 12.2f && t.rpm > 1800 -> ShiftAlertLevel.LOW_VOLT
            t.rpm >= profile.redlineRpm -> ShiftAlertLevel.RED
            t.rpm >= profile.amberRpm -> ShiftAlertLevel.AMBER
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
