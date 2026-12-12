package com.wameed.vision.core.common

/**
 * System-wide compute/memory/thermal operational pressure tier (`Phase 2`, Sec. 6).
 */
enum class SystemResourceState {
    NORMAL,
    CONSTRAINED,
    CRITICAL,
    RECOVERY,
}

/**
 * Scheduling priority tiers enforced across coordinated tasks and model residency (`Phase 2`, Sec. 6).
 */
enum class PriorityClass {
    SAFETY_CRITICAL,
    INTERACTIVE_FOREGROUND,
    BACKGROUND_USEFUL,
    OPTIONAL_ENHANCEMENT,
}
