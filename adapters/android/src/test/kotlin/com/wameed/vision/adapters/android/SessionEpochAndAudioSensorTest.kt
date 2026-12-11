package com.wameed.vision.adapters.android

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.BufferId
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.platform.AudioCaptureState
import com.wameed.vision.core.contracts.platform.MotionSample
import com.wameed.vision.core.contracts.platform.SensorSampleReliability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.TIRAMISU])
class SessionEpochAndAudioSensorTest {

    @Test
    fun `P2-INT-016 sudden process death and cold restart mints new epoch and rejects stale handles`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val ids = DeterministicIdGenerator("epoch")
        val prefsName = "test_process_death_epoch"

        // Process 1 starts cleanly and registers a buffer handle
        val process1Guard = AndroidSessionEpochGuard(context, ids, prefsName = prefsName)
        val session1 = process1Guard.advanceEpochOnProcessStart()
        val buffer1 = BufferId("frame-101")
        process1Guard.registerHandle(session1, buffer1)
        assertEquals(1L, process1Guard.currentEpoch())
        assertTrue(process1Guard.isSessionValid(session1))
        assertTrue(process1Guard.isHandleValid(session1, buffer1))

        // Process 1 dies suddenly (zero onDestroy / zero stopSession / zero cleanup)
        // Process 2 starts cold reading the same SharedPreferences store
        val process2Guard = AndroidSessionEpochGuard(context, ids, prefsName = prefsName)
        val session2 = process2Guard.advanceEpochOnProcessStart()

        assertEquals(2L, process2Guard.currentEpoch())
        assertNotEquals(session1, session2)
        assertTrue(process2Guard.isSessionValid(session2))
        assertFalse(process2Guard.isSessionValid(session1))
        assertFalse(process2Guard.isHandleValid(session1, buffer1))
    }

    @Test
    fun `P2-INT-017 audio capture enforces permission handles revocation and recreates cleanly`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("aud")
        val epochGuard = AndroidSessionEpochGuard(context, ids, prefsName = "test_audio_perm")
        epochGuard.advanceEpochOnProcessStart()

        val permissionGranted = AtomicBoolean(false)
        val releasedCount = AtomicInteger(0)
        val startedCount = AtomicInteger(0)

        val adapter = AndroidAudioCaptureAdapter(
            context = context,
            clock = clock,
            sessionEpochGuard = epochGuard,
            recorderFactory = object : AudioRecorderFactory {
                override fun create(sampleRateHz: Int): AppResult<AudioRecordHandle> = AppResult.Success(
                    object : AudioRecordHandle {
                        override fun startRecording() {
                            startedCount.incrementAndGet()
                        }

                        override fun stopAndRelease() {
                            releasedCount.incrementAndGet()
                        }
                    },
                )
            },
            permissionChecker = { permissionGranted.get() },
        )

        // Rejected without user initiation or permission
        assertTrue(adapter.startCapture(userInitiated = false) is AppResult.Failure)
        val denied = adapter.startCapture(userInitiated = true)
        assertTrue(denied is AppResult.Failure)
        assertEquals(ErrorCategory.PERMISSION_ERROR, (denied as AppResult.Failure).error.category)
        assertEquals(AudioCaptureState.PERMISSION_DENIED, adapter.captureState.value)

        // Grant permission -> capture starts
        permissionGranted.set(true)
        assertTrue(adapter.startCapture(userInitiated = true) is AppResult.Success)
        assertEquals(AudioCaptureState.CAPTURING, adapter.captureState.value)
        assertEquals(1, startedCount.get())

        // Revoke permission mid-capture -> releases hardware and transitions to PERMISSION_DENIED
        permissionGranted.set(false)
        adapter.onPermissionRevoked()
        assertEquals(AudioCaptureState.PERMISSION_DENIED, adapter.captureState.value)
        assertEquals(1, releasedCount.get())

        // Re-grant permission -> clean recreation
        permissionGranted.set(true)
        assertTrue(adapter.startCapture(userInitiated = true) is AppResult.Success)
        assertEquals(AudioCaptureState.CAPTURING, adapter.captureState.value)
        assertEquals(2, startedCount.get())

        adapter.stopCapture("USER_DONE")
        assertEquals(AudioCaptureState.IDLE, adapter.captureState.value)
        assertEquals(2, releasedCount.get())
    }

    @Test
    fun `sensor gateway probes caveats and motion sample forbids authoritative heading claim`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val gateway = AndroidSensorGateway(context, clock)
        val probe = gateway.probeCapabilities()
        assertTrue(probe is AppResult.Success)
        val report = (probe as AppResult.Success).value
        assertTrue(report.magneticInterferenceCaveat.isNotBlank())
        assertTrue(report.driftCaveat.isNotBlank())

        assertThrows(IllegalArgumentException::class.java) {
            MotionSample(
                sessionId = AndroidSessionEpochGuard(context, prefsName = "test_motion").advanceEpochOnProcessStart(),
                sampleSequence = 1L,
                captureTimeMonotonicMs = 1_000L,
                coordinateFrame = CoordinateFrame.DEVICE_FRAME,
                reliability = SensorSampleReliability.VALID_CALIBRATED,
                authoritativeHeadingClaimed = true,
            )
        }

        val androidClock = AndroidClock()
        assertTrue(androidClock.wallClockMillis() > 0L)
        assertTrue(androidClock.monotonicMillis() >= 0L)
    }
}
