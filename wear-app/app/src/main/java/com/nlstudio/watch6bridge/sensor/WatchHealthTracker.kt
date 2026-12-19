package com.nlstudio.watch6bridge.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.util.Log
import com.nlstudio.watch6bridge.model.BridgeStateRepository

/**
 * Lightweight hardware-batched Heart Rate and Step Counter tracker.
 * Runs off the UI thread on the shared background Handler with 5-second FIFO batching.
 */
class WatchHealthTracker(
    context: Context,
    private val bgHandler: Handler,
    private val onMetricsSampled: (heartRateBpm: Int, steps: Int) -> Unit
) : SensorEventListener {
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val heartRateSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_HEART_RATE)
    private val stepSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)

    @Volatile
    private var lastHr = 0

    @Volatile
    private var lastSteps = 0

    private var lastPushMs = 0L
    private var isTracking = false

    fun start() {
        if (isTracking) return
        isTracking = true
        heartRateSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL, MAX_BATCH_LATENCY_US, bgHandler)
        } ?: Log.w(TAG, "Heart rate sensor not found")

        stepSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL, MAX_BATCH_LATENCY_US, bgHandler)
        } ?: Log.w(TAG, "Step counter sensor not found")
    }

    fun stop() {
        if (!isTracking) return
        isTracking = false
        sensorManager.unregisterListener(this)
    }

    fun forcePushNow() {
        bgHandler.post {
            onMetricsSampled(lastHr, lastSteps)
            lastPushMs = System.currentTimeMillis()
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        var shouldPushImmediately = false
        when (event.sensor.type) {
            Sensor.TYPE_HEART_RATE -> {
                val bpm = event.values.firstOrNull()?.toInt() ?: 0
                if (bpm > 0 && bpm != lastHr) {
                    if (lastHr == 0) shouldPushImmediately = true
                    lastHr = bpm
                    BridgeStateRepository.update { it.copy(heartRateBpm = bpm) }
                }
            }
            Sensor.TYPE_STEP_COUNTER -> {
                val steps = event.values.firstOrNull()?.toInt() ?: 0
                if (steps >= 0 && steps != lastSteps) {
                    if (lastSteps == 0 && steps > 0) shouldPushImmediately = true
                    lastSteps = steps
                    BridgeStateRepository.update { it.copy(stepCount = steps) }
                }
            }
        }

        val now = System.currentTimeMillis()
        if ((shouldPushImmediately || now - lastPushMs >= PUSH_INTERVAL_MS) && (lastHr > 0 || lastSteps > 0)) {
            lastPushMs = now
            onMetricsSampled(lastHr, lastSteps)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        private const val TAG = "WatchHealthTracker"
        private const val MAX_BATCH_LATENCY_US = 5_000_000 // 5s hardware FIFO batching
        private const val PUSH_INTERVAL_MS = 30_000L
    }
}
