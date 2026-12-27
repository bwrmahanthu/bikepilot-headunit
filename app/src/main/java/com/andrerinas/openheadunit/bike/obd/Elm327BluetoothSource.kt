package com.andrerinas.openheadunit.bike.obd

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.File
import com.andrerinas.openheadunit.bike.model.ActiveTabMode
import com.andrerinas.openheadunit.bike.model.AdvancedTelemetry
import com.andrerinas.openheadunit.bike.model.BikeCalculations
import com.andrerinas.openheadunit.bike.model.DtcCode
import com.andrerinas.openheadunit.bike.model.ObdConnectionState
import com.andrerinas.openheadunit.bike.model.RawPidEntry
import com.andrerinas.openheadunit.utils.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.UUID

/** Raw snapshot polled from a real ELM327 adapter over Bluetooth Classic SPP. */
data class ObdRawSample(
    val rpm: Int? = null,
    val speedKmh: Int? = null,
    val coolantTempC: Int? = null,
    val throttlePct: Float? = null,
    val engineLoadPct: Float? = null,
    val intakeTempC: Int? = null,
    val mafGps: Float? = null,
    val mapKpa: Int? = null,
    val batteryVoltageV: Float? = null,
    val milOn: Boolean? = null,
    val supportedPids: Set<String>? = null,
    val rawPids: List<RawPidEntry> = emptyList(),
    val advanced: AdvancedTelemetry = AdvancedTelemetry()
)

/**
 * Bluetooth Classic RFCOMM / SPP client for ELM327 OBD-II adapters.
 * Safe across API 16–36: guards `BLUETOOTH_CONNECT` on Android 12+ and catches `SecurityException`.
 */
class Elm327BluetoothSource(private val context: Context) {

    @Volatile
    private var socket: BluetoothSocket? = null
    @Volatile
    private var input: InputStream? = null
    @Volatile
    private var output: OutputStream? = null
    private var pollJob: Job? = null
    private val ioMutex = Mutex()

    @Volatile
    private var supportedPids: Set<String> = emptySet()

    val isConnected: Boolean
        get() = try {
            socket?.isConnected == true
        } catch (_: Exception) {
            false
        }

    /** Connects to [address], initializes the ELM327 adapter, and starts polling PIDs. */
    fun connectAndPoll(
        scope: CoroutineScope,
        address: String,
        protocol: String,
        onState: (ObdConnectionState, String) -> Unit,
        onSample: (ObdRawSample) -> Unit,
        singleStrategyOnly: Boolean = false
    ) {
        val previousJob = pollJob
        previousJob?.cancel()
        closeSocketQuietly()
        pollJob = scope.launch(Dispatchers.IO) {
            // Wait briefly for any previous socket teardown so the ELM327 single RFCOMM slot is released.
            if (previousJob != null) {
                try {
                    previousJob.join()
                } catch (e: CancellationException) {
                    throw e
                }
                delay(400L)
            }
            if (!hasBluetoothConnectPermission(context)) {
                onState(ObdConnectionState.ERROR, "Bluetooth permission required")
                return@launch
            }
            val adapter = getBluetoothAdapter(context)
            if (adapter == null) {
                onState(ObdConnectionState.ERROR, "Bluetooth unavailable on device")
                return@launch
            }
            if (!adapter.isEnabled) {
                onState(ObdConnectionState.ERROR, "Bluetooth is turned off")
                return@launch
            }

            onState(ObdConnectionState.CONNECTING, "Connecting to $address...")
            try {
                openSocketWithFallbacks(adapter, address, singleStrategyOnly)
            } catch (e: CancellationException) {
                closeSocketQuietly()
                throw e
            } catch (e: SecurityException) {
                AppLog.w(TAG, "Bluetooth permission denied while connecting: ${e.message}")
                closeSocketQuietly()
                onState(ObdConnectionState.ERROR, "Bluetooth permission denied")
                return@launch
            } catch (e: Exception) {
                AppLog.w(TAG, "Failed to connect ELM327 at $address: ${e.javaClass.simpleName}: ${e.message}")
                closeSocketQuietly()
                onState(ObdConnectionState.ERROR, e.message ?: "Connection failed")
                return@launch
            }

            try {
                val adapterId = initElm327(protocol)
                val pid00Resp = sendCommandLocked("0100", timeoutMs = 4500L)
                val discovered = Elm327Protocol.parseSupportedPids(pid00Resp, 0x00)
                val allSupported = LinkedHashSet<String>(discovered)
                if (discovered.contains("20")) {
                    val p20 = Elm327Protocol.parseSupportedPids(sendCommandLocked("0120", 3000L), 0x20)
                    allSupported.addAll(p20)
                    if (p20.contains("40")) {
                        val p40 = Elm327Protocol.parseSupportedPids(sendCommandLocked("0140", 3000L), 0x40)
                        allSupported.addAll(p40)
                        if (p40.contains("60")) {
                            val p60 = Elm327Protocol.parseSupportedPids(sendCommandLocked("0160", 3000L), 0x60)
                            allSupported.addAll(p60)
                            if (p60.contains("80")) {
                                allSupported.addAll(Elm327Protocol.parseSupportedPids(sendCommandLocked("0180", 3000L), 0x80))
                            }
                        }
                    }
                }
                supportedPids = allSupported
                AppLog.i(TAG, "ELM327 ready ($adapterId), supported PIDs: ${allSupported.sorted().joinToString(",")}")
                onState(ObdConnectionState.CONNECTED, "Connected ($address)")
            } catch (e: CancellationException) {
                closeSocketQuietly()
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "ELM327 init failed: ${e.javaClass.simpleName}: ${e.message}")
                closeSocketQuietly()
                onState(ObdConnectionState.ERROR, "Adapter init failed: ${e.message ?: "timeout"}")
                return@launch
            }

            pollLoop(onState, onSample)
        }
    }

    /**
     * Connects to a Bluetooth Classic ELM327 adapter using a 3-stage fallback:
     * 1. Standard secure SPP (`createRfcommSocketToServiceRecord`)
     * 2. Insecure SPP (`createInsecureRfcommSocketToServiceRecord`) — fixes ELM327 v2.1 auth drops
     * 3. Direct RFCOMM channel 1 via reflection — bypasses broken SDP lookups (`error: 0x4`)
     */
    @SuppressLint("MissingPermission")
    private suspend fun openSocketWithFallbacks(
        adapter: BluetoothAdapter,
        address: String,
        singleStrategyOnly: Boolean = false
    ) {
        try {
            adapter.cancelDiscovery()
        } catch (_: SecurityException) {
            // Non-fatal if discovery cannot be canceled.
        }
        val device = adapter.getRemoteDevice(address.trim().uppercase(Locale.US))
        val allStrategies: List<Pair<String, () -> BluetoothSocket>> = listOf(
            "insecure SPP" to { device.createInsecureRfcommSocketToServiceRecord(SPP_UUID) },
            "direct RFCOMM ch1" to {
                val method = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                method.invoke(device, 1) as BluetoothSocket
            },
            "secure SPP" to { device.createRfcommSocketToServiceRecord(SPP_UUID) }
        )
        // Background auto-reconnect uses a single fast probe so it doesn't jam 2.4 GHz Wi-Fi Direct.
        val strategies = if (singleStrategyOnly) allStrategies.take(1) else allStrategies

        var lastError: Exception? = null
        for ((index, entry) in strategies.withIndex()) {
            val (label, factory) = entry
            var candidate: BluetoothSocket? = null
            try {
                AppLog.i(TAG, "ELM327 connect attempt ${index + 1}/${strategies.size} ($label) -> $address")
                candidate = factory()
                val activeSocket = candidate
                withTimeout(CONNECT_TIMEOUT_MS) {
                    activeSocket.connect()
                }
                if (!currentCoroutineContext().isActive) {
                    try { activeSocket.close() } catch (_: Exception) {}
                    throw CancellationException("Connect canceled")
                }
                socket = activeSocket
                input = activeSocket.inputStream
                output = activeSocket.outputStream
                AppLog.i(TAG, "ELM327 connected via $label")
                return
            } catch (e: CancellationException) {
                try { candidate?.close() } catch (_: Exception) {}
                throw e
            } catch (e: SecurityException) {
                try { candidate?.close() } catch (_: Exception) {}
                throw e
            } catch (e: Exception) {
                lastError = e
                AppLog.w(TAG, "ELM327 $label failed: ${e.javaClass.simpleName}: ${e.message}")
                try { candidate?.close() } catch (_: Exception) {}
                if (index < strategies.lastIndex) {
                    delay(450L)
                }
            }
        }
        throw lastError ?: IOException("Unable to connect to ELM327 adapter")
    }

    private suspend fun runEcuCapabilityProbe(adapterId: String, mode01Pids: Set<String>) {
        try {
            val sb = StringBuilder()
            fun emit(line: String) {
                sb.appendLine(line)
                Log.i("ECU_PROBE", line)
            }
            fun clean(raw: String): String =
                raw.replace(">", "").replace("\r", " ").replace("\n", " ").replace(WS_REGEX, " ").trim()

            emit("ADAPTER: $adapterId")
            emit("PROTOCOL: ${clean(sendCommandLocked("ATDP", 1500L))}")
            emit("PROTOCOL_NUM: ${clean(sendCommandLocked("ATDPN", 1500L))}")
            emit("ATRV: ${clean(sendCommandLocked("ATRV", 1500L))}")
            val sortedPids = mode01Pids.sorted()
            emit("MODE01_SUPPORTED(${sortedPids.size}): ${sortedPids.joinToString(",")}")

            // Query one sample value for every supported Mode 01 PID (skip bitmap PIDs).
            val skipBitmaps = setOf("00", "20", "40", "60", "80", "A0", "C0")
            for (pid in sortedPids) {
                if (pid in skipBitmaps) continue
                val resp = clean(sendCommandLocked("01$pid", 1500L))
                emit("01$pid => $resp")
            }

            // Probe Mode 09 (VIN, Cal ID, ECU Name), Mode 02 (Freeze Frame), Mode 0A (Permanent DTCs).
            val m09 = clean(sendCommandLocked("0900", 2000L))
            emit("0900 => $m09")
            emit("0902_VIN => ${clean(sendCommandLocked("0902", 2500L))}")
            emit("0904_CALID => ${clean(sendCommandLocked("0904", 2500L))}")
            emit("090A_ECUNAME => ${clean(sendCommandLocked("090A", 2500L))}")
            emit("0202_FREEZE_DTC => ${clean(sendCommandLocked("0202", 2000L))}")
            emit("03_STORED_DTC => ${clean(sendCommandLocked("03", 2000L))}")
            emit("07_PENDING_DTC => ${clean(sendCommandLocked("07", 2000L))}")
            emit("0A_PERM_DTC => ${clean(sendCommandLocked("0A", 2000L))}")

            File(context.filesDir, "ecu_probe.txt").writeText(sb.toString())
            Log.i("ECU_PROBE", "PROBE_DONE")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("ECU_PROBE", "Probe error: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private suspend fun initElm327(protocol: String): String {
        var id = "unknown"
        ioMutex.withLock {
            for (cmd in Elm327Protocol.initCommands(protocol)) {
                val timeout = if (cmd == "ATZ") 3500L else 1800L
                val resp = sendCommandUnsafe(cmd, timeout)
                if (cmd == "ATZ") {
                    id = resp.replace(">", "").replace("\r", " ").replace("\n", " ").trim().ifEmpty { "ELM327" }
                    delay(800L)
                }
            }
            if (id == "ELM327" || id == "unknown") {
                val ati = sendCommandUnsafe("ATI", 1500L)
                val cleanAti = ati.replace(">", "").replace("\r", " ").replace("\n", " ").trim()
                if (cleanAti.isNotEmpty()) id = cleanAti
            }
            // Fast adaptive timing + shorter 64ms timeout for responsive CAN motorcycle polling.
            sendCommandUnsafe("ATAT2", 800L)
            sendCommandUnsafe("ATST10", 800L)
        }
        return id
    }

    private suspend fun readStaticAdvancedPids(rawList: MutableList<RawPidEntry>): AdvancedTelemetry {
        fun has(pid: String): Boolean = supportedPids.isEmpty() || supportedPids.contains(pid)
        var distSinceClear: Int? = null
        var timeSinceClear: Int? = null
        var warmups: Int? = null
        var distMil: Int? = null
        var timeMil: Int? = null
        var fuelType: String? = null
        var obdStd: String? = null
        var secAirHex: String? = null
        var o2Hex: String? = null

        if (has("31")) {
            val r = sendCommand("0131", 1500L)
            distSinceClear = Elm327Protocol.parseDistanceKm(r, 0x31)
            if (distSinceClear != null) rawList.add(RawPidEntry("0131", "Dist Since Clear", "$distSinceClear km", Elm327Protocol.extractRawHex(r)))
        }
        if (has("4E")) {
            val r = sendCommand("014E", 1500L)
            timeSinceClear = Elm327Protocol.parseMinutes(r, 0x4E)
            if (timeSinceClear != null) rawList.add(RawPidEntry("014E", "Time Since Clear", "$timeSinceClear min", Elm327Protocol.extractRawHex(r)))
        }
        if (has("30")) {
            val r = sendCommand("0130", 1500L)
            warmups = Elm327Protocol.parseWarmups(r)
            if (warmups != null) rawList.add(RawPidEntry("0130", "Warm-ups Clear", "$warmups", Elm327Protocol.extractRawHex(r)))
        }
        if (has("21")) {
            val r = sendCommand("0121", 1500L)
            distMil = Elm327Protocol.parseDistanceKm(r, 0x21)
            if (distMil != null) rawList.add(RawPidEntry("0121", "Dist MIL ON", "$distMil km", Elm327Protocol.extractRawHex(r)))
        }
        if (has("4D")) {
            val r = sendCommand("014D", 1500L)
            timeMil = Elm327Protocol.parseMinutes(r, 0x4D)
            if (timeMil != null) rawList.add(RawPidEntry("014D", "Time MIL ON", "$timeMil min", Elm327Protocol.extractRawHex(r)))
        }
        if (has("51")) {
            val r = sendCommand("0151", 1500L)
            fuelType = BikeCalculations.decodeFuelType(Elm327Protocol.parseSingleByte(r, 0x51))
            if (fuelType != null) rawList.add(RawPidEntry("0151", "Fuel Type", fuelType, Elm327Protocol.extractRawHex(r)))
        }
        if (has("1C")) {
            val r = sendCommand("011C", 1500L)
            obdStd = BikeCalculations.decodeObdStandard(Elm327Protocol.parseSingleByte(r, 0x1C))
            if (obdStd != null) rawList.add(RawPidEntry("011C", "OBD Standard", obdStd, Elm327Protocol.extractRawHex(r)))
        }
        if (has("12")) {
            val r = sendCommand("0112", 1500L)
            val b = Elm327Protocol.parseSingleByte(r, 0x12)
            if (b != null) {
                secAirHex = String.format(Locale.US, "0x%02X", b)
                rawList.add(RawPidEntry("0112", "Sec Air Status", secAirHex, Elm327Protocol.extractRawHex(r)))
            }
        }
        if (has("13")) {
            val r = sendCommand("0113", 1500L)
            val b = Elm327Protocol.parseSingleByte(r, 0x13)
            if (b != null) {
                o2Hex = String.format(Locale.US, "0x%02X", b)
                rawList.add(RawPidEntry("0113", "O₂ Present", o2Hex, Elm327Protocol.extractRawHex(r)))
            }
        }
        return AdvancedTelemetry(
            distSinceClearKm = distSinceClear,
            timeSinceClearMin = timeSinceClear,
            warmupsSinceClear = warmups,
            distMilOnKm = distMil,
            timeMilOnMin = timeMil,
            fuelTypeLabel = fuelType,
            obdStandardLabel = obdStd,
            secAirStatusHex = secAirHex,
            o2SensorsHex = o2Hex
        )
    }

    @Volatile
    private var useSingleFrameSuffix = true

    @Volatile
    private var replyHintFailures = 0

    @Volatile
    private var activeTabMode: ActiveTabMode = ActiveTabMode.NORMAL

    /** Adjusts secondary PID polling cadence without disabling advanced PIDs while riding. */
    fun setActiveTabMode(mode: ActiveTabMode) {
        activeTabMode = mode
    }

    /** Optional filter controlling which secondary PIDs are polled (null = poll all supported). */
    @Volatile
    var secondaryPidFilter: ((String) -> Boolean)? = null

    private suspend fun queryFastPid(pidCmd: String): String {
        if (useSingleFrameSuffix && pidCmd.startsWith("01") && pidCmd.length == 4) {
            val res = sendCommand("${pidCmd}1")
            val expectedHeader = "41${pidCmd.substring(2).uppercase(Locale.US)}"
            val compact = res.uppercase(Locale.US).replace(NON_HEX_REGEX, "")
            val isNoDataOrBusWait = res.contains("NO DATA", ignoreCase = true) ||
                res.contains("STOPPED", ignoreCase = true) ||
                res.contains("UNABLE", ignoreCase = true) ||
                res.contains("SEARCHING", ignoreCase = true)
            val isHintError = res.isBlank() ||
                res.contains("?") ||
                res.contains("ERR", ignoreCase = true) ||
                res.contains("FORMAT", ignoreCase = true) ||
                (!isNoDataOrBusWait && !compact.contains(expectedHeader))
            if (isHintError) {
                replyHintFailures++
                if (replyHintFailures >= MAX_REPLY_HINT_FAILURES) {
                    useSingleFrameSuffix = false
                    AppLog.i(TAG, "ELM327 reply-length hints disabled after $replyHintFailures failures; using standard PIDs")
                }
                return sendCommand(pidCmd)
            }
            replyHintFailures = 0
            return res
        }
        return sendCommand(pidCmd)
    }

    private suspend fun pollLoop(
        onState: (ObdConnectionState, String) -> Unit,
        onSample: (ObdRawSample) -> Unit
    ) {
        fun has(pid: String): Boolean = supportedPids.isEmpty() || supportedPids.contains(pid)
        useSingleFrameSuffix = true
        replyHintFailures = 0

        // Build round-robin list of secondary live PIDs (polled ONLY during steady cruise/idle).
        // Core safety/dashboard/health PIDs stay enabled; optional PIDs honor Advanced Cluster selection.
        fun wantOptional(pid: String): Boolean {
            if (!has(pid)) return false
            val f = secondaryPidFilter ?: return true
            return f(pid)
        }
        val secondaryQueue = ArrayList<String>(24).apply {
            add("0105"); add("0104"); add("010F"); add(if (supportedPids.contains("42")) "0142" else "ATRV")
            add("0101")
            if (has("06")) add("0106")
            if (has("07")) add("0107")
            if (has("33")) add("0133")
            if (has("03")) add("0103")
            if (wantOptional("0B")) add("010B")
            if (wantOptional("0E")) add("010E")
            if (wantOptional("1F")) add("011F")
            if (wantOptional("44")) add("0144")
            if (wantOptional("24")) add("0124")
            if (wantOptional("43")) add("0143")
            if (wantOptional("45")) add("0145")
            if (wantOptional("5D")) add("015D")
            if (wantOptional("2E")) add("012E")
            if (wantOptional("14")) add("0114")
            if (wantOptional("4C")) add("014C")
            if (wantOptional("5C")) add("015C")
        }
        var secIdx = 0
        var staticLoaded = false
        var cycle = 0
        var consecutiveErrors = 0
        var consecutiveNoData = 0
        var zeroedForKeyOff = false
        var lastRpm = 0
        var revBoostTicks = 0

        // Lightweight 5s OBD_PERF telemetry counters
        var perfWindowStartMs = System.currentTimeMillis()
        var perfRpmReads = 0
        var perfRpmTotalMs = 0L
        var perfBoostTicks = 0
        var perfSecReads = 0

        while (currentCoroutineContext().isActive && isConnected) {
            try {
                val rawList = ArrayList<RawPidEntry>(4)

                // Always read RPM first and emit immediately for minimum tachometer latency.
                val t0 = System.currentTimeMillis()
                val rpmRaw = queryFastPid("010C")
                val rpmMs = System.currentTimeMillis() - t0
                val rpm = Elm327Protocol.parseRpm(rpmRaw)
                if (rpm != null) {
                    perfRpmReads++
                    perfRpmTotalMs += rpmMs
                    if (kotlin.math.abs(rpm - lastRpm) >= 120) {
                        revBoostTicks = 3
                    }
                    lastRpm = rpm
                    rawList.add(RawPidEntry("010C", "Engine RPM", "$rpm rpm", Elm327Protocol.extractRawHex(rpmRaw)))
                }

                // RPM-priority slot: adapt secondary PID cadence to visible tab without dropping advanced data.
                val tabMode = activeTabMode
                var speed: Int? = null
                var throttle: Float? = null
                var maf: Float? = null
                var fastCoolant: Int? = null
                var fastVolt: Float? = null
                var doSecondary = false

                if (tabMode == ActiveTabMode.NAV_LIGHT) {
                    when (cycle % 4) {
                        0 -> {
                            val speedRaw = queryFastPid("010D")
                            speed = Elm327Protocol.parseSpeed(speedRaw)
                            if (speed != null) rawList.add(RawPidEntry("010D", "Vehicle Speed", "$speed km/h", Elm327Protocol.extractRawHex(speedRaw)))
                        }
                        1 -> {
                            val throttleRaw = queryFastPid("0111")
                            throttle = Elm327Protocol.parseThrottle(throttleRaw)
                            if (throttle != null) {
                                rawList.add(RawPidEntry("0111", "Throttle Pos", String.format(Locale.US, "%.1f%%", throttle), Elm327Protocol.extractRawHex(throttleRaw)))
                            }
                        }
                        2 -> {
                            val coolantRaw = queryFastPid("0105")
                            fastCoolant = Elm327Protocol.parseCoolantTemp(coolantRaw)
                            if (fastCoolant != null) rawList.add(RawPidEntry("0105", "Coolant Temp", "$fastCoolant °C", Elm327Protocol.extractRawHex(coolantRaw)))
                        }
                        else -> {
                            val voltCmd = if (supportedPids.contains("42")) "0142" else "ATRV"
                            val vRaw = if (voltCmd == "0142") queryFastPid("0142") else sendCommand("ATRV")
                            fastVolt = Elm327Protocol.parseModuleVoltage(vRaw) ?: Elm327Protocol.parseAtrvVoltage(vRaw)
                            if (fastVolt != null) {
                                rawList.add(RawPidEntry(voltCmd, "Battery Voltage", String.format(Locale.US, "%.1f V", fastVolt), vRaw.replace(">", "").trim()))
                            }
                        }
                    }
                    if (revBoostTicks <= 0 && cycle % 5 == 4) {
                        doSecondary = true
                    }
                } else {
                    when (cycle % 4) {
                        0 -> {
                            val speedRaw = queryFastPid("010D")
                            speed = Elm327Protocol.parseSpeed(speedRaw)
                            if (speed != null) rawList.add(RawPidEntry("010D", "Vehicle Speed", "$speed km/h", Elm327Protocol.extractRawHex(speedRaw)))
                        }
                        1 -> {
                            val throttleRaw = queryFastPid("0111")
                            throttle = Elm327Protocol.parseThrottle(throttleRaw)
                            if (throttle != null) {
                                rawList.add(RawPidEntry("0111", "Throttle Pos", String.format(Locale.US, "%.1f%%", throttle), Elm327Protocol.extractRawHex(throttleRaw)))
                            }
                        }
                        2 -> {
                            val speedRaw = queryFastPid("010D")
                            speed = Elm327Protocol.parseSpeed(speedRaw)
                            if (speed != null) rawList.add(RawPidEntry("010D", "Vehicle Speed", "$speed km/h", Elm327Protocol.extractRawHex(speedRaw)))
                            if (revBoostTicks <= 0 && has("10")) {
                                val mRaw = queryFastPid("0110")
                                maf = Elm327Protocol.parseMaf(mRaw)
                                if (maf != null) rawList.add(RawPidEntry("0110", "MAF Airflow", String.format(Locale.US, "%.2f g/s", maf), Elm327Protocol.extractRawHex(mRaw)))
                            }
                        }
                        else -> {
                            if (revBoostTicks > 0) {
                                // During rapid revving, keep polling throttle instead of slow secondary PIDs.
                                val throttleRaw = queryFastPid("0111")
                                throttle = Elm327Protocol.parseThrottle(throttleRaw)
                                if (throttle != null) {
                                    rawList.add(RawPidEntry("0111", "Throttle Pos", String.format(Locale.US, "%.1f%%", throttle), Elm327Protocol.extractRawHex(throttleRaw)))
                                }
                            }
                        }
                    }
                    val secInterval = if (tabMode == ActiveTabMode.FULL_ADV) 2 else 3
                    if (revBoostTicks <= 0 && cycle % secInterval == secInterval - 1) {
                        doSecondary = true
                    }
                }
                if (revBoostTicks > 0) {
                    revBoostTicks--
                    perfBoostTicks++
                }

                // Emit fast RPM/Speed/Throttle immediately.
                if (rawList.isNotEmpty()) {
                    consecutiveErrors = 0
                    consecutiveNoData = 0
                    zeroedForKeyOff = false
                    onSample(
                        ObdRawSample(
                            rpm = rpm,
                            speedKmh = speed,
                            coolantTempC = fastCoolant,
                            throttlePct = throttle,
                            mafGps = maf,
                            batteryVoltageV = fastVolt,
                            supportedPids = supportedPids,
                            rawPids = rawList.toList()
                        )
                    )
                    rawList.clear()
                } else {
                    // Bike ignition turned off while ELM327 BT stays powered (NO DATA / empty / UNABLE TO CONNECT).
                    consecutiveNoData++
                    if (consecutiveNoData >= 3) {
                        if (!zeroedForKeyOff) {
                            zeroedForKeyOff = true
                            onSample(
                                ObdRawSample(
                                    rpm = 0,
                                    speedKmh = 0,
                                    coolantTempC = 0,
                                    throttlePct = 0f,
                                    engineLoadPct = 0f,
                                    intakeTempC = 0,
                                    mafGps = 0f,
                                    batteryVoltageV = 0f,
                                    supportedPids = supportedPids,
                                    rawPids = emptyList()
                                )
                            )
                        }
                        onState(ObdConnectionState.CONNECTED, "Ignition off — waiting for ECU")
                        cycle++
                        delay(300L)
                        continue
                    }
                }

                if (!staticLoaded && cycle >= 8 && revBoostTicks <= 0) {
                    staticLoaded = true
                    val adv = readStaticAdvancedPids(rawList)
                    if (rawList.isNotEmpty()) {
                        onSample(ObdRawSample(supportedPids = supportedPids, rawPids = rawList, advanced = adv))
                    }
                } else if (doSecondary && secondaryQueue.isNotEmpty()) {
                    val pid = secondaryQueue[secIdx % secondaryQueue.size]
                    secIdx++
                    perfSecReads++
                    val secSample = pollSecondaryPid(pid)
                    if (secSample != null) {
                        consecutiveErrors = 0
                        onSample(secSample)
                    }
                }

                val nowPerf = System.currentTimeMillis()
                val elapsedPerf = nowPerf - perfWindowStartMs
                if (elapsedPerf >= 5000L && perfRpmReads > 0) {
                    val hz = perfRpmReads * 1000f / elapsedPerf
                    val avgMs = perfRpmTotalMs / perfRpmReads
                    Log.i(
                        "OBD_PERF",
                        String.format(
                            Locale.US,
                            "rpmHz=%.2f avgRpmMs=%d singleFrame=%s tabMode=%s boostTicks=%d secPids=%d lastRpm=%d",
                            hz, avgMs, useSingleFrameSuffix, activeTabMode, perfBoostTicks, perfSecReads, lastRpm
                        )
                    )
                    perfWindowStartMs = nowPerf
                    perfRpmReads = 0
                    perfRpmTotalMs = 0L
                    perfBoostTicks = 0
                    perfSecReads = 0
                }

                cycle++
                delay(POLL_INTERVAL_MS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                consecutiveErrors++
                AppLog.w(TAG, "ELM327 poll error ($consecutiveErrors): ${e.javaClass.simpleName}: ${e.message}")
                if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                    closeSocketQuietly()
                    onState(ObdConnectionState.ERROR, "Lost OBD-II connection")
                    return
                }
                delay(400L)
            }
        }
    }

    /** Extracted from [pollLoop] so ART JIT compiles both methods cleanly. */
    private suspend fun pollSecondaryPid(pid: String): ObdRawSample? {
        val rawList = ArrayList<RawPidEntry>(1)
        var coolant: Int? = null
        var load: Float? = null
        var intake: Int? = null
        var mapKpa: Int? = null
        var voltage: Float? = null
        var milOn: Boolean? = null
        var adv = AdvancedTelemetry()

        when (pid) {
            "0105" -> {
                val r = queryFastPid("0105")
                coolant = Elm327Protocol.parseCoolantTemp(r)
                if (coolant != null) rawList.add(RawPidEntry("0105", "Coolant Temp", "$coolant °C", Elm327Protocol.extractRawHex(r)))
            }
            "0104" -> {
                val r = queryFastPid("0104")
                load = Elm327Protocol.parseEngineLoad(r)
                if (load != null) rawList.add(RawPidEntry("0104", "Engine Load", String.format(Locale.US, "%.1f%%", load), Elm327Protocol.extractRawHex(r)))
            }
            "010F" -> {
                val r = queryFastPid("010F")
                intake = Elm327Protocol.parseIntakeTemp(r)
                if (intake != null) rawList.add(RawPidEntry("010F", "Intake Temp", "$intake °C", Elm327Protocol.extractRawHex(r)))
            }
            "0142", "ATRV" -> {
                val vRaw = if (pid == "0142") queryFastPid("0142") else sendCommand("ATRV")
                voltage = Elm327Protocol.parseModuleVoltage(vRaw) ?: Elm327Protocol.parseAtrvVoltage(vRaw)
                if (voltage != null) {
                    rawList.add(RawPidEntry(pid, "Battery Voltage", String.format(Locale.US, "%.1f V", voltage), vRaw.replace(">", "").trim()))
                }
            }
            "0101" -> {
                val r = queryFastPid("0101")
                milOn = Elm327Protocol.parseMonitorStatus(r)?.milOn
            }
            "010B" -> {
                val r = queryFastPid("010B")
                mapKpa = Elm327Protocol.parseMap(r)
                if (mapKpa != null) {
                    adv = adv.copy(mapKpa = mapKpa)
                    rawList.add(RawPidEntry("010B", "MAP Pressure", "$mapKpa kPa", Elm327Protocol.extractRawHex(r)))
                }
            }
            "010E" -> {
                val r = queryFastPid("010E")
                val timing = Elm327Protocol.parseTimingAdvance(r)
                if (timing != null) {
                    adv = adv.copy(timingAdvanceDeg = timing)
                    rawList.add(RawPidEntry("010E", "Timing Adv", String.format(Locale.US, "%.1f°", timing), Elm327Protocol.extractRawHex(r)))
                }
            }
            "0106" -> {
                val r = queryFastPid("0106")
                val stft = Elm327Protocol.parseFuelTrim(r, 0x06)
                if (stft != null) {
                    adv = adv.copy(stftPct = stft)
                    rawList.add(RawPidEntry("0106", "STFT Trim", String.format(Locale.US, "%+.1f%%", stft), Elm327Protocol.extractRawHex(r)))
                }
            }
            "0107" -> {
                val r = queryFastPid("0107")
                val ltft = Elm327Protocol.parseFuelTrim(r, 0x07)
                if (ltft != null) {
                    adv = adv.copy(ltftPct = ltft)
                    rawList.add(RawPidEntry("0107", "LTFT Trim", String.format(Locale.US, "%+.1f%%", ltft), Elm327Protocol.extractRawHex(r)))
                }
            }
            "0133" -> {
                val r = queryFastPid("0133")
                val baro = Elm327Protocol.parseBaroPressure(r)
                if (baro != null) {
                    adv = adv.copy(baroKpa = baro, altitudeM = BikeCalculations.estimateAltitudeMeters(baro))
                    rawList.add(RawPidEntry("0133", "Barometric", "$baro kPa", Elm327Protocol.extractRawHex(r)))
                }
            }
            "011F" -> {
                val r = queryFastPid("011F")
                val rt = Elm327Protocol.parseEngineRunTime(r)
                if (rt != null) {
                    adv = adv.copy(runTimeSec = rt)
                    rawList.add(RawPidEntry("011F", "Run Time", BikeCalculations.formatRunTime(rt), Elm327Protocol.extractRawHex(r)))
                }
            }
            "0103" -> {
                val r = queryFastPid("0103")
                val fs = BikeCalculations.decodeFuelSystemStatus(Elm327Protocol.parseFuelSystemStatus(r))
                if (fs != null) {
                    adv = adv.copy(fuelSystemStatus = fs)
                    rawList.add(RawPidEntry("0103", "Fuel System", fs, Elm327Protocol.extractRawHex(r)))
                }
            }
            "0144" -> {
                val r = queryFastPid("0144")
                val lam = Elm327Protocol.parseCommandedLambda(r)
                if (lam != null) {
                    adv = adv.copy(commandedLambda = lam)
                    rawList.add(RawPidEntry("0144", "Cmd Lambda", String.format(Locale.US, "%.2f", lam), Elm327Protocol.extractRawHex(r)))
                }
            }
            "0124" -> {
                val r = queryFastPid("0124")
                val wb = Elm327Protocol.parseWidebandO2(r)
                if (wb != null) {
                    adv = adv.copy(widebandO2Lambda = wb.first, widebandO2VoltageV = wb.second)
                    rawList.add(RawPidEntry("0124", "Wideband O₂", String.format(Locale.US, "%.2f λ / %.2fV", wb.first, wb.second), Elm327Protocol.extractRawHex(r)))
                }
            }
            "0143" -> {
                val r = queryFastPid("0143")
                val al = Elm327Protocol.parseAbsoluteLoad(r)
                if (al != null) {
                    adv = adv.copy(absLoadPct = al)
                    rawList.add(RawPidEntry("0143", "Abs Load", String.format(Locale.US, "%.1f%%", al), Elm327Protocol.extractRawHex(r)))
                }
            }
            "0145" -> {
                val r = queryFastPid("0145")
                val rt = Elm327Protocol.parseRelativeThrottle(r)
                if (rt != null) {
                    adv = adv.copy(relThrottlePct = rt)
                    rawList.add(RawPidEntry("0145", "Rel Throttle", String.format(Locale.US, "%.1f%%", rt), Elm327Protocol.extractRawHex(r)))
                }
            }
            "015D" -> {
                val r = queryFastPid("015D")
                val it = Elm327Protocol.parseInjectionTiming(r)
                if (it != null) {
                    adv = adv.copy(injectionTimingDeg = it)
                    rawList.add(RawPidEntry("015D", "Inj Timing", String.format(Locale.US, "%.1f°", it), Elm327Protocol.extractRawHex(r)))
                }
            }
            "012E" -> {
                val r = queryFastPid("012E")
                val ev = Elm327Protocol.parseEvapPurge(r)
                if (ev != null) {
                    adv = adv.copy(evapPurgePct = ev)
                    rawList.add(RawPidEntry("012E", "EVAP Purge", String.format(Locale.US, "%.1f%%", ev), Elm327Protocol.extractRawHex(r)))
                }
            }
            "0114" -> {
                val r = queryFastPid("0114")
                val nb = Elm327Protocol.parseNarrowbandO2(r)
                if (nb != null) {
                    adv = adv.copy(narrowbandO2VoltageV = nb.first, narrowbandO2TrimPct = nb.second)
                    rawList.add(RawPidEntry("0114", "O₂ S1 Voltage", String.format(Locale.US, "%.3fV", nb.first), Elm327Protocol.extractRawHex(r)))
                }
            }
            "014C" -> {
                val r = queryFastPid("014C")
                val ct = Elm327Protocol.parseCommandedThrottle(r)
                if (ct != null) {
                    adv = adv.copy(cmdThrottlePct = ct)
                    rawList.add(RawPidEntry("014C", "Cmd Throttle", String.format(Locale.US, "%.1f%%", ct), Elm327Protocol.extractRawHex(r)))
                }
            }
            "015C" -> {
                val r = queryFastPid("015C")
                val ot = Elm327Protocol.parseOilTemp(r)
                if (ot != null) {
                    adv = adv.copy(oilTempC = ot)
                    rawList.add(RawPidEntry("015C", "Oil Temp", "$ot °C", Elm327Protocol.extractRawHex(r)))
                }
            }
            "0141" -> {
                val r = queryFastPid("0141")
                val mc = Elm327Protocol.parseMonitorCycleStatus(r)
                if (mc != null) {
                    adv = adv.copy(monitorCycleLabel = mc)
                    rawList.add(RawPidEntry("0141", "Cycle Monitor", mc, Elm327Protocol.extractRawHex(r)))
                }
            }
        }

        if (rawList.isEmpty() && milOn == null) return null
        return ObdRawSample(
            coolantTempC = coolant,
            engineLoadPct = load,
            intakeTempC = intake,
            mapKpa = mapKpa,
            batteryVoltageV = voltage,
            milOn = milOn,
            supportedPids = supportedPids,
            rawPids = rawList,
            advanced = adv
        )
    }

    /** Reads stored (Mode 03) and pending (Mode 07) DTCs from the connected adapter. */
    suspend fun readDtcs(): List<DtcCode> = withContext(Dispatchers.IO) {
        if (!isConnected) return@withContext emptyList()
        val storedResp = sendCommand("03", timeoutMs = 4000L)
        val pendingResp = sendCommand("07", timeoutMs = 4000L)
        val combined = LinkedHashMap<String, DtcCode>()
        for (dtc in Elm327Protocol.parseDtcs(storedResp, isPending = false)) {
            combined[dtc.code] = dtc
        }
        for (dtc in Elm327Protocol.parseDtcs(pendingResp, isPending = true)) {
            if (!combined.containsKey(dtc.code)) {
                combined[dtc.code] = dtc
            }
        }
        combined.values.toList()
    }

    /** Sends Mode 04 to clear stored & pending DTCs and reset MIL. */
    suspend fun clearDtcs(): Boolean = withContext(Dispatchers.IO) {
        if (!isConnected) return@withContext false
        val resp = sendCommand("04", timeoutMs = 4000L)
        Elm327Protocol.isClearDtcSuccess(resp)
    }

    /** Reads Mode 09 02 VIN and Mode 02 freeze-frame snapshot for diagnostics. */
    suspend fun readFreezeFrameAndVin(): com.andrerinas.openheadunit.bike.model.FreezeFrameSnapshot =
        withContext(Dispatchers.IO) {
            if (!isConnected) return@withContext com.andrerinas.openheadunit.bike.model.FreezeFrameSnapshot()
            val vin = parseVinAscii(sendCommand("0902", 3000L))
            val dtcRaw = sendCommand("0202", 1800L)
            val freezeDtc = Elm327Protocol.parseDtcs(dtcRaw, isPending = false).firstOrNull()?.code
            val rpm = parseFreezeByte2(sendCommand("020C", 1500L), 0x0C)?.let { (it.first * 256 + it.second) / 4 }
            val speed = parseFreezeByte1(sendCommand("020D", 1500L), 0x0D)
            val coolant = parseFreezeByte1(sendCommand("0205", 1500L), 0x05)?.let { it - 40 }
            val throttle = parseFreezeByte1(sendCommand("0211", 1500L), 0x11)?.let { it * 100f / 255f }
            val stft = parseFreezeByte1(sendCommand("0206", 1500L), 0x06)?.let { (it - 128) * 100f / 128f }
            val ltft = parseFreezeByte1(sendCommand("0207", 1500L), 0x07)?.let { (it - 128) * 100f / 128f }
            val load = parseFreezeByte1(sendCommand("0204", 1500L), 0x04)?.let { it * 100f / 255f }
            com.andrerinas.openheadunit.bike.model.FreezeFrameSnapshot(
                vin = vin,
                freezeDtc = freezeDtc,
                rpm = rpm,
                speedKmh = speed,
                coolantTempC = coolant,
                throttlePct = throttle,
                stftPct = stft,
                ltftPct = ltft,
                loadPct = load,
                capturedAtMs = System.currentTimeMillis()
            )
        }

    private fun parseFreezeByte1(raw: String, pid: Int): Int? {
        val hex = Elm327Protocol.extractRawHex(raw).replace(" ", "").uppercase(Locale.US)
        val marker = String.format(Locale.US, "42%02X", pid)
        val idx = hex.indexOf(marker)
        if (idx < 0 || idx + 8 > hex.length) return null
        return hex.substring(idx + 6, idx + 8).toIntOrNull(16)
    }

    private fun parseFreezeByte2(raw: String, pid: Int): Pair<Int, Int>? {
        val hex = Elm327Protocol.extractRawHex(raw).replace(" ", "").uppercase(Locale.US)
        val marker = String.format(Locale.US, "42%02X", pid)
        val idx = hex.indexOf(marker)
        if (idx < 0 || idx + 10 > hex.length) return null
        val a = hex.substring(idx + 6, idx + 8).toIntOrNull(16) ?: return null
        val b = hex.substring(idx + 8, idx + 10).toIntOrNull(16) ?: return null
        return a to b
    }

    private fun parseVinAscii(raw: String): String? {
        if (raw.contains("NO DATA", ignoreCase = true) || raw.contains("ERROR", ignoreCase = true)) return null
        val tokens = raw.uppercase(Locale.US)
            .split(NON_HEX_SPLIT_REGEX)
            .filter { it.length == 2 }
        val start = tokens.indices.firstOrNull { i ->
            i + 2 < tokens.size && tokens[i] == "49" && tokens[i + 1] == "02"
        } ?: return null
        val sb = StringBuilder()
        for (i in (start + 3) until tokens.size) {
            val b = tokens[i].toIntOrNull(16) ?: continue
            if (b in 0x30..0x39 || b in 0x41..0x5A) {
                sb.append(b.toChar())
            }
            if (sb.length >= 17) break
        }
        return sb.toString().takeIf { it.length >= 8 }
    }

    fun disconnect() {
        stop()
    }

    fun stop() {
        pollJob?.cancel()
        pollJob = null
        closeSocketQuietly()
    }

    private suspend fun sendCommand(command: String, timeoutMs: Long = COMMAND_TIMEOUT_MS): String =
        ioMutex.withLock {
            sendCommandUnsafe(command, timeoutMs)
        }

    private suspend fun sendCommandLocked(command: String, timeoutMs: Long = COMMAND_TIMEOUT_MS): String =
        sendCommand(command, timeoutMs)

    // Reusable buffers guarded by ioMutex to avoid per-command allocations in the poll loop.
    private val cmdBuffer = ByteArray(32)
    private val readBuffer = ByteArray(128)
    private val readSb = StringBuilder(64)

    private fun sendCommandUnsafe(command: String, timeoutMs: Long): String {
        val out = output ?: throw IOException("OBD output stream closed")
        val inp = input ?: throw IOException("OBD input stream closed")

        // Drain any stale bytes before issuing the command.
        while (inp.available() > 0) {
            inp.read()
        }

        val cmdLen = command.length
        if (cmdLen + 1 <= cmdBuffer.size) {
            for (i in 0 until cmdLen) {
                cmdBuffer[i] = command[i].code.toByte()
            }
            cmdBuffer[cmdLen] = '\r'.code.toByte()
            out.write(cmdBuffer, 0, cmdLen + 1)
        } else {
            out.write((command + "\r").toByteArray(Charsets.US_ASCII))
        }
        out.flush()

        readSb.setLength(0)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val avail = inp.available()
            if (avail > 0) {
                val read = inp.read(readBuffer, 0, minOf(avail, readBuffer.size))
                if (read == -1) throw IOException("OBD stream ended")
                var foundPrompt = false
                for (i in 0 until read) {
                    val ch = (readBuffer[i].toInt() and 0xFF).toChar()
                    readSb.append(ch)
                    if (ch == '>') foundPrompt = true
                }
                if (foundPrompt) break
            } else {
                try {
                    Thread.sleep(2L)
                } catch (_: InterruptedException) {
                    throw IOException("Interrupted waiting for ELM327")
                }
            }
        }
        return readSb.toString()
    }

    private fun closeSocketQuietly() {
        try {
            input?.close()
        } catch (_: Exception) {
        }
        try {
            output?.close()
        } catch (_: Exception) {
        }
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        input = null
        output = null
        socket = null
    }

    companion object {
        private const val TAG = "Elm327BluetoothSource"
        private val WS_REGEX = Regex("\\s+")
        private val NON_HEX_REGEX = Regex("[^0-9A-F]")
        private val NON_HEX_SPLIT_REGEX = Regex("[^0-9A-F]+")
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val COMMAND_TIMEOUT_MS = 1_200L
        private const val POLL_INTERVAL_MS = 0L
        private const val MAX_CONSECUTIVE_ERRORS = 3
        private const val MAX_REPLY_HINT_FAILURES = 2

        /** Returns true if the app holds permission to inspect/connect paired Bluetooth Classic devices. */
        fun hasBluetoothConnectPermission(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.BLUETOOTH_CONNECT
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
        }

        private fun getBluetoothAdapter(context: Context): BluetoothAdapter? {
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR2) {
                    val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
                    manager?.adapter ?: @Suppress("DEPRECATION") BluetoothAdapter.getDefaultAdapter()
                } else {
                    @Suppress("DEPRECATION") BluetoothAdapter.getDefaultAdapter()
                }
            } catch (_: Exception) {
                null
            }
        }

        /**
         * Returns bonded Bluetooth Classic devices as `name to macAddress` pairs.
         * Returns an empty list cleanly if permission is missing, Bluetooth is off, or unavailable.
         */
        @SuppressLint("MissingPermission")
        fun getPairedDevices(context: Context): List<Pair<String, String>> {
            if (!hasBluetoothConnectPermission(context)) return emptyList()
            val adapter = getBluetoothAdapter(context) ?: return emptyList()
            return try {
                adapter.bondedDevices
                    ?.map { device ->
                        val name = try {
                            device.name?.takeIf { it.isNotBlank() } ?: "OBD Adapter"
                        } catch (_: SecurityException) {
                            "OBD Adapter"
                        }
                        name to device.address
                    }
                    ?.sortedBy { it.first.lowercase(Locale.US) }
                    ?: emptyList()
            } catch (e: SecurityException) {
                AppLog.w(TAG, "Unable to list bonded BT devices", e)
                emptyList()
            }
        }
    }
}
