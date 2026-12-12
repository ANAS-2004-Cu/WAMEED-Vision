package com.wameed.vision.adapters.airuntime

import com.wameed.vision.core.common.BufferId
import com.wameed.vision.core.contracts.perception.HazardCategoryHint
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.util.zip.ZipInputStream
import kotlin.math.roundToInt

/**
 * Geometry and plane-stride metadata for [YuvFramePixels].
 */
data class YuvFrameGeometry(
    val width: Int,
    val height: Int,
    val rotationDegrees: Int,
    val yRowStride: Int,
    val uvRowStride: Int,
    val uvPixelStride: Int,
) {
    init {
        require(width > 0 && height > 0) { "Frame dimensions must be positive" }
    }
}

/**
 * Pure primitive YUV_420_888 plane snapshot detached from Android `ImageProxy` lifecycle
 * so native camera buffers can close immediately while perception runs safely.
 */
class YuvFramePixels(
    val bufferId: BufferId,
    val geometry: YuvFrameGeometry,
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

/**
 * COCO label catalog & YUV preprocessing utilities for on-device object detection and offline OCR/Face.
 */
object CocoLabelsCatalog {

    private const val BITS_PER_CHANNEL = 8
    private const val YUV_Y_OFFSET = 16
    private const val YUV_UV_OFFSET = 128
    private const val COEFF_C = 298
    private const val COEFF_E_R = 409
    private const val COEFF_D_G = 100
    private const val COEFF_E_G = 208
    private const val COEFF_D_B = 516
    private const val YUV_ROUNDING = 128
    private const val MAX_CHANNEL = 255
    private const val MAX_CHANNEL_F = 255f
    private const val BYTE_MASK = 0xFF
    private const val RIGHT_ANGLE = 90
    private const val HALF_TURN = 180
    private const val THREE_QUARTER_TURN = 270
    private const val FULL_CIRCLE = 360
    private const val NV21_NUMERATOR = 3
    private const val NV21_DENOMINATOR = 2

    private val defaultLabels: List<String> = listOf(
        "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat", "traffic light",
        "fire hydrant", "???", "stop sign", "parking meter", "bench", "bird", "cat", "dog", "horse", "sheep",
        "cow", "elephant", "bear", "zebra", "giraffe", "???", "backpack", "umbrella", "???", "???",
        "handbag", "tie", "suitcase", "frisbee", "skis", "snowboard", "sports ball", "kite", "baseball bat",
        "baseball glove", "skateboard", "surfboard", "tennis racket", "bottle", "???", "wine glass", "cup",
        "fork", "knife", "spoon", "bowl", "banana", "apple", "sandwich", "orange", "broccoli", "carrot",
        "hot dog", "pizza", "donut", "cake", "chair", "couch", "potted plant", "bed", "???", "dining table",
        "???", "???", "toilet", "???", "tv", "laptop", "mouse", "remote", "keyboard", "cell phone",
        "microwave", "oven", "toaster", "sink", "refrigerator", "???", "book", "clock", "vase", "scissors",
        "teddy bear", "hair drier", "toothbrush",
    )

    private val vehicleLabels = setOf("bicycle", "car", "motorcycle", "bus", "train", "truck")
    private val doorLabels = setOf("door")

    fun extractLabelsFromTfliteZip(modelBytes: ByteArray): List<String> {
        val parsed = runCatching {
            ZipInputStream(ByteArrayInputStream(modelBytes)).use { zip ->
                var entry = zip.nextEntry
                var result: List<String>? = null
                while (entry != null && result == null) {
                    val lowerName = entry.name.lowercase()
                    if (lowerName.endsWith("labels.txt") || lowerName.endsWith("labelmap.txt")) {
                        result = zip.readBytes()
                            .toString(Charsets.UTF_8)
                            .lineSequence()
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .toList()
                    }
                    entry = zip.nextEntry
                }
                result
            }
        }.getOrNull()
        return if (!parsed.isNullOrEmpty()) parsed else defaultLabels
    }

    fun resolveLabel(cocoClassIndex: Int, labels: List<String> = defaultLabels): String {
        val raw = labels.getOrNull(cocoClassIndex) ?: defaultLabels.getOrNull(cocoClassIndex) ?: "object"
        return if (raw == "???") "object" else raw
    }

    fun mapHazardCategory(label: String): HazardCategoryHint {
        val lower = label.lowercase()
        return when {
            lower == "person" -> HazardCategoryHint.PERSON
            lower in vehicleLabels -> HazardCategoryHint.MOVING_VEHICLE_OR_CART
            lower in doorLabels -> HazardCategoryHint.DOOR
            else -> HazardCategoryHint.GENERAL_OBSTACLE
        }
    }

    fun fillUprightRgbUint8Buffer(
        frame: YuvFramePixels,
        targetSize: Int,
        outBuffer: ByteBuffer,
    ) {
        fillUprightRgbBuffer(frame, targetSize, outBuffer, writeAsFloat32 = false)
    }

    fun fillUprightRgbBuffer(
        frame: YuvFramePixels,
        targetSize: Int,
        outBuffer: ByteBuffer,
        writeAsFloat32: Boolean,
    ) {
        outBuffer.clear()
        val normRot = ((frame.rotationDegrees % FULL_CIRCLE) + FULL_CIRCLE) % FULL_CIRCLE
        val rotW = if (normRot == RIGHT_ANGLE || normRot == THREE_QUARTER_TURN) frame.height else frame.width
        val rotH = if (normRot == RIGHT_ANGLE || normRot == THREE_QUARTER_TURN) frame.width else frame.height

        for (dy in 0 until targetSize) {
            val ry = ((dy + 0.5f) * rotH / targetSize).toInt().coerceIn(0, rotH - 1)
            for (dx in 0 until targetSize) {
                val rx = ((dx + 0.5f) * rotW / targetSize).toInt().coerceIn(0, rotW - 1)
                val (sx, sy) = mapRotatedToSource(rx, ry, normRot, frame.width, frame.height)
                writeRgbPixel(frame, sx, sy, outBuffer, writeAsFloat32)
            }
        }
        outBuffer.rewind()
    }

    fun toNv21ByteArray(frame: YuvFramePixels): ByteArray {
        val ySize = frame.width * frame.height
        val nv21 = ByteArray((ySize * NV21_NUMERATOR) / NV21_DENOMINATOR)
        for (row in 0 until frame.height) {
            val srcOffset = (row * frame.yRowStride).coerceIn(0, frame.yBytes.size)
            val copyLen = frame.width.coerceAtMost(frame.yBytes.size - srcOffset).coerceAtLeast(0)
            System.arraycopy(frame.yBytes, srcOffset, nv21, row * frame.width, copyLen)
        }
        var outIdx = ySize
        val halfH = frame.height / 2
        val halfW = frame.width / 2
        val uLen = frame.uBytes.size
        val vLen = frame.vBytes.size
        for (row in 0 until halfH) {
            for (col in 0 until halfW) {
                val uvOffset = row * frame.uvRowStride + col * frame.uvPixelStride
                val vByte = if (uvOffset in 0 until vLen) frame.vBytes[uvOffset] else 0
                val uByte = if (uvOffset in 0 until uLen) frame.uBytes[uvOffset] else 0
                if (outIdx + 1 < nv21.size) {
                    nv21[outIdx++] = vByte
                    nv21[outIdx++] = uByte
                }
            }
        }
        return nv21
    }

    private fun mapRotatedToSource(
        rx: Int,
        ry: Int,
        normRot: Int,
        srcW: Int,
        srcH: Int,
    ): Pair<Int, Int> = when (normRot) {
        RIGHT_ANGLE -> ry.coerceIn(0, srcW - 1) to (srcH - 1 - rx).coerceIn(0, srcH - 1)
        HALF_TURN -> (srcW - 1 - rx).coerceIn(0, srcW - 1) to (srcH - 1 - ry).coerceIn(0, srcH - 1)
        THREE_QUARTER_TURN -> (srcW - 1 - ry).coerceIn(0, srcW - 1) to rx.coerceIn(0, srcH - 1)
        else -> rx.coerceIn(0, srcW - 1) to ry.coerceIn(0, srcH - 1)
    }

    private fun writeRgbPixel(
        frame: YuvFramePixels,
        sx: Int,
        sy: Int,
        out: ByteBuffer,
        writeAsFloat32: Boolean,
    ) {
        val yIdx = sy * frame.yRowStride + sx
        val uvIdx = (sy / 2) * frame.uvRowStride + (sx / 2) * frame.uvPixelStride

        val yRaw = if (yIdx in frame.yBytes.indices) frame.yBytes[yIdx].toInt() and BYTE_MASK else 0
        val uRaw = if (uvIdx in frame.uBytes.indices) frame.uBytes[uvIdx].toInt() and BYTE_MASK else YUV_UV_OFFSET
        val vRaw = if (uvIdx in frame.vBytes.indices) frame.vBytes[uvIdx].toInt() and BYTE_MASK else YUV_UV_OFFSET

        val yNonNeg = (yRaw - YUV_Y_OFFSET).coerceAtLeast(0)
        val u = uRaw - YUV_UV_OFFSET
        val v = vRaw - YUV_UV_OFFSET

        val r = ((COEFF_C * yNonNeg + COEFF_E_R * v + YUV_ROUNDING) shr BITS_PER_CHANNEL).coerceIn(0, MAX_CHANNEL)
        val g = ((COEFF_C * yNonNeg - COEFF_D_G * u - COEFF_E_G * v + YUV_ROUNDING) shr BITS_PER_CHANNEL)
            .coerceIn(0, MAX_CHANNEL)
        val b = ((COEFF_C * yNonNeg + COEFF_D_B * u + YUV_ROUNDING) shr BITS_PER_CHANNEL).coerceIn(0, MAX_CHANNEL)

        if (writeAsFloat32) {
            out.putFloat(r / MAX_CHANNEL_F)
            out.putFloat(g / MAX_CHANNEL_F)
            out.putFloat(b / MAX_CHANNEL_F)
        } else {
            out.put(r.toByte())
            out.put(g.toByte())
            out.put(b.toByte())
        }
    }
}

private const val PERCENT_MULTIPLIER = 100.0

/**
 * Convenience converter calculating COCO ID -> normalized score key lookup.
 */
fun roundConfidencePercent(score: Double): Int = (score.coerceIn(0.0, 1.0) * PERCENT_MULTIPLIER).roundToInt()
