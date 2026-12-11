package com.wameed.vision.adapters.android

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.platform.MotionSample
import com.wameed.vision.core.contracts.platform.Quaternion
import com.wameed.vision.core.contracts.platform.SensorCapabilityReport
import com.wameed.vision.core.contracts.platform.SensorGateway
import com.wameed.vision.core.contracts.platform.SensorSampleReliability
import com.wameed.vision.core.contracts.platform.Vector3
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

/**
 * Android [SensorGateway] backed by [SensorManager] (`FR-034`, `ADR-005`).
 *
 * Emits [MotionSample] in [CoordinateFrame.DEVICE_FRAME] with explicit indoor magnetic
 * disturbance and drift caveats, never claiming authoritative single-sensor heading.
 */
class AndroidSensorGateway(
    context: Context,
    private val clock: Clock,
) : SensorGateway {

    private val sensorManager: SensorManager? =
        context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    private val _latestMotionSample = MutableStateFlow<MotionSample?>(null)
    override val latestMotionSample: StateFlow<MotionSample?> = _latestMotionSample.asStateFlow()

    private val lock = Any()
    private val sampleSequence = AtomicLong(0L)
    private var activeSessionId: SessionId? = null
    private var lastAccel: Vector3? = null
    private var lastGyro: Vector3? = null
    private var lastRotation: Quaternion? = null
    private var lastMagnet: Vector3? = null

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val sessionId = synchronized(lock) { activeSessionId } ?: return
            updateSample(sessionId, event)
        }

        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {
            if (accuracy == SensorManager.SENSOR_STATUS_UNRELIABLE &&
                sensor.type == Sensor.TYPE_MAGNETIC_FIELD
            ) {
                val current = _latestMotionSample.value ?: return
                _latestMotionSample.value = current.copy(
                    reliability = SensorSampleReliability.MAGNETIC_DISTURBANCE_SUSPECTED,
                )
            }
        }
    }

    override fun probeCapabilities(): AppResult<SensorCapabilityReport> {
        val manager = sensorManager ?: return AppResult.Failure(
            DomainError(
                errorCode = "SENSOR_SERVICE_UNAVAILABLE",
                category = ErrorCategory.RESOURCE_ERROR,
                recoverable = false,
                retryable = false,
                recommendedRecovery = RecoveryMechanism.DEGRADE,
                source = "AndroidSensorGateway",
                occurredAtMonotonicMs = clock.monotonicMillis(),
                diagnosticMessage = "Android SensorManager unavailable",
            ),
        )
        return AppResult.Success(
            SensorCapabilityReport(
                hasAccelerometer = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null,
                hasGyroscope = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null,
                hasRotationVector = manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) != null,
                hasMagnetometer = manager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD) != null,
            ),
        )
    }

    override fun startMonitoring(sessionId: SessionId): AppResult<Unit> {
        val manager = sensorManager ?: return AppResult.Failure(
            DomainError(
                errorCode = "SENSOR_SERVICE_UNAVAILABLE",
                category = ErrorCategory.RESOURCE_ERROR,
                recoverable = false,
                retryable = false,
                recommendedRecovery = RecoveryMechanism.DEGRADE,
                source = "AndroidSensorGateway",
                occurredAtMonotonicMs = clock.monotonicMillis(),
                diagnosticMessage = "Android SensorManager unavailable",
            ),
        )
        synchronized(lock) {
            activeSessionId = sessionId
            sampleSequence.set(0L)
            listOfNotNull(
                manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER),
                manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE),
                manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR),
                manager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD),
            ).forEach { sensor ->
                manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME)
            }
        }
        return AppResult.Success(Unit)
    }

    override fun stopMonitoring() {
        synchronized(lock) {
            activeSessionId = null
            sensorManager?.unregisterListener(listener)
        }
    }

    private fun updateSample(sessionId: SessionId, event: SensorEvent) {
        var reliability = SensorSampleReliability.VALID_CALIBRATED
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER ->
                lastAccel = Vector3(event.values[0], event.values[1], event.values[2])
            Sensor.TYPE_GYROSCOPE ->
                lastGyro = Vector3(event.values[0], event.values[1], event.values[2])
            Sensor.TYPE_ROTATION_VECTOR -> {
                val w = if (event.values.size > ROTATION_W_INDEX) event.values[ROTATION_W_INDEX] else 0f
                lastRotation = Quaternion(event.values[0], event.values[1], event.values[2], w)
            }
            Sensor.TYPE_MAGNETIC_FIELD -> {
                lastMagnet = Vector3(event.values[0], event.values[1], event.values[2])
                if (event.accuracy <= SensorManager.SENSOR_STATUS_ACCURACY_LOW) {
                    reliability = SensorSampleReliability.MAGNETIC_DISTURBANCE_SUSPECTED
                }
            }
        }
        if (event.accuracy == SensorManager.SENSOR_STATUS_UNRELIABLE &&
            reliability == SensorSampleReliability.VALID_CALIBRATED
        ) {
            reliability = SensorSampleReliability.UNRELIABLE_OR_UNCALIBRATED
        }
        _latestMotionSample.value = MotionSample(
            sessionId = sessionId,
            sampleSequence = sampleSequence.incrementAndGet(),
            captureTimeMonotonicMs = clock.monotonicMillis(),
            coordinateFrame = CoordinateFrame.DEVICE_FRAME,
            accelerationMps2 = lastAccel,
            angularVelocityRadPerSec = lastGyro,
            rotationVector = lastRotation,
            magneticFieldMicroTesla = lastMagnet,
            reliability = reliability,
            authoritativeHeadingClaimed = false,
        )
    }

    companion object {
        private const val ROTATION_W_INDEX = 3
    }
}
