package com.wameed.vision.adapters.airuntime

import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.RecoveryMechanism
import java.util.concurrent.TimeUnit
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * Pure JVM detected-face observation with normalized upright coordinates and an L2-normalized
 * geometric landmark descriptor (`ADR-005`, `ADR-014`).
 */
class OfflineFaceObservation(
    val leftNormalized: Float,
    val topNormalized: Float,
    val rightNormalized: Float,
    val bottomNormalized: Float,
    val descriptor: FloatArray,
    val qualityScore: Float,
)

internal fun interface OfflineFaceDetectorBackend {
    fun detect(frame: YuvFramePixels): List<OfflineFaceObservation>
}

internal class RealMlKitFaceDetectorBackend(
    private val timeoutMs: Long = MlKitOfflineFaceDetectorAdapter.DEFAULT_FACE_TIMEOUT_MS,
) : OfflineFaceDetectorBackend {

    override fun detect(frame: YuvFramePixels): List<OfflineFaceObservation> {
        val nv21 = CocoLabelsCatalog.toNv21ByteArray(frame)
        val inputImage = InputImage.fromByteArray(
            nv21,
            frame.width,
            frame.height,
            frame.rotationDegrees,
            InputImage.IMAGE_FORMAT_NV21,
        )
        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setMinFaceSize(MIN_FACE_PROPORTION)
            .build()
        val client = FaceDetection.getClient(options)
        return try {
            val faces = Tasks.await(client.process(inputImage), timeoutMs, TimeUnit.MILLISECONDS)
            val normRot = ((frame.rotationDegrees % FULL_CIRCLE) + FULL_CIRCLE) % FULL_CIRCLE
            val rotW = if (normRot == RIGHT_ANGLE || normRot == THREE_QUARTER_TURN) frame.height else frame.width
            val rotH = if (normRot == RIGHT_ANGLE || normRot == THREE_QUARTER_TURN) frame.width else frame.height
            faces.map { face -> projectFace(face, rotW.toFloat(), rotH.toFloat()) }
        } finally {
            client.close()
        }
    }

    private fun projectFace(face: Face, imgW: Float, imgH: Float): OfflineFaceObservation {
        val box = face.boundingBox
        val left = (box.left / imgW).coerceIn(0f, 1f)
        val top = (box.top / imgH).coerceIn(0f, 1f)
        val right = (box.right / imgW).coerceIn(left, 1f)
        val bottom = (box.bottom / imgH).coerceIn(top, 1f)
        val boxW = (box.width().toFloat()).coerceAtLeast(1f)
        val boxH = (box.height().toFloat()).coerceAtLeast(1f)
        val descriptor = buildGeometricDescriptor(face, boxW, boxH)
        return OfflineFaceObservation(
            leftNormalized = left,
            topNormalized = top,
            rightNormalized = right,
            bottomNormalized = bottom,
            descriptor = descriptor,
            qualityScore = if ((right - left) >= GOOD_FACE_SIZE) HIGH_FACE_QUALITY else MODERATE_FACE_QUALITY,
        )
    }

    private fun buildGeometricDescriptor(face: Face, boxW: Float, boxH: Float): FloatArray {
        val raw = FloatArray(DESCRIPTOR_DIM)
        val leftEye = face.getLandmark(FaceLandmark.LEFT_EYE)?.position
        val rightEye = face.getLandmark(FaceLandmark.RIGHT_EYE)?.position
        val nose = face.getLandmark(FaceLandmark.NOSE_BASE)?.position
        val mouthLeft = face.getLandmark(FaceLandmark.MOUTH_LEFT)?.position
        val mouthRight = face.getLandmark(FaceLandmark.MOUTH_RIGHT)?.position
        val mouthBottom = face.getLandmark(FaceLandmark.MOUTH_BOTTOM)?.position
        val leftCheek = face.getLandmark(FaceLandmark.LEFT_CHEEK)?.position
        val rightCheek = face.getLandmark(FaceLandmark.RIGHT_CHEEK)?.position
        val centerX = face.boundingBox.exactCenterX()
        val centerY = face.boundingBox.exactCenterY()

        raw[IDX_ASPECT] = (boxW / boxH).coerceIn(0f, ASPECT_CAP)
        if (leftEye != null && rightEye != null) {
            raw[IDX_EYE_SPAN] = hypot(rightEye.x - leftEye.x, rightEye.y - leftEye.y) / boxW
            raw[IDX_LEFT_EYE_X] = (leftEye.x - centerX) / boxW
            raw[IDX_LEFT_EYE_Y] = (leftEye.y - centerY) / boxH
            raw[IDX_RIGHT_EYE_X] = (rightEye.x - centerX) / boxW
            raw[IDX_RIGHT_EYE_Y] = (rightEye.y - centerY) / boxH
        }
        if (nose != null) {
            raw[IDX_NOSE_X] = (nose.x - centerX) / boxW
            raw[IDX_NOSE_Y] = (nose.y - centerY) / boxH
            if (leftEye != null) {
                raw[IDX_EYE_NOSE_L] = hypot(nose.x - leftEye.x, nose.y - leftEye.y) / boxH
            }
            if (rightEye != null) {
                raw[IDX_EYE_NOSE_R] = hypot(nose.x - rightEye.x, nose.y - rightEye.y) / boxH
            }
        }
        if (mouthLeft != null && mouthRight != null) {
            raw[IDX_MOUTH_SPAN] = hypot(mouthRight.x - mouthLeft.x, mouthRight.y - mouthLeft.y) / boxW
        }
        if (nose != null && mouthBottom != null) {
            raw[IDX_NOSE_MOUTH] = hypot(mouthBottom.x - nose.x, mouthBottom.y - nose.y) / boxH
        }
        if (leftCheek != null && rightCheek != null) {
            raw[IDX_CHEEK_SPAN] = hypot(rightCheek.x - leftCheek.x, rightCheek.y - leftCheek.y) / boxW
        }
        if (mouthBottom != null) {
            raw[IDX_MOUTH_Y] = (mouthBottom.y - centerY) / boxH
        }
        raw[IDX_YAW] = (face.headEulerAngleY / EULER_NORM).coerceIn(-1f, 1f)
        raw[IDX_PITCH] = (face.headEulerAngleX / EULER_NORM).coerceIn(-1f, 1f)
        return normalizeL2(raw)
    }

    private fun normalizeL2(vector: FloatArray): FloatArray {
        var normSq = 0.0
        for (v in vector) normSq += v * v
        val norm = sqrt(normSq).toFloat()
        if (norm <= NORM_EPSILON) return vector
        return FloatArray(vector.size) { idx -> vector[idx] / norm }
    }

    companion object {
        private const val DESCRIPTOR_DIM = 16
        private const val MIN_FACE_PROPORTION = 0.12f
        private const val RIGHT_ANGLE = 90
        private const val THREE_QUARTER_TURN = 270
        private const val FULL_CIRCLE = 360
        private const val GOOD_FACE_SIZE = 0.14f
        private const val HIGH_FACE_QUALITY = 0.85f
        private const val MODERATE_FACE_QUALITY = 0.65f
        private const val ASPECT_CAP = 2.0f
        private const val EULER_NORM = 45f
        private const val NORM_EPSILON = 1e-6f
        private const val IDX_ASPECT = 0
        private const val IDX_EYE_SPAN = 1
        private const val IDX_LEFT_EYE_X = 2
        private const val IDX_LEFT_EYE_Y = 3
        private const val IDX_RIGHT_EYE_X = 4
        private const val IDX_RIGHT_EYE_Y = 5
        private const val IDX_NOSE_X = 6
        private const val IDX_NOSE_Y = 7
        private const val IDX_EYE_NOSE_L = 8
        private const val IDX_EYE_NOSE_R = 9
        private const val IDX_MOUTH_SPAN = 10
        private const val IDX_NOSE_MOUTH = 11
        private const val IDX_CHEEK_SPAN = 12
        private const val IDX_MOUTH_Y = 13
        private const val IDX_YAW = 14
        private const val IDX_PITCH = 15
    }
}

/**
 * Bundled offline ML Kit Face Detection & landmark descriptor extractor (`ADR-005`, `ADR-014`).
 */
class MlKitOfflineFaceDetectorAdapter internal constructor(
    private val clock: Clock,
    private val frameProvider: () -> YuvFramePixels?,
    private val backend: OfflineFaceDetectorBackend,
) {
    constructor(
        clock: Clock,
        frameProvider: () -> YuvFramePixels?,
        timeoutMs: Long = DEFAULT_FACE_TIMEOUT_MS,
    ) : this(
        clock = clock,
        frameProvider = frameProvider,
        backend = RealMlKitFaceDetectorBackend(timeoutMs),
    )

    fun detectFaces(): AppResult<List<OfflineFaceObservation>> {
        val frame = frameProvider() ?: return AppResult.Success(emptyList())
        return runCatching {
            backend.detect(frame)
        }.fold(
            onSuccess = { AppResult.Success(it) },
            onFailure = { err ->
                AppResult.Failure(
                    DomainError(
                        errorCode = "FACE_DETECTION_FAILED",
                        category = ErrorCategory.RUNTIME_ERROR,
                        recoverable = true,
                        retryable = true,
                        recommendedRecovery = RecoveryMechanism.DEGRADE,
                        source = "MlKitOfflineFaceDetectorAdapter",
                        occurredAtMonotonicMs = clock.monotonicMillis(),
                        diagnosticMessage = err.message ?: "Offline face detection unavailable",
                    ),
                )
            },
        )
    }

    companion object {
        const val DEFAULT_FACE_TIMEOUT_MS = 1_500L
    }
}
