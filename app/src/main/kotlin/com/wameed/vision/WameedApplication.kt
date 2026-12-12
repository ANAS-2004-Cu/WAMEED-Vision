package com.wameed.vision

import android.app.Application
import com.wameed.vision.adapters.airuntime.AndroidDeviceResourceProfiler
import com.wameed.vision.adapters.airuntime.CpuReferenceRuntimeAdapter
import com.wameed.vision.adapters.airuntime.DefaultModelResidencyManager
import com.wameed.vision.adapters.airuntime.ResilientServiceRuntimeOrchestrator
import com.wameed.vision.adapters.airuntime.Sha256ModelIntegrityVerifier
import com.wameed.vision.adapters.android.AndroidAudioCaptureAdapter
import com.wameed.vision.adapters.android.AndroidClock
import com.wameed.vision.adapters.android.AndroidSensorGateway
import com.wameed.vision.adapters.android.AndroidSessionEpochGuard
import com.wameed.vision.adapters.android.CameraXSessionAdapter
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.contracts.BufferLeaseManager
import com.wameed.vision.core.contracts.platform.AudioCaptureGateway
import com.wameed.vision.core.contracts.platform.CameraSessionGateway
import com.wameed.vision.core.contracts.platform.SensorGateway
import com.wameed.vision.core.contracts.platform.SessionEpochGuard
import com.wameed.vision.core.contracts.runtime.DeviceResourceProfiler
import com.wameed.vision.core.contracts.runtime.ModelResidencyManager
import com.wameed.vision.core.contracts.runtime.RuntimeEngineType
import com.wameed.vision.core.coordination.DefaultBufferLeaseManager
import java.util.UUID

/**
 * Composition root shell for WAMEED-Vision.
 *
 * Advances the durable process epoch in [onCreate] (`P2-INT-016`) and wires platform and
 * runtime/resource gateways without auto-starting camera/mic hardware or loading ML models at startup.
 */
class WameedApplication : Application() {

    lateinit var clock: Clock
        private set
    lateinit var idGenerator: IdGenerator
        private set
    lateinit var sessionEpochGuard: SessionEpochGuard
        private set
    lateinit var bufferLeaseManager: BufferLeaseManager
        private set
    lateinit var cameraSessionGateway: CameraSessionGateway
        private set
    lateinit var audioCaptureGateway: AudioCaptureGateway
        private set
    lateinit var sensorGateway: SensorGateway
        private set
    lateinit var modelIntegrityVerifier: Sha256ModelIntegrityVerifier
        private set
    lateinit var modelResidencyManager: ModelResidencyManager
        private set
    lateinit var deviceResourceProfiler: DeviceResourceProfiler
        private set
    lateinit var serviceRuntimeOrchestrator: ResilientServiceRuntimeOrchestrator
        private set

    override fun onCreate() {
        super.onCreate()
        val androidClock = AndroidClock()
        val uuidGenerator = IdGenerator { UUID.randomUUID().toString() }
        val epochGuard = AndroidSessionEpochGuard(this, uuidGenerator).also {
            it.advanceEpochOnProcessStart()
        }
        val leaseManager = DefaultBufferLeaseManager(
            capacity = DEFAULT_LIVE_BUFFER_POOL_CAPACITY,
            clock = androidClock,
            idGenerator = uuidGenerator,
        )
        val verifier = Sha256ModelIntegrityVerifier(androidClock)
        val residency = DefaultModelResidencyManager(androidClock)
        val profiler = AndroidDeviceResourceProfiler(this, androidClock)
        val cpuAdapter = CpuReferenceRuntimeAdapter(androidClock, uuidGenerator)

        clock = androidClock
        idGenerator = uuidGenerator
        sessionEpochGuard = epochGuard
        bufferLeaseManager = leaseManager
        cameraSessionGateway = CameraXSessionAdapter(
            context = this,
            clock = androidClock,
            idGenerator = uuidGenerator,
            bufferLeaseManager = leaseManager,
            sessionEpochGuard = epochGuard,
        )
        audioCaptureGateway = AndroidAudioCaptureAdapter(
            context = this,
            clock = androidClock,
            sessionEpochGuard = epochGuard,
        )
        sensorGateway = AndroidSensorGateway(
            context = this,
            clock = androidClock,
        )
        modelIntegrityVerifier = verifier
        modelResidencyManager = residency
        deviceResourceProfiler = profiler
        serviceRuntimeOrchestrator = ResilientServiceRuntimeOrchestrator(
            clock = androidClock,
            integrityVerifier = verifier,
            residencyManager = residency,
            resourceProfiler = profiler,
            enginesByType = mapOf(RuntimeEngineType.CPU_REFERENCE to cpuAdapter),
        )
    }

    companion object {
        private const val DEFAULT_LIVE_BUFFER_POOL_CAPACITY = 4
    }
}
