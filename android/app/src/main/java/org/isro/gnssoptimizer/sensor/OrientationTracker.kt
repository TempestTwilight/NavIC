package org.isro.gnssoptimizer.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.util.Log
import android.view.Display
import android.view.Surface

data class OrientationData(
    val azimuthDeg: Double,
    val pitchDeg: Double,
    val rollDeg: Double,
    val accuracy: Int,
    val timestampNs: Long,
    val displayHeadingDeg: Double = azimuthDeg
)

class OrientationTracker(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
    private val rotationSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    private val rotationMatrix = FloatArray(9)
    private val remappedMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)
    private val remappedAngles = FloatArray(3)

    @Volatile var currentOrientation: OrientationData = OrientationData(0.0, 0.0, 0.0, 3, 0L)
        private set

    @Volatile var isTracking: Boolean = false
        private set

    var onOrientationChanged: ((OrientationData) -> Unit)? = null

    fun start() {
        if (isTracking) return
        if (rotationSensor != null) {
            sensorManager.registerListener(this, rotationSensor, SensorManager.SENSOR_DELAY_UI)
            isTracking = true
            Log.i("OrientationTracker", "Sensor listener registered.")
        } else {
            Log.w("OrientationTracker", "TYPE_ROTATION_VECTOR sensor not available.")
        }
    }

    fun stop() {
        if (!isTracking) return
        sensorManager.unregisterListener(this)
        isTracking = false
        Log.i("OrientationTracker", "Sensor listener unregistered.")
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_ROTATION_VECTOR) {
            SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
            SensorManager.getOrientation(rotationMatrix, orientationAngles)

            // orientationAngles[0] = azimuth in radians (-pi to pi)
            // orientationAngles[1] = pitch in radians (-pi/2 to pi/2)
            // orientationAngles[2] = roll in radians (-pi to pi)
            val azDegRaw = Math.toDegrees(orientationAngles[0].toDouble())
            val pitchDeg = Math.toDegrees(orientationAngles[1].toDouble())
            val rollDeg = Math.toDegrees(orientationAngles[2].toDouble())

            // Normalize azimuth to [0, 360) matching OrientationDeg.csv
            val azimuthDeg = ((azDegRaw % 360.0) + 360.0) % 360.0

            // Remap into a separate matrix for UI compass heading so ML features
            // and raw CSV logs keep the physical body frame across screen rotation.
            val rotation = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
            val displayHeadingDeg = if (rotation == Surface.ROTATION_0) {
                azimuthDeg
            } else {
                val (axisX, axisY) = remapAxesForRotation(rotation)
                if (SensorManager.remapCoordinateSystem(rotationMatrix, axisX, axisY, remappedMatrix)) {
                    SensorManager.getOrientation(remappedMatrix, remappedAngles)
                    val remappedAz = Math.toDegrees(remappedAngles[0].toDouble())
                    ((remappedAz % 360.0) + 360.0) % 360.0
                } else {
                    azimuthDeg
                }
            }

            currentOrientation = OrientationData(
                azimuthDeg = azimuthDeg,
                pitchDeg = pitchDeg,
                rollDeg = rollDeg,
                accuracy = event.accuracy,
                timestampNs = event.timestamp,
                displayHeadingDeg = displayHeadingDeg
            )
            onOrientationChanged?.invoke(currentOrientation)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // Updated on sensor changed
    }

    companion object {
        fun remapAxesForRotation(rotation: Int): Pair<Int, Int> = when (rotation) {
            Surface.ROTATION_90 -> SensorManager.AXIS_Y to SensorManager.AXIS_MINUS_X
            Surface.ROTATION_180 -> SensorManager.AXIS_MINUS_X to SensorManager.AXIS_MINUS_Y
            Surface.ROTATION_270 -> SensorManager.AXIS_MINUS_Y to SensorManager.AXIS_X
            else -> SensorManager.AXIS_X to SensorManager.AXIS_Y
        }
    }
}
