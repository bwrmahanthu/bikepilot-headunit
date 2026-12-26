package com.andrerinas.openheadunit.bike

import com.andrerinas.openheadunit.bike.model.VehicleProfile
import com.andrerinas.openheadunit.bike.obd.DemoTelemetrySource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DemoTelemetrySourceTest {

    @Test
    fun simulatesFullRideCycleWithWarmUpAndGearProgression() {
        val source = DemoTelemetrySource()
        val profile = VehicleProfile(totalGears = 6, topRpm = 12000)

        val dt = 0.066 // ~15 Hz
        var maxRpm = 0
        var maxSpeed = 0f
        var maxGear = 0
        var firstTemp = 0
        var lastTemp = 0

        // Simulate 50 seconds (> 1 full 48s ride loop)
        val steps = (50.0 / dt).toInt()
        for (i in 0 until steps) {
            val frame = source.step(dt, profile)
            if (i == 0) firstTemp = frame.coolantTempC
            lastTemp = frame.coolantTempC
            if (frame.rpm > maxRpm) maxRpm = frame.rpm
            if (frame.speedKmh > maxSpeed) maxSpeed = frame.speedKmh
            if (frame.gear > maxGear) maxGear = frame.gear
            assertTrue("RPM out of bounds: ${frame.rpm}", frame.rpm in 0..profile.topRpm)
            assertTrue("Throttle out of bounds: ${frame.throttlePct}", frame.throttlePct in 0f..100f)
            assertTrue("Voltage unrealistic: ${frame.batteryVoltageV}", frame.batteryVoltageV in 12.0f..15.0f)
            assertTrue("Raw PIDs should be populated", frame.rawPids.isNotEmpty())
        }

        assertEquals(30, firstTemp)
        assertTrue("Coolant should warm up toward ~92°C, got $lastTemp", lastTemp >= 80)
        assertTrue("Expected dynamic RPM sweep, maxRpm=$maxRpm", maxRpm > 6000)
        assertTrue("Expected brisk speed, maxSpeed=$maxSpeed", maxSpeed > 80f)
        assertEquals(6, maxGear)
    }

    @Test
    fun faultInjectionTogglesMilAndDtcsCleanly() {
        val source = DemoTelemetrySource()
        val profile = VehicleProfile()

        val healthy = source.step(0.066, profile)
        assertFalse(healthy.milOn)
        assertFalse(healthy.demoFaultActive)
        assertTrue(healthy.dtcCodes.isEmpty())

        source.setDemoFault(true)
        val faulted = source.step(0.066, profile)
        assertTrue(faulted.milOn)
        assertTrue(faulted.demoFaultActive)
        assertTrue(faulted.dtcCodes.isNotEmpty())

        source.setDemoFault(false)
        val cleared = source.step(0.066, profile)
        assertFalse(cleared.milOn)
        assertFalse(cleared.demoFaultActive)
        assertTrue(cleared.dtcCodes.isEmpty())
    }
}
