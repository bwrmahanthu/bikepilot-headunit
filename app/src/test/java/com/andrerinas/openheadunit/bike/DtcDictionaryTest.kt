package com.andrerinas.openheadunit.bike

import com.andrerinas.openheadunit.bike.model.DtcDictionary
import com.andrerinas.openheadunit.bike.model.DtcSeverity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DtcDictionaryTest {

    @Test
    fun decodesKnownCodesWithAccurateSeverity() {
        val lean = DtcDictionary.decode("p0171")
        assertEquals("P0171", lean.code)
        assertTrue(lean.description.contains("lean", ignoreCase = true))
        assertEquals(DtcSeverity.WARNING, lean.severity)
        assertFalse(lean.isPending)

        val misfire = DtcDictionary.decode("P0300", isPending = true)
        assertEquals(DtcSeverity.CRITICAL, misfire.severity)
        assertTrue(misfire.isPending)

        val fan = DtcDictionary.decode("P0480")
        assertTrue(fan.description.contains("fan", ignoreCase = true))
        assertEquals(DtcSeverity.CRITICAL, fan.severity)
    }

    @Test
    fun providesMeaningfulFallbacksForUnknownPrefixes() {
        val mfg = DtcDictionary.decode("P1234")
        assertTrue(mfg.description.contains("Manufacturer-specific", ignoreCase = true))

        val ign = DtcDictionary.decode("P0399")
        assertTrue(ign.description.contains("ignition", ignoreCase = true))
        assertEquals(DtcSeverity.CRITICAL, ign.severity)

        val trans = DtcDictionary.decode("P0799")
        assertTrue(trans.description.contains("transmission", ignoreCase = true))

        val abs = DtcDictionary.decode("C0555")
        assertTrue(abs.description.contains("Chassis", ignoreCase = true))

        val body = DtcDictionary.decode("B0999")
        assertTrue(body.description.contains("Body", ignoreCase = true))

        val net = DtcDictionary.decode("U0401")
        assertTrue(net.description.contains("Network", ignoreCase = true))
    }
}
