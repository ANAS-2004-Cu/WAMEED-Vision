package com.wameed.vision

import android.app.Application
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
import com.wameed.vision.core.coordination.DefaultBufferLeaseManager
import java.util.UUID

/**
 * Composition root shell for WAMEED-Vision.
 *
 * Advances the durable process epoch in [onCreate] so stale sessions/handles from prior killed
 * OS processes are rejected (`P2-INT-016`), and wires platform gateways without auto-starting
 * camera or microphone hardware on launch (`FR-061`, `FR-067`).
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
    }

    companion object {
        private const val DEFAULT_LIVE_BUFFER_POOL_CAPACITY = 4
    }
}
