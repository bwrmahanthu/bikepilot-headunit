package com.andrerinas.openheadunit.bike

import com.andrerinas.openheadunit.bike.obd.Elm327Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Elm327ProtocolTest {

    @Test
    fun initCommandsIncludeProtocolAndCoreAtSetup() {
        val cmds = Elm327Protocol.initCommands("6")
        assertEquals(listOf("ATZ", "ATE0", "ATL0", "ATS0", "ATH0", "ATSP6"), cmds)

        val fallback = Elm327Protocol.initCommands("invalid")
        assertEquals("ATSP0", fallback.last())
    }

    @Test
    fun parseRpmHandlesSpacesCompactAndSearchingPrefix() {
        assertEquals(1726, Elm327Protocol.parseRpm("41 0C 1A F8\r>"))
        assertEquals(1726, Elm327Protocol.parseRpm("410C1AF8"))
        assertEquals(3400, Elm327Protocol.parseRpm("SEARCHING...\r\n41 0C 35 20\r>"))
        assertEquals(4000, Elm327Protocol.parseRpm("010C\r7E8 04 41 0C 3E 80\r>"))
    }

    @Test
    fun parseSpeedCoolantThrottleLoadIntakeMafMapVoltage() {
        assertEquals(85, Elm327Protocol.parseSpeed("41 0D 55\r>"))
        assertEquals(92, Elm327Protocol.parseCoolantTemp("41 05 84\r>"))
        assertEquals(-40, Elm327Protocol.parseCoolantTemp("41 05 00\r>"))
        assertEquals(50.2f, Elm327Protocol.parseThrottle("41 11 80\r>")!!, 0.2f)
        assertEquals(100.0f, Elm327Protocol.parseEngineLoad("41 04 FF\r>")!!, 0.01f)
        assertEquals(35, Elm327Protocol.parseIntakeTemp("41 0F 4B\r>"))
        assertEquals(12.34f, Elm327Protocol.parseMaf("41 10 04 D2\r>")!!, 0.01f)
        assertEquals(101, Elm327Protocol.parseMap("41 0B 65\r>"))
        assertEquals(14.12f, Elm327Protocol.parseModuleVoltage("41 42 37 28\r>")!!, 0.01f)
    }

    @Test
    fun parseMonitorStatusDecodesMilAndDtcCount() {
        val status = Elm327Protocol.parseMonitorStatus("41 01 83 07 65 00\r>")
        assertNotNull(status)
        assertTrue(status!!.milOn)
        assertEquals(3, status.dtcCount)

        val clear = Elm327Protocol.parseMonitorStatus("41 01 00 07 65 00\r>")
        assertNotNull(clear)
        assertFalse(clear!!.milOn)
        assertEquals(0, clear.dtcCount)
    }

    @Test
    fun parseSupportedPidsDecodesBitmask() {
        // BE 1F A8 13 -> includes 01, 03, 04, 05, 06, 07, 0C, 0D, 0F, 10, 11, 13, 15, 1C, 1F, 20
        val pids = Elm327Protocol.parseSupportedPids("41 00 BE 1F A8 13\r>")
        assertTrue(pids.contains("01"))
        assertTrue(pids.contains("04"))
        assertTrue(pids.contains("05"))
        assertTrue(pids.contains("0C"))
        assertTrue(pids.contains("0D"))
        assertTrue(pids.contains("0F"))
        assertTrue(pids.contains("10"))
        assertTrue(pids.contains("11"))
        assertTrue(pids.contains("20"))
        assertFalse(pids.contains("02"))
    }

    @Test
    fun parseAtrvVoltageHandlesUnitsAndErrors() {
        assertEquals(12.6f, Elm327Protocol.parseAtrvVoltage("12.6V\r>")!!, 0.01f)
        assertEquals(14.1f, Elm327Protocol.parseAtrvVoltage("ATRV\r14.1\r>")!!, 0.01f)
        assertNull(Elm327Protocol.parseAtrvVoltage("NO DATA"))
        assertNull(Elm327Protocol.parseAtrvVoltage("UNABLE TO CONNECT"))
    }

    @Test
    fun parseDtcsDecodesIso9141AndCanMultiFrame() {
        // ISO 9141 single frame: 3 pairs, zero-padded
        val iso = Elm327Protocol.parseDtcs("43 01 33 03 01 00 00\r>", isPending = false)
        assertEquals(listOf("P0133", "P0301"), iso.map { it.code })
        assertTrue(iso.all { !it.isPending })

        // CAN ISO 15765-4 multi-frame with count byte (04) and 4 DTCs
        val can = Elm327Protocol.parseDtcs(
            "00A\r\n0: 43 04 01 71 03 00\r\n1: 04 20 81 05 00 00\r>",
            isPending = false
        )
        assertEquals(listOf("P0171", "P0300", "P0420", "B0105"), can.map { it.code })

        // Pending Mode 07 (0x47)
        val pending = Elm327Protocol.parseDtcs("7E8 04 47 01 01 22\r>", isPending = true)
        assertEquals(listOf("P0122"), pending.map { it.code })
        assertTrue(pending.first().isPending)

        // All-zero / no DTCs
        assertTrue(Elm327Protocol.parseDtcs("43 00 00 00 00 00 00\r>").isEmpty())
        assertTrue(Elm327Protocol.parseDtcs("43 00\r>").isEmpty())
    }

    @Test
    fun decodeDtcPairCoversAllFourSaeJ2012Prefixes() {
        assertEquals("P0171", Elm327Protocol.decodeDtcPair(0x01, 0x71))
        assertEquals("C0035", Elm327Protocol.decodeDtcPair(0x40, 0x35))
        assertEquals("B1234", Elm327Protocol.decodeDtcPair(0x92, 0x34))
        assertEquals("U0100", Elm327Protocol.decodeDtcPair(0xC1, 0x00))
    }

    @Test
    fun handlesGarbageNoDataStoppedAndClearResponses() {
        val errorResponses = listOf("", "   ", "NO DATA", "UNABLE TO CONNECT", "STOPPED", "CAN ERROR", "?")
        for (input in errorResponses) {
            assertTrue("Expected error for '$input'", Elm327Protocol.isErrorResponse(input))
            assertNull(Elm327Protocol.parseRpm(input))
            assertNull(Elm327Protocol.parseSpeed(input))
            assertNull(Elm327Protocol.parseCoolantTemp(input))
            assertTrue(Elm327Protocol.parseDtcs(input).isEmpty())
        }

        // Arbitrary non-hex garbage must yield no parsed values without crashing.
        val garbage = "ZZZZ"
        assertTrue(Elm327Protocol.extractHexBytes(garbage).isEmpty())
        assertNull(Elm327Protocol.parseRpm(garbage))
        assertNull(Elm327Protocol.parseSpeed(garbage))
        assertNull(Elm327Protocol.parseCoolantTemp(garbage))
        assertNull(Elm327Protocol.parseAtrvVoltage(garbage))
        assertTrue(Elm327Protocol.parseDtcs(garbage).isEmpty())

        assertTrue(Elm327Protocol.isClearDtcSuccess("44\r>"))
        assertTrue(Elm327Protocol.isClearDtcSuccess("OK\r>"))
        assertFalse(Elm327Protocol.isClearDtcSuccess("NO DATA\r>"))
        assertFalse(Elm327Protocol.isClearDtcSuccess("ERROR\r>"))
    }

    @Test
    fun parseScram411AdvancedPids() {
        assertEquals(5.0f, Elm327Protocol.parseTimingAdvance("410E8A")!!, 0.05f)
        assertEquals(0.0f, Elm327Protocol.parseFuelTrim("410680", 0x06)!!, 0.05f)
        assertEquals(0.0f, Elm327Protocol.parseFuelTrim("410780", 0x07)!!, 0.05f)
        assertEquals(101, Elm327Protocol.parseBaroPressure("413365"))
        assertEquals(0x01, Elm327Protocol.parseFuelSystemStatus("41030101"))
        assertEquals(1.0f, Elm327Protocol.parseCommandedLambda("41448000")!!, 0.01f)
        val wb = Elm327Protocol.parseWidebandO2("412480009FD7")!!
        assertEquals(1.0f, wb.first, 0.01f)
        assertEquals(4.99f, wb.second, 0.05f)
        assertEquals(5886, Elm327Protocol.parseDistanceKm("413116FE", 0x31))
        assertEquals(9008, Elm327Protocol.parseMinutes("414E2330", 0x4E))
        assertEquals(255, Elm327Protocol.parseWarmups("4130FF"))
        assertEquals(1, Elm327Protocol.parseSingleByte("415101", 0x51))
        assertEquals(0, Elm327Protocol.parseOilTemp("415C28"))
        assertEquals(0.0f, Elm327Protocol.parseInjectionTiming("415D6900")!!, 0.05f)
        assertEquals("Ready", Elm327Protocol.parseMonitorCycleStatus("414100076000"))
    }
}
