package com.andrerinas.openheadunit.bike.obd

import android.content.Context
import android.os.SystemClock
import com.andrerinas.openheadunit.bike.model.AccelTimerTracker
import com.andrerinas.openheadunit.bike.model.ActiveTabMode
import com.andrerinas.openheadunit.bike.model.AdvancedPidItem
import com.andrerinas.openheadunit.bike.model.AdvancedTelemetry
import com.andrerinas.openheadunit.bike.model.BikeAnalytics
import com.andrerinas.openheadunit.bike.model.BikeCalculations
import com.andrerinas.openheadunit.bike.model.BikeTelemetry
import com.andrerinas.openheadunit.bike.model.CrankDipTracker
import com.andrerinas.openheadunit.bike.model.EconomyAnalyzer
import com.andrerinas.openheadunit.bike.model.ElevationTracker
import com.andrerinas.openheadunit.bike.model.FreezeFrameSnapshot
import com.andrerinas.openheadunit.bike.model.FuelTrimHealthTracker
import com.andrerinas.openheadunit.bike.model.FuelTrimStatus
import com.andrerinas.openheadunit.bike.model.ImuSnapshot
import com.andrerinas.openheadunit.bike.model.ObdConnectionState
import com.andrerinas.openheadunit.bike.model.RawPidEntry
import com.andrerinas.openheadunit.bike.model.RideHistoryEntry
import com.andrerinas.openheadunit.bike.model.ServiceItemStatus
import com.andrerinas.openheadunit.bike.model.VehicleProfile
import com.andrerinas.openheadunit.utils.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Process-wide singleton repository driving live OBD-II or Demo Mode telemetry,
 * vehicle profile persistence, trip/peak statistics, and 60-sample rolling sparkline buffers.
 */
class BikeTelemetryRepository(
    private val context: Context,
    private val settings: Settings,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() }
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val demoSource = DemoTelemetrySource()
    private val bluetoothSource = Elm327BluetoothSource(context)
    val dataLogger = BikeDataLogger()

    private val _profile = MutableStateFlow(VehicleProfile.fromSettings(settings))
    val profile: StateFlow<VehicleProfile> = _profile.asStateFlow()

    private var odometerKm = sanitizeKm(settings.bikeOdometerKm)
    private var trip2DistanceKm = sanitizeKm(settings.bikeTrip2Km)
    private var tripFuelUsedL = sanitizeKm(settings.bikeTripFuelUsedL)
    private var tripDistanceKm = resolveInitialTrip1Km()
    private var fuelEmaKmL = sanitizeKm(settings.bikeFuelEmaKmL)
    private val avgAccumulatorPersisted = settings.hasBikeAvgFuelAccumulator
    // Independent AVG FUEL accumulator, seeded once from legacy Trip 1 stats on upgrade.
    private var avgFuelDistanceKm = if (avgAccumulatorPersisted) {
        sanitizeKm(settings.bikeAvgFuelDistanceKm)
    } else {
        tripDistanceKm
    }
    private var avgFuelUsedL = if (avgAccumulatorPersisted) {
        sanitizeKm(settings.bikeAvgFuelUsedL)
    } else {
        tripFuelUsedL
    }
    // Legacy saved average (before the independent accumulator existed). Used only until the
    // new accumulator has a meaningful sample; cleared by resetAvgFuel().
    private var legacyAvgFallbackKmL =
        if (BikeCalculations.cumulativeAvgKmL(avgFuelDistanceKm, avgFuelUsedL) <= 0f) {
            sanitizeKm(settings.bikeAvgFuelKmL).coerceIn(0f, 99.9f)
        } else 0f
    private var avgFuelKmL = resolveInitialAvgFuelKmL()
    private var lastFlushedOdometerKm = odometerKm
    private var lastFlushedTrip1Km = tripDistanceKm
    private var lastFlushedTrip2Km = trip2DistanceKm
    private var lastFlushedTripFuelL = tripFuelUsedL
    private var lastFlushedAvgFuelKmL = avgFuelKmL
    private var lastFlushedFuelEmaKmL = fuelEmaKmL
    private var lastFlushedAvgFuelDistanceKm = avgFuelDistanceKm
    private var lastFlushedAvgFuelUsedL = avgFuelUsedL
    private var lastDistanceFlushMs = 0L

    private val fuelTrimTracker = FuelTrimHealthTracker()
    private val demoFuelTrimTracker = FuelTrimHealthTracker()
    private val demoEconomyAnalyzer = EconomyAnalyzer()
    private val demoElevationTracker = ElevationTracker()
    private var demoRideScore = 10.0f
    private var demoPrevScoreSpeedKmh = 0f
    private var demoSessionActive = false

    /**
     * Real persisted/session stats saved while Demo Mode is active. Demo Mode lets the reset/edit
     * actions run against the in-memory counters (so they behave normally in the simulator), but
     * those actions must never leak into the rider's real Trip/Fuel/AVG/odometer data on exit.
     */
    private data class DemoRealStatsSnapshot(
        val odometerKm: Float,
        val tripDistanceKm: Float,
        val trip2DistanceKm: Float,
        val tripFuelUsedL: Float,
        val avgFuelDistanceKm: Float,
        val avgFuelUsedL: Float,
        val avgFuelKmL: Float,
        val fuelEmaKmL: Float,
        val legacyAvgFallbackKmL: Float,
        val lastFlushedOdometerKm: Float,
        val lastFlushedTrip1Km: Float,
        val lastFlushedTrip2Km: Float,
        val lastFlushedTripFuelL: Float,
        val lastFlushedAvgFuelKmL: Float,
        val lastFlushedFuelEmaKmL: Float,
        val lastFlushedAvgFuelDistanceKm: Float,
        val lastFlushedAvgFuelUsedL: Float,
        val lastDistanceFlushMs: Long,
        val maxRpm: Int,
        val maxSpeedKmh: Int,
        val peakTempC: Int,
        val sessionStartMs: Long,
        val rideStartMs: Long,
        val rideStartDistKm: Float,
        val rideStartFuelL: Float,
        val rideSavedForSession: Boolean
    )

    private var demoRealStatsSnapshot: DemoRealStatsSnapshot? = null
    private val crankDipTracker = CrankDipTracker(
        initialMinVolt = settings.bikeLastCrankMinVolt,
        initialTimeMs = settings.bikeLastCrankTimeMs
    )

    private val _telemetry = MutableStateFlow(
        BikeTelemetry(
            avgFuelKmL = avgFuelKmL,
            tripFuelUsedL = tripFuelUsedL,
            estimatedRangeKm = BikeCalculations.estimateRangeKm(
                if (avgFuelKmL > 0f) avgFuelKmL else _profile.value.baselineKmL,
                _profile.value.tankCapacityL,
                tripDistanceKm
            ),
            tripDistanceKm = tripDistanceKm,
            trip2DistanceKm = trip2DistanceKm,
            odometerKm = odometerKm,
            connectionState = ObdConnectionState.DISCONNECTED,
            connectionMessage = "Idle",
            crankMinVolt = crankDipTracker.minVolt,
            crankWeak = crankDipTracker.isWeak,
            effectiveAmberRpm = _profile.value.amberRpm,
            effectiveRedlineRpm = _profile.value.redlineRpm
        )
    )
    val telemetry: StateFlow<BikeTelemetry> = _telemetry.asStateFlow()

    private val rpmRing = FloatArray(HISTORY_SIZE)
    private val speedRing = FloatArray(HISTORY_SIZE)
    private val tempRing = FloatArray(HISTORY_SIZE)
    private val throttleRing = FloatArray(HISTORY_SIZE)

    private val _rpmHistory = MutableStateFlow(FloatArray(HISTORY_SIZE))
    val rpmHistory: StateFlow<FloatArray> = _rpmHistory.asStateFlow()

    private val _speedHistory = MutableStateFlow(FloatArray(HISTORY_SIZE))
    val speedHistory: StateFlow<FloatArray> = _speedHistory.asStateFlow()

    private val _tempHistory = MutableStateFlow(FloatArray(HISTORY_SIZE))
    val tempHistory: StateFlow<FloatArray> = _tempHistory.asStateFlow()

    private val _throttleHistory = MutableStateFlow(FloatArray(HISTORY_SIZE))
    val throttleHistory: StateFlow<FloatArray> = _throttleHistory.asStateFlow()

    private var demoJob: Job? = null
    private var reconnectJob: Job? = null
    private var reconnectAttempt = 0
    private var manualDisconnect = false
    private var running = false
    private var lastGear = 0
    private var lastGearCandidate = 0
    private var lastGearCandidateCount = 0
    private var lastGearRpm = 0
    private var latestRawSpeedKmh = 0f
    private var sessionStartMs = 0L
    private var lastSampleMs = 0L
    private var lastIntegrationMs = 0L
    private var lastRpmFreshMs = 0L
    private var lastSpeedFreshMs = 0L
    private var lastMafFreshMs = 0L
    private var lastHistoryPushMs = 0L

    private var maxRpm = 0
    private var maxSpeedKmh = 0
    private var peakTempC = 0
    private var rideScore = 10.0f
    private var prevScoreSpeedKmh = 0f
    private var rideStartDistKm = tripDistanceKm
    private var rideStartFuelL = tripFuelUsedL
    private var rideStartMs = 0L
    private var rideSavedForSession = false
    private var currentImu = ImuSnapshot()

    private val accelTimers = AccelTimerTracker(
        best0to60Sec = settings.bikeBest0to60Sec,
        best0to100Sec = settings.bikeBest0to100Sec,
        best40to80Sec = settings.bikeBest40to80Sec
    )
    private val elevationTracker = ElevationTracker()
    private val economyAnalyzer = EconomyAnalyzer()

    private val stateLock = Any()

    init {
        refreshSecondaryPidFilter()
    }

    /** Adjusts ELM327 secondary PID cadence for the active tab without stopping advanced PIDs. */
    fun setActiveTabMode(mode: ActiveTabMode) {
        bluetoothSource.setActiveTabMode(mode)
    }

    /** Updates the ELM327 secondary PID polling filter from Settings. */
    fun refreshSecondaryPidFilter() {
        if (!settings.bikePollOnlyEnabledPids) {
            bluetoothSource.secondaryPidFilter = null
            return
        }
        val enabled = AdvancedPidItem.decodeEnabled(settings.bikeAdvancedClusterPidsCsv)
        val wantedHex = HashSet<String>()
        for (item in enabled) {
            val code = item.pidCode.removeSuffix("*")
            if (code.startsWith("01") && code.length == 4) {
                wantedHex.add(code.substring(2).uppercase(java.util.Locale.US))
            }
        }
        // Always poll secondary PIDs assigned to Dashboard / Cluster customizable slots
        for (slotName in listOf(
            settings.bikeDashGearSlot,
            settings.bikeClusterGearSlot,
            settings.bikeClusterTile1Slot,
            settings.bikeClusterTile2Slot
        )) {
            val item = AdvancedPidItem.entries.firstOrNull { it.name == slotName } ?: continue
            val code = item.pidCode.removeSuffix("*")
            if (code.startsWith("01") && code.length == 4) {
                wantedHex.add(code.substring(2).uppercase(java.util.Locale.US))
            }
        }
        bluetoothSource.secondaryPidFilter = { pid -> pid.uppercase(java.util.Locale.US) in wantedHex }
    }

    private fun enterDemoLocked() {
        if (demoSessionActive) return
        demoRealStatsSnapshot = DemoRealStatsSnapshot(
            odometerKm = odometerKm,
            tripDistanceKm = tripDistanceKm,
            trip2DistanceKm = trip2DistanceKm,
            tripFuelUsedL = tripFuelUsedL,
            avgFuelDistanceKm = avgFuelDistanceKm,
            avgFuelUsedL = avgFuelUsedL,
            avgFuelKmL = avgFuelKmL,
            fuelEmaKmL = fuelEmaKmL,
            legacyAvgFallbackKmL = legacyAvgFallbackKmL,
            lastFlushedOdometerKm = lastFlushedOdometerKm,
            lastFlushedTrip1Km = lastFlushedTrip1Km,
            lastFlushedTrip2Km = lastFlushedTrip2Km,
            lastFlushedTripFuelL = lastFlushedTripFuelL,
            lastFlushedAvgFuelKmL = lastFlushedAvgFuelKmL,
            lastFlushedFuelEmaKmL = lastFlushedFuelEmaKmL,
            lastFlushedAvgFuelDistanceKm = lastFlushedAvgFuelDistanceKm,
            lastFlushedAvgFuelUsedL = lastFlushedAvgFuelUsedL,
            lastDistanceFlushMs = lastDistanceFlushMs,
            maxRpm = maxRpm,
            maxSpeedKmh = maxSpeedKmh,
            peakTempC = peakTempC,
            sessionStartMs = sessionStartMs,
            rideStartMs = rideStartMs,
            rideStartDistKm = rideStartDistKm,
            rideStartFuelL = rideStartFuelL,
            rideSavedForSession = rideSavedForSession
        )
        demoSessionActive = true
    }

    /** Leaves Demo Mode and restores the real stats snapshot, if one was taken. */
    private fun exitDemoLocked(): Boolean {
        if (!demoSessionActive) return false
        demoSessionActive = false
        val snap = demoRealStatsSnapshot
        demoRealStatsSnapshot = null
        if (snap != null) {
            odometerKm = snap.odometerKm
            tripDistanceKm = snap.tripDistanceKm
            trip2DistanceKm = snap.trip2DistanceKm
            tripFuelUsedL = snap.tripFuelUsedL
            avgFuelDistanceKm = snap.avgFuelDistanceKm
            avgFuelUsedL = snap.avgFuelUsedL
            avgFuelKmL = snap.avgFuelKmL
            fuelEmaKmL = snap.fuelEmaKmL
            legacyAvgFallbackKmL = snap.legacyAvgFallbackKmL
            lastFlushedOdometerKm = snap.lastFlushedOdometerKm
            lastFlushedTrip1Km = snap.lastFlushedTrip1Km
            lastFlushedTrip2Km = snap.lastFlushedTrip2Km
            lastFlushedTripFuelL = snap.lastFlushedTripFuelL
            lastFlushedAvgFuelKmL = snap.lastFlushedAvgFuelKmL
            lastFlushedFuelEmaKmL = snap.lastFlushedFuelEmaKmL
            lastFlushedAvgFuelDistanceKm = snap.lastFlushedAvgFuelDistanceKm
            lastFlushedAvgFuelUsedL = snap.lastFlushedAvgFuelUsedL
            lastDistanceFlushMs = snap.lastDistanceFlushMs
            maxRpm = snap.maxRpm
            maxSpeedKmh = snap.maxSpeedKmh
            peakTempC = snap.peakTempC
            sessionStartMs = snap.sessionStartMs
            rideStartMs = snap.rideStartMs
            rideStartDistKm = snap.rideStartDistKm
            rideStartFuelL = snap.rideStartFuelL
            rideSavedForSession = snap.rideSavedForSession
        }
        return true
    }

    /** Publishes restored real stats to the UI after leaving Demo Mode. */
    private fun restoreRealStatsToTelemetry() {
        val cur = _telemetry.value
        val avg = avgFuelKmL
        _telemetry.value = cur.copy(
            tripDistanceKm = tripDistanceKm,
            trip2DistanceKm = trip2DistanceKm,
            tripFuelUsedL = tripFuelUsedL,
            odometerKm = odometerKm,
            avgFuelKmL = avg,
            maxRpm = maxRpm,
            maxSpeedKmh = maxSpeedKmh,
            peakTempC = peakTempC,
            rideScore = rideScore,
            elevGainM = elevationTracker.gainMeters,
            slopePct = elevationTracker.slopePct,
            fuelTrimStatus = fuelTrimTracker.status,
            fuelTrimSummary = fuelTrimTracker.summary,
            estimatedRangeKm = BikeCalculations.estimateRangeKm(
                if (avg > 0f) avg else _profile.value.baselineKmL,
                _profile.value.tankCapacityL,
                tripDistanceKm
            )
        )
    }

    // Track last known raw PID entries by key so alternating ELM327 polls don't erase other rows.
    private val rawPidMap = LinkedHashMap<String, RawPidEntry>()
    private var rawPidsSnapshot: List<RawPidEntry> = emptyList()
    private var rawPidsDirty: Boolean = false

    /** Starts telemetry according to persisted settings (demo mode or auto-connect Bluetooth). */
    fun start() {
        if (running) return
        running = true
        if (sessionStartMs == 0L) sessionStartMs = nowMs()
        when {
            settings.obdDemoMode -> startDemoMode()
            settings.obdAutoConnect && settings.obdDeviceAddress.isNotBlank() ->
                connectBluetooth(settings.obdDeviceAddress, settings.obdDeviceName)
            else -> _telemetry.value = _telemetry.value.copy(
                connectionState = ObdConnectionState.DISCONNECTED,
                connectionMessage = "Select OBD-II adapter or enable Demo Mode"
            )
        }
    }

    /** Stops polling and releases any active Bluetooth socket. */
    fun stop() {
        running = false
        manualDisconnect = true
        reconnectJob?.cancel()
        reconnectJob = null
        stopDemoLoop()
        bluetoothSource.disconnect()
        val wasDemo = synchronized(stateLock) {
            val restored = exitDemoLocked()
            if (!restored) {
                maybeSaveRideHistoryLocked(nowMs())
                persistDistancesLocked(nowMs(), force = true)
            } else {
                // Real counters were flushed before Demo started and restored unchanged; only write
                // if the snapshot is still dirty so Demo never rewrites already-saved values.
                persistDistancesLocked(nowMs(), force = false)
            }
            restored
        }
        if (wasDemo) restoreRealStatsToTelemetry()
        _telemetry.value = _telemetry.value.copy(
            connectionState = ObdConnectionState.DISCONNECTED,
            connectionMessage = "Disconnected"
        )
    }

    /** Enables smooth offline demo telemetry simulation. */
    fun startDemoMode() {
        running = true
        manualDisconnect = true
        reconnectJob?.cancel()
        reconnectJob = null
        settings.obdDemoMode = true
        bluetoothSource.disconnect()
        stopDemoLoop()
        synchronized(stateLock) {
            if (!demoSessionActive) {
                // Flush dirty real counters to disk before a demo session that no longer persists
                // anything. Unchanged counters are already stored, so don't rewrite them.
                persistDistancesLocked(nowMs(), force = false)
            }
            enterDemoLocked()
            demoRideScore = 10.0f
            demoPrevScoreSpeedKmh = 0f
            demoFuelTrimTracker.reset()
            demoEconomyAnalyzer.reset()
            demoElevationTracker.reset()
            rawPidMap.clear()
            if (sessionStartMs == 0L) sessionStartMs = nowMs()
            lastSampleMs = nowMs()
            lastIntegrationMs = 0L
            lastRpmFreshMs = 0L
            lastSpeedFreshMs = 0L
            lastMafFreshMs = 0L
            lastHistoryPushMs = 0L
        }

        _telemetry.value = _telemetry.value.copy(
            connectionState = ObdConnectionState.DEMO,
            connectionMessage = "Demo Mode (Simulated)"
        )

        demoJob = scope.launch {
            while (isActive) {
                val now = nowMs()
                val dtSec = synchronized(stateLock) {
                    val dt = ((now - lastSampleMs).coerceIn(16L, 250L)) / 1000.0
                    lastSampleMs = now
                    dt
                }
                val currentProfile = _profile.value
                val frame = demoSource.step(dtSec, currentProfile)
                applyDemoFrame(frame, currentProfile, dtSec.toFloat(), now)
                delay(DemoTelemetrySource.TICK_INTERVAL_MS)
            }
        }
    }

    /** Connects to a paired Bluetooth Classic ELM327 adapter. */
    fun connectBluetooth(address: String, name: String, isAutoRetry: Boolean = false) {
        val cleanAddress = address.trim()
        if (cleanAddress.isEmpty()) {
            _telemetry.value = _telemetry.value.copy(
                connectionState = ObdConnectionState.ERROR,
                connectionMessage = "No Bluetooth device selected"
            )
            return
        }
        if (!isAutoRetry) reconnectAttempt = 0
        running = true
        manualDisconnect = false
        reconnectJob?.cancel()
        reconnectJob = null
        settings.obdDemoMode = false
        settings.obdDeviceAddress = cleanAddress
        if (name.isNotBlank()) settings.obdDeviceName = name.trim()
        refreshSecondaryPidFilter()

        stopDemoLoop()
        val wasDemo = synchronized(stateLock) {
            val restored = exitDemoLocked()
            if (restored) persistDistancesLocked(nowMs(), force = false)
            rawPidMap.clear()
            if (sessionStartMs == 0L) sessionStartMs = nowMs()
            if (rideStartMs == 0L) {
                rideStartMs = nowMs()
                rideStartDistKm = tripDistanceKm
                rideStartFuelL = tripFuelUsedL
                rideSavedForSession = false
            }
            lastSampleMs = nowMs()
            lastIntegrationMs = 0L
            lastRpmFreshMs = 0L
            lastSpeedFreshMs = 0L
            lastMafFreshMs = 0L
            lastHistoryPushMs = 0L
            restored
        }
        if (wasDemo) restoreRealStatsToTelemetry()

        bluetoothSource.connectAndPoll(
            scope = scope,
            address = cleanAddress,
            protocol = settings.obdProtocol,
            onState = { state, msg ->
                val label = if (state == ObdConnectionState.CONNECTED && name.isNotBlank()) {
                    if (msg.startsWith("Ignition off")) msg else "Connected: $name"
                } else {
                    msg
                }
                if (state == ObdConnectionState.DISCONNECTED || state == ObdConnectionState.ERROR ||
                    msg.startsWith("Ignition off")
                ) {
                    synchronized(stateLock) {
                        maybeSaveRideHistoryLocked(nowMs())
                        persistDistancesLocked(nowMs(), force = true)
                    }
                    zeroLiveReadings(state, label)
                    if ((state == ObdConnectionState.DISCONNECTED || state == ObdConnectionState.ERROR) &&
                        !manualDisconnect && running && settings.bikeAutoReconnectObd && !settings.obdDemoMode
                    ) {
                        scheduleAutoReconnect(cleanAddress, name)
                    }
                } else {
                    if (state == ObdConnectionState.CONNECTED) {
                        reconnectAttempt = 0
                        synchronized(stateLock) {
                            if (rideSavedForSession) {
                                rideStartMs = nowMs()
                                rideStartDistKm = tripDistanceKm
                                rideStartFuelL = tripFuelUsedL
                                rideSavedForSession = false
                            }
                        }
                    }
                    _telemetry.value = _telemetry.value.copy(
                        connectionState = state,
                        connectionMessage = label
                    )
                }
            },
            onSample = { sample ->
                applyObdSample(sample, _profile.value, nowMs())
            },
            singleStrategyOnly = isAutoRetry
        )
    }

    private fun scheduleAutoReconnect(address: String, name: String) {
        if (reconnectJob?.isActive == true) return
        val delayMs = when (reconnectAttempt) {
            0 -> 15_000L
            1 -> 30_000L
            else -> 60_000L
        }
        reconnectAttempt = (reconnectAttempt + 1).coerceAtMost(5)
        reconnectJob = scope.launch {
            delay(delayMs)
            if (running && !manualDisconnect && settings.bikeAutoReconnectObd && !settings.obdDemoMode) {
                connectBluetooth(address, name, isAutoRetry = true)
            }
        }
    }

    /** Immediately flushes odometer, trip distances, fuel used, and avg fuel to SharedPreferences. */
    fun flushPersistentStats() {
        synchronized(stateLock) {
            persistDistancesLocked(nowMs(), force = true)
        }
    }

    /** Disconnects Bluetooth or stops demo mode without changing saved settings. */
    fun disconnect() {
        running = false
        manualDisconnect = true
        reconnectJob?.cancel()
        reconnectJob = null
        stopDemoLoop()
        bluetoothSource.disconnect()
        val wasDemo = synchronized(stateLock) {
            val restored = exitDemoLocked()
            if (!restored) {
                maybeSaveRideHistoryLocked(nowMs())
                persistDistancesLocked(nowMs(), force = true)
            } else {
                persistDistancesLocked(nowMs(), force = false)
            }
            restored
        }
        if (wasDemo) restoreRealStatsToTelemetry()
        zeroLiveReadings(ObdConnectionState.DISCONNECTED, "Disconnected")
    }

    /** Zeroes all live engine/sensor readings (preserving trip, odo, peaks, and saved settings). */
    private fun zeroLiveReadings(state: ObdConnectionState, message: String) {
        val snapshot = synchronized(stateLock) {
            lastGear = 0
            lastGearCandidate = 0
            lastGearCandidateCount = 0
            lastGearRpm = 0
            latestRawSpeedKmh = 0f
            prevScoreSpeedKmh = 0f
            lastRpmFreshMs = 0L
            lastSpeedFreshMs = 0L
            lastMafFreshMs = 0L
            lastIntegrationMs = 0L
            fuelTrimTracker.reset()
            val cur = _telemetry.value
            val effRedline = BikeAnalytics.computeEffectiveRedline(_profile.value, 0, settings.bikeDynamicColdRedline)
            pushHistoryIfDueLocked(nowMs(), 0f, 0f, 0f, 0f)
            cur.copy(
                rpm = 0,
                speedKmh = 0f,
                rawSpeedKmh = 0f,
                gearNumber = 0,
                gearLabel = BikeCalculations.gearLabel(0, _profile.value),
                coolantTempC = 0,
                instantFuelKmL = 0f,
                throttlePct = 0f,
                rawThrottlePct = 0f,
                batteryVoltageV = 0f,
                engineLoadPct = 0f,
                intakeTempC = 0,
                mafGps = 0f,
                connectionState = state,
                connectionMessage = message,
                warmUp = BikeAnalytics.evaluateWarmUp(cur.copy(rpm = 0, connectionState = state)),
                safetyAlert = com.andrerinas.openheadunit.bike.model.ShiftAlertLevel.NONE,
                healthVerdict = BikeAnalytics.evaluateEngineHealth(cur.copy(rpm = 0, connectionState = state), _profile.value),
                fuelTrimStatus = FuelTrimStatus.UNKNOWN,
                fuelTrimSummary = "--",
                crankMinVolt = crankDipTracker.minVolt,
                crankWeak = crankDipTracker.isWeak,
                effectiveAmberRpm = effRedline.amberRpm,
                effectiveRedlineRpm = effRedline.redlineRpm,
                coldRedlineActive = effRedline.coldRedlineActive,
                advanced = cur.advanced.copy(
                    timingAdvanceDeg = null,
                    stftPct = null,
                    ltftPct = null,
                    runTimeSec = null,
                    commandedLambda = null,
                    widebandO2Lambda = null,
                    widebandO2VoltageV = null,
                    absLoadPct = null,
                    relThrottlePct = null,
                    injectionTimingDeg = null,
                    evapPurgePct = null,
                    narrowbandO2VoltageV = null,
                    narrowbandO2TrimPct = null,
                    cmdThrottlePct = null,
                    mapKpa = null
                )
            )
        }
        _telemetry.value = snapshot
    }

    /** Reads stored and pending DTCs (returns simulated faults when in Demo Mode). */
    fun readDtcs() {
        scope.launch {
            val state = _telemetry.value.connectionState
            if (state == ObdConnectionState.DEMO) {
                val faultOn = demoSource.demoFaultActive
                val frame = demoSource.step(0.0, _profile.value)
                _telemetry.value = _telemetry.value.copy(
                    milOn = faultOn,
                    dtcCodes = frame.dtcCodes,
                    demoFaultActive = faultOn
                )
                return@launch
            }
            if (state == ObdConnectionState.CONNECTED) {
                val dtcs = bluetoothSource.readDtcs()
                val freeze = bluetoothSource.readFreezeFrameAndVin()
                _telemetry.value = _telemetry.value.copy(
                    milOn = dtcs.isNotEmpty() || _telemetry.value.milOn,
                    dtcCodes = dtcs,
                    freezeFrame = freeze
                )
            }
        }
    }

    /** Clears stored/pending DTCs and resets MIL status. */
    fun clearDtcs() {
        scope.launch {
            val state = _telemetry.value.connectionState
            if (state == ObdConnectionState.DEMO) {
                demoSource.setDemoFault(false)
                _telemetry.value = _telemetry.value.copy(
                    milOn = false,
                    dtcCodes = emptyList(),
                    demoFaultActive = false
                )
                return@launch
            }
            if (state == ObdConnectionState.CONNECTED) {
                val ok = bluetoothSource.clearDtcs()
                if (ok) {
                    _telemetry.value = _telemetry.value.copy(
                        milOn = false,
                        dtcCodes = emptyList()
                    )
                }
            }
        }
    }

    /** Toggles simulated fault codes for testing the Diagnostics UI in Demo Mode. */
    fun toggleDemoFault(enabled: Boolean) {
        demoSource.setDemoFault(enabled)
        _telemetry.value = _telemetry.value.copy(
            demoFaultActive = enabled,
            milOn = if (_telemetry.value.connectionState == ObdConnectionState.DEMO) enabled else _telemetry.value.milOn,
            dtcCodes = if (!enabled && _telemetry.value.connectionState == ObdConnectionState.DEMO) emptyList() else _telemetry.value.dtcCodes
        )
        if (enabled && _telemetry.value.connectionState == ObdConnectionState.DEMO) {
            readDtcs()
        }
    }

    /** Resets Trip 1 distance, peak readings, and session timer. */
    fun resetTrip() {
        resetTrip1()
    }

    /** Resets Trip 1 distance, peak readings, and session timer while preserving AVG fuel. */
    fun resetTrip1() {
        val preservedAvgKmL = synchronized(stateLock) {
            tripDistanceKm = 0f
            lastFlushedTrip1Km = 0f
            tripFuelUsedL = 0f
            lastFlushedTripFuelL = 0f
            if (!demoSessionActive) {
                settings.bikeTrip1Km = 0f
                settings.bikeTripFuelUsedL = 0f
            }
            maxRpm = 0
            maxSpeedKmh = 0
            peakTempC = 0
            if (!demoSessionActive) elevationTracker.reset()
            rideStartDistKm = 0f
            rideStartFuelL = 0f
            rideSavedForSession = false
            // AVG FUEL uses its own accumulator (avgFuelDistanceKm / avgFuelUsedL) and is
            // deliberately left untouched here.
            val now = nowMs()
            sessionStartMs = now
            persistDistancesLocked(now, force = true)
            avgFuelKmL
        }
        _telemetry.value = _telemetry.value.copy(
            tripDistanceKm = 0f,
            tripFuelUsedL = 0f,
            maxRpm = 0,
            maxSpeedKmh = 0,
            peakTempC = 0,
            sessionElapsedSec = 0L,
            avgFuelKmL = preservedAvgKmL,
            estimatedRangeKm = BikeCalculations.estimateRangeKm(
                if (preservedAvgKmL > 0f) preservedAvgKmL else _profile.value.baselineKmL,
                _profile.value.tankCapacityL,
                0f
            )
        )
    }

    /** Clears the persistent AVG FUEL accumulator and starts a fresh average (leaves trips/odometer intact). */
    fun resetAvgFuel() {
        val (baselineKmL, tripKm) = synchronized(stateLock) {
            avgFuelDistanceKm = 0f
            avgFuelUsedL = 0f
            avgFuelKmL = 0f
            fuelEmaKmL = 0f
            legacyAvgFallbackKmL = 0f
            lastFlushedAvgFuelDistanceKm = 0f
            lastFlushedAvgFuelUsedL = 0f
            lastFlushedAvgFuelKmL = 0f
            lastFlushedFuelEmaKmL = 0f
            if (!demoSessionActive) {
                settings.bikeAvgFuelKmL = 0f
                settings.bikeFuelEmaKmL = 0f
            }
            persistDistancesLocked(nowMs(), force = true)
            _profile.value.baselineKmL to tripDistanceKm
        }
        _telemetry.value = _telemetry.value.copy(
            avgFuelKmL = 0f,
            estimatedRangeKm = BikeCalculations.estimateRangeKm(
                if (baselineKmL > 0f) baselineKmL else 28f,
                _profile.value.tankCapacityL,
                tripKm
            )
        )
    }

    /** Clears only Fuel Used and starts a fresh trip fuel total (leaves Trip 1/2, AVG Fuel, and odo intact). */
    fun resetFuelUsed() {
        val now = nowMs()
        synchronized(stateLock) {
            tripFuelUsedL = 0f
            lastFlushedTripFuelL = 0f
            rideStartFuelL = 0f
            if (!demoSessionActive) {
                settings.bikeTripFuelUsedL = 0f
            }
            persistDistancesLocked(now, force = true)
        }
        _telemetry.value = _telemetry.value.copy(tripFuelUsedL = 0f)
    }

    /** Resets persistent Trip 2 distance to 0 and saves immediately. */
    fun resetTrip2() {
        val odoSnapshot = synchronized(stateLock) {
            trip2DistanceKm = 0f
            lastFlushedTrip2Km = 0f
            if (!demoSessionActive) {
                settings.bikeTrip2Km = 0f
            }
            persistDistancesLocked(nowMs(), force = true)
            odometerKm
        }
        _telemetry.value = _telemetry.value.copy(
            trip2DistanceKm = 0f,
            odometerKm = odoSnapshot
        )
    }

    /** Sets the persistent total odometer reading in km (clamped >= 0) and saves immediately. */
    fun setOdometerKm(value: Float) {
        val clean = sanitizeKm(value)
        synchronized(stateLock) {
            odometerKm = clean
            lastFlushedOdometerKm = clean
            if (!demoSessionActive) {
                settings.bikeOdometerKm = clean
                lastDistanceFlushMs = nowMs()
            }
        }
        _telemetry.value = _telemetry.value.copy(odometerKm = clean)
    }

    /** Saves and immediately applies an updated [VehicleProfile]. */
    fun updateProfile(profile: VehicleProfile) {
        val clean = profile.normalized()
        clean.saveToSettings(settings)
        _profile.value = clean
        val cur = _telemetry.value
        val (gear, tripKm) = synchronized(stateLock) {
            val g = BikeCalculations.estimateGear(cur.rpm, cur.speedKmh, clean, lastGear)
            lastGear = g
            g to tripDistanceKm
        }
        val effectiveAvg = if (cur.avgFuelKmL > 0f) cur.avgFuelKmL else clean.baselineKmL
        val effRedline = BikeAnalytics.computeEffectiveRedline(clean, cur.coolantTempC, settings.bikeDynamicColdRedline)
        _telemetry.value = cur.copy(
            gearNumber = gear,
            gearLabel = BikeCalculations.gearLabel(gear, clean),
            estimatedRangeKm = BikeCalculations.estimateRangeKm(effectiveAvg, clean.tankCapacityL, tripKm),
            effectiveAmberRpm = effRedline.amberRpm,
            effectiveRedlineRpm = effRedline.redlineRpm,
            coldRedlineActive = effRedline.coldRedlineActive
        )
    }

    /** Resets the active [VehicleProfile] back to default motorcycle values. */
    fun resetProfileDefaults() {
        updateProfile(VehicleProfile())
    }

    /**
     * Records the current live `RPM / rawSpeed` ratio for [gear] (1-based) and saves it to profile.
     * Returns the saved ratio, or `null` if the bike isn't moving steadily (`rawSpeed < 8` or `rpm < 1200`).
     */
    fun learnGearRatio(gear: Int): Float? {
        val (rpm, rawSpeed) = synchronized(stateLock) {
            _telemetry.value.rpm to latestRawSpeedKmh
        }
        val profile = _profile.value
        if (gear !in 1..profile.totalGears || rawSpeed < 8f || rpm < 1200) return null
        val ratio = (rpm.toFloat() / rawSpeed).coerceIn(20f, 260f)
        val ratios = BikeCalculations.resolveGearRatios(profile).toMutableList()
        if (gear - 1 !in ratios.indices) return null
        ratios[gear - 1] = ratio
        val csv = ratios.joinToString(",") { String.format(java.util.Locale.US, "%.1f", it) }
        updateProfile(profile.copy(gearRatiosCsv = csv))
        return ratio
    }

    /** Clears custom gear ratios so factory defaults (Scram 411 for 5-speed) apply again. */
    fun resetGearRatiosToDefault() {
        updateProfile(_profile.value.copy(gearRatiosCsv = ""))
    }

    /** Stores the latest IMU lean/G snapshot in memory without triggering redundant UI emissions. */
    fun updateImu(imu: ImuSnapshot) {
        currentImu = imu
    }

    /**
     * Records a full-tank pump fill-up to calibrate fuel estimation accuracy.
     * Compares [litersPumped] against OBD-estimated `tripFuelUsedL`, updates `bikeFuelCorrectionFactor`,
     * and resets Trip 1 for the fresh tank. Returns the new correction factor, or `null` if invalid.
     */
    fun recordFullTankFillUp(litersPumped: Float): Float? {
        if (!litersPumped.isFinite() || litersPumped < 0.5f || litersPumped > 40f) return null
        val newFactor = synchronized(stateLock) {
            if (demoSessionActive) return null
            val est = tripFuelUsedL
            val f = if (est >= 0.3f) {
                val ratio = litersPumped / est
                // Blend gently with existing factor to avoid one bad pump top-off skewing everything.
                val blended = settings.bikeFuelCorrectionFactor * 0.35f + (settings.bikeFuelCorrectionFactor * ratio) * 0.65f
                blended.coerceIn(0.6f, 1.5f)
            } else {
                settings.bikeFuelCorrectionFactor
            }
            settings.bikeFuelCorrectionFactor = f
            f
        }
        resetTrip1()
        return newFactor
    }

    fun getServiceStatuses(): List<ServiceItemStatus> =
        BikeAnalytics.evaluateServiceStatuses(odometerKm, settings.bikeServiceLastOdoCsv)

    fun markServiceDone(id: String) {
        val map = BikeAnalytics.decodeServiceMap(settings.bikeServiceLastOdoCsv)
        map[id] = odometerKm
        settings.bikeServiceLastOdoCsv = BikeAnalytics.encodeServiceMap(map)
    }

    fun getRideHistory(): List<RideHistoryEntry> =
        BikeAnalytics.decodeRideHistory(settings.bikeRideHistoryJson)

    fun clearRideHistory() {
        synchronized(stateLock) {
            if (demoSessionActive) return
            settings.bikeRideHistoryJson = "[]"
        }
    }

    fun resetAccelBests() {
        synchronized(stateLock) {
            if (demoSessionActive) return
            accelTimers.resetBests()
            settings.bikeBest0to60Sec = 0f
            settings.bikeBest0to100Sec = 0f
            settings.bikeBest40to80Sec = 0f
        }
        _telemetry.value = _telemetry.value.copy(
            best0to60Sec = 0f,
            best0to100Sec = 0f,
            best40to80Sec = 0f,
            last0to60Sec = 0f,
            last0to100Sec = 0f,
            last40to80Sec = 0f
        )
    }

    private fun maybeSaveRideHistoryLocked(nowMs: Long) {
        if (demoSessionActive || rideSavedForSession || rideStartMs <= 0L) return
        val dist = (tripDistanceKm - rideStartDistKm).coerceAtLeast(0f)
        val durSec = ((nowMs - rideStartMs) / 1000L).coerceAtLeast(0L)
        if (dist < 0.2f && durSec < 60L) return
        val fuel = (tripFuelUsedL - rideStartFuelL).coerceAtLeast(0f)
        val avgSpd = if (durSec > 10L) (dist / (durSec / 3600f)).coerceIn(0f, 200f) else 0f
        val avgKmL = if (dist >= 0.05f && fuel >= 0.005f) (dist / fuel).coerceIn(1f, 99.9f) else avgFuelKmL
        val list = BikeAnalytics.decodeRideHistory(settings.bikeRideHistoryJson)
        list.add(
            0,
            RideHistoryEntry(
                timestampMs = System.currentTimeMillis(),
                distanceKm = dist,
                durationSec = durSec,
                avgSpeedKmh = avgSpd,
                maxSpeedKmh = maxSpeedKmh,
                maxRpm = maxRpm,
                avgFuelKmL = avgKmL,
                fuelUsedL = fuel,
                peakTempC = peakTempC,
                elevGainM = elevationTracker.gainMeters,
                rideScore = rideScore,
                peakLeanLeftDeg = currentImu.peakLeftDeg,
                peakLeanRightDeg = currentImu.peakRightDeg
            )
        )
        settings.bikeRideHistoryJson = BikeAnalytics.encodeRideHistory(list)
        rideSavedForSession = true
    }

    /** Updates the persisted ELM327 AT protocol code (e.g. "0" = Auto, "6" = CAN 11/500). */
    fun setObdProtocol(proto: String) {
        settings.obdProtocol = proto.trim().ifEmpty { "0" }
    }

    internal fun applyDemoFrame(frame: DemoFrame, profile: VehicleProfile, dtSec: Float, nowMs: Long) {
        val speedKmh = profile.calibrateSpeedKmh(frame.speedKmh)
        val fuelFlowLph = BikeCalculations.estimateFuelFlowLph(
            mafGps = frame.mafGps,
            speedKmh = speedKmh,
            throttlePct = frame.throttlePct,
            baselineKmL = profile.baselineKmL,
            cmdLambda = frame.advanced.commandedLambda,
            stftPct = frame.advanced.stftPct,
            ltftPct = frame.advanced.ltftPct,
            correctionFactor = settings.bikeFuelCorrectionFactor
        )
        val instFuel = if (speedKmh >= 2.0f && fuelFlowLph > 0.03f) {
            (speedKmh / fuelFlowLph).coerceIn(0f, 99.9f)
        } else 0f
        val snapshot = synchronized(stateLock) {
            if (!demoSessionActive) return
            // Demo Mode animates live gauges only: saved counters, peaks, AVG/EMA, best timers,
            // ride history, and SharedPreferences are never modified by simulated frames.
            val avgFuel = avgFuelKmL
            val avgFuelBasis = if (avgFuel > 0f) avgFuel else profile.baselineKmL
            val rangeKm = BikeCalculations.estimateRangeKm(avgFuelBasis, profile.tankCapacityL, tripDistanceKm)
            demoRideScore = computeRideScore(
                currentScore = demoRideScore,
                prevSpeedKmh = demoPrevScoreSpeedKmh,
                speedKmh = speedKmh,
                rpm = frame.rpm,
                throttlePct = frame.throttlePct,
                avgKmL = avgFuelBasis,
                dtSec = dtSec,
                profile = profile
            )
            demoPrevScoreSpeedKmh = speedKmh
            demoElevationTracker.update(frame.advanced.altitudeM, tripDistanceKm, speedKmh)

            pushHistoryIfDueLocked(nowMs, frame.rpm.toFloat(), speedKmh, frame.coolantTempC.toFloat(), frame.throttlePct)
            demoFuelTrimTracker.update(
                stftPct = frame.advanced.stftPct,
                ltftPct = frame.advanced.ltftPct,
                coolantTempC = frame.coolantTempC,
                rpm = frame.rpm,
                speedKmh = speedKmh,
                loadPct = frame.engineLoadPct,
                fuelSystemStatus = frame.advanced.fuelSystemStatus
            )
            val effRedline = BikeAnalytics.computeEffectiveRedline(
                profile = profile,
                coolantTempC = frame.coolantTempC,
                enabled = settings.bikeDynamicColdRedline
            )
            val eco = demoEconomyAnalyzer.update(
                rpm = frame.rpm,
                speedKmh = speedKmh,
                throttlePct = frame.throttlePct,
                instantFuelKmL = instFuel,
                avgFuelKmL = avgFuel,
                coolantTempC = frame.coolantTempC,
                fuelTrimStatus = demoFuelTrimTracker.status,
                effectiveAmberRpm = effRedline.amberRpm,
                effectiveRedlineRpm = effRedline.redlineRpm,
                dtSec = dtSec,
                profile = profile,
                gearNumber = frame.gear,
                engineLoadPct = frame.engineLoadPct,
                commandedLambda = frame.advanced.commandedLambda
            )

            val rawSnap = _telemetry.value.copy(
                rpm = frame.rpm,
                speedKmh = speedKmh,
                gearNumber = frame.gear,
                gearLabel = BikeCalculations.gearLabel(frame.gear, profile),
                coolantTempC = frame.coolantTempC,
                avgFuelKmL = avgFuel,
                instantFuelKmL = instFuel,
                tripFuelUsedL = tripFuelUsedL,
                estimatedRangeKm = rangeKm,
                throttlePct = frame.throttlePct,
                rawThrottlePct = frame.throttlePct,
                batteryVoltageV = frame.batteryVoltageV,
                engineLoadPct = frame.engineLoadPct,
                intakeTempC = frame.intakeTempC,
                mafGps = frame.mafGps,
                tripDistanceKm = tripDistanceKm,
                trip2DistanceKm = trip2DistanceKm,
                odometerKm = odometerKm,
                maxRpm = maxRpm,
                maxSpeedKmh = maxSpeedKmh,
                peakTempC = peakTempC,
                sessionElapsedSec = ((nowMs - sessionStartMs).coerceAtLeast(0L)) / 1000L,
                connectionState = ObdConnectionState.DEMO,
                milOn = frame.milOn,
                supportedPids = frame.supportedPids,
                rawPids = frame.rawPids,
                dtcCodes = frame.dtcCodes,
                demoFaultActive = frame.demoFaultActive,
                rideScore = demoRideScore,
                advanced = frame.advanced,
                elevGainM = demoElevationTracker.gainMeters,
                slopePct = demoElevationTracker.slopePct,
                best0to60Sec = accelTimers.best0to60Sec,
                best0to100Sec = accelTimers.best0to100Sec,
                best40to80Sec = accelTimers.best40to80Sec,
                last0to60Sec = accelTimers.last0to60Sec,
                last0to100Sec = accelTimers.last0to100Sec,
                last40to80Sec = accelTimers.last40to80Sec,
                imu = currentImu,
                fuelTrimStatus = demoFuelTrimTracker.status,
                fuelTrimSummary = demoFuelTrimTracker.summary,
                crankMinVolt = crankDipTracker.minVolt,
                crankWeak = crankDipTracker.isWeak,
                effectiveAmberRpm = effRedline.amberRpm,
                effectiveRedlineRpm = effRedline.redlineRpm,
                coldRedlineActive = effRedline.coldRedlineActive,
                ecoPct = eco.pct,
                ecoState = eco.state,
                ecoHint = eco.hint
            )
            rawSnap.copy(
                warmUp = BikeAnalytics.evaluateWarmUp(rawSnap),
                safetyAlert = BikeAnalytics.evaluateSafetyAlert(rawSnap, profile, settings.bikeShiftAlertEnabled),
                healthVerdict = BikeAnalytics.evaluateEngineHealth(rawSnap, profile)
            )
        }
        _telemetry.value = snapshot
        if (settings.bikeDataLoggingEnabled) {
            dataLogger.recordIfDue(nowMs, snapshot)
        }
    }

    private fun applyObdSample(sample: ObdRawSample, profile: VehicleProfile, nowMs: Long) {
        val snapshot = synchronized(stateLock) {
            val dtSec = ((nowMs - lastSampleMs).coerceIn(16L, 2000L)) / 1000f
            lastSampleMs = nowMs
            // Integration uses true elapsed time between callbacks (no 16 ms floor, which used to
            // over-count every secondary-PID callback) and skips long gaps instead of inventing
            // a fixed 2 s of motion after sleep/reconnect.
            val integrationMs = if (lastIntegrationMs > 0L && nowMs > lastIntegrationMs) {
                nowMs - lastIntegrationMs
            } else 0L
            lastIntegrationMs = nowMs

            val cur = _telemetry.value
            val hasFreshRpm = sample.rpm != null
            val hasFreshSpeed = sample.speedKmh != null
            val hasFreshMaf = sample.mafGps != null
            if (hasFreshRpm) lastRpmFreshMs = nowMs
            if (hasFreshSpeed) lastSpeedFreshMs = nowMs
            if (hasFreshMaf) lastMafFreshMs = nowMs

            val rpm = sample.rpm ?: cur.rpm
            val rawVolt = sample.batteryVoltageV
            val voltage = when {
                rawVolt == null -> cur.batteryVoltageV
                !rawVolt.isFinite() || rawVolt < 5.0f -> cur.batteryVoltageV // Ignore key-off unpowered glitch (0.00V–4.99V)
                else -> rawVolt
            }
            val rawSpeedKmh = sample.speedKmh?.toFloat()?.let { spd ->
                // Ignore key-off dummy speed frames (e.g. 10 km/h -> 11.0 km/h) when engine is stopped
                if (rpm == 0 && (cur.rpm == 0 || (rawVolt != null && rawVolt < 5.0f)) && spd > 0f) 0f else spd
            }
            val wheelRawSpeed = if (rawSpeedKmh != null) {
                latestRawSpeedKmh = rawSpeedKmh.coerceAtLeast(0f)
                latestRawSpeedKmh
            } else {
                latestRawSpeedKmh
            }
            val speedKmh = when {
                rawSpeedKmh == null -> cur.speedKmh
                rawSpeedKmh <= 0f -> 0f
                else -> profile.calibrateSpeedKmh(rawSpeedKmh)
            }
            val incCoolant = sample.coolantTempC
            val coolant = when {
                incCoolant == null -> cur.coolantTempC
                rpm == 0 && cur.coolantTempC > 0 && incCoolant - cur.coolantTempC > 10 -> cur.coolantTempC
                else -> incCoolant
            }
            val rawThrottle = sample.throttlePct ?: cur.rawThrottlePct
            val throttle = profile.calibrateThrottlePct(rawThrottle)
            val load = sample.engineLoadPct ?: cur.engineLoadPct
            val intake = sample.intakeTempC ?: cur.intakeTempC
            val maf = sample.mafGps ?: cur.mafGps
            val mil = sample.milOn ?: cur.milOn

            val prevAdv = cur.advanced
            val incAdv = sample.advanced
            val mergedAdv = AdvancedTelemetry(
                timingAdvanceDeg = incAdv.timingAdvanceDeg ?: prevAdv.timingAdvanceDeg,
                stftPct = incAdv.stftPct ?: prevAdv.stftPct,
                ltftPct = incAdv.ltftPct ?: prevAdv.ltftPct,
                baroKpa = incAdv.baroKpa ?: prevAdv.baroKpa,
                altitudeM = incAdv.altitudeM ?: prevAdv.altitudeM,
                runTimeSec = incAdv.runTimeSec ?: prevAdv.runTimeSec,
                fuelSystemStatus = incAdv.fuelSystemStatus ?: prevAdv.fuelSystemStatus,
                commandedLambda = incAdv.commandedLambda ?: prevAdv.commandedLambda,
                widebandO2Lambda = incAdv.widebandO2Lambda ?: prevAdv.widebandO2Lambda,
                widebandO2VoltageV = incAdv.widebandO2VoltageV ?: prevAdv.widebandO2VoltageV,
                absLoadPct = incAdv.absLoadPct ?: prevAdv.absLoadPct,
                relThrottlePct = incAdv.relThrottlePct ?: prevAdv.relThrottlePct,
                injectionTimingDeg = incAdv.injectionTimingDeg ?: prevAdv.injectionTimingDeg,
                evapPurgePct = incAdv.evapPurgePct ?: prevAdv.evapPurgePct,
                narrowbandO2VoltageV = incAdv.narrowbandO2VoltageV ?: prevAdv.narrowbandO2VoltageV,
                narrowbandO2TrimPct = incAdv.narrowbandO2TrimPct ?: prevAdv.narrowbandO2TrimPct,
                cmdThrottlePct = incAdv.cmdThrottlePct ?: prevAdv.cmdThrottlePct,
                oilTempC = incAdv.oilTempC ?: prevAdv.oilTempC,
                mapKpa = incAdv.mapKpa ?: sample.mapKpa ?: prevAdv.mapKpa,
                distSinceClearKm = incAdv.distSinceClearKm ?: prevAdv.distSinceClearKm,
                timeSinceClearMin = incAdv.timeSinceClearMin ?: prevAdv.timeSinceClearMin,
                warmupsSinceClear = incAdv.warmupsSinceClear ?: prevAdv.warmupsSinceClear,
                distMilOnKm = incAdv.distMilOnKm ?: prevAdv.distMilOnKm,
                timeMilOnMin = incAdv.timeMilOnMin ?: prevAdv.timeMilOnMin,
                fuelTypeLabel = incAdv.fuelTypeLabel ?: prevAdv.fuelTypeLabel,
                obdStandardLabel = incAdv.obdStandardLabel ?: prevAdv.obdStandardLabel,
                secAirStatusHex = incAdv.secAirStatusHex ?: prevAdv.secAirStatusHex,
                o2SensorsHex = incAdv.o2SensorsHex ?: prevAdv.o2SensorsHex,
                monitorCycleLabel = incAdv.monitorCycleLabel ?: prevAdv.monitorCycleLabel
            )

            // Exact fuel consumption physics: MAF / (14.7 * cmdLambda) * (1 + STFT + LTFT) / 745 g/L * pumpCorrection.
            val mafEverSeen = lastMafFreshMs > 0L
            val rpmFresh = hasFreshRpm || (
                lastRpmFreshMs > 0L &&
                    nowMs - lastRpmFreshMs <= RPM_STALE_MS
                )
            val engineRunning = rpm > 0 && rpmFresh
            val speedTrusted = hasFreshSpeed || (
                lastSpeedFreshMs > 0L &&
                    nowMs - lastSpeedFreshMs <= SPEED_STALE_MS &&
                    engineRunning
                )
            val mafTrusted = hasFreshMaf || (
                mafEverSeen &&
                    nowMs - lastMafFreshMs <= MAF_STALE_MS &&
                    engineRunning
                )
            val fuelFlowLph = BikeCalculations.estimateFuelFlowLph(
                mafGps = maf,
                speedKmh = speedKmh,
                throttlePct = throttle,
                baselineKmL = profile.baselineKmL,
                cmdLambda = mergedAdv.commandedLambda,
                stftPct = mergedAdv.stftPct,
                ltftPct = mergedAdv.ltftPct,
                correctionFactor = settings.bikeFuelCorrectionFactor
            )
            val instFuel = if (engineRunning && speedTrusted && speedKmh >= 2.0f && fuelFlowLph > 0.03f) {
                (speedKmh / fuelFlowLph).coerceIn(0f, 99.9f)
            } else 0f

            // Only integrate with fresh-enough speed/MAF data while the engine is running.
            // Ignition-off polls reuse stale speed/MAF from the previous running sample and used
            // to creep the odometer/trip/AVG-fuel accumulators forward.
            val integrationValid = integrationMs in 1L..MAX_INTEGRATION_GAP_MS
            val deltaKm = if (integrationValid && engineRunning && speedTrusted) {
                (speedKmh * (integrationMs / 3_600_000f)).coerceAtLeast(0f)
            } else 0f
            val fallbackFlowUsable = !mafEverSeen && (speedTrusted || speedKmh < 2f)
            val deltaL = if (integrationValid && engineRunning && (mafTrusted || fallbackFlowUsable)) {
                (fuelFlowLph * (integrationMs / 3_600_000f)).coerceAtLeast(0f)
            } else 0f
            tripDistanceKm += deltaKm
            trip2DistanceKm += deltaKm
            odometerKm += deltaKm
            tripFuelUsedL += deltaL
            avgFuelDistanceKm += deltaKm
            avgFuelUsedL += deltaL
            updateAvgFuelKmLFromAccumulatorLocked()
            maybePersistDistancesLocked(nowMs)
            if (rpm > maxRpm) maxRpm = rpm
            val speedInt = speedKmh.roundToInt()
            if (speedInt > maxSpeedKmh) maxSpeedKmh = speedInt
            if (coolant > peakTempC) peakTempC = coolant

            // Match gear ONLY on fresh back-to-back RPM+Speed pairs to eliminate stale-speed skew during hard pulls.
            val freshGearPair = sample.rpm != null && rawSpeedKmh != null
            lastGearRpm = rpm
            val gear = when {
                wheelRawSpeed <= 0.1f -> {
                    lastGearCandidate = 0
                    lastGearCandidateCount = 0
                    0
                }
                wheelRawSpeed < 4.0f || rpm < 800 -> if (lastGear in 1..profile.totalGears) lastGear else 0
                !freshGearPair && lastGear in 1..profile.totalGears -> lastGear
                else -> {
                    val est = BikeCalculations.estimateGear(rpm, wheelRawSpeed, profile, lastGear)
                    if (lastGear == 0 || est == lastGear) {
                        lastGearCandidate = est
                        lastGearCandidateCount = 0
                        est
                    } else if (est == lastGearCandidate) {
                        // Switch immediately on the 2nd agreeing fresh RPM+Speed pair (snappy shifts, glitch-free).
                        lastGearCandidateCount = 0
                        est
                    } else {
                        lastGearCandidate = est
                        lastGearCandidateCount = 1
                        lastGear
                    }
                }
            }
            lastGear = gear

            if (instFuel > 1f) {
                fuelEmaKmL = if (fuelEmaKmL <= 0f) instFuel else fuelEmaKmL * 0.92f + instFuel * 0.08f
            }
            val avgFuel = avgFuelKmL
            val avgFuelBasis = if (avgFuel > 0f) avgFuel else profile.baselineKmL
            val rangeKm = BikeCalculations.estimateRangeKm(avgFuelBasis, profile.tankCapacityL, tripDistanceKm)
            updateRideScoreLocked(speedKmh, rpm, throttle, avgFuelBasis, dtSec, profile)
            elevationTracker.update(mergedAdv.altitudeM, tripDistanceKm, wheelRawSpeed)
            if (accelTimers.update(wheelRawSpeed, nowMs)) {
                settings.bikeBest0to60Sec = accelTimers.best0to60Sec
                settings.bikeBest0to100Sec = accelTimers.best0to100Sec
                settings.bikeBest40to80Sec = accelTimers.best40to80Sec
            }

            for (entry in sample.rawPids) {
                val prev = rawPidMap[entry.pid]
                if (prev != entry) {
                    rawPidMap[entry.pid] = entry
                    rawPidsDirty = true
                }
            }

            pushHistoryIfDueLocked(nowMs, rpm.toFloat(), speedKmh, coolant.toFloat(), throttle)
            fuelTrimTracker.update(
                stftPct = incAdv.stftPct,
                ltftPct = incAdv.ltftPct,
                coolantTempC = coolant,
                rpm = rpm,
                speedKmh = speedKmh,
                loadPct = load,
                fuelSystemStatus = mergedAdv.fuelSystemStatus
            )
            if (crankDipTracker.update(rpm, voltage, nowMs)) {
                settings.bikeLastCrankMinVolt = crankDipTracker.minVolt
                settings.bikeLastCrankTimeMs = crankDipTracker.lastCrankTimeMs
            }
            val effRedline = BikeAnalytics.computeEffectiveRedline(
                profile = profile,
                coolantTempC = coolant,
                enabled = settings.bikeDynamicColdRedline
            )
            val eco = economyAnalyzer.update(
                rpm = rpm,
                speedKmh = speedKmh,
                throttlePct = throttle,
                instantFuelKmL = instFuel,
                avgFuelKmL = avgFuel,
                coolantTempC = coolant,
                fuelTrimStatus = fuelTrimTracker.status,
                effectiveAmberRpm = effRedline.amberRpm,
                effectiveRedlineRpm = effRedline.redlineRpm,
                dtSec = dtSec,
                profile = profile,
                gearNumber = gear,
                engineLoadPct = load,
                commandedLambda = mergedAdv.commandedLambda
            )

            val rawSnap = cur.copy(
                rpm = rpm,
                speedKmh = speedKmh,
                rawSpeedKmh = wheelRawSpeed,
                gearNumber = gear,
                gearLabel = BikeCalculations.gearLabel(gear, profile),
                coolantTempC = coolant,
                avgFuelKmL = avgFuel,
                instantFuelKmL = instFuel,
                tripFuelUsedL = tripFuelUsedL,
                estimatedRangeKm = rangeKm,
                throttlePct = throttle,
                rawThrottlePct = rawThrottle,
                batteryVoltageV = voltage,
                engineLoadPct = load,
                intakeTempC = intake,
                mafGps = maf,
                tripDistanceKm = tripDistanceKm,
                trip2DistanceKm = trip2DistanceKm,
                odometerKm = odometerKm,
                maxRpm = maxRpm,
                maxSpeedKmh = maxSpeedKmh,
                peakTempC = peakTempC,
                sessionElapsedSec = ((nowMs - sessionStartMs).coerceAtLeast(0L)) / 1000L,
                milOn = mil,
                supportedPids = sample.supportedPids ?: cur.supportedPids,
                rawPids = if (rawPidsDirty) {
                    rawPidsDirty = false
                    rawPidsSnapshot = rawPidMap.values.toList()
                    rawPidsSnapshot
                } else {
                    rawPidsSnapshot
                },
                rideScore = rideScore,
                advanced = mergedAdv,
                elevGainM = elevationTracker.gainMeters,
                slopePct = elevationTracker.slopePct,
                best0to60Sec = accelTimers.best0to60Sec,
                best0to100Sec = accelTimers.best0to100Sec,
                best40to80Sec = accelTimers.best40to80Sec,
                last0to60Sec = accelTimers.last0to60Sec,
                last0to100Sec = accelTimers.last0to100Sec,
                last40to80Sec = accelTimers.last40to80Sec,
                imu = currentImu,
                fuelTrimStatus = fuelTrimTracker.status,
                fuelTrimSummary = fuelTrimTracker.summary,
                crankMinVolt = crankDipTracker.minVolt,
                crankWeak = crankDipTracker.isWeak,
                effectiveAmberRpm = effRedline.amberRpm,
                effectiveRedlineRpm = effRedline.redlineRpm,
                coldRedlineActive = effRedline.coldRedlineActive,
                ecoPct = eco.pct,
                ecoState = eco.state,
                ecoHint = eco.hint
            )
            rawSnap.copy(
                warmUp = BikeAnalytics.evaluateWarmUp(rawSnap),
                safetyAlert = BikeAnalytics.evaluateSafetyAlert(rawSnap, profile, settings.bikeShiftAlertEnabled),
                healthVerdict = BikeAnalytics.evaluateEngineHealth(rawSnap, profile)
            )
        }
        _telemetry.value = snapshot
        if (settings.bikeDataLoggingEnabled) {
            dataLogger.recordIfDue(nowMs, snapshot)
        }
    }

    private fun pushHistoryIfDueLocked(nowMs: Long, rpm: Float, speed: Float, temp: Float, throttle: Float) {
        if (lastHistoryPushMs != 0L && nowMs - lastHistoryPushMs < HISTORY_INTERVAL_MS) return
        lastHistoryPushMs = nowMs

        shiftAppend(rpmRing, rpm)
        shiftAppend(speedRing, speed)
        shiftAppend(tempRing, temp)
        shiftAppend(throttleRing, throttle)

        _rpmHistory.value = rpmRing.copyOf()
        _speedHistory.value = speedRing.copyOf()
        _tempHistory.value = tempRing.copyOf()
        _throttleHistory.value = throttleRing.copyOf()
    }

    private fun shiftAppend(ring: FloatArray, value: Float) {
        System.arraycopy(ring, 1, ring, 0, ring.size - 1)
        ring[ring.size - 1] = value
    }

    private fun maybePersistDistancesLocked(nowMs: Long) {
        if (lastDistanceFlushMs == 0L) {
            lastDistanceFlushMs = nowMs
            return
        }
        val odoDelta = odometerKm - lastFlushedOdometerKm
        val trip1Delta = tripDistanceKm - lastFlushedTrip1Km
        val trip2Delta = trip2DistanceKm - lastFlushedTrip2Km
        val fuelDelta = kotlin.math.abs(tripFuelUsedL - lastFlushedTripFuelL)
        val avgDistanceDelta = kotlin.math.abs(avgFuelDistanceKm - lastFlushedAvgFuelDistanceKm)
        val avgFuelDelta = kotlin.math.abs(avgFuelUsedL - lastFlushedAvgFuelUsedL)
        val distanceDue = odoDelta >= DISTANCE_FLUSH_KM ||
            trip1Delta >= DISTANCE_FLUSH_KM ||
            trip2Delta >= DISTANCE_FLUSH_KM ||
            avgDistanceDelta >= DISTANCE_FLUSH_KM ||
            fuelDelta >= 0.01f ||
            avgFuelDelta >= 0.01f
        val timeDue = (nowMs - lastDistanceFlushMs) >= DISTANCE_FLUSH_INTERVAL_MS &&
            (odometerKm != lastFlushedOdometerKm ||
                tripDistanceKm != lastFlushedTrip1Km ||
                trip2DistanceKm != lastFlushedTrip2Km ||
                tripFuelUsedL != lastFlushedTripFuelL ||
                avgFuelDistanceKm != lastFlushedAvgFuelDistanceKm ||
                avgFuelUsedL != lastFlushedAvgFuelUsedL ||
                kotlin.math.abs(avgFuelKmL - lastFlushedAvgFuelKmL) >= 0.05f)
        if (distanceDue || timeDue) {
            persistDistancesLocked(nowMs, force = true)
        }
    }

    private fun persistDistancesLocked(nowMs: Long, force: Boolean = false) {
        if (demoSessionActive) return
        val odoDirty = force || odometerKm != lastFlushedOdometerKm
        val trip1Dirty = force || tripDistanceKm != lastFlushedTrip1Km
        val trip2Dirty = force || trip2DistanceKm != lastFlushedTrip2Km
        val fuelDirty = force || kotlin.math.abs(tripFuelUsedL - lastFlushedTripFuelL) >= 0.005f
        val avgDirty = force || kotlin.math.abs(avgFuelKmL - lastFlushedAvgFuelKmL) >= 0.05f
        val emaDirty = force || kotlin.math.abs(fuelEmaKmL - lastFlushedFuelEmaKmL) >= 0.05f
        val avgAccDirty = force ||
            avgFuelDistanceKm != lastFlushedAvgFuelDistanceKm ||
            avgFuelUsedL != lastFlushedAvgFuelUsedL
        if (odoDirty || trip1Dirty || trip2Dirty || fuelDirty || avgDirty || emaDirty || avgAccDirty) {
            settings.saveBikeDistances(
                odometerKm = odometerKm,
                trip1Km = tripDistanceKm,
                trip2Km = trip2DistanceKm,
                tripFuelUsedL = tripFuelUsedL,
                avgFuelKmL = avgFuelKmL,
                fuelEmaKmL = fuelEmaKmL,
                avgFuelDistanceKm = avgFuelDistanceKm,
                avgFuelUsedL = avgFuelUsedL
            )
            lastFlushedOdometerKm = odometerKm
            lastFlushedTrip1Km = tripDistanceKm
            lastFlushedTrip2Km = trip2DistanceKm
            lastFlushedTripFuelL = tripFuelUsedL
            lastFlushedAvgFuelKmL = avgFuelKmL
            lastFlushedFuelEmaKmL = fuelEmaKmL
            lastFlushedAvgFuelDistanceKm = avgFuelDistanceKm
            lastFlushedAvgFuelUsedL = avgFuelUsedL
        }
        lastDistanceFlushMs = nowMs
    }

    private fun resolveInitialTrip1Km(): Float {
        if (settings.hasBikeTrip1Km) return sanitizeKm(settings.bikeTrip1Km)
        // One-time migration from older builds that saved tripFuelUsedL without trip1Km:
        // avoid dividing 0.05 km by historical fuel used (which collapsed avg fuel to 1.0 km/L).
        if (tripFuelUsedL > 0.005f) {
            val base = _profile.value.baselineKmL.let { if (it.isFinite() && it > 0f) it else 28.0f }
            val inferred = if (trip2DistanceKm > 0f) {
                (tripFuelUsedL * base).coerceAtMost(trip2DistanceKm)
            } else {
                0f
            }
            if (inferred <= 0f) {
                tripFuelUsedL = 0f
                settings.bikeTripFuelUsedL = 0f
            }
            settings.bikeTrip1Km = inferred
            return inferred
        }
        return 0f
    }

    private fun resolveInitialAvgFuelKmL(): Float {
        val fromAccumulator = BikeCalculations.cumulativeAvgKmL(avgFuelDistanceKm, avgFuelUsedL)
        if (fromAccumulator > 0f) return fromAccumulator
        return legacyAvgFallbackKmL.coerceIn(0f, 99.9f)
    }

    /** Recomputes AVG FUEL strictly from its independent accumulator; `0` renders as `--`. */
    private fun updateAvgFuelKmLFromAccumulatorLocked() {
        val cumulative = BikeCalculations.cumulativeAvgKmL(avgFuelDistanceKm, avgFuelUsedL)
        if (cumulative > 0f) {
            avgFuelKmL = cumulative
            legacyAvgFallbackKmL = 0f
        } else {
            avgFuelKmL = legacyAvgFallbackKmL.coerceIn(0f, 99.9f)
        }
    }

    /** Computes smooth 0–10 eco/riding score from efficiency (40%), braking/throttle (30%), and gear RPM band (30%). */
    private fun updateRideScoreLocked(
        speedKmh: Float,
        rpm: Int,
        throttlePct: Float,
        avgKmL: Float,
        dtSec: Float,
        profile: VehicleProfile
    ) {
        rideScore = computeRideScore(
            currentScore = rideScore,
            prevSpeedKmh = prevScoreSpeedKmh,
            speedKmh = speedKmh,
            rpm = rpm,
            throttlePct = throttlePct,
            avgKmL = avgKmL,
            dtSec = dtSec,
            profile = profile
        )
        prevScoreSpeedKmh = speedKmh
    }

    private fun computeRideScore(
        currentScore: Float,
        prevSpeedKmh: Float,
        speedKmh: Float,
        rpm: Int,
        throttlePct: Float,
        avgKmL: Float,
        dtSec: Float,
        profile: VehicleProfile
    ): Float {
        if (speedKmh < 3f && rpm < 600) {
            return currentScore
        }
        val decelRate = if (dtSec > 0.02f) (speedKmh - prevSpeedKmh) / dtSec else 0f

        // 1. Fuel efficiency (40%) relative to profile baseline
        val base = profile.baselineKmL.coerceAtLeast(5f)
        val effScore = ((avgKmL / base) * 8.5f).coerceIn(1f, 10f)

        // 2. Smoothness / braking & throttle discipline (30%)
        var smoothScore = 10f
        if (decelRate < -14f) smoothScore -= 4.5f
        else if (decelRate < -8f) smoothScore -= 2.0f
        if (throttlePct > 85f) smoothScore -= 3.5f
        else if (throttlePct > 65f) smoothScore -= 1.2f
        smoothScore = smoothScore.coerceIn(1f, 10f)

        // 3. Appropriate gear / RPM band (30%)
        val top = profile.topRpm.coerceAtLeast(4000).toFloat()
        val gearScore = when {
            speedKmh < 5f -> 9.0f
            rpm >= profile.redlineRpm -> 2.0f
            rpm >= profile.amberRpm -> 5.0f
            rpm < (top * 0.24f) && speedKmh > 25f -> 5.5f // lugging
            rpm.toFloat() in (top * 0.28f)..(top * 0.68f) -> 10.0f // optimal sweet spot
            else -> 8.0f
        }

        val instantComposite = (effScore * 0.40f + smoothScore * 0.30f + gearScore * 0.30f).coerceIn(0f, 10f)
        return (currentScore * 0.96f + instantComposite * 0.04f).coerceIn(0f, 10f)
    }

    private fun sanitizeKm(value: Float): Float =
        if (value.isFinite() && value > 0f) value else 0f

    private fun stopDemoLoop() {
        demoJob?.cancel()
        demoJob = null
    }

    private fun nowMs(): Long = clockMs()

    companion object {
        const val HISTORY_SIZE = 60
        private const val HISTORY_INTERVAL_MS = 250L // ~15 seconds of 60-sample sparkline history
        private const val DISTANCE_FLUSH_KM = 0.5f
        private const val DISTANCE_FLUSH_INTERVAL_MS = 30_000L
        private const val SPEED_STALE_MS = 2_000L
        private const val MAF_STALE_MS = 2_500L
        private const val RPM_STALE_MS = 2_000L
        private const val MAX_INTEGRATION_GAP_MS = 2_500L
    }
}
