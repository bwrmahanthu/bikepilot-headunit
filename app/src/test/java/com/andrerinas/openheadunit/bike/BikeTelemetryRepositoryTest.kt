package com.andrerinas.openheadunit.bike

import android.content.Context
import android.content.SharedPreferences
import com.andrerinas.openheadunit.bike.obd.BikeTelemetryRepository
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
}
