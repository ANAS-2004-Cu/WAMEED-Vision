package com.wameed.vision.core.domain

import com.wameed.vision.core.common.DepthEstimate as CommonDepthEstimate

typealias WalkableAreaState = com.wameed.vision.core.common.WalkableAreaState
typealias DepthEstimateType = com.wameed.vision.core.common.DepthEstimateType
typealias DepthEstimate = CommonDepthEstimate

fun DepthEstimate.metricMetersOrNull(): Double? =
    (this as? CommonDepthEstimate.Metric)?.distanceMeters
