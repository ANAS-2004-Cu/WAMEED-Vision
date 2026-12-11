package com.wameed.vision.core.contracts

/**
 * Temporal validity axis of an observation, event, or evidence artifact evaluated strictly
 * against monotonic time (`Phase 2 Detailed Technical Design v1.3`, Sec. 3.2-3.3).
 *
 * Values: `FRESH`, `STALE`, `UNKNOWN`, `CONFLICT`, `INVALID`.
 */
typealias Freshness = com.wameed.vision.core.common.Freshness
