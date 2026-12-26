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
    val rawPids: List<RawPidEntry> = emptyList()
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
        onSample: (ObdRawSample) -> Unit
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
                openSocketWithFallbacks(adapter, address)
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
                runEcuCapabilityProbe(adapterId, allSupported)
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
    private suspend fun openSocketWithFallbacks(adapter: BluetoothAdapter, address: String) {
        try {
            adapter.cancelDiscovery()
        } catch (_: SecurityException) {
            // Non-fatal if discovery cannot be canceled.
        }
        val device = adapter.getRemoteDevice(address.trim().uppercase(Locale.US))
        val strategies: List<Pair<String, () -> BluetoothSocket>> = listOf(
            "insecure SPP" to { device.createInsecureRfcommSocketToServiceRecord(SPP_UUID) },
            "direct RFCOMM ch1" to {
                val method = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                method.invoke(device, 1) as BluetoothSocket
            },
            "secure SPP" to { device.createRfcommSocketToServiceRecord(SPP_UUID) }
        )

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
                raw.replace(">", "").replace("\r", " ").replace("\n", " ").replace(Regex("\\s+"), " ").trim()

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
        }
        return id
    }

    private suspend fun pollLoop(
        onState: (ObdConnectionState, String) -> Unit,
        onSample: (ObdRawSample) -> Unit
    ) {
        var cycle = 0
        var consecutiveErrors = 0
        while (currentCoroutineContext().isActive && isConnected) {
            try {
                val rawList = ArrayList<RawPidEntry>(9)
                val rpmRaw = sendCommand("010C")
                val rpm = Elm327Protocol.parseRpm(rpmRaw)
                if (rpm != null) rawList.add(RawPidEntry("010C", "Engine RPM", "$rpm rpm", Elm327Protocol.extractRawHex(rpmRaw)))

                val speedRaw = sendCommand("010D")
                val speed = Elm327Protocol.parseSpeed(speedRaw)
                if (speed != null) rawList.add(RawPidEntry("010D", "Vehicle Speed", "$speed km/h", Elm327Protocol.extractRawHex(speedRaw)))

                val throttleRaw = sendCommand("0111")
                val throttle = Elm327Protocol.parseThrottle(throttleRaw)
                if (throttle != null) {
                    rawList.add(RawPidEntry("0111", "Throttle Pos", String.format(Locale.US, "%.1f%%", throttle), Elm327Protocol.extractRawHex(throttleRaw)))
                }

                var coolant: Int? = null
                var load: Float? = null
                var intake: Int? = null
                var maf: Float? = null
                var mapKpa: Int? = null
                var voltage: Float? = null
                var milOn: Boolean? = null

                // Poll slower-changing PIDs on alternating cycles to keep RPM/speed responsive.
                when (cycle % 4) {
                    0 -> {
                        val cRaw = sendCommand("0105")
                        coolant = Elm327Protocol.parseCoolantTemp(cRaw)
                        if (coolant != null) rawList.add(RawPidEntry("0105", "Coolant Temp", "$coolant °C", Elm327Protocol.extractRawHex(cRaw)))
                    }
                    1 -> {
                        val lRaw = sendCommand("0104")
                        load = Elm327Protocol.parseEngineLoad(lRaw)
                        if (load != null) rawList.add(RawPidEntry("0104", "Engine Load", String.format(Locale.US, "%.1f%%", load), Elm327Protocol.extractRawHex(lRaw)))
                        if (supportedPids.isEmpty() || supportedPids.contains("10")) {
                            val mRaw = sendCommand("0110")
                            maf = Elm327Protocol.parseMaf(mRaw)
                            if (maf != null) rawList.add(RawPidEntry("0110", "MAF Airflow", String.format(Locale.US, "%.2f g/s", maf), Elm327Protocol.extractRawHex(mRaw)))
                        }
                    }
                    2 -> {
                        val iRaw = sendCommand("010F")
                        intake = Elm327Protocol.parseIntakeTemp(iRaw)
                        if (intake != null) rawList.add(RawPidEntry("010F", "Intake Temp", "$intake °C", Elm327Protocol.extractRawHex(iRaw)))
                        if (supportedPids.isEmpty() || supportedPids.contains("0B")) {
                            val mapRaw = sendCommand("010B")
                            mapKpa = Elm327Protocol.parseMap(mapRaw)
                            if (mapKpa != null) rawList.add(RawPidEntry("010B", "MAP Pressure", "$mapKpa kPa", Elm327Protocol.extractRawHex(mapRaw)))
                        }
                    }
                    3 -> {
                        val vRaw = if (supportedPids.contains("42")) sendCommand("0142") else sendCommand("ATRV")
                        voltage = Elm327Protocol.parseModuleVoltage(vRaw) ?: Elm327Protocol.parseAtrvVoltage(vRaw)
                        if (voltage != null) {
                            rawList.add(
                                RawPidEntry(
                                    if (supportedPids.contains("42")) "0142" else "ATRV",
                                    "Battery Voltage",
                                    String.format(Locale.US, "%.1f V", voltage),
                                    vRaw.replace(">", "").trim()
                                )
                            )
                        }
                        val monRaw = sendCommand("0101")
                        milOn = Elm327Protocol.parseMonitorStatus(monRaw)?.milOn
                    }
                }

                if (rawList.isNotEmpty()) {
                    consecutiveErrors = 0
                    onSample(
                        ObdRawSample(
                            rpm = rpm,
                            speedKmh = speed,
                            coolantTempC = coolant,
                            throttlePct = throttle,
                            engineLoadPct = load,
                            intakeTempC = intake,
                            mafGps = maf,
                            mapKpa = mapKpa,
                            batteryVoltageV = voltage,
                            milOn = milOn,
                            supportedPids = supportedPids,
                            rawPids = rawList
                        )
                    )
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

    private fun sendCommandUnsafe(command: String, timeoutMs: Long): String {
        val out = output ?: throw IOException("OBD output stream closed")
        val inp = input ?: throw IOException("OBD input stream closed")

        // Drain any stale bytes before issuing the command.
        while (inp.available() > 0) {
            inp.read()
        }

        out.write((command + "\r").toByteArray(Charsets.US_ASCII))
        out.flush()

        val sb = StringBuilder(64)
        val buffer = ByteArray(128)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val avail = inp.available()
            if (avail > 0) {
                val read = inp.read(buffer, 0, minOf(avail, buffer.size))
                if (read == -1) throw IOException("OBD stream ended")
                val chunk = String(buffer, 0, read, Charsets.US_ASCII)
                sb.append(chunk)
                if (chunk.indexOf('>') >= 0) break
            } else {
                try {
                    Thread.sleep(10L)
                } catch (_: InterruptedException) {
                    throw IOException("Interrupted waiting for ELM327")
                }
            }
        }
        return sb.toString()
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
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val COMMAND_TIMEOUT_MS = 2_000L
        private const val POLL_INTERVAL_MS = 60L
        private const val MAX_CONSECUTIVE_ERRORS = 5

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
