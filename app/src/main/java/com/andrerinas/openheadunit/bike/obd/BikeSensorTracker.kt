package com.andrerinas.openheadunit.bike.obd

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.andrerinas.openheadunit.bike.model.ImuSnapshot
import com.andrerinas.openheadunit.utils.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Zero-latency lean angle & longitudinal G-force tracker using the phone accelerometer.
 * Mounts smoothly in landscape on the handlebar with one-tap upright calibration.
 */
class BikeSensorTracker(
    context: Context,
    private val settings: Settings
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val accelSensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private var gx = 0f
    private var gy = 0f
    private var gz = 9.81f
    private var rawRoll = 0f
    private var rawPitch = 0f
    private var initialized = false
    private var registered = false

    private var zeroRollRad = settings.bikeImuCalibRollRad
    private var zeroPitchRad = settings.bikeImuCalibPitchRad
    private var peakLeft = settings.bikePeakLeanLeftDeg
    private var peakRight = settings.bikePeakLeanRightDeg
    private var peakBrake = 0f
    private var peakAccel = 0f

    private var lastEmitMs = 0L
    private var lastPeakFlushMs = 0L
    private var peaksDirty = false

    private val _imu = MutableStateFlow(
        ImuSnapshot(
            peakLeftDeg = peakLeft,
            peakRightDeg = peakRight,
            available = accelSensor != null
        )
    )
    val imu: StateFlow<ImuSnapshot> = _imu.asStateFlow()

    fun start() {
        val sm = sensorManager ?: return
        val s = accelSensor ?: return
        if (registered) return
        registered = sm.registerListener(this, s, SensorManager.SENSOR_DELAY_UI)
    }

    fun stop() {
        if (!registered) return
        try {
            sensorManager?.unregisterListener(this)
        } catch (_: Throwable) {
        }
        registered = false
        flushPeaksIfDirty()
    }

    private fun flushPeaksIfDirty() {
        if (!peaksDirty) return
        peaksDirty = false
        settings.bikePeakLeanLeftDeg = peakLeft
        settings.bikePeakLeanRightDeg = peakRight
    }

    /** Records the bike's current upright orientation as 0° lean / 0.0 G. */
    fun calibrateZero() {
        zeroRollRad = rawRoll
        zeroPitchRad = rawPitch
        settings.bikeImuCalibRollRad = zeroRollRad
        settings.bikeImuCalibPitchRad = zeroPitchRad
        peakLeft = 0f
        peakRight = 0f
        peakBrake = 0f
        peakAccel = 0f
        settings.bikePeakLeanLeftDeg = 0f
        settings.bikePeakLeanRightDeg = 0f
        _imu.value = _imu.value.copy(
            leanDeg = 0f,
            peakLeftDeg = 0f,
            peakRightDeg = 0f,
            longG = 0f,
            peakBrakeG = 0f,
            peakAccelG = 0f
        )
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null || event.sensor.type != Sensor.TYPE_ACCELEROMETER) return
        val ax = event.values[0]
        val ay = event.values[1]
        val az = event.values[2]
        if (!initialized) {
            gx = ax; gy = ay; gz = az
            initialized = true
        } else {
            val alpha = 0.88f
            gx = alpha * gx + (1f - alpha) * ax
            gy = alpha * gy + (1f - alpha) * ay
            gz = alpha * gz + (1f - alpha) * az
        }

        // Landscape handlebar mounting: side-to-side gravity projects onto Y/Z, fore-aft onto X/Z.
        val denom = sqrt((gx * gx + gz * gz).toDouble()).toFloat().coerceAtLeast(0.5f)
        rawRoll = atan2(gy.toDouble(), denom.toDouble()).toFloat()
        rawPitch = atan2(gx.toDouble(), gz.toDouble()).toFloat()

        val leanDeg = Math.toDegrees((rawRoll - zeroRollRad).toDouble()).toFloat().coerceIn(-65f, 65f)
        val linX = ax - gx
        val longG = (linX / SensorManager.GRAVITY_EARTH).coerceIn(-2.0f, 2.0f)

        val now = event.timestamp / 1_000_000L
        var peakChanged = false
        if (leanDeg < -peakLeft && abs(leanDeg) >= 3f && abs(leanDeg) <= 60f) {
            peakLeft = abs(leanDeg)
            peaksDirty = true
            peakChanged = true
        } else if (leanDeg > peakRight && leanDeg >= 3f && leanDeg <= 60f) {
            peakRight = leanDeg
            peaksDirty = true
            peakChanged = true
        }
        if (longG < -peakBrake) peakBrake = abs(longG)
        if (longG > peakAccel) peakAccel = longG

        if (peaksDirty && now - lastPeakFlushMs >= 5000L) {
            lastPeakFlushMs = now
            flushPeaksIfDirty()
        }

        if (!peakChanged && now - lastEmitMs < 200L) return
        lastEmitMs = now

        _imu.value = ImuSnapshot(
            leanDeg = leanDeg,
            peakLeftDeg = peakLeft,
            peakRightDeg = peakRight,
            longG = longG,
            peakBrakeG = peakBrake,
            peakAccelG = peakAccel,
            available = true
        )
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
