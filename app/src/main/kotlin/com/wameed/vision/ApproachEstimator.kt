package com.wameed.vision

import kotlin.math.sqrt

/** Whether the gap to something is shrinking, and who is doing the moving. */
internal enum class Closing { NO, IT_COMES, YOU_GO }

/**
 * An object that keeps growing in the picture is getting nearer. If the phone's motion sensor shows the user is
 * standing, the object is coming; if the user is walking, it is reported as the user closing in, because one
 * camera cannot separate the two movements. While the phone is being turned nothing is judged.
 */
internal class ApproachEstimator {
    private data class Point(val atMs: Long, val value: Float)

    private val shaking = ArrayDeque<Point>()
    private val sizes = HashMap<String, ArrayDeque<Point>>()
    private var turnedAtMs: Long? = null

    /** [acceleration] is the size of the accelerometer vector, [turnRate] of the gyroscope's. */
    @Synchronized
    fun onMotion(acceleration: Float, turnRate: Float, nowMs: Long) {
        shaking.addLast(Point(nowMs, acceleration))
        trim(shaking, nowMs)
        if (turnRate > TURNING_RAD_PER_SEC) turnedAtMs = nowMs
    }

    /** [heights] holds the tallest box of each label in this frame, as a share of the picture. */
    @Synchronized
    fun closing(heights: Map<String, Float>, nowMs: Long): Map<String, Closing> {
        val turning = turnedAtMs?.let { nowMs - it < WINDOW_MS } ?: false
        if (turning) sizes.clear()
        sizes.values.forEach { trim(it, nowMs) }
        val walking = isWalking()
        return heights.mapValues { (label, height) ->
            val history = sizes.getOrPut(label) { ArrayDeque() }
            history.addLast(Point(nowMs, height))
            when {
                turning || !isGrowing(history) -> Closing.NO
                walking -> Closing.YOU_GO
                else -> Closing.IT_COMES
            }
        }
    }

    private fun isGrowing(history: ArrayDeque<Point>): Boolean {
        if (history.size < MIN_POINTS || history.last().atMs - history.first().atMs < MIN_SPAN_MS) return false
        val half = history.size / 2
        val before = history.take(half).map { it.value }.average()
        val after = history.takeLast(half).map { it.value }.average()
        return after > before * GROWTH
    }

    private fun isWalking(): Boolean {
        if (shaking.size < MIN_POINTS) return false
        val mean = shaking.sumOf { it.value.toDouble() } / shaking.size
        val variance = shaking.sumOf { (it.value - mean) * (it.value - mean) } / shaking.size
        return sqrt(variance) > WALKING_DEVIATION
    }

    private fun trim(points: ArrayDeque<Point>, nowMs: Long) {
        while (points.isNotEmpty() && nowMs - points.first().atMs > WINDOW_MS) points.removeFirst()
    }

    private companion object {
        const val WINDOW_MS = 2_500L
        const val MIN_SPAN_MS = 1_000L
        const val MIN_POINTS = 4
        const val GROWTH = 1.18
        const val WALKING_DEVIATION = 0.9
        const val TURNING_RAD_PER_SEC = 1.2f
    }
}
