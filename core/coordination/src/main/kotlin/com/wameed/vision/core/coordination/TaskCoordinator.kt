package com.wameed.vision.core.coordination

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.contracts.ExecutionStatus

/**
 * Coordinates bounded foreground/background execution lifecycles and preemption rules.
 */
interface TaskCoordinator {
    fun submit(taskDescriptor: CoordinatedTaskDescriptor): AppResult<ExecutionStatus>

    fun cancel(taskId: String): AppResult<ExecutionStatus>

    fun statusOf(taskId: String): ExecutionStatus
}

/**
 * Descriptor for a coordinated execution unit managed by [TaskCoordinator].
 */
data class CoordinatedTaskDescriptor(
    val taskId: String,
    val priority: TaskPriority,
    val deadlineMonotonicMillis: Long?,
)

/**
 * Scheduling priority tiers enforced by [TaskCoordinator].
 */
enum class TaskPriority {
    SAFETY_CRITICAL,
    INTERACTIVE,
    BACKGROUND,
}
