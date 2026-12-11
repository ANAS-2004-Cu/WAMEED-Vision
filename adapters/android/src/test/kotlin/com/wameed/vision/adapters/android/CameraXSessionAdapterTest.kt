package com.wameed.vision.adapters.android

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import androidx.camera.core.ImageProxy
import androidx.test.core.app.ApplicationProvider
import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.contracts.BufferDropReason
import com.wameed.vision.core.contracts.BufferLeaseState
import com.wameed.vision.core.contracts.platform.CameraCapabilityReport
import com.wameed.vision.core.contracts.platform.CameraSessionState
import com.wameed.vision.core.contracts.platform.PixelFormatType
import com.wameed.vision.core.coordination.DefaultBufferLeaseManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowCameraCharacteristics
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.TIRAMISU])
class CameraXSessionAdapterTest {

    private class FakeCameraBinder : CameraXAnalysisBinder {
        var boundCount = 0
        var unboundCount = 0
        var lastFormat: PixelFormatType? = null

        override fun bindAnalysis(
            preferredFormat: PixelFormatType,
            onImageProxy: (ImageProxy) -> Unit,
        ): AppResult<Unit> {
            boundCount++
            lastFormat = preferredFormat
            return AppResult.Success(Unit)
        }

        override fun unbindAll() {
            unboundCount++
        }
    }

    private fun stubReport(hwBuffer: Boolean = false): CameraCapabilityReport = CameraCapabilityReport(
        hasBackCamera = true,
        yuv420Supported = true,
        privateHardwareBufferSupported = hwBuffer,
        arCoreSupported = false,
        arCoreDepthSupported = false,
        sensorOrientationDegrees = 90,
        focalLengthMm = 4.2f,
        resolutionWidth = 1280,
        resolutionHeight = 720,
    )

    @Test
    fun `P2-INT-002 camera stop while two consumers hold leases drains active leases without double close`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("cam")
        val epochGuard = AndroidSessionEpochGuard(context, ids, prefsName = "test_cam_stop")
        epochGuard.advanceEpochOnProcessStart()

        val leaseManager = DefaultBufferLeaseManager(capacity = 2, clock = clock, idGenerator = ids)
        val binder = FakeCameraBinder()
        val adapter = CameraXSessionAdapter(
            clock = clock,
            idGenerator = ids,
            bufferLeaseManager = leaseManager,
            sessionEpochGuard = epochGuard,
            config = CameraAdapterConfig(
                capabilityProbe = object : CameraCapabilityProbe {
                    override fun probe() = AppResult.Success(stubReport())
                },
                cameraBinder = binder,
                permissionChecker = { true },
            ),
        )

        val sessionRes = adapter.startSession(userInitiated = true)
        assertTrue(sessionRes is AppResult.Success)
        assertEquals(CameraSessionState.ACTIVE, adapter.sessionState.value)

        val proxyCloseCount = AtomicInteger(0)
        val frameRes = adapter.ingestFrame(
            frame = RawFrameSpec(640, 480, 90, PixelFormatType.YUV_420_888, 460_800L),
            closeAction = { proxyCloseCount.incrementAndGet() },
        )
        assertTrue(frameRes is AppResult.Success)
        val bufferId = (frameRes as AppResult.Success).value.bufferId

        // 2 concurrent consumers acquire leases on the frame
        val lease1 = (leaseManager.acquireLease(bufferId, "detector") as AppResult.Success).value
        val lease2 = (leaseManager.acquireLease(bufferId, "depth") as AppResult.Success).value
        assertEquals(BufferLeaseState.LEASED, leaseManager.stateOf(bufferId))
        assertEquals(0, proxyCloseCount.get())

        // Camera Stop while 2 consumers remain active
        adapter.stopSession("USER_STOPPED")
        assertEquals(CameraSessionState.STOPPED, adapter.sessionState.value)
        assertEquals(1, binder.unboundCount)
        assertEquals(BufferLeaseState.EXPIRED, leaseManager.stateOf(bufferId))
        assertEquals(0, proxyCloseCount.get())

        // New frame intake and new lease acquisition are blocked immediately
        val rejectedAfterStop = adapter.ingestFrame(
            RawFrameSpec(640, 480, 90, PixelFormatType.YUV_420_888, 460_800L),
        ) {}
        assertTrue(rejectedAfterStop is AppResult.Failure)
        assertTrue(leaseManager.acquireLease(bufferId, "late-consumer") is AppResult.Failure)

        // Consumer 1 finishes -> still EXPIRED, proxy not closed yet
        adapter.releaseConsumerLease(lease1)
        assertEquals(BufferLeaseState.EXPIRED, leaseManager.stateOf(bufferId))
        assertEquals(0, proxyCloseCount.get())

        // Consumer 2 finishes -> RELEASED, proxy closed exactly once
        adapter.releaseConsumerLease(lease2)
        assertEquals(BufferLeaseState.RELEASED, leaseManager.stateOf(bufferId))
        assertEquals(1, proxyCloseCount.get())

        // Double-release safety -> proxy close count remains 1
        adapter.releaseConsumerLease(lease2)
        assertEquals(1, proxyCloseCount.get())
    }

    @Test
    fun `P2-INT-006 and P2-INT-017 permission revocation invalidates session and permits clean recreation`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("perm")
        val epochGuard = AndroidSessionEpochGuard(context, ids, prefsName = "test_cam_perm")
        epochGuard.advanceEpochOnProcessStart()

        val permissionGranted = AtomicBoolean(true)
        val leaseManager = DefaultBufferLeaseManager(capacity = 2, clock = clock, idGenerator = ids)
        val binder = FakeCameraBinder()
        val adapter = CameraXSessionAdapter(
            clock = clock,
            idGenerator = ids,
            bufferLeaseManager = leaseManager,
            sessionEpochGuard = epochGuard,
            config = CameraAdapterConfig(
                capabilityProbe = object : CameraCapabilityProbe {
                    override fun probe() = AppResult.Success(stubReport())
                },
                cameraBinder = binder,
                permissionChecker = { permissionGranted.get() },
            ),
        )

        // Non-user-initiated start is rejected
        assertTrue(adapter.startSession(userInitiated = false) is AppResult.Failure)
        assertEquals(CameraSessionState.STOPPED, adapter.sessionState.value)

        // User-initiated start succeeds
        assertTrue(adapter.startSession(userInitiated = true) is AppResult.Success)
        assertEquals(CameraSessionState.ACTIVE, adapter.sessionState.value)

        // Permission revoked mid-session
        permissionGranted.set(false)
        adapter.onPermissionRevoked()
        assertEquals(CameraSessionState.FAILED, adapter.sessionState.value)
        assertTrue(adapter.startSession(userInitiated = true) is AppResult.Failure)

        // Permission re-granted -> clean session recreation
        permissionGranted.set(true)
        val recreated = adapter.startSession(userInitiated = true)
        assertTrue(recreated is AppResult.Success)
        assertEquals(CameraSessionState.ACTIVE, adapter.sessionState.value)
        assertEquals(2, binder.boundCount)
    }

    @Test
    fun `AT-10 host queue bounding drops superseded frames under slow consumer without backlog`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("at10")
        val epochGuard = AndroidSessionEpochGuard(context, ids, prefsName = "test_cam_at10")
        epochGuard.advanceEpochOnProcessStart()

        // Capacity 2: frame 1 leased by slow consumer, frames 2..10 arrive rapidly
        val leaseManager = DefaultBufferLeaseManager(capacity = 2, clock = clock, idGenerator = ids)
        val adapter = CameraXSessionAdapter(
            clock = clock,
            idGenerator = ids,
            bufferLeaseManager = leaseManager,
            sessionEpochGuard = epochGuard,
            config = CameraAdapterConfig(
                capabilityProbe = object : CameraCapabilityProbe {
                    override fun probe() = AppResult.Success(stubReport())
                },
                cameraBinder = FakeCameraBinder(),
                permissionChecker = { true },
            ),
        )
        adapter.startSession(userInitiated = true)

        val closedFrames = AtomicInteger(0)
        val spec = RawFrameSpec(640, 480, 0, PixelFormatType.YUV_420_888, 460_800L)
        val firstFrame = (adapter.ingestFrame(spec) { closedFrames.incrementAndGet() } as AppResult.Success).value
        val slowLease = (leaseManager.acquireLease(firstFrame.bufferId, "slow-ocr") as AppResult.Success).value

        repeat(9) {
            clock.advanceBy(16L)
            adapter.ingestFrame(spec) { closedFrames.incrementAndGet() }
        }

        val metrics = leaseManager.metrics()
        assertTrue(metrics.activeAllocatedCount <= 2)
        assertTrue((metrics.dropCountsByReason[BufferDropReason.SUPERSEDED_LATEST_FRAME] ?: 0L) >= 7L)
        adapter.releaseConsumerLease(slowLease)
    }

    @Test
    fun `capability probing falls back to YUV_420_888 below API 29 and defaults arCoreDepthSupported false`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clock = FakeClock()
        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val characteristics = ShadowCameraCharacteristics.newCameraCharacteristics()
        val shadowChars = shadowOf(characteristics)
        shadowChars.set(CameraCharacteristics.LENS_FACING, CameraCharacteristics.LENS_FACING_BACK)
        shadowChars.set(CameraCharacteristics.SENSOR_ORIENTATION, 90)
        shadowChars.set(
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL,
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL,
        )
        shadowOf(cameraManager).addCamera("0", characteristics)

        val legacyProbe = AndroidCamera2CapabilityProbe(context, clock, apiLevelProvider = { 28 })
        val legacyReport = (legacyProbe.probe() as AppResult.Success).value
        assertTrue(legacyReport.hasBackCamera)
        assertTrue(legacyReport.yuv420Supported)
        assertFalse(legacyReport.privateHardwareBufferSupported)
        assertFalse(legacyReport.arCoreDepthSupported)

        val modernProbe = AndroidCamera2CapabilityProbe(context, clock, apiLevelProvider = { 29 })
        val modernReport = (modernProbe.probe() as AppResult.Success).value
        assertTrue(modernReport.privateHardwareBufferSupported)
        assertFalse(modernReport.arCoreDepthSupported)
    }
}
