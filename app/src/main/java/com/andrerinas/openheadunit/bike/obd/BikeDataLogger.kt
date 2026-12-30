package com.andrerinas.openheadunit.bike.obd

import com.andrerinas.openheadunit.bike.model.BikeTelemetry
import com.andrerinas.openheadunit.bike.model.ObdConnectionState
import com.andrerinas.openheadunit.bike.model.VehicleProfile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Lightweight 1 Hz ring logger storing ride telemetry for AI-ready CSV/JSON export.
 * Caps memory at 7,200 rows (~2 hours of riding, < 1 MB RAM on 1.8 GB devices).
 */
class BikeDataLogger(private val maxRows: Int = 7200) {

    data class LogRow(
        val wallTimeMs: Long,
        val elapsedSec: Long,
        val source: String,
        val rpm: Int,
        val speedKmh: Float,
        val gear: String,
        val rawThrottlePct: Float,
        val throttlePct: Float,
        val coolantTempC: Int,
        val oilTempC: Int?,
        val intakeTempC: Int,
        val engineLoadPct: Float,
        val absLoadPct: Float?,
        val relThrottlePct: Float?,
        val mafGps: Float,
        val mapKpa: Int?,
        val baroKpa: Int?,
        val altitudeM: Int?,
        val timingAdvDeg: Float?,
        val injTimingDeg: Float?,
        val stftPct: Float?,
        val ltftPct: Float?,
        val cmdLambda: Float?,
        val wbO2Lambda: Float?,
        val wbO2V: Float?,
        val nbO2V: Float?,
        val fuelLoop: String?,
        val evapPurgePct: Float?,
        val batteryV: Float,
        val instKmpl: Float,
        val avgKmpl: Float,
        val fuelUsedL: Float,
        val odoKm: Float,
        val tripKm: Float,
        val runTimeSec: Int?
    )

    private val lock = Any()
    private val rows = ArrayDeque<LogRow>(512)
    private var lastSampleElapsedMs: Long = 0L

    val count: Int
        get() = synchronized(lock) { rows.size }

    fun recordIfDue(nowElapsedMs: Long, t: BikeTelemetry) {
        if (t.connectionState != ObdConnectionState.CONNECTED && t.connectionState != ObdConnectionState.DEMO) {
            return
        }
        synchronized(lock) {
            if (lastSampleElapsedMs != 0L && nowElapsedMs - lastSampleElapsedMs < SAMPLE_INTERVAL_MS) {
                return
            }
            lastSampleElapsedMs = nowElapsedMs
            if (rows.size >= maxRows) {
                rows.removeFirst()
            }
            val adv = t.advanced
            rows.addLast(
                LogRow(
                    wallTimeMs = System.currentTimeMillis(),
                    elapsedSec = t.sessionElapsedSec,
                    source = if (t.connectionState == ObdConnectionState.CONNECTED) "OBD" else "DEMO",
                    rpm = t.rpm,
                    speedKmh = t.speedKmh,
                    gear = t.gearLabel,
                    rawThrottlePct = t.rawThrottlePct,
                    throttlePct = t.throttlePct,
                    coolantTempC = t.coolantTempC,
                    oilTempC = adv.oilTempC,
                    intakeTempC = t.intakeTempC,
                    engineLoadPct = t.engineLoadPct,
                    absLoadPct = adv.absLoadPct,
                    relThrottlePct = adv.relThrottlePct,
                    mafGps = t.mafGps,
                    mapKpa = adv.mapKpa,
                    baroKpa = adv.baroKpa,
                    altitudeM = adv.altitudeM,
                    timingAdvDeg = adv.timingAdvanceDeg,
                    injTimingDeg = adv.injectionTimingDeg,
                    stftPct = adv.stftPct,
                    ltftPct = adv.ltftPct,
                    cmdLambda = adv.commandedLambda,
                    wbO2Lambda = adv.widebandO2Lambda,
                    wbO2V = adv.widebandO2VoltageV,
                    nbO2V = adv.narrowbandO2VoltageV,
                    fuelLoop = adv.fuelSystemStatus,
                    evapPurgePct = adv.evapPurgePct,
                    batteryV = t.batteryVoltageV,
                    instKmpl = t.instantFuelKmL,
                    avgKmpl = t.avgFuelKmL,
                    fuelUsedL = t.tripFuelUsedL,
                    odoKm = t.odometerKm,
                    tripKm = t.tripDistanceKm,
                    runTimeSec = adv.runTimeSec
                )
            )
        }
    }

    fun clear() {
        synchronized(lock) {
            rows.clear()
            lastSampleElapsedMs = 0L
        }
    }

    fun exportCsv(): String {
        val snapshot = synchronized(lock) { rows.toList() }
        val fmt = isoFormat()
        val sb = StringBuilder(snapshot.size * 180 + 512)
        sb.appendLine(
            "timestamp_iso,elapsed_s,source,rpm,speed_kmh,gear,raw_throttle_pct,throttle_pct," +
                "coolant_temp_c,oil_temp_c,intake_temp_c,engine_load_pct,abs_load_pct,rel_throttle_pct," +
                "maf_gps,map_kpa,baro_kpa,altitude_m,timing_adv_deg,inj_timing_deg,stft_pct,ltft_pct," +
                "cmd_lambda,wb_o2_lambda,wb_o2_v,nb_o2_v,fuel_loop,evap_purge_pct,battery_v," +
                "inst_kmpl,avg_kmpl,fuel_used_l,odo_km,trip_km,run_time_s"
        )
        for (r in snapshot) {
            sb.append(fmt.format(Date(r.wallTimeMs))).append(',')
            sb.append(r.elapsedSec).append(',')
            sb.append(r.source).append(',')
            sb.append(r.rpm).append(',')
            sb.append(f1(r.speedKmh)).append(',')
            sb.append(r.gear).append(',')
            sb.append(f1(r.rawThrottlePct)).append(',')
            sb.append(f1(r.throttlePct)).append(',')
            sb.append(r.coolantTempC).append(',')
            sb.append(r.oilTempC ?: "").append(',')
            sb.append(r.intakeTempC).append(',')
            sb.append(f1(r.engineLoadPct)).append(',')
            sb.append(r.absLoadPct?.let(::f1) ?: "").append(',')
            sb.append(r.relThrottlePct?.let(::f1) ?: "").append(',')
            sb.append(f2(r.mafGps)).append(',')
            sb.append(r.mapKpa ?: "").append(',')
            sb.append(r.baroKpa ?: "").append(',')
            sb.append(r.altitudeM ?: "").append(',')
            sb.append(r.timingAdvDeg?.let(::f1) ?: "").append(',')
            sb.append(r.injTimingDeg?.let(::f1) ?: "").append(',')
            sb.append(r.stftPct?.let(::f1) ?: "").append(',')
            sb.append(r.ltftPct?.let(::f1) ?: "").append(',')
            sb.append(r.cmdLambda?.let(::f3) ?: "").append(',')
            sb.append(r.wbO2Lambda?.let(::f3) ?: "").append(',')
            sb.append(r.wbO2V?.let(::f2) ?: "").append(',')
            sb.append(r.nbO2V?.let(::f3) ?: "").append(',')
            sb.append(r.fuelLoop?.replace(',', ' ') ?: "").append(',')
            sb.append(r.evapPurgePct?.let(::f1) ?: "").append(',')
            sb.append(f2(r.batteryV)).append(',')
            sb.append(f2(r.instKmpl)).append(',')
            sb.append(f2(r.avgKmpl)).append(',')
            sb.append(f3(r.fuelUsedL)).append(',')
            sb.append(f2(r.odoKm)).append(',')
            sb.append(f2(r.tripKm)).append(',')
            sb.append(r.runTimeSec ?: "")
            sb.append('\n')
        }
        return sb.toString()
    }

    fun exportJson(profile: VehicleProfile, latest: BikeTelemetry): String {
        val snapshot = synchronized(lock) { rows.toList() }
        val fmt = isoFormat()
        val sb = StringBuilder(snapshot.size * 340 + 1024)
        sb.append("{\n")
        sb.append("  \"format\": \"bikepilot-ai-telemetry-v1\",\n")
        sb.append("  \"exported_at\": \"").append(fmt.format(Date())).append("\",\n")
        sb.append("  \"vehicle\": {\n")
        sb.append("    \"name\": \"").append(esc(profile.vehicleName)).append("\",\n")
        sb.append("    \"type\": \"").append(profile.vehicleType.id).append("\",\n")
        sb.append("    \"gears\": ").append(profile.totalGears).append(",\n")
        sb.append("    \"top_rpm\": ").append(profile.topRpm).append(",\n")
        sb.append("    \"redline_rpm\": ").append(profile.redlineRpm).append(",\n")
        sb.append("    \"tank_l\": ").append(f1(profile.tankCapacityL)).append(",\n")
        sb.append("    \"speed_scale\": ").append(f3(profile.speedScale)).append(",\n")
        sb.append("    \"speed_offset_kmh\": ").append(f1(profile.speedOffsetKmh)).append(",\n")
        sb.append("    \"throttle_min_pct\": ").append(f1(profile.throttleMinPct)).append(",\n")
        sb.append("    \"throttle_max_pct\": ").append(f1(profile.throttleMaxPct)).append("\n")
        sb.append("  },\n")
        sb.append("  \"summary\": {\n")
        sb.append("    \"sample_count\": ").append(snapshot.size).append(",\n")
        sb.append("    \"max_rpm\": ").append(latest.maxRpm).append(",\n")
        sb.append("    \"max_speed_kmh\": ").append(latest.maxSpeedKmh).append(",\n")
        sb.append("    \"peak_temp_c\": ").append(latest.peakTempC).append(",\n")
        sb.append("    \"trip_km\": ").append(f2(latest.tripDistanceKm)).append(",\n")
        sb.append("    \"trip_fuel_used_l\": ").append(f3(latest.tripFuelUsedL)).append(",\n")
        sb.append("    \"avg_kmpl\": ").append(f2(latest.avgFuelKmL)).append(",\n")
        sb.append("    \"dist_since_dtc_clear_km\": ").append(latest.advanced.distSinceClearKm ?: "null").append(",\n")
        sb.append("    \"time_since_dtc_clear_min\": ").append(latest.advanced.timeSinceClearMin ?: "null").append("\n")
        sb.append("  },\n")
        sb.append("  \"analysis_hint\": \"Analyze fuel efficiency, AFR/fuel trims (STFT+LTFT), timing advance vs RPM/load, thermal behavior, and gear shift points to suggest optimization.\",\n")
        sb.append("  \"samples\": [\n")
        for ((i, r) in snapshot.withIndex()) {
            sb.append("    {\"t\":\"").append(fmt.format(Date(r.wallTimeMs))).append("\",")
            sb.append("\"src\":\"").append(r.source).append("\",")
            sb.append("\"rpm\":").append(r.rpm).append(",")
            sb.append("\"spd\":").append(f1(r.speedKmh)).append(",")
            sb.append("\"g\":\"").append(r.gear).append("\",")
            sb.append("\"thr_raw\":").append(f1(r.rawThrottlePct)).append(",")
            sb.append("\"thr\":").append(f1(r.throttlePct)).append(",")
            sb.append("\"temp\":").append(r.coolantTempC).append(",")
            sb.append("\"oil\":").append(r.oilTempC ?: "null").append(",")
            sb.append("\"iat\":").append(r.intakeTempC).append(",")
            sb.append("\"load\":").append(f1(r.engineLoadPct)).append(",")
            sb.append("\"abs_load\":").append(r.absLoadPct?.let(::f1) ?: "null").append(",")
            sb.append("\"maf\":").append(f2(r.mafGps)).append(",")
            sb.append("\"map\":").append(r.mapKpa ?: "null").append(",")
            sb.append("\"baro\":").append(r.baroKpa ?: "null").append(",")
            sb.append("\"alt_m\":").append(r.altitudeM ?: "null").append(",")
            sb.append("\"tim\":").append(r.timingAdvDeg?.let(::f1) ?: "null").append(",")
            sb.append("\"inj\":").append(r.injTimingDeg?.let(::f1) ?: "null").append(",")
            sb.append("\"stft\":").append(r.stftPct?.let(::f1) ?: "null").append(",")
            sb.append("\"ltft\":").append(r.ltftPct?.let(::f1) ?: "null").append(",")
            sb.append("\"cmd_lam\":").append(r.cmdLambda?.let(::f3) ?: "null").append(",")
            sb.append("\"wb_lam\":").append(r.wbO2Lambda?.let(::f3) ?: "null").append(",")
            sb.append("\"nb_o2_v\":").append(r.nbO2V?.let(::f3) ?: "null").append(",")
            sb.append("\"loop\":").append(r.fuelLoop?.let { "\"${esc(it)}\"" } ?: "null").append(",")
            sb.append("\"evap\":").append(r.evapPurgePct?.let(::f1) ?: "null").append(",")
            sb.append("\"batt\":").append(f2(r.batteryV)).append(",")
            sb.append("\"i_kmpl\":").append(f2(r.instKmpl)).append(",")
            sb.append("\"a_kmpl\":").append(f2(r.avgKmpl)).append(",")
            sb.append("\"fuel_l\":").append(f3(r.fuelUsedL)).append("}")
            if (i < snapshot.lastIndex) sb.append(',')
            sb.append('\n')
        }
        sb.append("  ]\n}\n")
        return sb.toString()
    }

    private fun isoFormat(): SimpleDateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }
    private fun f1(v: Float): String = String.format(Locale.US, "%.1f", v)
    private fun f2(v: Float): String = String.format(Locale.US, "%.2f", v)
    private fun f3(v: Float): String = String.format(Locale.US, "%.3f", v)
    private fun esc(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")

    companion object {
        private const val SAMPLE_INTERVAL_MS = 1_000L
    }
}
