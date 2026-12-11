package com.wameed.vision.core.contracts.platform

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.BufferId
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.contracts.ContractPayload
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.InboundPort
import kotlinx.coroutines.flow.StateFlow

/**
 * Canonical camera acquisition session lifecycle states (`Architecture v1.2`, Sec. 11).
 *
 * Strictly separates voluntary [STOPPED] from [INTERRUPTED] (system/policy loss)
 * and [FAILED] (permission revocation or unrecoverable hardware error).
 */
enum class CameraSessionState {
    STOPPED,
    STARTING,
    ACTIVE,
    DEGRADED,
    INTERRUPTED,
    STOPPING,
    FAILED,
}

/**
 * Pixel buffer format supported by the active camera acquisition path.
 */
enum class PixelFormatType {
    /** Mandatory compatibility fallback across all Android 7+ devices (`Phase 3`, Sec. 4.3). */
    YUV_420_888,

    /** Optional zero-copy Android 10+ (`API 29+`) format after runtime capability probe. */
    PRIVATE_HARDWARE_BUFFER,

    UNKNOWN,
}

/**
 * Runtime-probed camera and spatial depth capability profile.
 *
 * [arCoreDepthSupported] defaults to `false` unless empirically verified (`P3-OD-02`, Galaxy A23).
 */
data class CameraCapabilityReport(
    val hasBackCamera: Boolean,
    val yuv420Supported: Boolean,
    val privateHardwareBufferSupported: Boolean,
    val arCoreSupported: Boolean,
    val arCoreDepthSupported: Boolean = false,
    val sensorOrientationDegrees: Int,
    val focalLengthMm: Float?,
    val resolutionWidth: Int,
    val resolutionHeight: Int,
) {
    init {
        require(sensorOrientationDegrees in VALID_ORIENTATION_DEGREES) {
            "sensorOrientationDegrees must be a right-angle orientation, got $sensorOrientationDegrees"
        }
        require(resolutionWidth >= 0 && resolutionHeight >= 0) {
            "Camera resolution must be non-negative"
        }
    }

    companion object {
        private val VALID_ORIENTATION_DEGREES = setOf(0, 90, 180, 270)
    }
}

/**
 * Android-free frame descriptor emitted after a camera frame is registered in `BufferLeaseManager`.
 */
data class CameraFrameMetadata(
    val bufferId: BufferId,
    val sessionId: SessionId,
    val sourceSequence: Long,
    val captureTimeMonotonicMs: Long,
    val rotationDegrees: Int,
    val width: Int,
    val height: Int,
    val pixelFormat: PixelFormatType,
    val coordinateFrame: CoordinateFrame = CoordinateFrame.IMAGE_FRAME,
) : ContractPayload {
    init {
        require(sourceSequence >= 0L) { "sourceSequence must be non-negative" }
        require(width > 0 && height > 0) { "Frame dimensions must be positive" }
    }
}

/**
 * Platform-independent camera acquisition gateway implemented by `:adapters:android` (`ADR-005`).
 */
interface CameraSessionGateway : InboundPort {
    val sessionState: StateFlow<CameraSessionState>

    fun probeCapabilities(): AppResult<CameraCapabilityReport>

    fun startSession(userInitiated: Boolean): AppResult<SessionId>

    fun stopSession(reason: String): AppResult<Unit>

    fun onPermissionRevoked()

    fun onSystemInterrupted(reason: String)
}
