package com.wameed.vision.core.contracts.platform

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.contracts.InboundPort
import kotlinx.coroutines.flow.StateFlow

/**
 * Lifecycle state of user-triggered offline audio capture (`FR-038`, `FR-059`).
 */
enum class AudioCaptureState {
    IDLE,
    STARTING,
    CAPTURING,
    STOPPING,
    INTERRUPTED,
    PERMISSION_DENIED,
    FAILED,
}

/**
 * Platform-independent audio capture gateway enforcing explicit user-triggered capture,
 * runtime `RECORD_AUDIO` checks, and zero always-on background capture.
 */
interface AudioCaptureGateway : InboundPort {
    val captureState: StateFlow<AudioCaptureState>

    fun hasRecordPermission(): Boolean

    fun startCapture(userInitiated: Boolean): AppResult<SessionId>

    fun stopCapture(reason: String): AppResult<Unit>

    fun onPermissionRevoked()

    fun onSystemInterrupted(reason: String)
}
