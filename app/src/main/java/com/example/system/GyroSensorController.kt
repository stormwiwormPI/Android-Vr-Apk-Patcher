package com.example.system

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.example.model.SensorTelemetry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToInt

/**
 * Live Android SensorManager controller reading real hardware Rotation Vector / Gyroscope
 * orientation for the Split-Screen Curved VR Preview & Sensor Calibration Sandbox.
 */
class GyroSensorController(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val rotationSensor: Sensor? =
        sensorManager?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val gyroSensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val accelSensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private val _telemetry = MutableStateFlow(
        SensorTelemetry(
            hasGyroscope = gyroSensor != null,
            hasRotationVector = rotationSensor != null,
            hasAccelerometer = accelSensor != null,
        )
    )
    val telemetry: StateFlow<SensorTelemetry> = _telemetry.asStateFlow()

    private val rotationMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)
    private var yawOffset = 0f
    private var pitchOffset = 0f
    private var rollOffset = 0f
    private var lastRawYaw = 0f
    private var lastRawPitch = 0f
    private var lastRawRoll = 0f

    private var eventCount = 0
    private var windowStartNs = 0L
    private var measuredHz = 0
    private var isListening = false

    fun start() {
        if (isListening) return
        val sm = sensorManager ?: return
        var registered = false
        rotationSensor?.let {
            registered = sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) || registered
        }
        gyroSensor?.let {
            registered = sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) || registered
        }
        if (rotationSensor == null && accelSensor != null) {
            registered = sm.registerListener(this, accelSensor, SensorManager.SENSOR_DELAY_GAME) || registered
        }
        isListening = registered
        eventCount = 0
        windowStartNs = System.nanoTime()
        _telemetry.value = _telemetry.value.copy(isLive = registered)
    }

    fun stop() {
        if (!isListening) return
        sensorManager?.unregisterListener(this)
        isListening = false
        _telemetry.value = _telemetry.value.copy(isLive = false)
    }

    fun recenter() {
        yawOffset = lastRawYaw
        pitchOffset = lastRawPitch
        rollOffset = lastRawRoll
        _telemetry.value = _telemetry.value.copy(yawDeg = 0f, pitchDeg = 0f, rollDeg = 0f)
    }

    override fun onSensorChanged(event: SensorEvent) {
        val now = System.nanoTime()
        eventCount++
        val elapsedNs = now - windowStartNs
        if (elapsedNs >= 1_000_000_000L) {
            measuredHz = (eventCount * 1_000_000_000.0 / elapsedNs).roundToInt()
            eventCount = 0
            windowStartNs = now
        }

        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                SensorManager.getOrientation(rotationMatrix, orientationAngles)
                lastRawYaw = Math.toDegrees(orientationAngles[0].toDouble()).toFloat()
                lastRawPitch = Math.toDegrees(orientationAngles[1].toDouble()).toFloat()
                lastRawRoll = Math.toDegrees(orientationAngles[2].toDouble()).toFloat()
                emitOrientation()
            }

            Sensor.TYPE_GYROSCOPE -> {
                if (rotationSensor == null) {
                    // Fallback integration when only raw gyro is present
                    val dt = 0.02f
                    lastRawYaw += Math.toDegrees((event.values[1] * dt).toDouble()).toFloat()
                    lastRawPitch += Math.toDegrees((event.values[0] * dt).toDouble()).toFloat()
                    lastRawRoll += Math.toDegrees((event.values[2] * dt).toDouble()).toFloat()
                    emitOrientation()
                } else {
                    _telemetry.value = _telemetry.value.copy(gyroRateHz = measuredHz)
                }
            }

            Sensor.TYPE_ACCELEROMETER -> {
                if (rotationSensor == null && gyroSensor == null) {
                    val ax = event.values[0]
                    val ay = event.values[1]
                    val az = event.values[2]
                    lastRawPitch = Math.toDegrees(kotlin.math.atan2(ay.toDouble(), az.toDouble())).toFloat()
                    lastRawRoll = Math.toDegrees(kotlin.math.atan2(ax.toDouble(), az.toDouble())).toFloat()
                    emitOrientation()
                }
            }
        }
    }

    private fun emitOrientation() {
        _telemetry.value = _telemetry.value.copy(
            yawDeg = wrapAngle(lastRawYaw - yawOffset),
            pitchDeg = (lastRawPitch - pitchOffset).coerceIn(-89f, 89f),
            rollDeg = wrapAngle(lastRawRoll - rollOffset),
            gyroRateHz = measuredHz,
            isLive = true,
        )
    }

    private fun wrapAngle(deg: Float): Float {
        var a = deg % 360f
        if (a > 180f) a -= 360f
        if (a < -180f) a += 360f
        return a
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
