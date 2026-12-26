package com.andrerinas.openheadunit.bike.model

import java.util.Locale

/**
 * Pure-Kotlin lookup table for common generic OBD-II and motorcycle-specific DTCs (SAE J2012).
 * Unknown codes still receive a useful system-based fallback description and severity.
 */
object DtcDictionary {

    private data class Entry(val description: String, val severity: DtcSeverity)

    private val entries: Map<String, Entry> = mapOf(
        // Fuel & Air Metering (P00xx - P02xx)
        "P0010" to Entry("Intake camshaft position actuator circuit (Bank 1)", DtcSeverity.WARNING),
        "P0011" to Entry("Intake camshaft position timing over-advanced (Bank 1)", DtcSeverity.WARNING),
        "P0012" to Entry("Intake camshaft position timing over-retarded (Bank 1)", DtcSeverity.WARNING),
        "P0030" to Entry("O2 sensor heater control circuit (Bank 1, Sensor 1)", DtcSeverity.WARNING),
        "P0031" to Entry("O2 sensor heater control circuit low (Bank 1, Sensor 1)", DtcSeverity.WARNING),
        "P0032" to Entry("O2 sensor heater control circuit high (Bank 1, Sensor 1)", DtcSeverity.WARNING),
        "P0036" to Entry("O2 sensor heater control circuit (Bank 1, Sensor 2)", DtcSeverity.WARNING),
        "P0053" to Entry("O2 sensor heater resistance (Bank 1, Sensor 1)", DtcSeverity.INFO),
        "P0100" to Entry("Mass or volume air flow circuit malfunction", DtcSeverity.WARNING),
        "P0101" to Entry("MAF sensor circuit range/performance problem", DtcSeverity.WARNING),
        "P0102" to Entry("MAF sensor circuit low input", DtcSeverity.WARNING),
        "P0103" to Entry("MAF sensor circuit high input", DtcSeverity.WARNING),
        "P0105" to Entry("MAP / barometric pressure circuit malfunction", DtcSeverity.WARNING),
        "P0106" to Entry("MAP / barometric pressure circuit range/performance", DtcSeverity.WARNING),
        "P0107" to Entry("MAP sensor circuit low input", DtcSeverity.WARNING),
        "P0108" to Entry("MAP sensor circuit high input", DtcSeverity.WARNING),
        "P0110" to Entry("Intake air temperature sensor circuit malfunction", DtcSeverity.INFO),
        "P0111" to Entry("Intake air temperature sensor range/performance", DtcSeverity.INFO),
        "P0112" to Entry("Intake air temperature sensor circuit low input", DtcSeverity.INFO),
        "P0113" to Entry("Intake air temperature sensor circuit high input", DtcSeverity.INFO),
        "P0115" to Entry("Engine coolant temperature sensor circuit malfunction", DtcSeverity.WARNING),
        "P0116" to Entry("Engine coolant temperature sensor range/performance", DtcSeverity.WARNING),
        "P0117" to Entry("Engine coolant temperature sensor circuit low input", DtcSeverity.CRITICAL),
        "P0118" to Entry("Engine coolant temperature sensor circuit high input", DtcSeverity.CRITICAL),
        "P0120" to Entry("Throttle position sensor (TPS) A circuit malfunction", DtcSeverity.WARNING),
        "P0121" to Entry("Throttle position sensor (TPS) A range/performance", DtcSeverity.WARNING),
        "P0122" to Entry("Throttle position sensor (TPS) A circuit low input", DtcSeverity.WARNING),
        "P0123" to Entry("Throttle position sensor (TPS) A circuit high input", DtcSeverity.WARNING),
        "P0125" to Entry("Insufficient coolant temp for closed loop fuel control", DtcSeverity.INFO),
        "P0128" to Entry("Coolant thermostat temperature below regulating level", DtcSeverity.INFO),
        "P0130" to Entry("O2 sensor circuit malfunction (Bank 1, Sensor 1)", DtcSeverity.WARNING),
        "P0131" to Entry("O2 sensor circuit low voltage (Bank 1, Sensor 1)", DtcSeverity.WARNING),
        "P0132" to Entry("O2 sensor circuit high voltage (Bank 1, Sensor 1)", DtcSeverity.WARNING),
        "P0133" to Entry("O2 sensor slow response (Bank 1, Sensor 1)", DtcSeverity.INFO),
        "P0134" to Entry("O2 sensor no activity detected (Bank 1, Sensor 1)", DtcSeverity.WARNING),
        "P0135" to Entry("O2 sensor heater circuit malfunction (Bank 1, Sensor 1)", DtcSeverity.WARNING),
        "P0136" to Entry("O2 sensor circuit malfunction (Bank 1, Sensor 2)", DtcSeverity.INFO),
        "P0137" to Entry("O2 sensor circuit low voltage (Bank 1, Sensor 2)", DtcSeverity.INFO),
        "P0138" to Entry("O2 sensor circuit high voltage (Bank 1, Sensor 2)", DtcSeverity.INFO),
        "P0141" to Entry("O2 sensor heater circuit malfunction (Bank 1, Sensor 2)", DtcSeverity.INFO),
        "P0170" to Entry("Fuel trim malfunction (Bank 1)", DtcSeverity.WARNING),
        "P0171" to Entry("System too lean (Bank 1)", DtcSeverity.WARNING),
        "P0172" to Entry("System too rich (Bank 1)", DtcSeverity.WARNING),
        "P0174" to Entry("System too lean (Bank 2)", DtcSeverity.WARNING),
        "P0175" to Entry("System too rich (Bank 2)", DtcSeverity.WARNING),
        "P0195" to Entry("Engine oil temperature sensor circuit malfunction", DtcSeverity.WARNING),
        "P0196" to Entry("Engine oil temperature sensor range/performance", DtcSeverity.WARNING),
        "P0200" to Entry("Fuel injector circuit malfunction", DtcSeverity.CRITICAL),
        "P0201" to Entry("Fuel injector circuit malfunction - Cylinder 1", DtcSeverity.CRITICAL),
        "P0202" to Entry("Fuel injector circuit malfunction - Cylinder 2", DtcSeverity.CRITICAL),
        "P0203" to Entry("Fuel injector circuit malfunction - Cylinder 3", DtcSeverity.CRITICAL),
        "P0204" to Entry("Fuel injector circuit malfunction - Cylinder 4", DtcSeverity.CRITICAL),
        "P0217" to Entry("Engine coolant over-temperature condition", DtcSeverity.CRITICAL),
        "P0219" to Entry("Engine overspeed condition", DtcSeverity.CRITICAL),
        "P0220" to Entry("Throttle position sensor (TPS) B circuit malfunction", DtcSeverity.WARNING),
        "P0222" to Entry("Throttle position sensor (TPS) B circuit low input", DtcSeverity.WARNING),
        "P0223" to Entry("Throttle position sensor (TPS) B circuit high input", DtcSeverity.WARNING),
        "P0230" to Entry("Fuel pump primary circuit malfunction", DtcSeverity.CRITICAL),
        "P0231" to Entry("Fuel pump secondary circuit low", DtcSeverity.CRITICAL),
        "P0232" to Entry("Fuel pump secondary circuit high", DtcSeverity.WARNING),

        // Ignition & Misfire (P03xx)
        "P0300" to Entry("Random/multiple cylinder misfire detected", DtcSeverity.CRITICAL),
        "P0301" to Entry("Cylinder 1 misfire detected", DtcSeverity.CRITICAL),
        "P0302" to Entry("Cylinder 2 misfire detected", DtcSeverity.CRITICAL),
        "P0303" to Entry("Cylinder 3 misfire detected", DtcSeverity.CRITICAL),
        "P0304" to Entry("Cylinder 4 misfire detected", DtcSeverity.CRITICAL),
        "P0320" to Entry("Ignition/distributor engine speed input circuit", DtcSeverity.CRITICAL),
        "P0325" to Entry("Knock sensor 1 circuit malfunction (Bank 1)", DtcSeverity.WARNING),
        "P0335" to Entry("Crankshaft position sensor A circuit malfunction", DtcSeverity.CRITICAL),
        "P0336" to Entry("Crankshaft position sensor A range/performance", DtcSeverity.CRITICAL),
        "P0340" to Entry("Camshaft position sensor A circuit malfunction", DtcSeverity.CRITICAL),
        "P0341" to Entry("Camshaft position sensor A range/performance", DtcSeverity.WARNING),
        "P0350" to Entry("Ignition coil primary/secondary circuit malfunction", DtcSeverity.CRITICAL),
        "P0351" to Entry("Ignition coil A primary/secondary circuit malfunction", DtcSeverity.CRITICAL),
        "P0352" to Entry("Ignition coil B primary/secondary circuit malfunction", DtcSeverity.CRITICAL),
        "P0353" to Entry("Ignition coil C primary/secondary circuit malfunction", DtcSeverity.CRITICAL),
        "P0354" to Entry("Ignition coil D primary/secondary circuit malfunction", DtcSeverity.CRITICAL),

        // Auxiliary Emissions Controls (P04xx)
        "P0401" to Entry("Exhaust gas recirculation (EGR) flow insufficient", DtcSeverity.INFO),
        "P0403" to Entry("EGR control circuit malfunction", DtcSeverity.INFO),
        "P0420" to Entry("Catalyst system efficiency below threshold (Bank 1)", DtcSeverity.WARNING),
        "P0430" to Entry("Catalyst system efficiency below threshold (Bank 2)", DtcSeverity.WARNING),
        "P0440" to Entry("Evaporative emission (EVAP) system malfunction", DtcSeverity.INFO),
        "P0441" to Entry("EVAP system incorrect purge flow", DtcSeverity.INFO),
        "P0442" to Entry("EVAP system small leak detected", DtcSeverity.INFO),
        "P0443" to Entry("EVAP purge control valve circuit malfunction", DtcSeverity.INFO),
        "P0455" to Entry("EVAP system large leak detected", DtcSeverity.INFO),
        "P0456" to Entry("EVAP system very small leak detected", DtcSeverity.INFO),
        "P0460" to Entry("Fuel level sensor circuit malfunction", DtcSeverity.INFO),
        "P0480" to Entry("Cooling fan 1 control circuit malfunction", DtcSeverity.CRITICAL),
        "P0481" to Entry("Cooling fan 2 control circuit malfunction", DtcSeverity.WARNING),

        // Vehicle Speed, Idle & Auxiliary Inputs (P05xx)
        "P0500" to Entry("Vehicle speed sensor (VSS) A malfunction", DtcSeverity.WARNING),
        "P0501" to Entry("Vehicle speed sensor (VSS) A range/performance", DtcSeverity.WARNING),
        "P0505" to Entry("Idle air control (IAC) system malfunction", DtcSeverity.WARNING),
        "P0506" to Entry("Idle air control RPM lower than expected", DtcSeverity.INFO),
        "P0507" to Entry("Idle air control RPM higher than expected", DtcSeverity.INFO),
        "P0520" to Entry("Engine oil pressure sensor/switch circuit", DtcSeverity.CRITICAL),
        "P0521" to Entry("Engine oil pressure sensor range/performance", DtcSeverity.CRITICAL),
        "P0522" to Entry("Engine oil pressure sensor low voltage", DtcSeverity.CRITICAL),
        "P0523" to Entry("Engine oil pressure sensor high voltage", DtcSeverity.WARNING),
        "P0560" to Entry("System voltage malfunction", DtcSeverity.WARNING),
        "P0562" to Entry("System voltage low (check battery / stator / regulator)", DtcSeverity.WARNING),
        "P0563" to Entry("System voltage high (check regulator/rectifier)", DtcSeverity.CRITICAL),

        // Computer & Output Circuits (P06xx)
        "P0600" to Entry("Serial communication link malfunction", DtcSeverity.WARNING),
        "P0601" to Entry("Internal control module memory checksum error", DtcSeverity.CRITICAL),
        "P0602" to Entry("Control module programming error", DtcSeverity.CRITICAL),
        "P0605" to Entry("Internal control module ROM error", DtcSeverity.CRITICAL),
        "P0606" to Entry("ECM/PCM processor fault", DtcSeverity.CRITICAL),
        "P0627" to Entry("Fuel pump control circuit open", DtcSeverity.CRITICAL),
        "P0638" to Entry("Throttle actuator control range/performance (Bank 1)", DtcSeverity.WARNING),
        "P0641" to Entry("Sensor reference voltage A circuit open", DtcSeverity.CRITICAL),
        "P0650" to Entry("Malfunction indicator lamp (MIL) control circuit", DtcSeverity.INFO),
        "P0651" to Entry("Sensor reference voltage B circuit open", DtcSeverity.CRITICAL),
        "P0660" to Entry("Intake manifold tuning valve control circuit", DtcSeverity.INFO),
        "P0685" to Entry("ECM/PCM power relay control circuit open", DtcSeverity.CRITICAL),

        // Transmission & Gear Position (P07xx - P09xx)
        "P0700" to Entry("Transmission control system malfunction", DtcSeverity.WARNING),
        "P0705" to Entry("Transmission range / gear position sensor circuit", DtcSeverity.WARNING),
        "P0706" to Entry("Gear position sensor range/performance", DtcSeverity.WARNING),
        "P0715" to Entry("Input/turbine speed sensor circuit malfunction", DtcSeverity.WARNING),
        "P0720" to Entry("Output speed sensor circuit malfunction", DtcSeverity.WARNING),
        "P0730" to Entry("Incorrect gear ratio", DtcSeverity.WARNING),
        "P0850" to Entry("Neutral / park switch input circuit malfunction", DtcSeverity.INFO),
        "P0851" to Entry("Neutral switch input circuit low", DtcSeverity.INFO),
        "P0852" to Entry("Neutral switch input circuit high", DtcSeverity.INFO),
        "P0915" to Entry("Gear shift position circuit range/performance", DtcSeverity.WARNING),

        // Extended Fuel/Air & Motorcycle Drive-by-Wire (P2xxx)
        "P2004" to Entry("Intake manifold runner control stuck open", DtcSeverity.WARNING),
        "P2008" to Entry("Intake manifold runner control circuit open", DtcSeverity.WARNING),
        "P2096" to Entry("Post-catalyst fuel trim too lean (Bank 1)", DtcSeverity.INFO),
        "P2097" to Entry("Post-catalyst fuel trim too rich (Bank 1)", DtcSeverity.INFO),
        "P2100" to Entry("Throttle actuator control motor circuit open", DtcSeverity.CRITICAL),
        "P2101" to Entry("Throttle actuator control motor range/performance", DtcSeverity.CRITICAL),
        "P2106" to Entry("Throttle actuator control forced limited power", DtcSeverity.CRITICAL),
        "P2111" to Entry("Throttle actuator control system stuck open", DtcSeverity.CRITICAL),
        "P2118" to Entry("Throttle actuator control motor current range", DtcSeverity.CRITICAL),
        "P2122" to Entry("Accelerator/twist-grip position sensor D low", DtcSeverity.CRITICAL),
        "P2123" to Entry("Accelerator/twist-grip position sensor D high", DtcSeverity.CRITICAL),
        "P2127" to Entry("Accelerator/twist-grip position sensor E low", DtcSeverity.CRITICAL),
        "P2128" to Entry("Accelerator/twist-grip position sensor E high", DtcSeverity.CRITICAL),
        "P2135" to Entry("TPS A/B voltage correlation fault", DtcSeverity.CRITICAL),
        "P2138" to Entry("Twist-grip / accelerator sensor D/E voltage correlation", DtcSeverity.CRITICAL),
        "P2177" to Entry("System too lean off idle (Bank 1)", DtcSeverity.WARNING),
        "P2178" to Entry("System too rich off idle (Bank 1)", DtcSeverity.WARNING),
        "P2187" to Entry("System too lean at idle (Bank 1)", DtcSeverity.WARNING),
        "P2188" to Entry("System too rich at idle (Bank 1)", DtcSeverity.WARNING),
        "P2195" to Entry("O2 sensor signal biased/stuck lean (Bank 1, Sensor 1)", DtcSeverity.WARNING),
        "P2196" to Entry("O2 sensor signal biased/stuck rich (Bank 1, Sensor 1)", DtcSeverity.WARNING),
        "P2226" to Entry("Barometric pressure circuit malfunction", DtcSeverity.WARNING),
        "P2227" to Entry("Barometric pressure circuit range/performance", DtcSeverity.WARNING),
        "P2231" to Entry("O2 sensor signal shorted to heater circuit", DtcSeverity.WARNING),
        "P2270" to Entry("O2 sensor signal biased/stuck lean (Bank 1, Sensor 2)", DtcSeverity.INFO),
        "P2271" to Entry("O2 sensor signal biased/stuck rich (Bank 1, Sensor 2)", DtcSeverity.INFO),
        "P2300" to Entry("Ignition coil A primary control circuit low", DtcSeverity.CRITICAL),
        "P2301" to Entry("Ignition coil A primary control circuit high", DtcSeverity.CRITICAL),
        "P2303" to Entry("Ignition coil B primary control circuit low", DtcSeverity.CRITICAL),
        "P2304" to Entry("Ignition coil B primary control circuit high", DtcSeverity.CRITICAL),
        "P2610" to Entry("ECM/PCM internal engine off timer performance", DtcSeverity.INFO)
    )

    /** Decodes a normalized DTC string (e.g. "P0171") into a [DtcCode] with fallback metadata. */
    fun decode(rawCode: String, isPending: Boolean = false): DtcCode {
        val code = rawCode.trim().uppercase(Locale.US)
        val known = entries[code]
        if (known != null) {
            return DtcCode(
                code = code,
                description = known.description,
                severity = known.severity,
                isPending = isPending
            )
        }
        return DtcCode(
            code = code,
            description = fallbackDescription(code),
            severity = fallbackSeverity(code),
            isPending = isPending
        )
    }

    /** Returns a human-readable system fallback based on the SAE J2012 prefix and digit. */
    fun fallbackDescription(rawCode: String): String {
        val code = rawCode.trim().uppercase(Locale.US)
        if (code.length < 2) return "Unknown diagnostic trouble code"
        return when (code[0]) {
            'P' -> {
                val isManufacturer = code[1] == '1' || code[1] == '3'
                val scope = if (isManufacturer) "Manufacturer-specific" else "Generic powertrain"
                val subsystem = if (code.length >= 3) {
                    when (code[2]) {
                        '0' -> "fuel/air metering & auxiliary emissions"
                        '1', '2' -> "fuel & air metering"
                        '3' -> "ignition system or misfire"
                        '4' -> "auxiliary emissions control"
                        '5' -> "vehicle speed, idle & auxiliary inputs"
                        '6' -> "computer & output circuit"
                        '7', '8', '9' -> "transmission / drivetrain"
                        else -> "powertrain system"
                    }
                } else {
                    "powertrain system"
                }
                "$scope fault ($subsystem)"
            }
            'C' -> "Chassis subsystem fault (ABS, suspension, or stability)"
            'B' -> "Body electrical or instrument cluster fault"
            'U' -> "Network / CAN communication fault"
            else -> "Unknown diagnostic trouble code"
        }
    }

    private fun fallbackSeverity(code: String): DtcSeverity {
        if (code.length < 3) return DtcSeverity.WARNING
        return when (code[0]) {
            'P' -> when (code[2]) {
                '3', '6' -> DtcSeverity.CRITICAL
                '4' -> DtcSeverity.INFO
                else -> DtcSeverity.WARNING
            }
            'U' -> DtcSeverity.WARNING
            'B' -> DtcSeverity.INFO
            else -> DtcSeverity.WARNING
        }
    }
}
