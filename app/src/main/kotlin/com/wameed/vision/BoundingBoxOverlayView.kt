package com.wameed.vision

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.wameed.vision.presentation.DetectedBoxUiModel

/**
 * High-contrast accessible camera bounding-box overlay (`NFR 5.7`, `WP-11`, `WP-12`).
 *
 * Renders object hazard boxes and consented/unregistered face boxes with stroke patterns,
 * symbol tags (`[!]`, `[+]`, `[F]`, `[?]`), relative direction, and approximate non-metric depth.
 */
class BoundingBoxOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    @Volatile
    private var boxes: List<DetectedBoxUiModel> = emptyList()

    private val hazardBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF3B30")
        style = Paint.Style.STROKE
        strokeWidth = CRITICAL_STROKE_PX
        pathEffect = DashPathEffect(floatArrayOf(DASH_ON_PX, DASH_OFF_PX), 0f)
    }

    private val nearBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF9F0A")
        style = Paint.Style.STROKE
        strokeWidth = NORMAL_STROKE_PX
    }

    private val standardBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#30D158")
        style = Paint.Style.STROKE
        strokeWidth = NORMAL_STROKE_PX
    }

    private val registeredFacePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#64D2FF")
        style = Paint.Style.STROKE
        strokeWidth = FACE_STROKE_PX
    }

    private val unregisteredFacePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFD60A")
        style = Paint.Style.STROKE
        strokeWidth = FACE_STROKE_PX
        pathEffect = DashPathEffect(floatArrayOf(DASH_ON_PX, DASH_OFF_PX), 0f)
    }

    private val labelBackgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC0A0A0C")
        style = Paint.Style.FILL
    }

    private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = LABEL_TEXT_PX
        isFakeBoldText = true
    }

    private val scratchRect = RectF()
    private val labelBgRect = RectF()

    fun setDetectedBoxes(newBoxes: List<DetectedBoxUiModel>) {
        boxes = newBoxes
        contentDescription = if (newBoxes.isEmpty()) {
            "No objects detected in current camera frame"
        } else {
            newBoxes.joinToString("; ") { box ->
                val dist = if (box.approximateDistanceLabel.isNotBlank()) {
                    " ${box.approximateDistanceLabel}"
                } else {
                    ""
                }
                "${box.label} ${box.confidencePercent}% ${box.directionLabel}$dist"
            }
        }
        invalidate()
    }

    fun currentBoxesSnapshot(): List<DetectedBoxUiModel> = boxes

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        for (box in boxes) {
            drawSingleBox(canvas, box, w, h)
        }
    }

    private fun drawSingleBox(
        canvas: Canvas,
        box: DetectedBoxUiModel,
        canvasW: Float,
        canvasH: Float,
    ) {
        val left = (box.leftNormalized * canvasW).coerceIn(0f, canvasW)
        val top = (box.topNormalized * canvasH).coerceIn(0f, canvasH)
        val right = (box.rightNormalized * canvasW).coerceIn(left, canvasW)
        val bottom = (box.bottomNormalized * canvasH).coerceIn(top, canvasH)
        scratchRect.set(left, top, right, bottom)

        val strokePaint = selectPaint(box)
        canvas.drawRoundRect(scratchRect, BOX_RADIUS_PX, BOX_RADIUS_PX, strokePaint)

        val tagPrefix = when {
            box.isFaceBox && box.isRegisteredFace -> "[F]"
            box.isFaceBox -> "[?]"
            box.isCriticalHazard -> "[!]"
            else -> "[+]"
        }
        val distPart = if (box.approximateDistanceLabel.isNotBlank()) {
            " • ${box.approximateDistanceLabel}"
        } else {
            ""
        }
        val caption = "$tagPrefix ${box.label} ${box.confidencePercent}% • ${box.directionLabel}$distPart"
        val textWidth = labelTextPaint.measureText(caption)
        val pillTop = (top - LABEL_HEIGHT_PX).coerceAtLeast(0f)
        val pillRight = (left + textWidth + LABEL_HORIZONTAL_PAD_PX).coerceAtMost(canvasW)
        labelBgRect.set(left, pillTop, pillRight, pillTop + LABEL_HEIGHT_PX)
        canvas.drawRoundRect(labelBgRect, PILL_RADIUS_PX, PILL_RADIUS_PX, labelBackgroundPaint)
        canvas.drawText(
            caption,
            left + LABEL_TEXT_OFFSET_X,
            pillTop + LABEL_HEIGHT_PX - LABEL_TEXT_BASELINE_OFFSET,
            labelTextPaint,
        )
    }

    private fun selectPaint(box: DetectedBoxUiModel): Paint = when {
        box.isFaceBox && box.isRegisteredFace -> registeredFacePaint
        box.isFaceBox -> unregisteredFacePaint
        box.isCriticalHazard -> hazardBoxPaint
        box.proximityLabel.contains("NEAR", ignoreCase = true) ||
            box.proximityLabel.contains("IMMEDIATE", ignoreCase = true) ||
            box.proximityLabel.contains("قريب") -> nearBoxPaint
        else -> standardBoxPaint
    }

    companion object {
        private const val CRITICAL_STROKE_PX = 8f
        private const val FACE_STROKE_PX = 6f
        private const val NORMAL_STROKE_PX = 5f
        private const val DASH_ON_PX = 18f
        private const val DASH_OFF_PX = 8f
        private const val BOX_RADIUS_PX = 10f
        private const val PILL_RADIUS_PX = 6f
        private const val LABEL_TEXT_PX = 32f
        private const val LABEL_HEIGHT_PX = 46f
        private const val LABEL_HORIZONTAL_PAD_PX = 20f
        private const val LABEL_TEXT_OFFSET_X = 10f
        private const val LABEL_TEXT_BASELINE_OFFSET = 12f
    }
}
