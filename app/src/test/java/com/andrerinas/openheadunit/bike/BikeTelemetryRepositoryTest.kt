package com.andrerinas.openheadunit.bike

import android.content.Context
import android.content.SharedPreferences
import com.andrerinas.openheadunit.bike.model.ObdConnectionState
import com.andrerinas.openheadunit.bike.obd.BikeTelemetryRepository
import com.andrerinas.openheadunit.bike.obd.DemoFrame
import com.andrerinas.openheadunit.bike.obd.DemoTelemetrySource
import com.andrerinas.openheadunit.utils.Settings
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyFloat
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock

class BikeTelemetryRepositoryTest {

    private fun fakeSettings(initial: Map<String, Any> = emptyMap()): Pair<Settings, MutableMap<String, Any>> {
        val store = initial.toMutableMap()
        val mockContext = mock(Context::class.java)
        val mockPrefs = mock(SharedPreferences::class.java)
        val mockEditor = mock(SharedPreferences.Editor::class.java)

        `when`(mockContext.getSharedPreferences(anyString(), anyInt())).thenReturn(mockPrefs)
        `when`(mockPrefs.edit()).thenReturn(mockEditor)
        `when`(mockPrefs.contains(anyString())).thenAnswer { inv ->
            store.containsKey(inv.getArgument<String>(0))
        }

        `when`(mockPrefs.getString(anyString(), anyString())).thenAnswer { inv ->
            (store[inv.getArgument<String>(0)] as? String) ?: inv.getArgument<String>(1)
        }
        `when`(mockPrefs.getInt(anyString(), anyInt())).thenAnswer { inv ->
            (store[inv.getArgument<String>(0)] as? Int) ?: inv.getArgument<Int>(1)
        }
        `when`(mockPrefs.getFloat(anyString(), anyFloat())).thenAnswer { inv ->
            (store[inv.getArgument<String>(0)] as? Float) ?: inv.getArgument<Float>(1)
        }
        `when`(mockPrefs.getBoolean(anyString(), anyBoolean())).thenAnswer { inv ->
            (store[inv.getArgument<String>(0)] as? Boolean) ?: inv.getArgument<Boolean>(1)
        }

        `when`(mockEditor.putFloat(anyString(), anyFloat())).thenAnswer { inv ->
            store[inv.getArgument<String>(0)] = inv.getArgument<Float>(1)
            mockEditor
        }
        `when`(mockEditor.putString(anyString(), anyString())).thenAnswer { inv ->
            store[inv.getArgument<String>(0)] = inv.getArgument<String>(1)
            mockEditor
        }
        `when`(mockEditor.putInt(anyString(), anyInt())).thenAnswer { inv ->
            store[inv.getArgument<String>(0)] = inv.getArgument<Int>(1)
            mockEditor
        }
        `when`(mockEditor.putBoolean(anyString(), anyBoolean())).thenAnswer { inv ->
            store[inv.getArgument<String>(0)] = inv.getArgument<Boolean>(1)
            mockEditor
        }

        return Settings(mockContext) to store
    }

    @Test
    fun loadsPersistedDistancesAndSupportsSetAndResets() {
        val (settings, _) = fakeSettings()
        settings.bikeOdometerKm = 1745.2f
        settings.bikeTrip2Km = 18.6f

        var fakeNow = 1000L
        val repo = BikeTelemetryRepository(mock(Context::class.java), settings, clockMs = { fakeNow })

        assertEquals(1745.2f, repo.telemetry.value.odometerKm, 0.001f)
        assertEquals(18.6f, repo.telemetry.value.trip2DistanceKm, 0.001f)

        // setOdometerKm clamps negative/non-finite to 0f and persists
        repo.setOdometerKm(-50f)
        assertEquals(0f, repo.telemetry.value.odometerKm, 0.001f)
        assertEquals(0f, settings.bikeOdometerKm, 0.001f)

        repo.setOdometerKm(Float.NaN)
        assertEquals(0f, repo.telemetry.value.odometerKm, 0.001f)

        repo.setOdometerKm(2500.5f)
        assertEquals(2500.5f, repo.telemetry.value.odometerKm, 0.001f)
        assertEquals(2500.5f, settings.bikeOdometerKm, 0.001f)

        // resetTrip2 clears Trip 2 and persists 0f while preserving odometer
        repo.resetTrip2()
        assertEquals(0f, repo.telemetry.value.trip2DistanceKm, 0.001f)
        assertEquals(0f, settings.bikeTrip2Km, 0.001f)
        assertEquals(2500.5f, repo.telemetry.value.odometerKm, 0.001f)

        // resetTrip delegates to resetTrip1 without clobbering odometer or saved AVG fuel
        settings.bikeAvgFuelKmL = 29.4f
        val repoWithAvg = BikeTelemetryRepository(mock(Context::class.java), settings, clockMs = { fakeNow })
        repoWithAvg.resetTrip()
        assertEquals(0f, repoWithAvg.telemetry.value.tripDistanceKm, 0.001f)
        assertEquals(2500.5f, repoWithAvg.telemetry.value.odometerKm, 0.001f)
        assertEquals(29.4f, repoWithAvg.telemetry.value.avgFuelKmL, 0.01f)
        assertEquals(29.4f, settings.bikeAvgFuelKmL, 0.01f)
    }

    @Test
    fun independentAvgFuelAccumulatorSurvivesTripResetAndResetsIndependently() {
        val (settings, _) = fakeSettings(
            mapOf(
                "bike-odometer-km" to 1000f,
                "bike-trip1-km" to 10f,
                "bike-trip2-km" to 4f,
                "bike-trip-fuel-used-l" to 0.30f,
                "bike-avg-fuel-kml" to 99.0f, // stale saved value must not override the accumulator
                "bike-avg-fuel-distance-km" to 20f,
                "bike-avg-fuel-used-l" to 0.60f
            )
        )
        val repo = BikeTelemetryRepository(mock(Context::class.java), settings, clockMs = { 2000L })

        // 20 km / 0.60 L -> 33.33 km/L (ignoring stale 99.0 saved average)
        assertEquals(33.33f, repo.telemetry.value.avgFuelKmL, 0.05f)

        // Resetting Trip 1 clears trip readings but leaves AVG FUEL and its accumulator untouched.
        repo.resetTrip1()
        assertEquals(0f, repo.telemetry.value.tripDistanceKm, 0.001f)
        assertEquals(0f, repo.telemetry.value.tripFuelUsedL, 0.001f)
        assertEquals(33.33f, repo.telemetry.value.avgFuelKmL, 0.05f)
        assertEquals(20f, settings.bikeAvgFuelDistanceKm, 0.001f)
        assertEquals(0.60f, settings.bikeAvgFuelUsedL, 0.001f)
        assertEquals(1000f, repo.telemetry.value.odometerKm, 0.001f)

        // A fresh repository still restores AVG FUEL from the independent accumulator.
        val reopened = BikeTelemetryRepository(mock(Context::class.java), settings, clockMs = { 3000L })
        assertEquals(33.33f, reopened.telemetry.value.avgFuelKmL, 0.05f)

        // Resetting AVG FUEL clears the accumulator and shows "--" (0f) without touching trips/odo.
        settings.bikeTrip1Km = 7.5f
        settings.bikeTripFuelUsedL = 0.25f
        val beforeReset = BikeTelemetryRepository(mock(Context::class.java), settings, clockMs = { 4000L })
        beforeReset.resetAvgFuel()
        assertEquals(0f, beforeReset.telemetry.value.avgFuelKmL, 0.001f)
        assertEquals(7.5f, beforeReset.telemetry.value.tripDistanceKm, 0.001f)
        assertEquals(0.25f, beforeReset.telemetry.value.tripFuelUsedL, 0.001f)
        assertEquals(1000f, beforeReset.telemetry.value.odometerKm, 0.001f)
        assertEquals(0f, settings.bikeAvgFuelDistanceKm, 0.001f)
        assertEquals(0f, settings.bikeAvgFuelUsedL, 0.001f)
        assertEquals(0f, settings.bikeAvgFuelKmL, 0.001f)

        // Reset persists (including across restart) and does not resurrect the legacy saved average.
        val afterReset = BikeTelemetryRepository(mock(Context::class.java), settings, clockMs = { 5000L })
        assertEquals(0f, afterReset.telemetry.value.avgFuelKmL, 0.001f)
    }

    @Test
    fun resetFuelUsedClearsOnlyFuelAndPreservesTripsAvgOdoAndBest() {
        val (settings, _) = fakeSettings(
            mapOf(
                "bike-odometer-km" to 27852f,
                "bike-trip1-km" to 87.51f,
                "bike-trip2-km" to 42.0f,
                "bike-trip-fuel-used-l" to 2.312f,
                "bike-avg-fuel-kml" to 37.85f,
                "bike-avg-fuel-distance-km" to 87.51f,
                "bike-avg-fuel-used-l" to 2.312f,
                "bike-fuel-ema-kml" to 38.2f,
                "bike-best-0-60-s" to 4.2f,
                "bike-ride-history-json" to "[{\"distanceKm\":12.3}]"
            )
        )
        val repo = BikeTelemetryRepository(mock(Context::class.java), settings, clockMs = { 1000L })
        repo.resetFuelUsed()

        assertEquals(0f, repo.telemetry.value.tripFuelUsedL, 0.001f)
        assertEquals(87.51f, repo.telemetry.value.tripDistanceKm, 0.001f)
        assertEquals(42.0f, repo.telemetry.value.trip2DistanceKm, 0.001f)
        assertEquals(27852f, repo.telemetry.value.odometerKm, 0.001f)
        assertEquals(37.85f, repo.telemetry.value.avgFuelKmL, 0.05f)

        assertEquals(0f, settings.bikeTripFuelUsedL, 0.001f)
        assertEquals(87.51f, settings.bikeTrip1Km, 0.001f)
        assertEquals(42.0f, settings.bikeTrip2Km, 0.001f)
        assertEquals(27852f, settings.bikeOdometerKm, 0.001f)
        assertEquals(87.51f, settings.bikeAvgFuelDistanceKm, 0.001f)
        assertEquals(2.312f, settings.bikeAvgFuelUsedL, 0.001f)
        assertEquals(37.85f, settings.bikeAvgFuelKmL, 0.05f)
        assertEquals(38.2f, settings.bikeFuelEmaKmL, 0.001f)
        assertEquals(4.2f, settings.bikeBest0to60Sec, 0.001f)
        assertEquals("[{\"distanceKm\":12.3}]", settings.bikeRideHistoryJson)

        val reopened = BikeTelemetryRepository(mock(Context::class.java), settings, clockMs = { 2000L })
        assertEquals(0f, reopened.telemetry.value.tripFuelUsedL, 0.001f)
        assertEquals(87.51f, reopened.telemetry.value.tripDistanceKm, 0.001f)
        assertEquals(37.85f, reopened.telemetry.value.avgFuelKmL, 0.05f)
    }

    @Test
    fun demoModeLeavesSavedCountersBestTimersAndRideHistoryStatic() {
        val historyJson = "[{\"distanceKm\":12.3}]"
        val initial = mapOf(
            "bike-odometer-km" to 27852f,
            "bike-trip1-km" to 87.51f,
            "bike-trip2-km" to 42f,
            "bike-trip-fuel-used-l" to 2.312f,
            "bike-avg-fuel-kml" to 37.85f,
            "bike-avg-fuel-distance-km" to 87.51f,
            "bike-avg-fuel-used-l" to 2.312f,
            "bike-fuel-ema-kml" to 38.2f,
            "bike-best-0-60-s" to 4.2f,
            "bike-best-0-100-s" to 8.8f,
            "bike-best-40-80-s" to 3.1f,
            "bike-ride-history-json" to historyJson,
            "obd-demo-mode" to false
        )
        val (settings, store) = fakeSettings(initial)
        var fakeNow = 10_000L
        val repo = BikeTelemetryRepository(mock(Context::class.java), settings, clockMs = { fakeNow })
        repo.startDemoMode()

        val frame = DemoFrame(
            rpm = 7200,
            speedKmh = 128f,
            gear = 4,
            coolantTempC = 96,
            throttlePct = 82f,
            batteryVoltageV = 14.0f,
            engineLoadPct = 78f,
            intakeTempC = 35,
            mafGps = 32f,
            demoFaultActive = false,
            dtcCodes = emptyList(),
            milOn = false,
            rawPids = emptyList(),
            supportedPids = DemoTelemetrySource.SUPPORTED_PIDS
        )
        repeat(40) {
            repo.applyDemoFrame(frame, repo.profile.value, 0.25f, fakeNow)
            fakeNow += 250L
        }

        val t = repo.telemetry.value
        assertEquals(ObdConnectionState.DEMO, t.connectionState)
        assertEquals(27852f, t.odometerKm, 0.001f)
        assertEquals(87.51f, t.tripDistanceKm, 0.001f)
        assertEquals(42f, t.trip2DistanceKm, 0.001f)
        assertEquals(2.312f, t.tripFuelUsedL, 0.001f)
        assertEquals(37.85f, t.avgFuelKmL, 0.05f)
        assertEquals(0, t.maxRpm)
        assertEquals(0, t.maxSpeedKmh)
        assertEquals(0, t.peakTempC)

        // Let >60s pass, then stop Demo Mode: it must not append a ride-history entry or flush stats.
        fakeNow += 120_000L
        repo.disconnect()
        assertEquals(historyJson, settings.bikeRideHistoryJson)
        val expectedStore = initial.toMutableMap().apply { this["obd-demo-mode"] = true }
        assertEquals(expectedStore, store)
    }

    @Test
    fun migratesLegacyTripStatsIntoIndependentAvgAccumulator() {
        val (settings, _) = fakeSettings(
            mapOf(
                "bike-odometer-km" to 27852f,
                "bike-trip1-km" to 87.51f,
                "bike-trip-fuel-used-l" to 2.312f,
                "bike-avg-fuel-kml" to 37.86f
            )
        )
        val repo = BikeTelemetryRepository(mock(Context::class.java), settings, clockMs = { 1000L })
        // Seeded from legacy Trip 1 stats on first upgrade: 87.51 / 2.312 = 37.85 km/L.
        assertEquals(37.85f, repo.telemetry.value.avgFuelKmL, 0.05f)
        assertEquals(37.86f, settings.bikeAvgFuelKmL, 0.05f)

        repo.resetTrip1()
        assertEquals(0f, repo.telemetry.value.tripDistanceKm, 0.001f)
        assertEquals(0f, repo.telemetry.value.tripFuelUsedL, 0.001f)
        assertEquals(87.51f, settings.bikeAvgFuelDistanceKm, 0.001f)
        assertEquals(2.312f, settings.bikeAvgFuelUsedL, 0.001f)
        assertEquals(37.85f, repo.telemetry.value.avgFuelKmL, 0.05f)
        assertEquals(37.85f, settings.bikeAvgFuelKmL, 0.05f)

        val reopened = BikeTelemetryRepository(mock(Context::class.java), settings, clockMs = { 2000L })
        assertEquals(37.85f, reopened.telemetry.value.avgFuelKmL, 0.05f)
    }

    @Test
    fun legacySavedAvgFuelIsUsedUntilAccumulatorHasData() {
        val (settings, _) = fakeSettings(
            mapOf("bike-avg-fuel-kml" to 29.4f)
        )
        val repo = BikeTelemetryRepository(mock(Context::class.java), settings, clockMs = { 1000L })
        assertEquals(29.4f, repo.telemetry.value.avgFuelKmL, 0.01f)

        // Older builds had no accumulator keys; after a trip reset the saved average still shows.
        repo.resetTrip1()
        assertEquals(29.4f, repo.telemetry.value.avgFuelKmL, 0.01f)

        val reopened = BikeTelemetryRepository(mock(Context::class.java), settings, clockMs = { 2000L })
        assertEquals(29.4f, reopened.telemetry.value.avgFuelKmL, 0.01f)

        reopened.resetAvgFuel()
        val cleared = BikeTelemetryRepository(mock(Context::class.java), settings, clockMs = { 3000L })
        assertEquals(0f, cleared.telemetry.value.avgFuelKmL, 0.001f)
    }
}
