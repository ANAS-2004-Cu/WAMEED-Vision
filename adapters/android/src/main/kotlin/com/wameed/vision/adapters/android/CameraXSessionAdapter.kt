package com.wameed.vision.adapters.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.UseCaseGroup
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.BufferId
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.LeaseId
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.contracts.BufferDescriptor
import com.wameed.vision.core.contracts.BufferLeaseManager
import com.wameed.vision.core.contracts.BufferLeaseState
import com.wameed.vision.core.contracts.BufferPoolKind
import com.wameed.vision.core.contracts.BufferRecord
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.LeaseToken
import com.wameed.vision.core.contracts.platform.CameraCapabilityReport
import com.wameed.vision.core.contracts.platform.CameraFrameMetadata
import com.wameed.vision.core.contracts.platform.CameraSessionGateway
import com.wameed.vision.core.contracts.platform.CameraSessionState
import com.wameed.vision.core.contracts.platform.PixelFormatType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Internal seam for probing Android Camera2/API capabilities so host Robolectric tests
 * can test API < 29 fallback vs API >= 29 HardwareBuffer support deterministically.
 */
internal interface CameraCapabilityProbe {
    fun probe(): AppResult<CameraCapabilityReport>
}

/**
 * Internal seam binding/unbinding CameraX `ImageAnalysis` (`STRATEGY_KEEP_ONLY_LATEST`).
 */
internal interface CameraXAnalysisBinder {
    fun bindAnalysis(
        preferredFormat: PixelFormatType,
        onImageProxy: (ImageProxy) -> Unit,
    ): AppResult<Unit>

    fun setLifecycleOwner(owner: LifecycleOwner?) = Unit

    fun attachPreview(previewView: PreviewView) = Unit

    fun detachPreview() = Unit

    /** One full-resolution upright photo, or null if the camera cannot provide it. */
    fun takePhoto(onPhoto: (Bitmap?) -> Unit): Unit = onPhoto(null)

    fun unbindAll()
}

/**
 * Geometry and plane-stride metadata for [ExtractedYuvPlaneData].
 */
data class ExtractedYuvGeometry(
    val width: Int,
    val height: Int,
    val rotationDegrees: Int,
    val yRowStride: Int,
    val uvRowStride: Int,
    val uvPixelStride: Int,
)

/**
 * Primitive `YUV_420_888` snapshot copied before [ImageProxy.close] (`ADR-005`).
 */
class ExtractedYuvPlaneData(
    val bufferId: BufferId,
    val geometry: ExtractedYuvGeometry,
    val yBytes: ByteArray,
    val uBytes: ByteArray,
    val vBytes: ByteArray,
) {
    val width: Int get() = geometry.width
    val height: Int get() = geometry.height
    val rotationDegrees: Int get() = geometry.rotationDegrees
    val yRowStride: Int get() = geometry.yRowStride
    val uvRowStride: Int get() = geometry.uvRowStride
    val uvPixelStride: Int get() = geometry.uvPixelStride
}

internal class AndroidCamera2CapabilityProbe(
    context: Context,
    private val clock: Clock,
    private val apiLevelProvider: () -> Int = { Build.VERSION.SDK_INT },
) : CameraCapabilityProbe {

    private val appContext = context.applicationContext

    override fun probe(): AppResult<CameraCapabilityReport> {
        val manager = appContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return AppResult.Failure(
                cameraError("CAMERA_SERVICE_UNAVAILABLE", ErrorCategory.RESOURCE_ERROR, clock.monotonicMillis()),
            )
        return runCatching {
            val backCameraId = manager.cameraIdList.firstOrNull { id ->
                val facing = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
                facing == CameraCharacteristics.LENS_FACING_BACK
            }
            if (backCameraId == null) {
                CameraCapabilityReport(
                    hasBackCamera = false,
                    yuv420Supported = false,
                    privateHardwareBufferSupported = false,
                    arCoreSupported = false,
                    arCoreDepthSupported = false,
                    sensorOrientationDegrees = 0,
                    focalLengthMm = null,
                    resolutionWidth = 0,
                    resolutionHeight = 0,
                )
            } else {
                buildReport(manager.getCameraCharacteristics(backCameraId))
            }
        }.fold(
            onSuccess = { AppResult.Success(it) },
            onFailure = {
                AppResult.Failure(
                    cameraError("CAMERA_CAPABILITY_PROBE_FAILED", ErrorCategory.RUNTIME_ERROR, clock.monotonicMillis()),
                )
            },
        )
    }

    private fun buildReport(chars: CameraCharacteristics): CameraCapabilityReport {
        val orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: DEFAULT_SENSOR_ORIENTATION
        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val arraySize = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val hwLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
        val supportsHardwareBuffer = apiLevelProvider() >= Build.VERSION_CODES.Q &&
            hwLevel != null &&
            hwLevel != CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
        return CameraCapabilityReport(
            hasBackCamera = true,
            yuv420Supported = true,
            privateHardwareBufferSupported = supportsHardwareBuffer,
            arCoreSupported = false,
            arCoreDepthSupported = false,
            sensorOrientationDegrees = orientation,
            focalLengthMm = focal,
            resolutionWidth = arraySize?.width() ?: DEFAULT_WIDTH,
            resolutionHeight = arraySize?.height() ?: DEFAULT_HEIGHT,
        )
    }

    companion object {
        private const val DEFAULT_SENSOR_ORIENTATION = 90
        private const val DEFAULT_WIDTH = 1280
        private const val DEFAULT_HEIGHT = 720
    }
}

internal class DefaultCameraXAnalysisBinder(
    context: Context,
    lifecycleOwnerProvider: () -> LifecycleOwner? = { null },
) : CameraXAnalysisBinder {
    private val appContext = context.applicationContext
    private var analysisExecutor: ExecutorService? = null
    @Volatile
    private var currentOwner: LifecycleOwner? = lifecycleOwnerProvider()
    @Volatile
    private var previewUseCase: Preview? = null
    @Volatile
    private var analysisUseCase: ImageAnalysis? = null
    @Volatile
    private var stillUseCase: ImageCapture? = null
    @Volatile
    private var previewSurfaceProvider: Preview.SurfaceProvider? = null

    override fun setLifecycleOwner(owner: LifecycleOwner?) {
        currentOwner = owner
    }

    override fun attachPreview(previewView: PreviewView) {
        previewSurfaceProvider = previewView.surfaceProvider
        val owner = currentOwner ?: return
        val providerFuture = ProcessCameraProvider.getInstance(appContext)
        providerFuture.addListener(
            {
                runCatching {
                    val provider = providerFuture.get()
                    val preview = previewUseCase ?: Preview.Builder().build().also { previewUseCase = it }
                    preview.surfaceProvider = previewSurfaceProvider
                    if (!provider.isBound(preview)) {
                        provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview)
                    }
                }
            },
            ContextCompat.getMainExecutor(appContext),
        )
    }

    override fun detachPreview() {
        previewSurfaceProvider = null
        val existingPreview = previewUseCase ?: return
        existingPreview.surfaceProvider = null
        val providerFuture = ProcessCameraProvider.getInstance(appContext)
        providerFuture.addListener(
            {
                runCatching {
                    val provider = providerFuture.get()
                    provider.unbind(existingPreview)
                }
            },
            ContextCompat.getMainExecutor(appContext),
        )
    }

    override fun bindAnalysis(
        preferredFormat: PixelFormatType,
        onImageProxy: (ImageProxy) -> Unit,
    ): AppResult<Unit> {
        val owner = currentOwner ?: return AppResult.Success(Unit)
        val executor = analysisExecutor ?: Executors.newSingleThreadExecutor().also { analysisExecutor = it }
        // Use portable 3-plane YUV_420_888 for ImageAnalysis so LiteRT & ML Kit share consistent YUV/NV21 buffers.
        val outputFormat = ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888

        val providerFuture = ProcessCameraProvider.getInstance(appContext)
        providerFuture.addListener(
            {
                runCatching {
                    val provider = providerFuture.get()
                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setOutputImageFormat(outputFormat)
                        .build()
                    analysis.setAnalyzer(executor) { imageProxy -> onImageProxy(imageProxy) }
                    analysisUseCase = analysis
                    provider.unbindAll()
                    val still = ImageCapture.Builder()
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                        .build()
                    val activeSurface = previewSurfaceProvider
                    val useCases = mutableListOf<UseCase>(analysis)
                    if (activeSurface != null) {
                        useCases += Preview.Builder().build().also {
                            it.surfaceProvider = activeSurface
                            previewUseCase = it
                        }
                    }
                    // Some cameras cannot run a photo stream next to the others; guidance matters more.
                    stillUseCase = runCatching {
                        provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, group(useCases + still))
                        still
                    }.getOrElse {
                        provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, group(useCases))
                        null
                    }
                }
            },
            ContextCompat.getMainExecutor(appContext),
        )
        return AppResult.Success(Unit)
    }

    private fun group(useCases: List<UseCase>): UseCaseGroup =
        UseCaseGroup.Builder().apply { useCases.forEach { addUseCase(it) } }.build()

    override fun takePhoto(onPhoto: (Bitmap?) -> Unit) {
        val still = stillUseCase
        val executor = analysisExecutor
        if (still == null || executor == null) {
            onPhoto(null)
            return
        }
        still.takePicture(
            executor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    onPhoto(image.use { runCatching { upright(it) }.getOrNull() })
                }

                override fun onError(exception: ImageCaptureException) {
                    onPhoto(null)
                }
            },
        )
    }

    private fun upright(image: ImageProxy): Bitmap {
        val bitmap = image.toBitmap()
        val rotation = Matrix().apply { postRotate(image.imageInfo.rotationDegrees.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, rotation, true)
    }

    override fun unbindAll() {
        stillUseCase = null
        runCatching {
            if (currentOwner != null) {
                ProcessCameraProvider.getInstance(appContext).get().unbindAll()
            }
        }
        analysisUseCase = null
        previewUseCase = null
        analysisExecutor?.shutdown()
        analysisExecutor = null
    }
}

internal data class CameraAdapterConfig(
    val capabilityProbe: CameraCapabilityProbe,
    val cameraBinder: CameraXAnalysisBinder,
    val permissionChecker: () -> Boolean,
    val frameTtlMs: Long = CameraXSessionAdapter.DEFAULT_FRAME_TTL_MS,
    val onFramePublished: (CameraFrameMetadata) -> Unit = {},
    val onYuvFrameExtracted: ((ExtractedYuvPlaneData) -> Unit)? = null,
)

internal data class RawFrameSpec(
    val width: Int,
    val height: Int,
    val rotationDegrees: Int,
    val pixelFormat: PixelFormatType,
    val byteSize: Long,
)

/**
 * Android CameraX acquisition adapter implementing [CameraSessionGateway] (`ADR-005`, `ADR-009`, `ADR-011`).
 *
 * Strictly owns [ImageProxy] lifecycle internally and never exposes `ImageProxy` or `HardwareBuffer`
 * in any public API.
 */
class CameraXSessionAdapter internal constructor(
    private val clock: Clock,
    private val idGenerator: IdGenerator,
    private val bufferLeaseManager: BufferLeaseManager,
    private val sessionEpochGuard: AndroidSessionEpochGuard,
    private val config: CameraAdapterConfig,
) : CameraSessionGateway {

    /** Takes one full-resolution photo for reading text; see [CameraXAnalysisBinder.takePhoto]. */
    val takePhoto: ((Bitmap?) -> Unit) -> Unit get() = config.cameraBinder::takePhoto

    var onYuvFrameListener: ((ExtractedYuvPlaneData) -> Unit)? = null

    constructor(
        context: Context,
        clock: Clock,
        idGenerator: IdGenerator,
        bufferLeaseManager: BufferLeaseManager,
        sessionEpochGuard: AndroidSessionEpochGuard,
        onFramePublished: (CameraFrameMetadata) -> Unit = {},
    ) : this(
        clock = clock,
        idGenerator = idGenerator,
        bufferLeaseManager = bufferLeaseManager,
        sessionEpochGuard = sessionEpochGuard,
        config = CameraAdapterConfig(
            capabilityProbe = AndroidCamera2CapabilityProbe(context, clock),
            cameraBinder = DefaultCameraXAnalysisBinder(context),
            permissionChecker = {
                ContextCompat.checkSelfPermission(
                    context.applicationContext,
                    Manifest.permission.CAMERA,
                ) == PackageManager.PERMISSION_GRANTED
            },
            frameTtlMs = DEFAULT_FRAME_TTL_MS,
            onFramePublished = onFramePublished,
        ),
    )

    private class CloseOnceHandle(private val closeAction: () -> Unit) {
        private val closed = AtomicBoolean(false)
        fun closeOnce() {
            if (closed.compareAndSet(false, true)) {
                closeAction()
            }
        }
    }

    private val lock = Any()
    private val _sessionState = MutableStateFlow(CameraSessionState.STOPPED)
    override val sessionState: StateFlow<CameraSessionState> = _sessionState.asStateFlow()

    private val sequenceCounter = AtomicLong(0L)
    private val closeHandles = ConcurrentHashMap<BufferId, CloseOnceHandle>()
    private var activeSessionId: SessionId? = null
    private var activeFormat: PixelFormatType = PixelFormatType.YUV_420_888

    override fun probeCapabilities(): AppResult<CameraCapabilityReport> = config.capabilityProbe.probe()

    override fun startSession(userInitiated: Boolean): AppResult<SessionId> {
        val nowMs = clock.monotonicMillis()
        val probeResult = if (userInitiated && config.permissionChecker()) config.capabilityProbe.probe() else null
        return when {
            !userInitiated -> AppResult.Failure(
                cameraError("CAMERA_REQUIRES_USER_INITIATION", ErrorCategory.PERMISSION_ERROR, nowMs),
            )
            !config.permissionChecker() -> {
                _sessionState.value = CameraSessionState.FAILED
                AppResult.Failure(cameraError("CAMERA_PERMISSION_DENIED", ErrorCategory.PERMISSION_ERROR, nowMs))
            }
            probeResult is AppResult.Failure -> {
                _sessionState.value = CameraSessionState.FAILED
                probeResult
            }
            probeResult is AppResult.Success && !probeResult.value.hasBackCamera -> {
                _sessionState.value = CameraSessionState.FAILED
                AppResult.Failure(cameraError("NO_BACK_CAMERA_AVAILABLE", ErrorCategory.RESOURCE_ERROR, nowMs))
            }
            else -> bindActiveSession((probeResult as AppResult.Success).value)
        }
    }

    private fun bindActiveSession(report: CameraCapabilityReport): AppResult<SessionId> {
        val preferredFormat = if (report.privateHardwareBufferSupported) {
            PixelFormatType.PRIVATE_HARDWARE_BUFFER
        } else {
            PixelFormatType.YUV_420_888
        }
        return synchronized(lock) {
            _sessionState.value = CameraSessionState.STARTING
            val sessionId = sessionEpochGuard.currentSessionId()
            activeSessionId = sessionId
            activeFormat = preferredFormat
            sequenceCounter.set(0L)

            val bindResult = config.cameraBinder.bindAnalysis(preferredFormat) { imageProxy ->
                handleIncomingImageProxy(imageProxy)
            }
            when (bindResult) {
                is AppResult.Success -> {
                    _sessionState.value = CameraSessionState.ACTIVE
                    AppResult.Success(sessionId)
                }
                is AppResult.Failure -> {
                    activeSessionId = null
                    _sessionState.value = CameraSessionState.FAILED
                    bindResult
                }
            }
        }
    }

    override fun stopSession(reason: String): AppResult<Unit> {
        synchronized(lock) {
            if (_sessionState.value == CameraSessionState.STOPPED) {
                return AppResult.Success(Unit)
            }
            _sessionState.value = CameraSessionState.STOPPING
            config.cameraBinder.unbindAll()
            val stoppingSession = activeSessionId
            activeSessionId = null
            if (stoppingSession != null) {
                val invalidated = bufferLeaseManager.invalidateSession(stoppingSession)
                invalidated.forEach { record ->
                    if (record.state == BufferLeaseState.RELEASED) {
                        finalizeBufferClose(stoppingSession, record.descriptor.bufferId)
                    }
                }
            }
            _sessionState.value = CameraSessionState.STOPPED
            return AppResult.Success(Unit)
        }
    }

    override fun onPermissionRevoked() {
        synchronized(lock) {
            config.cameraBinder.unbindAll()
            val revokedSession = activeSessionId
            activeSessionId = null
            if (revokedSession != null) {
                val invalidated = bufferLeaseManager.invalidateSession(revokedSession)
                invalidated.forEach { record ->
                    if (record.state == BufferLeaseState.RELEASED) {
                        finalizeBufferClose(revokedSession, record.descriptor.bufferId)
                    }
                }
            }
            _sessionState.value = CameraSessionState.FAILED
        }
    }

    override fun onSystemInterrupted(reason: String) {
        synchronized(lock) {
            config.cameraBinder.unbindAll()
            val interruptedSession = activeSessionId
            activeSessionId = null
            if (interruptedSession != null) {
                val invalidated = bufferLeaseManager.invalidateSession(interruptedSession)
                invalidated.forEach { record ->
                    if (record.state == BufferLeaseState.RELEASED) {
                        finalizeBufferClose(interruptedSession, record.descriptor.bufferId)
                    }
                }
            }
            _sessionState.value = CameraSessionState.INTERRUPTED
        }
    }

    /**
     * Releases a consumer lease through [BufferLeaseManager] and closes the backing frame handle
     * at most once when the buffer reaches [BufferLeaseState.RELEASED] (`P2-INT-002`).
     */
    fun releaseConsumerLease(leaseToken: LeaseToken): AppResult<BufferRecord> {
        val result = bufferLeaseManager.releaseLease(leaseToken.leaseId)
        if (result is AppResult.Success) {
            val record = result.value
            if (record.state == BufferLeaseState.RELEASED) {
                finalizeBufferClose(record.descriptor.sessionId, record.descriptor.bufferId)
            }
        }
        return result
    }

    /** The camera is bound to this owner, with or without a preview on screen. */
    val useLifecycleOwner: (LifecycleOwner) -> Unit get() = config.cameraBinder::setLifecycleOwner

    fun attachPreview(lifecycleOwner: LifecycleOwner, previewView: PreviewView) {
        config.cameraBinder.setLifecycleOwner(lifecycleOwner)
        config.cameraBinder.attachPreview(previewView)
    }

    fun detachPreview() {
        config.cameraBinder.detachPreview()
    }

    internal fun handleIncomingImageProxy(imageProxy: ImageProxy) {
        val format = if (imageProxy.format == android.graphics.ImageFormat.YUV_420_888) {
            PixelFormatType.YUV_420_888
        } else {
            activeFormat
        }
        val frameSpec = RawFrameSpec(
            width = imageProxy.width,
            height = imageProxy.height,
            rotationDegrees = imageProxy.imageInfo.rotationDegrees,
            pixelFormat = format,
            byteSize = estimateByteSize(imageProxy.width, imageProxy.height, format),
        )
        val extractor = onYuvFrameListener ?: config.onYuvFrameExtracted
        val capturedPlanes = extractYuvSnapshotOrNull(imageProxy, format, extractor != null)
        val res = ingestFrameWithHook(
            frame = frameSpec,
            onBeforePublish = { bufferId ->
                if (extractor != null && capturedPlanes != null) {
                    extractor(capturedPlanes.toPlaneData(bufferId, frameSpec))
                }
            },
            closeAction = { imageProxy.close() },
        )
        if (res is AppResult.Success && extractor != null && capturedPlanes != null) {
            val publishedId = res.value.bufferId
            val record = bufferLeaseManager.recordOf(publishedId)
            val isIdle = record != null && record.activeLeaseCount == 0 && record.activeNativeWorkCount == 0
            if (isIdle) {
                bufferLeaseManager.expire(publishedId)
                if (bufferLeaseManager.stateOf(publishedId) == BufferLeaseState.RELEASED) {
                    finalizeBufferClose(res.value.sessionId, publishedId)
                }
            }
        }
    }

    internal fun ingestFrame(
        frame: RawFrameSpec,
        closeAction: () -> Unit,
    ): AppResult<CameraFrameMetadata> = ingestFrameWithHook(frame, null, closeAction)

    private fun ingestFrameWithHook(
        frame: RawFrameSpec,
        onBeforePublish: ((BufferId) -> Unit)?,
        closeAction: () -> Unit,
    ): AppResult<CameraFrameMetadata> {
        closeHandles.entries.removeAll { (id, handleToClose) ->
            val st = bufferLeaseManager.stateOf(id)
            val stale = st == null || st == BufferLeaseState.RELEASED
            if (stale) handleToClose.closeOnce()
            stale
        }
        val handle = CloseOnceHandle(closeAction)
        val nowMs = clock.monotonicMillis()
        val sessionId = synchronized(lock) {
            if (_sessionState.value != CameraSessionState.ACTIVE) null else activeSessionId
        }
        val validSession = sessionId != null && sessionEpochGuard.isSessionValid(sessionId)
        val bufferId = idGenerator.nextBufferId()
        val sequence = sequenceCounter.incrementAndGet()
        val descriptor = if (validSession) {
            BufferDescriptor(
                bufferId = bufferId,
                sessionId = sessionId!!,
                poolKind = BufferPoolKind.LIVE_FRAME,
                byteSize = frame.byteSize,
                captureTimeMonotonicMs = nowMs,
                validUntilMonotonicMs = nowMs + config.frameTtlMs,
                sourceSequence = sequence,
                coordinateFrame = CoordinateFrame.IMAGE_FRAME,
            )
        } else {
            null
        }
        val allocResult = descriptor?.let { bufferLeaseManager.allocate(it) }
        return when {
            !validSession -> {
                handle.closeOnce()
                AppResult.Failure(cameraError("SESSION_NOT_ACTIVE", ErrorCategory.RESOURCE_ERROR, nowMs))
            }
            allocResult is AppResult.Failure -> {
                handle.closeOnce()
                allocResult
            }
            else -> publishAllocatedFrame(descriptor!!, frame, handle, onBeforePublish)
        }
    }

    private fun publishAllocatedFrame(
        descriptor: BufferDescriptor,
        frame: RawFrameSpec,
        handle: CloseOnceHandle,
        onBeforePublish: ((BufferId) -> Unit)? = null,
    ): AppResult<CameraFrameMetadata> {
        closeHandles[descriptor.bufferId] = handle
        sessionEpochGuard.registerHandle(descriptor.sessionId, descriptor.bufferId)

        val publishResult = bufferLeaseManager.publish(descriptor.bufferId)
        if (publishResult is AppResult.Failure) {
            finalizeBufferClose(descriptor.sessionId, descriptor.bufferId)
            return publishResult
        }

        val metadata = CameraFrameMetadata(
            bufferId = descriptor.bufferId,
            sessionId = descriptor.sessionId,
            sourceSequence = descriptor.sourceSequence,
            captureTimeMonotonicMs = descriptor.captureTimeMonotonicMs,
            rotationDegrees = frame.rotationDegrees,
            width = frame.width,
            height = frame.height,
            pixelFormat = frame.pixelFormat,
            coordinateFrame = CoordinateFrame.IMAGE_FRAME,
        )
        onBeforePublish?.invoke(descriptor.bufferId)
        config.onFramePublished(metadata)
        return AppResult.Success(metadata)
    }

    private fun finalizeBufferClose(sessionId: SessionId, bufferId: BufferId) {
        sessionEpochGuard.unregisterHandle(sessionId, bufferId)
        closeHandles.remove(bufferId)?.closeOnce()
    }

    companion object {
        const val DEFAULT_FRAME_TTL_MS = 1_500L
    }
}

private const val YUV_PLANE_COUNT_LIMIT = 3
private const val YUV_BYTES_NUMERATOR = 3L
private const val YUV_BYTES_DENOMINATOR = 2L
private const val RGBA_BYTES_PER_PIXEL = 4L

private class RawYuvPlaneTriple(
    val y: ByteArray,
    val u: ByteArray,
    val v: ByteArray,
    val yStride: Int,
    val uvStride: Int,
    val uvPixelStride: Int,
) {
    fun toPlaneData(bufferId: BufferId, frameSpec: RawFrameSpec): ExtractedYuvPlaneData = ExtractedYuvPlaneData(
        bufferId = bufferId,
        geometry = ExtractedYuvGeometry(
            width = frameSpec.width,
            height = frameSpec.height,
            rotationDegrees = frameSpec.rotationDegrees,
            yRowStride = yStride,
            uvRowStride = uvStride,
            uvPixelStride = uvPixelStride,
        ),
        yBytes = y,
        uBytes = u,
        vBytes = v,
    )
}

private fun extractYuvSnapshotOrNull(
    imageProxy: ImageProxy,
    format: PixelFormatType,
    shouldExtract: Boolean,
): RawYuvPlaneTriple? {
    val canRead = shouldExtract && format == PixelFormatType.YUV_420_888 &&
        imageProxy.planes.size >= YUV_PLANE_COUNT_LIMIT
    return if (!canRead) {
        null
    } else {
        RawYuvPlaneTriple(
            y = copyPlaneBytes(imageProxy.planes[0].buffer),
            u = copyPlaneBytes(imageProxy.planes[1].buffer),
            v = copyPlaneBytes(imageProxy.planes[2].buffer),
            yStride = imageProxy.planes[0].rowStride,
            uvStride = imageProxy.planes[1].rowStride,
            uvPixelStride = imageProxy.planes[1].pixelStride,
        )
    }
}

private fun estimateByteSize(width: Int, height: Int, format: PixelFormatType): Long = when (format) {
    PixelFormatType.YUV_420_888 -> (width.toLong() * height.toLong() * YUV_BYTES_NUMERATOR) / YUV_BYTES_DENOMINATOR
    else -> width.toLong() * height.toLong() * RGBA_BYTES_PER_PIXEL
}

private fun copyPlaneBytes(buffer: java.nio.ByteBuffer): ByteArray {
    val dup = buffer.duplicate()
    dup.rewind()
    val bytes = ByteArray(dup.remaining())
    dup.get(bytes)
    return bytes
}

private fun cameraError(code: String, category: ErrorCategory, nowMs: Long): DomainError = DomainError(
    errorCode = code,
    category = category,
    recoverable = category != ErrorCategory.PERMISSION_ERROR,
    retryable = false,
    recommendedRecovery = if (category == ErrorCategory.PERMISSION_ERROR) {
        RecoveryMechanism.REJECT
    } else {
        RecoveryMechanism.RECOVER
    },
    source = "CameraXSessionAdapter",
    occurredAtMonotonicMs = nowMs,
    diagnosticMessage = "Camera gateway status: $code",
)
