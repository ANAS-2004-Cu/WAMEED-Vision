package com.wameed.vision.adapters.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.contracts.platform.AudioCaptureGateway
import com.wameed.vision.core.contracts.platform.AudioCaptureState
import com.wameed.vision.core.contracts.platform.SessionEpochGuard
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal interface AudioRecordHandle {
    fun startRecording()
    fun stopAndRelease()
}

internal interface AudioRecorderFactory {
    fun create(sampleRateHz: Int): AppResult<AudioRecordHandle>
}

internal class AndroidAudioRecorderFactory(
    private val clock: Clock,
) : AudioRecorderFactory {
    @SuppressLint("MissingPermission")
    override fun create(sampleRateHz: Int): AppResult<AudioRecordHandle> {
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRateHz,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val recorder = if (minBuf > 0) {
            runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sampleRateHz,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * BUFFER_MULTIPLIER,
                )
            }.getOrNull()
        } else {
            null
        }
        return when {
            minBuf <= 0 -> AppResult.Failure(
                audioError("AUDIO_BUFFER_SIZE_INVALID", ErrorCategory.RESOURCE_ERROR, clock.monotonicMillis()),
            )
            recorder == null -> AppResult.Failure(
                audioError("AUDIO_RECORD_INIT_FAILED", ErrorCategory.RESOURCE_ERROR, clock.monotonicMillis()),
            )
            recorder.state != AudioRecord.STATE_INITIALIZED -> {
                recorder.release()
                AppResult.Failure(
                    audioError("AUDIO_RECORD_NOT_INITIALIZED", ErrorCategory.RESOURCE_ERROR, clock.monotonicMillis()),
                )
            }
            else -> AppResult.Success(
                object : AudioRecordHandle {
                    override fun startRecording() {
                        recorder.startRecording()
                    }

                    override fun stopAndRelease() {
                        runCatching {
                            if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                                recorder.stop()
                            }
                        }
                        recorder.release()
                    }
                },
            )
        }
    }

    companion object {
        private const val BUFFER_MULTIPLIER = 2
    }
}

/**
 * Android [AudioCaptureGateway] enforcing explicit user-triggered start/stop,
 * runtime `RECORD_AUDIO` permission verification, and zero always-on background capture.
 */
class AndroidAudioCaptureAdapter internal constructor(
    context: Context,
    private val clock: Clock,
    private val sessionEpochGuard: SessionEpochGuard,
    private val recorderFactory: AudioRecorderFactory,
    private val permissionChecker: () -> Boolean,
    private val sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
) : AudioCaptureGateway {

    constructor(
        context: Context,
        clock: Clock,
        sessionEpochGuard: SessionEpochGuard,
    ) : this(
        context = context,
        clock = clock,
        sessionEpochGuard = sessionEpochGuard,
        recorderFactory = AndroidAudioRecorderFactory(clock),
        permissionChecker = {
            ContextCompat.checkSelfPermission(
                context.applicationContext,
                Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED
        },
        sampleRateHz = DEFAULT_SAMPLE_RATE_HZ,
    )

    private val lock = Any()
    private val _captureState = MutableStateFlow(AudioCaptureState.IDLE)
    override val captureState: StateFlow<AudioCaptureState> = _captureState.asStateFlow()

    private var activeHandle: AudioRecordHandle? = null
    private var activeCaptureSessionId: SessionId? = null

    override fun hasRecordPermission(): Boolean = permissionChecker()

    override fun startCapture(userInitiated: Boolean): AppResult<SessionId> {
        val nowMs = clock.monotonicMillis()
        return when {
            !userInitiated -> AppResult.Failure(
                audioError("AUDIO_REQUIRES_USER_INITIATION", ErrorCategory.PERMISSION_ERROR, nowMs),
            )
            !hasRecordPermission() -> {
                _captureState.value = AudioCaptureState.PERMISSION_DENIED
                AppResult.Failure(
                    audioError("RECORD_AUDIO_PERMISSION_DENIED", ErrorCategory.PERMISSION_ERROR, nowMs),
                )
            }
            else -> synchronized(lock) {
                _captureState.value = AudioCaptureState.STARTING
                val sessionId = sessionEpochGuard.currentSessionId()
                when (val created = recorderFactory.create(sampleRateHz)) {
                    is AppResult.Success -> {
                        activeHandle?.stopAndRelease()
                        activeHandle = created.value
                        activeHandle?.startRecording()
                        activeCaptureSessionId = sessionId
                        _captureState.value = AudioCaptureState.CAPTURING
                        AppResult.Success(sessionId)
                    }
                    is AppResult.Failure -> {
                        _captureState.value = AudioCaptureState.FAILED
                        created
                    }
                }
            }
        }
    }

    override fun stopCapture(reason: String): AppResult<Unit> {
        synchronized(lock) {
            if (_captureState.value == AudioCaptureState.IDLE && activeHandle == null) {
                return AppResult.Success(Unit)
            }
            _captureState.value = AudioCaptureState.STOPPING
            releaseActiveHandle()
            _captureState.value = AudioCaptureState.IDLE
            return AppResult.Success(Unit)
        }
    }

    override fun onPermissionRevoked() {
        synchronized(lock) {
            releaseActiveHandle()
            _captureState.value = AudioCaptureState.PERMISSION_DENIED
        }
    }

    override fun onSystemInterrupted(reason: String) {
        synchronized(lock) {
            releaseActiveHandle()
            _captureState.value = AudioCaptureState.INTERRUPTED
        }
    }

    private fun releaseActiveHandle() {
        activeHandle?.stopAndRelease()
        activeHandle = null
        activeCaptureSessionId = null
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE_HZ = 16_000
    }
}

private fun audioError(code: String, category: ErrorCategory, nowMs: Long): DomainError = DomainError(
    errorCode = code,
    category = category,
    recoverable = category != ErrorCategory.PERMISSION_ERROR,
    retryable = false,
    recommendedRecovery = if (category == ErrorCategory.PERMISSION_ERROR) {
        RecoveryMechanism.REJECT
    } else {
        RecoveryMechanism.RECOVER
    },
    source = "AndroidAudioCaptureAdapter",
    occurredAtMonotonicMs = nowMs,
    diagnosticMessage = "Audio gateway status: $code",
)
