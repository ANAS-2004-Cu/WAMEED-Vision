package com.wameed.vision.core.contracts.platform

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.BufferId
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.contracts.ContractPayload
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.InboundPort
import com.wameed.vision.core.contracts.Port
import kotlinx.coroutines.flow.StateFlow

/**
 * Immutable 3D vector sample in [CoordinateFrame.DEVICE_FRAME].
 */
data class Vector3(
    val x: Float,
    val y: Float,
    val z: Float,
)

/**
 * Immutable quaternion orientation sample in [CoordinateFrame.DEVICE_FRAME].
 */
data class Quaternion(
    val x: Float,
    val y: Float,
    val z: Float,
    val w: Float,
)

/**
 * Explicit reliability tag for inertial/magnetic motion samples (`FR-034`, `FR-018`).
 */
enum class SensorSampleReliability {
    VALID_CALIBRATED,
    UNRELIABLE_OR_UNCALIBRATED,
    MAGNETIC_DISTURBANCE_SUSPECTED,
    STALE,
}

/**
 * Runtime-probed device IMU and magnetometer availability with explicit indoor caveats.
 */
data class SensorCapabilityReport(
    val hasAccelerometer: Boolean,
    val hasGyroscope: Boolean,
    val hasRotationVector: Boolean,
    val hasMagnetometer: Boolean,
    val magneticInterferenceCaveat: String = "INDOOR_MAGNETIC_DISTURBANCE_POSSIBLE",
    val driftCaveat: String = "IMU_DRIFT_REQUIRES_VISUAL_OR_LANDMARK_FUSION",
)

/**
 * Device-frame inertial motion sample (`FR-034`).
 *
 * Enforces the invariant that a single-sensor IMU sample NEVER claims authoritative user heading.
 */
data class MotionSample(
    val sessionId: SessionId,
    val sampleSequence: Long,
    val captureTimeMonotonicMs: Long,
    val coordinateFrame: CoordinateFrame = CoordinateFrame.DEVICE_FRAME,
    val accelerationMps2: Vector3? = null,
    val angularVelocityRadPerSec: Vector3? = null,
    val rotationVector: Quaternion? = null,
    val magneticFieldMicroTesla: Vector3? = null,
    val reliability: SensorSampleReliability,
    val authoritativeHeadingClaimed: Boolean = false,
) : ContractPayload {
    init {
        require(sampleSequence >= 0L) { "sampleSequence must be non-negative" }
        require(coordinateFrame == CoordinateFrame.DEVICE_FRAME) {
            "MotionSample must use CoordinateFrame.DEVICE_FRAME, got $coordinateFrame"
        }
        require(!authoritativeHeadingClaimed) {
            "Single-sensor MotionSample must NEVER claim authoritative user heading"
        }
    }
}

/**
 * Platform-independent IMU/motion sensor gateway (`FR-034`, `ADR-005`).
 */
interface SensorGateway : InboundPort {
    val latestMotionSample: StateFlow<MotionSample?>

    fun probeCapabilities(): AppResult<SensorCapabilityReport>

    fun startMonitoring(sessionId: SessionId): AppResult<Unit>

    fun stopMonitoring()
}

/**
 * Process-death and session-epoch boundary guard (`P2-INT-016`).
 *
 * Fresh OS process creation advances the durable epoch and mints a new [SessionId] without
 * relying on `onDestroy` / `finally`, rejecting all stale handles and sessions from killed processes.
 */
interface SessionEpochGuard : Port {
    fun currentEpoch(): Long

    fun currentSessionId(): SessionId

    fun advanceEpochOnProcessStart(): SessionId

    fun isSessionValid(sessionId: SessionId): Boolean

    fun isHandleValid(sessionId: SessionId, bufferId: BufferId): Boolean
}
