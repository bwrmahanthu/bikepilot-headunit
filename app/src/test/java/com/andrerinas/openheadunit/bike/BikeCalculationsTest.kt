package com.andrerinas.openheadunit.bike

import com.andrerinas.openheadunit.bike.model.BikeCalculations
import com.andrerinas.openheadunit.bike.model.FuelUnit
import com.andrerinas.openheadunit.bike.model.SpeedUnit
import com.andrerinas.openheadunit.bike.model.TempUnit
import com.andrerinas.openheadunit.bike.model.VehicleProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BikeCalculationsTest {

    @Test
    fun defaultGearRatiosAreDescendingAndMatchCount() {
        val six = BikeCalculations.defaultGearRatios(6)
        assertEquals(6, six.size)
        for (i in 0 until six.lastIndex) {
            assertTrue("Expected ratio[$i] > ratio[${i + 1}]", six[i] > six[i + 1])
        }

        assertEquals(5, BikeCalculations.defaultGearRatios(5).size)
        assertEquals(4, BikeCalculations.defaultGearRatios(4).size)
    }

    @Test
    fun estimateGearMatchesRatiosAndAppliesHysteresis() {
        val profile = VehicleProfile(totalGears = 6)

        // Stopped -> Neutral; rolling slowly / clutch dip -> holds last gear
        assertEquals(0, BikeCalculations.estimateGear(1350, 0f, profile, previousGear = 0))
        assertEquals(0, BikeCalculations.estimateGear(1400, 0f, profile, previousGear = 1))
        assertEquals(1, BikeCalculations.estimateGear(1400, 2f, profile, previousGear = 1))

        // Exact matches for 1st (180), 3rd (95), 6th (55)
        assertEquals(1, BikeCalculations.estimateGear(5400, 30f, profile, previousGear = 0))
        assertEquals(3, BikeCalculations.estimateGear(5700, 60f, profile, previousGear = 2))
        assertEquals(6, BikeCalculations.estimateGear(5500, 100f, profile, previousGear = 5))

        // Boundary ratio between 2nd (125) and 3rd (95) -> hysteresis holds previousGear
        val boundaryRpm = (50f * 108f).toInt() // slightly closer to 3rd, within hysteresis band of 2nd
        assertEquals(2, BikeCalculations.estimateGear(boundaryRpm, 50f, profile, previousGear = 2))
        assertEquals(3, BikeCalculations.estimateGear(boundaryRpm, 50f, profile, previousGear = 3))
    }

    @Test
    fun gearLabelsRespectMotorcycleVsPrnd() {
        val bike = VehicleProfile(totalGears = 6, hasPrnd = false)
        assertEquals("N", BikeCalculations.gearLabel(0, bike))
        assertEquals("1", BikeCalculations.gearLabel(1, bike))
        assertEquals("6", BikeCalculations.gearLabel(6, bike))

        val car = VehicleProfile(totalGears = 6, hasPrnd = true)
        assertEquals("P", BikeCalculations.gearLabel(-2, car))
        assertEquals("R", BikeCalculations.gearLabel(-1, car))
        assertEquals("N", BikeCalculations.gearLabel(0, car))
        assertEquals("D", BikeCalculations.gearLabel(3, car))
    }

    @Test
    fun fuelAndRangeCalculationsProduceRealisticValues() {
        // Stationary returns 0 instant economy
        assertEquals(0f, BikeCalculations.estimateFuelKmL(0f, 2f, 2f, 28f), 0.001f)

        // MAF-based calculation
        val mafKmL = BikeCalculations.estimateFuelKmL(speedKmh = 90f, mafGps = 10f, throttlePct = 30f, baselineKmL = 28f)
        assertTrue("Expected realistic km/L from MAF, got $mafKmL", mafKmL in 20f..36f)

        // Throttle-based fallback (mafGps = 0)
        val cruiseKmL = BikeCalculations.estimateFuelKmL(speedKmh = 80f, mafGps = 0f, throttlePct = 20f, baselineKmL = 28f)
        val wotKmL = BikeCalculations.estimateFuelKmL(speedKmh = 80f, mafGps = 0f, throttlePct = 95f, baselineKmL = 28f)
        assertTrue(cruiseKmL > wotKmL)

        // Range estimation
        assertEquals(420, BikeCalculations.estimateRangeKm(28f, 15f, 0f))
        assertEquals(320, BikeCalculations.estimateRangeKm(28f, 15f, 100f))
        assertEquals(0, BikeCalculations.estimateRangeKm(28f, 15f, 999f))
    }

    @Test
    fun unitConversionsAndFormatting() {
        assertEquals("100", BikeCalculations.formatSpeed(100f, SpeedUnit.KMH))
        assertEquals("62", BikeCalculations.formatSpeed(100f, SpeedUnit.MPH))

        assertEquals("100°C", BikeCalculations.formatTemp(100, TempUnit.C))
        assertEquals("212°F", BikeCalculations.formatTemp(100, TempUnit.F))

        assertEquals("25.0", BikeCalculations.formatFuel(25f, FuelUnit.KM_L))
        assertEquals("4.0", BikeCalculations.formatFuel(25f, FuelUnit.L_100KM))
        assertEquals("58.8", BikeCalculations.formatFuel(25f, FuelUnit.MPG))
        assertEquals("--", BikeCalculations.formatFuel(0f, FuelUnit.KM_L))

        assertEquals("km/h", BikeCalculations.speedUnitLabel(SpeedUnit.KMH))
        assertEquals("mph", BikeCalculations.speedUnitLabel(SpeedUnit.MPH))
        assertEquals("°C", BikeCalculations.tempUnitLabel(TempUnit.C))
        assertEquals("°F", BikeCalculations.tempUnitLabel(TempUnit.F))
        assertEquals("L/100km", BikeCalculations.fuelUnitLabel(FuelUnit.L_100KM))
    }

    @Test
    fun speedometerCalibrationAppliesScaleOffsetAndStationaryClamp() {
        val defaultProfile = VehicleProfile()
        assertEquals(0f, defaultProfile.calibrateSpeedKmh(0f), 0.001f)
        assertEquals(100f, defaultProfile.calibrateSpeedKmh(100f), 0.001f)

        val calibrated = VehicleProfile(speedScale = 0.92f, speedOffsetKmh = -3f).normalized()
        assertEquals(0f, calibrated.calibrateSpeedKmh(0f), 0.001f)
        assertEquals(0f, calibrated.calibrateSpeedKmh(0.4f), 0.001f)
        assertEquals(89f, calibrated.calibrateSpeedKmh(100f), 0.01f)
        assertEquals(0f, calibrated.calibrateSpeedKmh(2f), 0.001f)

        val extreme = VehicleProfile(speedScale = 5f, speedOffsetKmh = -99f).normalized()
        assertEquals(1.50f, extreme.speedScale, 0.001f)
        assertEquals(-30f, extreme.speedOffsetKmh, 0.001f)
    }

    @Test
    fun exactFuelFlowAltitudeAndRunTimeCalculations() {
        // Sea level 101.325 kPa -> ~0 m, lower baro -> positive altitude
        val sea = BikeCalculations.estimateAltitudeMeters(101)!!
        assertTrue("Expected near sea level, got $sea", sea in -30..80)
        val hill = BikeCalculations.estimateAltitudeMeters(85)!!
        assertTrue("Expected ~1450m elevation at 85 kPa, got $hill", hill in 1300..1650)

        // MAF + lambda + trims fuel flow physics
        val stoichFlow = BikeCalculations.estimateFuelFlowLph(
            mafGps = 3.0f, speedKmh = 60f, throttlePct = 20f, baselineKmL = 30f,
            cmdLambda = 1.0f, stftPct = 0f, ltftPct = 0f
        )
        val richFlow = BikeCalculations.estimateFuelFlowLph(
            mafGps = 3.0f, speedKmh = 60f, throttlePct = 80f, baselineKmL = 30f,
            cmdLambda = 0.90f, stftPct = 5f, ltftPct = 2f
        )
        assertTrue("Rich/positive trim must consume more fuel", richFlow > stoichFlow)

        // Exact trip average = totalKm / totalFuelL
        assertEquals(30.0f, BikeCalculations.exactTripAvgKmL(15.0f, 0.50f, 20f, 28f), 0.05f)
        // Dedicated AVG FUEL accumulator: needs meaningful distance + fuel, then exact ratio
        assertEquals(0f, BikeCalculations.cumulativeAvgKmL(0.04f, 0.001f), 0.001f)
        assertEquals(0f, BikeCalculations.cumulativeAvgKmL(0.05f, 0.0019f), 0.001f)
        assertEquals(30.0f, BikeCalculations.cumulativeAvgKmL(15.0f, 0.50f), 0.01f)
        assertEquals(1.0f, BikeCalculations.cumulativeAvgKmL(1f, 30f), 0.001f)
        assertEquals(99.9f, BikeCalculations.cumulativeAvgKmL(50f, 0.1f), 0.001f)
        assertEquals(0f, BikeCalculations.cumulativeAvgKmL(Float.NaN, 1f), 0.001f)
        assertEquals(0f, BikeCalculations.cumulativeAvgKmL(1f, Float.POSITIVE_INFINITY), 0.001f)
        assertEquals("02:05", BikeCalculations.formatRunTime(125))
        assertEquals("1:01:05", BikeCalculations.formatRunTime(3665))
        assertEquals("Open Loop", BikeCalculations.decodeFuelSystemStatus(0x01))
        assertEquals("Closed Loop", BikeCalculations.decodeFuelSystemStatus(0x02))
        assertEquals("Petrol", BikeCalculations.decodeFuelType(1))

        // Throttle calibration: Scram 411 idle 9.8% -> 0%, WOT 85.0% -> 100%
        val scram = VehicleProfile(throttleMinPct = 9.8f, throttleMaxPct = 85.0f).normalized()
        assertEquals(0f, scram.calibrateThrottlePct(9.8f), 0.1f)
        assertEquals(100f, scram.calibrateThrottlePct(85.0f), 0.1f)
        assertEquals(0f, scram.calibrateThrottlePct(5f), 0.1f)
        assertEquals(100f, scram.calibrateThrottlePct(95f), 0.1f)
        assertEquals(50f, scram.calibrateThrottlePct(47.4f), 0.2f)
    }

    @Test
    fun economyAnalyzerDistinguishesEngineBrakingFromCoasting() {
        val profile = VehicleProfile(totalGears = 5, amberRpm = 5700, redlineRpm = 6200, topRpm = 6500, baselineKmL = 28f)
        val analyzer = com.andrerinas.openheadunit.bike.model.EconomyAnalyzer()

        // Closed throttle, in gear, high RPM at highway speed -> ENG BRK (even >= 85 km/h)
        val eb = analyzer.update(
            rpm = 4400, speedKmh = 90f, throttlePct = 0f,
            instantFuelKmL = 60f, avgFuelKmL = 28f, coolantTempC = 92,
            fuelTrimStatus = com.andrerinas.openheadunit.bike.model.FuelTrimStatus.OK,
            effectiveAmberRpm = 5700, effectiveRedlineRpm = 6200, dtSec = 0.25f,
            profile = profile, gearNumber = 5
        )
        assertEquals("ENG BRK", eb.hint)

        // Single delayed OBD speed dip (-2 km/h in 0.15s) should NOT falsely flash HARD BRK
        val jitter = analyzer.update(
            rpm = 4300, speedKmh = 88f, throttlePct = 0f,
            instantFuelKmL = 60f, avgFuelKmL = 28f, coolantTempC = 92,
            fuelTrimStatus = com.andrerinas.openheadunit.bike.model.FuelTrimStatus.OK,
            effectiveAmberRpm = 5700, effectiveRedlineRpm = 6200, dtSec = 0.15f,
            profile = profile, gearNumber = 5
        )
        assertEquals("ENG BRK", jitter.hint)

        // Clutch pulled in / idle RPM while rolling -> COASTING
        analyzer.reset()
        val coast = analyzer.update(
            rpm = 1350, speedKmh = 45f, throttlePct = 0f,
            instantFuelKmL = 55f, avgFuelKmL = 28f, coolantTempC = 92,
            fuelTrimStatus = com.andrerinas.openheadunit.bike.model.FuelTrimStatus.OK,
            effectiveAmberRpm = 5700, effectiveRedlineRpm = 6200, dtSec = 0.25f,
            profile = profile, gearNumber = 3
        )
        assertEquals("COASTING", coast.hint)
    }
}
