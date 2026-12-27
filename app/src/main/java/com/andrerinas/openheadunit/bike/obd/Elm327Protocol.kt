package com.andrerinas.openheadunit.bike.obd

import com.andrerinas.openheadunit.bike.model.DtcCode
import com.andrerinas.openheadunit.bike.model.DtcDictionary
import java.util.Locale

/** Parsed Mode 01 PID 01 readiness status. */
data class MonitorStatus(
    val milOn: Boolean,
    val dtcCount: Int
)

/**
 * Pure-Kotlin ELM327 command builder and response parser (zero Android dependencies).
 * Safely handles `SEARCHING...`, `NO DATA`, `UNABLE TO CONNECT`, `STOPPED`, `>` prompts,
 * line noise, and single- or multi-frame ISO 15765-4 (CAN) payloads.
 */
object Elm327Protocol {

    val ERROR_TOKENS = listOf(
        "NO DATA",
        "UNABLE TO CONNECT",
        "CAN ERROR",
        "BUS INIT",
        "ERROR",
        "STOPPED",
        "FB ERROR",
        "DATA ERROR",
        "BUFFER FULL",
        "?"
    )

    private val DTC_TYPE_CHARS = charArrayOf('P', 'C', 'B', 'U')
    private val HEX_PAIR_REGEX = Regex("[0-9A-F]{2}")
    private val CAN_MULTI_FRAME_PREFIX = Regex("^[0-9A-F]:\\s*")
    private val CAN_HEADER_PREFIX = Regex("^7E[8-F]\\s+")
    private val VOLTAGE_REGEX = Regex("(\\d{1,2}(?:\\.\\d{1,2})?)\\s*V?")

    /** Builds the ordered ELM327 initialization command sequence for the selected protocol. */
    fun initCommands(protocol: String = "0"): List<String> {
        val cleanProto = protocol.trim().uppercase(Locale.US).ifEmpty { "0" }
            .let { if (it.length == 1 && (it[0] in '0'..'9' || it[0] in 'A'..'C')) it else "0" }
        return listOf(
            "ATZ",
            "ATE0",
            "ATL0",
            "ATS0",
            "ATH0",
            "ATSP$cleanProto"
        )
    }

    /** Returns true if the raw ELM327 response indicates an error or missing data. */
    fun isErrorResponse(raw: String): Boolean {
        val upper = raw.uppercase(Locale.US).trim()
        if (upper.isEmpty()) return true
        if (upper == "?") return true
        for (token in ERROR_TOKENS) {
            if (token == "?") continue
            if (upper.contains(token)) return true
        }
        return false
    }

    /**
     * Strips prompts, echoes, `SEARCHING...`, ISO-TP length headers, and frame prefixes,
     * returning the extracted uppercase hex bytes in order.
     */
    fun extractHexBytes(raw: String): List<Int> {
        if (raw.isBlank()) return emptyList()
        val upper = raw.uppercase(Locale.US)
        if (upper.contains("NO DATA") || upper.contains("UNABLE TO CONNECT") ||
            upper.contains("CAN ERROR") || upper.contains("STOPPED") ||
            upper.contains("DATA ERROR") || upper.contains("FB ERROR")
        ) {
            return emptyList()
        }

        val cleanedLines = upper
            .replace("\r", "\n")
            .split('\n')
            .map { it.replace(">", "").trim() }
            .filter { line ->
                line.isNotEmpty() &&
                    !line.startsWith("SEARCHING") &&
                    !line.startsWith("OK") &&
                    !line.startsWith("ELM") &&
                    !line.startsWith("BUS INIT") &&
                    !line.startsWith("ERROR") &&
                    line != "?"
            }

        if (cleanedLines.isEmpty()) return emptyList()

        val bytes = ArrayList<Int>(16)
        for (line in cleanedLines) {
            var body = line
            // Strip optional CAN response header (e.g. "7E8 06 41 0C 1A F8")
            val headerMatch = CAN_HEADER_PREFIX.find(body)
            if (headerMatch != null) {
                body = body.substring(headerMatch.range.last + 1).trim()
                // Drop single-byte ISO-TP frame length when spaced ("06 41 ...")
                if (body.length >= 3 && body[2] == ' ' && body.substring(0, 2).all { it.isHexDigit() }) {
                    body = body.substring(3).trim()
                }
            }
            // Strip multi-frame CAN index prefix (e.g. "0:490201..." or "1: 01 33 ...")
            val frameMatch = CAN_MULTI_FRAME_PREFIX.find(body)
            if (frameMatch != null) {
                body = body.substring(frameMatch.range.last + 1).trim()
            } else if (body.length in 2..4 && body.all { it.isHexDigit() } && !body.startsWith("41") && !body.startsWith("43") && !body.startsWith("47") && !body.startsWith("44")) {
                // Standalone ISO-TP total byte count line (e.g. "00A" before "0:43...")
                continue
            }

            // Collapse whitespace & skip non-hex echoed commands (e.g. "010C") if followed by real response
            val compact = body.replace(" ", "")
            if (compact.isEmpty() || !compact.all { it.isHexDigit() }) continue

            var idx = 0
            while (idx + 1 < compact.length) {
                val pair = compact.substring(idx, idx + 2)
                if (HEX_PAIR_REGEX.matches(pair)) {
                    bytes.add(pair.toInt(16))
                }
                idx += 2
            }
        }
        return bytes
    }

    /** Finds payload bytes immediately after response header `[modeByte, pidByte]` (e.g. `0x41, 0x0C`). */
    private fun findPidPayload(raw: String, modeByte: Int, pidByte: Int, minBytes: Int): List<Int>? {
        val bytes = extractHexBytes(raw)
        if (bytes.size < 2 + minBytes) return null
        for (i in 0..(bytes.size - 2 - minBytes)) {
            if (bytes[i] == modeByte && bytes[i + 1] == pidByte) {
                return bytes.subList(i + 2, bytes.size)
            }
        }
        return null
    }

    /** Returns compact uppercase raw hex string for display in Diagnostics. */
    private val HEX_CHARS = "0123456789ABCDEF".toCharArray()

    fun extractRawHex(raw: String): String {
        val bytes = extractHexBytes(raw)
        if (bytes.isEmpty()) return ""
        val sb = StringBuilder(bytes.size * 3 - 1)
        for (i in bytes.indices) {
            if (i > 0) sb.append(' ')
            val b = bytes[i] and 0xFF
            sb.append(HEX_CHARS[b ushr 4])
            sb.append(HEX_CHARS[b and 0x0F])
        }
        return sb.toString()
    }

    /**
     * Parses `0100` (or `0120`/`0140`/`0160`) supported PID bitmask response.
     * Returns uppercase 2-char hex PID codes relative to [basePid] (e.g. `"04"`, `"0C"`, `"0D"`).
     */
    fun parseSupportedPids(raw: String, basePid: Int = 0x00): Set<String> {
        val payload = findPidPayload(raw, 0x41, basePid, 4) ?: return emptySet()
        val result = LinkedHashSet<String>()
        for (byteIndex in 0 until 4) {
            val b = payload[byteIndex]
            for (bit in 7 downTo 0) {
                if ((b and (1 shl bit)) != 0) {
                    val pidNumber = basePid + byteIndex * 8 + (8 - bit)
                    result.add(String.format(Locale.US, "%02X", pidNumber))
                }
            }
        }
        return result
    }

    /** Parses `0101` monitor status (MIL lamp bit + stored DTC count). */
    fun parseMonitorStatus(raw: String): MonitorStatus? {
        val p = findPidPayload(raw, 0x41, 0x01, 4) ?: return null
        val a = p[0]
        return MonitorStatus(
            milOn = (a and 0x80) != 0,
            dtcCount = a and 0x7F
        )
    }

    /** Parses `0104` calculated engine load (`0..100 %`). */
    fun parseEngineLoad(raw: String): Float? {
        val p = findPidPayload(raw, 0x41, 0x04, 1) ?: return null
        return (p[0] * 100f) / 255f
    }

    /** Parses `0105` engine coolant temperature (`°C`). */
    fun parseCoolantTemp(raw: String): Int? {
        val p = findPidPayload(raw, 0x41, 0x05, 1) ?: return null
        return p[0] - 40
    }

    /** Parses `010B` intake manifold absolute pressure (`kPa`). */
    fun parseMap(raw: String): Int? {
        val p = findPidPayload(raw, 0x41, 0x0B, 1) ?: return null
        return p[0]
    }

    /** Parses `010C` engine speed (`RPM`). */
    fun parseRpm(raw: String): Int? {
        val p = findPidPayload(raw, 0x41, 0x0C, 2) ?: return null
        return ((p[0] * 256) + p[1]) / 4
    }

    /** Parses `010D` vehicle speed (`km/h`). */
    fun parseSpeed(raw: String): Int? {
        val p = findPidPayload(raw, 0x41, 0x0D, 1) ?: return null
        return p[0]
    }

    /** Parses `010F` intake air temperature (`°C`). */
    fun parseIntakeTemp(raw: String): Int? {
        val p = findPidPayload(raw, 0x41, 0x0F, 1) ?: return null
        return p[0] - 40
    }

    /** Parses `0110` mass air flow rate (`g/s`). */
    fun parseMaf(raw: String): Float? {
        val p = findPidPayload(raw, 0x41, 0x10, 2) ?: return null
        return ((p[0] * 256) + p[1]) / 100f
    }

    /** Parses `0111` absolute throttle position (`0..100 %`). */
    fun parseThrottle(raw: String): Float? {
        val p = findPidPayload(raw, 0x41, 0x11, 1) ?: return null
        return (p[0] * 100f) / 255f
    }

    /** Parses `0142` control module voltage (`V`). */
    fun parseModuleVoltage(raw: String): Float? {
        val p = findPidPayload(raw, 0x41, 0x42, 2) ?: return null
        return ((p[0] * 256) + p[1]) / 1000f
    }

    /** Parses `0103` fuel system status (byte A). */
    fun parseFuelSystemStatus(raw: String): Int? = findPidPayload(raw, 0x41, 0x03, 1)?.get(0)

    /** Parses `0106` (STFT) or `0107` (LTFT) fuel trim (`-100..+99.2 %`). */
    fun parseFuelTrim(raw: String, pidByte: Int): Float? {
        val p = findPidPayload(raw, 0x41, pidByte, 1) ?: return null
        return ((p[0] - 128) * 100f) / 128f
    }

    /** Parses `010E` ignition timing advance (`deg before TDC`). */
    fun parseTimingAdvance(raw: String): Float? {
        val p = findPidPayload(raw, 0x41, 0x0E, 1) ?: return null
        return (p[0] / 2f) - 64f
    }

    /** Parses `0114` narrowband O2 sensor 1 (`voltage V` to `short-term trim %`). */
    fun parseNarrowbandO2(raw: String): Pair<Float, Float>? {
        val p = findPidPayload(raw, 0x41, 0x14, 2) ?: return null
        val volts = p[0] / 200f
        val trim = ((p[1] - 128) * 100f) / 128f
        return volts to trim
    }

    /** Parses `011F` run time since engine start (`seconds`). */
    fun parseEngineRunTime(raw: String): Int? = parseUInt16(raw, 0x1F)

    /** Parses `0121` (dist w/ MIL ON) or `0131` (dist since DTC clear) in `km`. */
    fun parseDistanceKm(raw: String, pidByte: Int): Int? = parseUInt16(raw, pidByte)

    /** Parses `0124` wideband O2 sensor 1 (`equivalence ratio lambda` to `voltage V`). */
    fun parseWidebandO2(raw: String): Pair<Float, Float>? {
        val p = findPidPayload(raw, 0x41, 0x24, 4) ?: return null
        val lambda = ((p[0] * 256) + p[1]) * 2f / 65536f
        val volts = ((p[2] * 256) + p[3]) * 8f / 65536f
        return lambda to volts
    }

    /** Parses `012E` commanded EVAP purge (`%`). */
    fun parseEvapPurge(raw: String): Float? = parsePercentByte(raw, 0x2E)

    /** Parses `0130` warm-ups since codes cleared. */
    fun parseWarmups(raw: String): Int? = findPidPayload(raw, 0x41, 0x30, 1)?.get(0)

    /** Parses `0133` absolute barometric pressure (`kPa`). */
    fun parseBaroPressure(raw: String): Int? = findPidPayload(raw, 0x41, 0x33, 1)?.get(0)

    /** Parses `0141` monitor status this drive cycle. */
    fun parseMonitorCycleStatus(raw: String): String? {
        val p = findPidPayload(raw, 0x41, 0x41, 4) ?: return null
        val incomplete = (p[2] and p[3]) != 0
        return if (incomplete) "Pending" else "Ready"
    }

    /** Parses `0143` absolute load value (`%`). */
    fun parseAbsoluteLoad(raw: String): Float? {
        val p = findPidPayload(raw, 0x41, 0x43, 2) ?: return null
        return ((p[0] * 256) + p[1]) * 100f / 255f
    }

    /** Parses `0144` commanded fuel-air equivalence ratio (`lambda`). */
    fun parseCommandedLambda(raw: String): Float? {
        val p = findPidPayload(raw, 0x41, 0x44, 2) ?: return null
        return ((p[0] * 256) + p[1]) * 2f / 65536f
    }

    /** Parses `0145` relative throttle position (`%`). */
    fun parseRelativeThrottle(raw: String): Float? = parsePercentByte(raw, 0x45)

    /** Parses `014C` commanded throttle actuator (`%`). */
    fun parseCommandedThrottle(raw: String): Float? = parsePercentByte(raw, 0x4C)

    /** Parses `014D` (time w/ MIL ON) or `014E` (time since DTC clear) in `minutes`. */
    fun parseMinutes(raw: String, pidByte: Int): Int? = parseUInt16(raw, pidByte)

    /** Parses `015C` engine oil temperature (`°C`). */
    fun parseOilTemp(raw: String): Int? {
        val p = findPidPayload(raw, 0x41, 0x5C, 1) ?: return null
        return p[0] - 40
    }

    /** Parses `015D` fuel injection timing (`deg`). */
    fun parseInjectionTiming(raw: String): Float? {
        val p = findPidPayload(raw, 0x41, 0x5D, 2) ?: return null
        return ((p[0] * 256) + p[1]) / 128f - 210f
    }

    /** Parses any 1-byte Mode 01 PID (`0112`, `0113`, `011C`, `0151`). */
    fun parseSingleByte(raw: String, pidByte: Int): Int? = findPidPayload(raw, 0x41, pidByte, 1)?.get(0)

    private fun parseUInt16(raw: String, pidByte: Int): Int? {
        val p = findPidPayload(raw, 0x41, pidByte, 2) ?: return null
        return (p[0] * 256) + p[1]
    }

    private fun parsePercentByte(raw: String, pidByte: Int): Float? {
        val p = findPidPayload(raw, 0x41, pidByte, 1) ?: return null
        return (p[0] * 100f) / 255f
    }

    /** Parses `ATRV` adapter voltage string (e.g. `"12.6V"` or `"14.1"`). */
    fun parseAtrvVoltage(raw: String): Float? {
        if (isErrorResponse(raw)) return null
        val cleaned = raw.replace(">", "").uppercase(Locale.US)
            .replace("ATRV", "")
            .trim()
        val match = VOLTAGE_REGEX.find(cleaned) ?: return null
        val value = match.groupValues[1].toFloatOrNull() ?: return null
        return if (value in 0f..36f) value else null
    }

    /**
     * Parses Mode `03` (stored, response `0x43`) or Mode `07` (pending, response `0x47`)
     * DTC responses per SAE J2012.
     *
     * Handles both:
     * - ISO 9141 / KWP2000 format: `43 01 33 00 00 00 00` (3 DTC pairs per frame, zero-padded)
     * - CAN ISO 15765-4 format: `43 02 01 33 03 01` (optional DTC count byte after `43`/`47`)
     */
    fun parseDtcs(raw: String, isPending: Boolean = false): List<DtcCode> {
        val bytes = extractHexBytes(raw)
        if (bytes.isEmpty()) return emptyList()
        val header = if (isPending) 0x47 else 0x43

        val results = LinkedHashMap<String, DtcCode>()
        var idx = 0
        while (idx < bytes.size) {
            if (bytes[idx] != header) {
                idx++
                continue
            }
            idx++
            // Collect bytes belonging to this header frame up to next header or end.
            val chunkStart = idx
            while (idx < bytes.size && bytes[idx] != header) {
                idx++
            }
            val payload = bytes.subList(chunkStart, idx)
            if (payload.isEmpty()) continue

            // If CAN format includes a 1-byte DTC count, payload length is odd (1 + 2*N).
            val pairsStart = if (payload.size % 2 == 1) 1 else 0
            var p = pairsStart
            while (p + 1 < payload.size) {
                val b1 = payload[p]
                val b2 = payload[p + 1]
                p += 2
                if (b1 == 0 && b2 == 0) continue
                val code = decodeDtcPair(b1, b2)
                results[code] = DtcDictionary.decode(code, isPending = isPending)
            }
        }
        return results.values.toList()
    }

    /** Decodes two raw bytes into a 5-character SAE J2012 DTC string (e.g. `0x01, 0x33 -> "P0133"`). */
    fun decodeDtcPair(b1: Int, b2: Int): String {
        val typeIdx = (b1 shr 6) and 0x03
        val typeChar = DTC_TYPE_CHARS[typeIdx]
        val secondDigit = (b1 shr 4) and 0x03
        val thirdDigit = b1 and 0x0F
        return String.format(Locale.US, "%c%d%X%02X", typeChar, secondDigit, thirdDigit, b2 and 0xFF)
    }

    /** Returns true if Mode `04` (clear DTCs) response confirms success (`44` or `OK`). */
    fun isClearDtcSuccess(raw: String): Boolean {
        val upper = raw.uppercase(Locale.US)
        if (upper.contains("NO DATA") || upper.contains("UNABLE") || upper.contains("ERROR")) {
            return false
        }
        val bytes = extractHexBytes(raw)
        if (bytes.contains(0x44)) return true
        return upper.contains("OK")
    }

    private fun Char.isHexDigit(): Boolean =
        this in '0'..'9' || this in 'A'..'F' || this in 'a'..'f'
}
